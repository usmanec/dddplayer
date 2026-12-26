package top.rootu.dddplayer.player

import android.util.Log
import android.util.LruCache
import androidx.media3.common.C
import androidx.media3.common.DataReader
import top.rootu.dddplayer.logic.Mp4Fragments
import kotlin.math.abs

/**
 * Any keyframe of a fragmented MP4 segment, not only the first one: segments may be half a minute long.
 * The table at the beginning of the segment tells where the frames are, then only the needed one is downloaded.
 */
class FragmentKeyframes {
    // Tables of the last segments: neighbouring frames are usually in the same one
    private val fragments = LruCache<String, List<Pair<Long, Mp4Fragments.Fragment>>>(32)
    @Volatile
    private var parsed: Pair<ByteArray, Mp4Fragments.Track?>? = null

    /**
     * @param name of the segment, for the cache of tables
     * @param timeUs the needed moment of the video
     * @param segmentUs where the segment begins
     * @param length of the segment, [C.LENGTH_UNSET] if it is not known
     * @param openAt opens the segment at a position with a limit of length, without the init segment
     * @return null if the segment is of another kind: then its first keyframe has to do
     */
    fun read(name: String, init: ByteArray, timeUs: Long, segmentUs: Long, length: Long, openAt: (Long, Long) -> VideoPiece): Keyframe? {
        val offsetUs = timeUs - segmentUs
        val track = (parsed?.takeIf { it.first === init } ?: (init to runCatching { Mp4Fragments.parseInit(init) }.getOrNull()).also { parsed = it })
            .second ?: return null
        var cost = 0
        val known = fragments.get(name) ?: run {
            val list = ArrayList<Pair<Long, Mp4Fragments.Fragment>>()
            var position = 0L
            // A segment may consist of several fragments: each has its own table
            while (list.size < MAX_FRAGMENTS && (length == C.LENGTH_UNSET.toLong() || position < length)) {
                val (bytes, moofAt) = openAt(position, MAX_TABLE_BYTES).use { readTable(it) } ?: break
                cost += bytes.size
                val fragment = runCatching { Mp4Fragments.parseMoof(bytes, moofAt, track) }.getOrNull() ?: break
                list += position + moofAt to fragment
                if (fragment.endUs - list[0].second.startUs > offsetUs) break
                val mdat = Mp4Fragments.box(bytes, Mp4Fragments.box(bytes, moofAt)!!.end.toInt()) ?: break
                position += mdat.end
            }
            // Only a table read to its end may be used for other moments of the segment
            if (list.size <= 1) fragments.put(name, list)
            list
        }
        val startUs = known.firstOrNull()?.second?.startUs ?: return null
        val (moofPosition, best) = known.flatMap { (at, fragment) -> fragment.keyframes.map { at to it } }
            .minByOrNull { abs(it.second.timeUs - startUs - offsetUs) } ?: return null
        if (best.size > MAX_FRAME_BYTES) return null
        val sample = ByteArray(best.size)
        openAt(moofPosition + best.offset, best.size.toLong()).use { if (!readFully(it, sample)) return null }
        Log.d("SeekPreview", "$name: ${known.sumOf { it.second.keyframes.size }} keyframes, at ${(best.timeUs - startUs) / 1000} for ${offsetUs / 1000} ms")
        val whole = init + Mp4Fragments.single(track, sample)
        return KeyframeReader.read(BytesReader(whole))?.let { Keyframe(it.format, it.data, segmentUs + best.timeUs - startUs, cost + sample.size) }
    }

    /** The beginning of the segment up to `mdat` and its header, and where `moof` is. */
    private fun readTable(piece: VideoPiece): Pair<ByteArray, Int>? {
        var bytes = ByteArray(16 * 1024)
        var size = 0
        fun load(until: Int): Boolean {
            if (until > MAX_TABLE_BYTES) return false
            if (until > bytes.size) bytes = bytes.copyOf(maxOf(until, bytes.size * 2))
            while (size < until) {
                val count = piece.read(bytes, size, until - size)
                if (count == C.RESULT_END_OF_INPUT) return false
                size += count
            }
            return true
        }
        var at = 0
        var moofAt = -1
        while (load(at + 16)) {
            val box = Mp4Fragments.box(bytes, at, size) ?: return null
            if (box.type == "mdat") return if (moofAt < 0) null else bytes.copyOf(size) to moofAt
            if (box.type == "moof") moofAt = at
            if (box.end > MAX_TABLE_BYTES || !load(box.end.toInt())) return null
            at = box.end.toInt()
        }
        return null
    }

    private fun readFully(piece: VideoPiece, into: ByteArray): Boolean {
        var size = 0
        while (size < into.size) {
            val count = piece.read(into, size, into.size - size)
            if (count == C.RESULT_END_OF_INPUT) return false
            size += count
        }
        return true
    }

    private class BytesReader(private val bytes: ByteArray) : DataReader {
        private var position = 0
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return C.RESULT_END_OF_INPUT
            val count = minOf(length, bytes.size - position)
            System.arraycopy(bytes, position, buffer, offset, count)
            position += count
            return count
        }
    }

    private companion object {
        const val MAX_TABLE_BYTES = 1024L * 1024
        const val MAX_FRAME_BYTES = 4 * 1024 * 1024
        const val MAX_FRAGMENTS = 20
    }
}
