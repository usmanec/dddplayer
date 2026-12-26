package top.rootu.dddplayer.logic

import java.io.ByteArrayOutputStream

/** The tables of fragmented MP4 (HLS and DASH segments): where the keyframes are, without reading the frames themselves. */
object Mp4Fragments {
    private const val NON_SYNC = 0x10000
    // Hours of video: more is a broken table
    private const val MAX_SAMPLES = 1_000_000

    /** The video track of an init segment. [flags], [size] and [duration] are for samples that do not state their own. */
    class Track(val id: Int, val timescale: Long, val flags: Int, val size: Int, val duration: Int)

    /** [timeUs] is from the beginning of the timeline, [offset] from the beginning of `moof`. */
    class Sample(val timeUs: Long, val offset: Long, val size: Int)

    /** Keyframes of one fragment and the time where it ends. */
    class Fragment(val startUs: Long, val endUs: Long, val keyframes: List<Sample>)

    class Box(val type: String, val start: Int, val body: Int, val end: Long)

    /** Header of the box at [at], null if it is not there whole. */
    fun box(data: ByteArray, at: Int, limit: Int = data.size): Box? {
        if (at < 0 || at + 8 > limit) return null
        val type = String(data, at + 4, 4, Charsets.ISO_8859_1)
        val size = int(data, at).toLong() and 0xFFFFFFFFL
        return when {
            size == 1L && at + 16 <= limit -> Box(type, at, at + 16, at + long(data, at + 8)).takeIf { it.end >= it.body }
            size >= 8L -> Box(type, at, at + 8, at + size)
            else -> null
        }
    }

    fun parseInit(init: ByteArray): Track? {
        val moov = children(init, 0, init.size).firstOrNull { it.type == "moov" } ?: return null
        val boxes = inside(init, moov)
        for (trak in boxes.filter { it.type == "trak" }) {
            val trackBoxes = inside(init, trak)
            val mdia = inside(init, trackBoxes.firstOrNull { it.type == "mdia" } ?: continue)
            val hdlr = mdia.firstOrNull { it.type == "hdlr" } ?: continue
            if (String(init, hdlr.body + 8, 4, Charsets.ISO_8859_1) != "vide") continue
            val tkhd = trackBoxes.firstOrNull { it.type == "tkhd" } ?: continue
            val mdhd = mdia.firstOrNull { it.type == "mdhd" } ?: continue
            val id = int(init, tkhd.body + if (init[tkhd.body].toInt() == 1) 20 else 12)
            val timescale = int(init, mdhd.body + if (init[mdhd.body].toInt() == 1) 20 else 12)
            if (timescale <= 0) continue
            val trex = boxes.firstOrNull { it.type == "mvex" }?.let { inside(init, it) }
                ?.firstOrNull { it.type == "trex" && int(init, it.body + 4) == id }
            return Track(
                id, timescale.toLong(), trex?.let { int(init, it.body + 20) } ?: 0,
                trex?.let { int(init, it.body + 16) } ?: 0, trex?.let { int(init, it.body + 12) } ?: 0
            )
        }
        return null
    }

    /** [data] holds a whole `moof` at [at]. Null if it has nothing of the track or says too little. */
    fun parseMoof(data: ByteArray, at: Int, track: Track): Fragment? {
        val moof = box(data, at) ?: return null
        if (moof.type != "moof" || moof.end > data.size) return null
        for (traf in inside(data, moof).filter { it.type == "traf" }) {
            val boxes = inside(data, traf)
            val tfhd = boxes.firstOrNull { it.type == "tfhd" } ?: continue
            if (int(data, tfhd.body + 4) != track.id) continue
            return parseTrack(data, tfhd, boxes, track)
        }
        return null
    }

