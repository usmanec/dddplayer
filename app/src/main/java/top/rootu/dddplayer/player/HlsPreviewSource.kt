package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import java.io.Closeable
import java.io.IOException
import java.math.BigInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

/**
 * Keyframes of an HLS video for seek previews. A segment is read from its beginning only until its first keyframe:
 * often that is the first frame, but not everywhere.
 * The playlist is the one being played: a server may give access to one quality at a time.
 */
class HlsPreviewSource(
    private val createSource: () -> DataSource,
    private val playlist: HlsMediaPlaylist,
    /** Segments are asked for as the player does it, without a range: the server cannot tell a preview from playback. */
    private val likePlayer: Boolean = false,
    private val maxSegmentBytes: Int = 4 * 1024 * 1024
) : PreviewSource {
    private val fragments = FragmentKeyframes()

    // The last key and init segment: usually they are the same for the whole playlist
    @Volatile
    private var key: Pair<Uri, ByteArray>? = null
    @Volatile
    private var init: Pair<HlsMediaPlaylist.Segment, ByteArray>? = null

    // The last segment read: neighbouring tiles are often in the same one
    @Volatile
    private var last: Pair<Int, Keyframe>? = null

    override fun read(positionMs: Long, isNeeded: () -> Boolean): Keyframe? {
        if (!likePlayer) readFromTable(positionMs, isNeeded)?.let { return it }
        val index = nearest(positionMs)
        // A segment may have no keyframe at all, then the next one has it
        for (i in index..minOf(if (likePlayer) index else index + 1, playlist.segments.size - 1)) {
            last?.takeIf { it.first == i }?.let { return it.second }
            open(playlist.segments[i], isNeeded).use { piece ->
                KeyframeReader.read(piece)?.let {
                    // A fragmented MP4 has times of its own, in TS they are counted from the first frame
                    val offsetUs = it.timeUs.takeIf { time -> time in 0..playlist.segments[i].durationUs } ?: 0L
                    return Keyframe(it.format, it.data, playlist.segments[i].relativeStartTimeUs + offsetUs, piece.bytesRead)
                        .also { frame -> last = i to frame }
                }
            }
        }
        return null
    }

    /** For fragmented MP4 without encryption: the nearest keyframe wherever it is in the segment. */
    private fun readFromTable(positionMs: Long, isNeeded: () -> Boolean): Keyframe? {
        val number = playlist.segments.indexOfLast { it.relativeStartTimeUs <= positionMs * 1000 }.coerceAtLeast(0)
        val segment = playlist.segments.getOrNull(number) ?: return null
        val initSegment = segment.initializationSegment ?: return null
        if (playlist.protectionSchemes != null || segment.fullSegmentEncryptionKeyUri != null) return null
        return fragments.read("$number", initBytes(initSegment), positionMs * 1000, segment.relativeStartTimeUs, segment.byteRangeLength) { position, length ->
            openSegment(segment, ByteArray(0), isNeeded, position, length)
        }
    }

    private fun initBytes(segment: HlsMediaPlaylist.Segment): ByteArray =
        init?.takeIf { it.first === segment }?.second ?: readInit(segment).also { init = segment to it }

    private fun nearest(positionMs: Long): Int =
        playlist.segments.indices.minByOrNull { abs(playlist.segments[it].relativeStartTimeUs - positionMs * 1000) }
            ?: throw IOException("No segments")

    /** The segment that starts nearest to [positionMs], as a file of its own (TS or fragmented MP4). */
    @Throws(IOException::class)
    fun open(positionMs: Long, isNeeded: () -> Boolean = { true }): VideoPiece = open(playlist.segments[nearest(positionMs)], isNeeded)

    private fun open(segment: HlsMediaPlaylist.Segment, isNeeded: () -> Boolean): VideoPiece {
        if (playlist.protectionSchemes != null) throw UnsupportedPreviewException("DRM")
        val head = segment.initializationSegment?.let(::initBytes)
        return openSegment(segment, head ?: ByteArray(0), isNeeded)
    }

    private fun readInit(segment: HlsMediaPlaylist.Segment): ByteArray {
        val bytes = openSegment(segment, ByteArray(0), isNeeded = { true }).use { piece ->
            val buffer = ByteArray(MAX_INIT_BYTES)
            var size = 0
            while (size < buffer.size) {
                val count = piece.read(buffer, size, buffer.size - size)
                if (count == C.RESULT_END_OF_INPUT) break
                size += count
            }
            buffer.copyOf(size)
        }
        // The padding of an encrypted segment would break the MP4 that follows
        val padding = bytes.lastOrNull()?.toInt() ?: return bytes
        return if (segment.fullSegmentEncryptionKeyUri != null && padding in 1..KEY_BYTES && padding <= bytes.size)
            bytes.copyOf(bytes.size - padding) else bytes
    }

    private fun openSegment(
        segment: HlsMediaPlaylist.SegmentBase, head: ByteArray, isNeeded: () -> Boolean,
        position: Long = 0L, limit: Long = maxSegmentBytes.toLong()
    ): VideoPiece {
        val cipher = cipherFor(segment)
        val hasRange = segment.byteRangeLength != C.LENGTH_UNSET.toLong()
        val spec = DataSpec.Builder().setUri(UriUtil.resolveToUri(playlist.baseUri, segment.url))
            .setPosition((if (hasRange) segment.byteRangeOffset else 0L) + position)
            .setLength(
                when {
                    likePlayer -> segment.byteRangeLength
                    hasRange -> minOf(segment.byteRangeLength - position, limit)
                    else -> limit
                }
            )
            .build()
        val source = createSource()
        try {
            source.open(spec)
        } catch (e: IOException) {
            DataSourceUtil.closeQuietly(source)
            throw e
        }
        return VideoPiece(source, cipher, head, isNeeded)
    }

    private fun cipherFor(segment: HlsMediaPlaylist.SegmentBase): Cipher? {
        val keyUrl = segment.fullSegmentEncryptionKeyUri ?: return null
        val iv = segment.encryptionIV ?: throw IOException("No IV")
        val keyUri = UriUtil.resolveToUri(playlist.baseUri, keyUrl)
        val keyBytes = key?.takeIf { it.first == keyUri }?.second ?: readKey(keyUri).also { key = keyUri to it }
        val number = BigInteger(iv.lowercase().removePrefix("0x"), 16).toByteArray()
        val ivBytes = ByteArray(KEY_BYTES)
        // toByteArray may add a leading zero byte, or be shorter than 16 bytes
        val count = minOf(number.size, KEY_BYTES)
        System.arraycopy(number, number.size - count, ivBytes, KEY_BYTES - count, count)
        // The segment is not read to its end, so there is no padding to check
        return Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
        }
    }

    private fun readKey(uri: Uri): ByteArray {
        val source = createSource()
        try {
            source.open(DataSpec(uri))
            return DataSourceUtil.readExactly(source, KEY_BYTES)
        } finally {
            DataSourceUtil.closeQuietly(source)
        }
    }

    private companion object {
        const val KEY_BYTES = 16
        const val MAX_INIT_BYTES = 256 * 1024
    }
}

/** [head], then the decrypted segment while it is being downloaded. */
class VideoPiece internal constructor(
    private val source: DataSource,
    private val cipher: Cipher?,
    head: ByteArray,
    private val isNeeded: () -> Boolean
) : DataReader, Closeable {
    private var ready = head
    private var position = 0
    var bytesRead = 0
        private set
    private val encrypted = ByteArray(if (cipher != null) 16 * 1024 else 0)

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (position == ready.size) {
            if (!isNeeded()) throw PreviewNotNeededException()
            if (cipher == null) return source.read(buffer, offset, length).also { if (it > 0) bytesRead += it }
            val count = source.read(encrypted, 0, encrypted.size)
            if (count == C.RESULT_END_OF_INPUT) return count
            bytesRead += count
            // Null until a whole block has come
            ready = cipher.update(encrypted, 0, count) ?: ByteArray(0)
            position = 0
        }
        val count = minOf(length, ready.size - position)
        System.arraycopy(ready, position, buffer, offset, count)
        position += count
        return count
    }

    override fun close() = DataSourceUtil.closeQuietly(source)
}
