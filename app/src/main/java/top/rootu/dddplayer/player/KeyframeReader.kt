package top.rootu.dddplayer.player

import android.util.SparseArray
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import java.io.EOFException
import java.io.IOException

/** A frame that can be decoded alone. */
class Keyframe(
    val format: Format,
    val data: ByteArray,
    /** Its place in the video. [KeyframeReader] counts from the beginning of the piece it reads. */
    val timeUs: Long,
    /** How much was downloaded for it. */
    val cost: Int = data.size
)

/** Where the frames for seek previews come from. */
interface PreviewSource {
    /**
     * The keyframe nearest to [positionMs], null if it is broken. May be called from several threads.
     * Stops with [PreviewNotNeededException] when [isNeeded] turns false.
     */
    @Throws(IOException::class)
    fun read(positionMs: Long, isNeeded: () -> Boolean): Keyframe?
    fun release() {}
}

/** The user has passed this frame while it was loading. */
class PreviewNotNeededException : IOException()

/** This video will never give previews: there is no sense in asking for other frames. */
class UnsupportedPreviewException(message: String) : IOException(message)

/** Takes the first keyframe out of a segment (TS, fragmented MP4 or WebM) with Media3, in the player's own process. */
object KeyframeReader {
    private const val TS_SYNC = 0x47.toByte()
    private const val WEBM_SYNC = 0x1A.toByte()

    /** Reads [data] no further than its first keyframe. Null if there is none. */
    fun read(data: DataReader): Keyframe? {
        // The length is not told, otherwise the extractors look for something at the end
        val input = DefaultExtractorInput(data, 0, C.LENGTH_UNSET.toLong())
        val first = ByteArray(1)
        if (!input.peekFully(first, 0, 1, true)) return null
        input.resetPeekPosition()
        val extractor: Extractor = when (first[0]) {
            TS_SYNC -> TsExtractor(
                TsExtractor.MODE_HLS, TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA, SubtitleParser.Factory.UNSUPPORTED,
                TimestampAdjuster(0), DefaultTsPayloadReaderFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES),
                TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES
            )
            WEBM_SYNC -> MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED, MatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES)
            else -> FragmentedMp4Extractor(SubtitleParser.Factory.UNSUPPORTED, FragmentedMp4Extractor.FLAG_EMIT_RAW_SUBTITLE_DATA)
        }
        val output = KeyframeOutput()
        try {
            extractor.init(output)
            val position = PositionHolder()
            while (output.keyframe == null) {
                if (extractor.read(input, position) != Extractor.RESULT_CONTINUE) break
            }
        } catch (_: EOFException) {
            // The piece ended before its keyframe
        } finally {
            extractor.release()
        }
        return output.keyframe
    }
}

/** Keeps the first keyframe of the video track and skips everything else. */
internal class KeyframeOutput : ExtractorOutput {
    var keyframe: Keyframe? = null
        private set
    var seekMap: SeekMap? = null
        private set
    var hasVideo = false
        private set
    private val tracks = SparseArray<Track>()

    // The first video track; a cover is an image track or comes later
    private var video: Track? = null

    /** Before going to another place in the file. */
    fun reset() {
        keyframe = null
        for (i in 0 until tracks.size()) tracks.valueAt(i).clear()
    }

    override fun track(id: Int, type: Int): TrackOutput =
        tracks.get(id) ?: Track(type == C.TRACK_TYPE_VIDEO && video == null).also {
            tracks.put(id, it)
            if (type == C.TRACK_TYPE_VIDEO && video == null) video = it
        }
    override fun endTracks() {}
    override fun seekMap(seekMap: SeekMap) {
        this.seekMap = seekMap
    }

    private inner class Track(private val isVideo: Boolean) : TrackOutput {
        private var format: Format? = null
        private var data = ByteArray(if (isVideo) 256 * 1024 else 4 * 1024)
        private var size = 0

        fun clear() {
            size = 0
        }

        override fun format(format: Format) {
            if (!isVideo || !MimeTypes.isVideo(format.sampleMimeType)) return
            this.format = format
            hasVideo = true
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            reserve(length)
            val count = input.read(data, size, length)
            if (count == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return count
                throw EOFException()
            }
            size += count
            return count
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            reserve(length)
            data.readBytes(this.data, size, length)
            size += length
        }

        private fun reserve(length: Int) {
            // Sound is only skipped, there is no need to keep it
            if (!isVideo) size = 0
            if (size + length > data.size) data = data.copyOf(maxOf(size + length, data.size * 2))
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            if (!isVideo) return
            val end = this.size - offset
            val start = end - size
            val format = format
            if (keyframe == null && format != null && start >= 0 && flags and C.BUFFER_FLAG_KEY_FRAME != 0) {
                keyframe = Keyframe(format, data.copyOfRange(start, end), timeUs)
            }
            // What belongs to the next frame stays
            System.arraycopy(data, end, data, 0, offset)
            this.size = offset
        }
    }
}