    private fun parseTrack(data: ByteArray, tfhd: Box, boxes: List<Box>, track: Track): Fragment? {
        val headFlags = int(data, tfhd.body) and 0xFFFFFF
        // An absolute offset is of no use when the segment is cut out of its file
        if (headFlags and 0x1 != 0) return null
        var pos = tfhd.body + 8
        if (headFlags and 0x2 != 0) pos += 4
        fun optional(flag: Int, default: Int) = if (headFlags and flag != 0) int(data, pos).also { pos += 4 } else default
        val defaultDuration = optional(0x8, track.duration)
        val defaultSize = optional(0x10, track.size)
        val defaultFlags = optional(0x20, track.flags)

        val tfdt = boxes.firstOrNull { it.type == "tfdt" } ?: return null
        val start = if (data[tfdt.body].toInt() == 1) long(data, tfdt.body + 4) else int(data, tfdt.body + 4).toLong() and 0xFFFFFFFFL
        var time = start
        var offset = -1L
        val keyframes = ArrayList<Sample>()
        for (trun in boxes.filter { it.type == "trun" }) {
            val flags = int(data, trun.body) and 0xFFFFFF
            val count = int(data, trun.body + 4)
            var at = trun.body + 8
            if (flags and 0x1 != 0) offset = int(data, at).toLong().also { at += 4 }
            if (offset < 0) return null
            val firstFlags = if (flags and 0x4 != 0) int(data, at).also { at += 4 } else null
            val entry = Integer.bitCount(flags and 0xF00) * 4
            if (count !in 0..MAX_SAMPLES || at + count.toLong() * entry > trun.end) return null
            for (i in 0 until count) {
                val duration = if (flags and 0x100 != 0) int(data, at).also { at += 4 } else defaultDuration
                val size = if (flags and 0x200 != 0) int(data, at).also { at += 4 } else defaultSize
                val own = if (flags and 0x400 != 0) int(data, at).also { at += 4 } else null
                if (flags and 0x800 != 0) at += 4
                if (size < 0) return null
                val sampleFlags = own ?: if (i == 0 && firstFlags != null) firstFlags else defaultFlags
                if (sampleFlags and NON_SYNC == 0 && size > 0) keyframes += Sample(time * 1_000_000 / track.timescale, offset, size)
                offset += size
                time += duration.toLong() and 0xFFFFFFFFL
            }
        }
        return Fragment(start * 1_000_000 / track.timescale, time * 1_000_000 / track.timescale, keyframes)
    }

    /** A fragment with one keyframe; it goes after the init segment. */
    fun single(track: Track, sample: ByteArray): ByteArray {
        fun moof(dataOffset: Int) = make("moof", make("mfhd", ints(0, 1)), make("traf",
            // The offset is counted from moof
            make("tfhd", ints(0x020000, track.id)), make("tfdt", ints(0, 0)),
            // Offset, then the size and flags of the only sample
            make("trun", ints(0x000601, 1, dataOffset, sample.size, 0x02000000))))
        return moof(moof(0).size + 8) + make("mdat", sample)
    }

    private fun make(type: String, vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ints(8 + parts.sumOf { it.size }), 0, 4)
        out.write(type.toByteArray(Charsets.ISO_8859_1), 0, 4)
        parts.forEach { out.write(it, 0, it.size) }
        return out.toByteArray()
    }

    private fun ints(vararg values: Int) = ByteArray(values.size * 4) { (values[it / 4] shr (24 - it % 4 * 8)).toByte() }

    private fun inside(data: ByteArray, box: Box) = children(data, box.body, minOf(box.end, data.size.toLong()).toInt())

    /** Boxes that are in the range whole. */
    private fun children(data: ByteArray, from: Int, to: Int): List<Box> {
        val list = ArrayList<Box>()
        var pos = from
        while (true) {
            val box = box(data, pos, to) ?: break
            if (box.end > to) break
            list += box
            pos = box.end.toInt()
        }
        return list
    }

    private fun long(data: ByteArray, at: Int): Long = (int(data, at).toLong() shl 32) or (int(data, at + 4).toLong() and 0xFFFFFFFFL)

    private fun int(data: ByteArray, at: Int): Int =
        (data[at].toInt() and 0xFF shl 24) or (data[at + 1].toInt() and 0xFF shl 16) or
            (data[at + 2].toInt() and 0xFF shl 8) or (data[at + 3].toInt() and 0xFF)
}
