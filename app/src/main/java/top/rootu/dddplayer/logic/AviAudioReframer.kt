package top.rootu.dddplayer.logic

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.DtsUtil
import androidx.media3.extractor.MpegAudioUtil
import kotlin.math.abs

/**
 * Re-frames raw compressed audio chunks (`01wb`) from AVI containers into complete,
 * frame-aligned AC-3, E-AC-3, MPEG/MP3, or DTS packets.
 *
 * Media3's `AviExtractor` forwards each AVI chunk verbatim without frame alignment.
 * When chunks split frames across boundaries or start mid-frame after a seek,
 * `FfmpegAudioDecoder` rejects them with `AVERROR_INVALIDDATA` (`Invalid data found when processing input`),
 * starving `AudioTrack` and eventually triggering `StuckPlayerException`.
 */
@UnstableApi
class AviAudioReframer(
    private val mimeType: String,
    private val expectedSampleRate: Int = 0
) {
    private data class FrameInfo(
        val frameSize: Int,
        val sampleCount: Int,
        val sampleRate: Int
    )

    private var buffer = ByteArray(INITIAL_CAPACITY)
    private var size = 0
    private var synced = false
    private var anchorTimeUs = C.TIME_UNSET
    private var emittedSamplesSinceAnchor = 0L
    private var anchorSampleRate = 0

    private val bitArray = ParsableBitArray()
    private val mpegHeader = MpegAudioUtil.Header()
    private val headerScratch = ByteArray(16)

    /** Clears buffered partial data and resets sync/timestamp state (call on seek). */
    fun reset() {
        size = 0
        synced = false
        anchorTimeUs = C.TIME_UNSET
        emittedSamplesSinceAnchor = 0L
        anchorSampleRate = 0
    }

    private fun currentTimeUs(): Long {
        if (anchorTimeUs == C.TIME_UNSET) return C.TIME_UNSET
        if (anchorSampleRate <= 0) return anchorTimeUs
        return anchorTimeUs + (emittedSamplesSinceAnchor * 1_000_000L) / anchorSampleRate
    }

    /**
     * Appends raw AVI chunk bytes and invokes [onFrame] for every complete, aligned audio frame.
     */
    fun feed(
        data: ByteArray,
        offset: Int,
        length: Int,
        chunkTimeUs: Long,
        onFrame: (frame: ByteArray, frameSize: Int, timeUs: Long) -> Unit
    ) {
        if (length <= 0) return
        ensureCapacity(size + length)
        System.arraycopy(data, offset, buffer, size, length)
        size += length

        val estimatedNowUs = currentTimeUs()
        if (chunkTimeUs != C.TIME_UNSET &&
            (estimatedNowUs == C.TIME_UNSET || abs(estimatedNowUs - chunkTimeUs) > MAX_TIMESTAMP_DRIFT_US)
        ) {
            anchorTimeUs = chunkTimeUs
            emittedSamplesSinceAnchor = 0L
        }

        val minHeader = minHeaderBytes()
        var pos = 0
        while (pos + minHeader <= size) {
            val info = parseHeaderAt(pos)
            if (info == null) {
                synced = false
                pos++
                continue
            }

            if (!synced) {
                // Require a matching next sync header to avoid locking onto false syncwords in payload
                val nextPos = pos + info.frameSize
                if (nextPos + minHeader > size) {
                    // Wait for more bytes before deciding
                    break
                }
                val nextInfo = parseHeaderAt(nextPos)
                if (nextInfo != null && nextInfo.sampleRate == info.sampleRate) {
                    synced = true
                } else {
                    pos++
                    continue
                }
            }

            if (pos + info.frameSize > size) {
                // Incomplete tail frame — keep it for the next AVI chunk
                break
            }

            if (anchorSampleRate != info.sampleRate) {
                val nowUs = currentTimeUs()
                if (nowUs != C.TIME_UNSET) {
                    anchorTimeUs = nowUs
                    emittedSamplesSinceAnchor = 0L
                }
                anchorSampleRate = info.sampleRate
            }

            val frame = ByteArray(info.frameSize)
            System.arraycopy(buffer, pos, frame, 0, info.frameSize)
            val frameTimeUs = currentTimeUs().takeIf { it != C.TIME_UNSET } ?: chunkTimeUs
            onFrame(frame, info.frameSize, frameTimeUs)

            if (anchorTimeUs != C.TIME_UNSET && info.sampleRate > 0 && info.sampleCount > 0) {
                emittedSamplesSinceAnchor += info.sampleCount.toLong()
            }
            pos += info.frameSize
        }

        compact(pos)
        // Safety cap: drop old garbage if sync cannot be found in a corrupted stream
        if (size > MAX_BUFFER_BYTES) {
            compact(size - MAX_BUFFER_BYTES / 2)
            synced = false
        }
    }

    private fun minHeaderBytes(): Int = when (mimeType) {
        MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L1, MimeTypes.AUDIO_MPEG_L2 -> 4
        else -> 16
    }

    private fun parseHeaderAt(pos: Int): FrameInfo? = when (mimeType) {
        MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3 -> parseAc3(pos)
        MimeTypes.AUDIO_MPEG, MimeTypes.AUDIO_MPEG_L1, MimeTypes.AUDIO_MPEG_L2 -> parseMpeg(pos)
        MimeTypes.AUDIO_DTS -> parseDts(pos)
        else -> null
    }

    private fun parseAc3(pos: Int): FrameInfo? {
        if (pos + 16 > size) return null
        if ((buffer[pos].toInt() and 0xFF) != 0x0B || (buffer[pos + 1].toInt() and 0xFF) != 0x77) {
            return null
        }
        System.arraycopy(buffer, pos, headerScratch, 0, 16)
        bitArray.reset(headerScratch, 16)
        val info = try {
            Ac3Util.parseAc3SyncframeInfo(bitArray)
        } catch (_: Exception) {
            return null
        }
        if (info.frameSize <= 6 || info.frameSize > MAX_FRAME_SIZE) return null
        if (info.sampleRate <= 0 || info.sampleCount <= 0) return null
        if (expectedSampleRate > 0 && info.sampleRate != expectedSampleRate) return null
        return FrameInfo(info.frameSize, info.sampleCount, info.sampleRate)
    }

    private fun parseMpeg(pos: Int): FrameInfo? {
        if (pos + 4 > size) return null
        val b0 = buffer[pos].toInt() and 0xFF
        val b1 = buffer[pos + 1].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val word = (b0 shl 24) or
            (b1 shl 16) or
            ((buffer[pos + 2].toInt() and 0xFF) shl 8) or
            (buffer[pos + 3].toInt() and 0xFF)
        if (!mpegHeader.setForHeaderData(word)) return null
        if (mpegHeader.frameSize < 4 || mpegHeader.frameSize > MAX_FRAME_SIZE) return null
        if (mpegHeader.sampleRate <= 0 || mpegHeader.samplesPerFrame <= 0) return null
        if (expectedSampleRate > 0 && mpegHeader.sampleRate != expectedSampleRate) return null
        return FrameInfo(mpegHeader.frameSize, mpegHeader.samplesPerFrame, mpegHeader.sampleRate)
    }

    private fun parseDts(pos: Int): FrameInfo? {
        if (pos + 16 > size) return null
        val word = ((buffer[pos].toInt() and 0xFF) shl 24) or
            ((buffer[pos + 1].toInt() and 0xFF) shl 16) or
            ((buffer[pos + 2].toInt() and 0xFF) shl 8) or
            (buffer[pos + 3].toInt() and 0xFF)
        if (DtsUtil.getFrameType(word) != DtsUtil.FRAME_TYPE_CORE) return null
        System.arraycopy(buffer, pos, headerScratch, 0, 16)
        val frameSize = try {
            DtsUtil.getDtsFrameSize(headerScratch)
        } catch (_: Exception) {
            return null
        }
        val sampleCount = try {
            DtsUtil.parseDtsAudioSampleCount(headerScratch)
        } catch (_: Exception) {
            return null
        }
        if (frameSize < 16 || frameSize > MAX_FRAME_SIZE || sampleCount <= 0) return null
        val sampleRate = expectedSampleRate.takeIf { it > 0 } ?: return null
        return FrameInfo(frameSize, sampleCount, sampleRate)
    }

    private fun ensureCapacity(needed: Int) {
        if (needed <= buffer.size) return
        var newCap = buffer.size.coerceAtLeast(INITIAL_CAPACITY)
        while (newCap < needed) newCap *= 2
        buffer = buffer.copyOf(newCap)
    }

    private fun compact(consumed: Int) {
        if (consumed <= 0) return
        val remaining = size - consumed
        if (remaining > 0) {
            System.arraycopy(buffer, consumed, buffer, 0, remaining)
        }
        size = remaining.coerceAtLeast(0)
    }

    companion object {
        private const val INITIAL_CAPACITY = 16 * 1024
        private const val MAX_FRAME_SIZE = 16 * 1024
        private const val MAX_BUFFER_BYTES = 64 * 1024
        private const val MAX_TIMESTAMP_DRIFT_US = 500_000L

        fun isSupported(mimeType: String?): Boolean = when (mimeType) {
            MimeTypes.AUDIO_AC3,
            MimeTypes.AUDIO_E_AC3,
            MimeTypes.AUDIO_MPEG,
            MimeTypes.AUDIO_MPEG_L1,
            MimeTypes.AUDIO_MPEG_L2,
            MimeTypes.AUDIO_DTS -> true
            else -> false
        }
    }
}
