package top.rootu.dddplayer.logic

/**
 * Places inside a file from which it can be read, each with its own time: clusters of Matroska, fragments of MP4, keyframes of
 * FLV. With them a file without an index can be seeked: jump, look at the time, jump closer.
 */
abstract class ContainerMarks {
    /** So many bytes from the beginning of a mark are enough for [timeAt]. */
    abstract val headerSize: Int

    /** The beginning of the file: scales of time and the like. */
    open fun readHead(head: ByteArray, size: Int) = Unit

    /** Time in microseconds if a mark begins at [at], -1 if not. */
    abstract fun timeAt(data: ByteArray, at: Int, end: Int): Long

    /**
     * Whether a mark may begin in the middle of a group of frames: it is of use only with a keyframe in it at or before the target.
     */
    open val hasKeyframesInside: Boolean get() = false

    /** The first mark that is wholly within [from]..[end], -1 if there is none. */
    fun find(data: ByteArray, from: Int, end: Int): Int = (from..end - headerSize).firstOrNull { timeAt(data, it, end) >= 0 } ?: -1

    protected fun byte(data: ByteArray, at: Int) = data[at].toInt() and 0xFF

    protected fun number(data: ByteArray, at: Int, size: Int): Long {
        var value = 0L
        for (i in at until at + size) value = value shl 8 or byte(data, i).toLong()
        return value
    }

    class Matroska : ContainerMarks() {
        private companion object {
            const val TRACKS = 0x1654AE6BL
        }

        private var scaleNs = 1_000_000L
        private var videoTrack = -1L

        override val headerSize = 32

        // A cluster may begin in the middle of a group of frames
        override val hasKeyframesInside get() = videoTrack > 0

        override fun readHead(head: ByteArray, size: Int) {
            // The first one may be only a mention in the table of contents
            for (i in 0 until size - 8) if (videoTrack < 0 && head[i] == 0x16.toByte() && number(head, i, 4) == TRACKS) {
                element(head, i, size)?.let { readTracks(head, it.body, minOf(it.end, size.toLong()).toInt()) }
            }
            // TimestampScale: 2A D7 B1, one byte of length, the number
            for (i in 0 until size - 12) {
                if (head[i] != 0x2A.toByte() || number(head, i, 3) != 0x2AD7B1L) continue
                val length = byte(head, i + 3) and 0x7F
                if (byte(head, i + 3) < 0x80 || length !in 1..8) continue
                scaleNs = number(head, i + 4, length).takeIf { it in 1..1_000_000_000 } ?: scaleNs
                return
            }
        }

        private fun readTracks(head: ByteArray, from: Int, to: Int) {
            children(head, from, to) { entry ->
                if (entry.id != 0xAEL) return@children
                var number = -1L
                var isVideo = false
                children(head, entry.body, minOf(entry.end, to.toLong()).toInt()) {
                    val length = (it.end - it.body).toInt()
                    if (it.id == 0xD7L && length in 1..8 && it.end <= to) number = number(head, it.body, length)
                    if (it.id == 0x83L && length in 1..8 && it.end <= to) isVideo = number(head, it.body, length) == 1L
                }
                if (isVideo && videoTrack < 0) videoTrack = number
            }
        }

        private inline fun children(data: ByteArray, from: Int, to: Int, use: (Element) -> Unit) {
            var at = from
            while (at < to - 2) {
                val element = element(data, at, to) ?: return
                use(element)
                if (element.end >= to) return
                at = element.end.toInt()
            }
        }

        class Element(val id: Long, val body: Int, val end: Long)

        /** Null if its header does not fit before [limit]. An unknown size counts as endless. */
        fun element(data: ByteArray, at: Int, limit: Int): Element? {
            if (at >= limit) return null
            val idLength = Integer.numberOfLeadingZeros(byte(data, at)) - 23
            if (idLength > 4 || at + idLength >= limit) return null
            val sizeLength = Integer.numberOfLeadingZeros(byte(data, at + idLength)) - 23
            val body = at + idLength + sizeLength
            if (sizeLength > 8 || body > limit) return null
            val mask = (1L shl 7 * sizeLength) - 1
            val size = number(data, at + idLength, sizeLength) and mask
            return Element(number(data, at, idLength), body, if (size == mask) Long.MAX_VALUE else body + size)
        }

        /** Time of the video keyframe in the block that is [element], relative to its cluster; null if it is something else. */
        fun keyframeUs(data: ByteArray, element: Element, limit: Int): Long? {
            var block = element
            if (element.id == 0xA0L) {
                block = element(data, element.body, limit)?.takeIf { it.id == 0xA1L } ?: return null
                // What follows the block in its group tells that it depends on another one; it is seen only if the frame is small
                val next = if (block.end < limit) element(data, block.end.toInt(), limit) else null
                if (next == null || next.id == 0xFBL) return null
            } else if (element.id != 0xA3L) return null
            val trackLength = Integer.numberOfLeadingZeros(byte(data, block.body)) - 23
            val time = block.body + trackLength
            if (time + 3 > limit || number(data, block.body, trackLength) and ((1L shl 7 * trackLength) - 1) != videoTrack) return null
            if (element.id == 0xA3L && data[time + 2].toInt() and 0x80 == 0) return null
            return number(data, time, 2).toShort() * scaleNs / 1000
        }

        override fun timeAt(data: ByteArray, at: Int, end: Int): Long {
            if (data[at] != 0x1F.toByte() || at + headerSize > end || number(data, at, 4) != 0x1F43B675L) return -1
            // The size of the cluster: as many bytes as there are leading zeros in the first one
            var next = at + 4 + Integer.numberOfLeadingZeros(byte(data, at + 4)) - 24 + 1
            if (next > at + 12) return -1
            // A checksum may come before the time
            if (number(data, next, 2) == 0xBF84L) next += 6
            val length = byte(data, next + 1) and 0x7F
            if (byte(data, next) != 0xE7 || byte(data, next + 1) < 0x80 || length !in 1..8) return -1
            val time = number(data, next + 2, length)
            return if (time in 0..Long.MAX_VALUE / scaleNs) time * scaleNs / 1000 else -1
        }
    }

    class FragmentedMp4 : ContainerMarks() {
        private val timescales = HashMap<Int, Long>()
        private var videoTrack = -1

        override val headerSize = 128

        override fun readHead(head: ByteArray, size: Int) {
            boxes(head, 0, size, "moov") { from, to ->
                boxes(head, from, to, "trak") { trackFrom, trackTo ->
                    var id = 0
                    boxes(head, trackFrom, trackTo, "tkhd") { at, _ -> id = number(head, at + if (head[at] == 1.toByte()) 20 else 12, 4).toInt() }
                    boxes(head, trackFrom, trackTo, "mdia") { mediaFrom, mediaTo ->
                        boxes(head, mediaFrom, mediaTo, "hdlr") { at, _ -> if (number(head, at + 8, 4) == 0x76696465L) videoTrack = id }
                        boxes(head, mediaFrom, mediaTo, "mdhd") { at, _ ->
                            timescales[id] = number(head, at + if (head[at] == 1.toByte()) 20 else 12, 4)
                        }
                    }
                }
            }
        }

        override fun timeAt(data: ByteArray, at: Int, end: Int): Long {
            if (at + headerSize > end || data[at + 4] != 'm'.code.toByte() || !isType(data, at, "moof") || !isType(data, at + 8, "mfhd")) return -1
            val track = at + 8 + number(data, at + 8, 4).toInt()
            if (track !in at + 24..at + 40 || !isType(data, track, "traf") || !isType(data, track + 8, "tfhd")) return -1
            val id = number(data, track + 20, 4).toInt()
            // A fragment of the sound alone is no place to begin the video from
            if (videoTrack >= 0 && id != videoTrack && track + number(data, track, 4) >= at + number(data, at, 4)) return -1
            val timescale = timescales[id] ?: return -1
            val decodeTime = track + 8 + number(data, track + 8, 4).toInt()
            if (timescale <= 0 || decodeTime !in track + 24..at + headerSize - 20 || !isType(data, decodeTime, "tfdt")) return -1
            val time = if (data[decodeTime + 8] == 1.toByte()) number(data, decodeTime + 12, 8) else number(data, decodeTime + 12, 4)
            return if (time in 0..Long.MAX_VALUE / 1_000_000) time * 1_000_000 / timescale else -1
        }

        private fun isType(data: ByteArray, at: Int, type: String) = type.indices.all { data[at + 4 + it] == type[it].code.toByte() }

        private fun boxes(data: ByteArray, from: Int, to: Int, type: String, use: (Int, Int) -> Unit) {
            var at = from
            while (at + 8 <= to) {
                val size = number(data, at, 4)
                if (size < 8) return
                val boxEnd = minOf(at + size, to.toLong()).toInt()
                // The longest that is read from a found one is 24 bytes
                if (isType(data, at, type) && boxEnd - at >= 32) use(at + 8, boxEnd)
                at = boxEnd
            }
        }
    }

    class Flv : ContainerMarks() {
        private var hasVideo = true

        override val headerSize = 16

        override fun readHead(head: ByteArray, size: Int) {
            if (size > 4) hasVideo = head[4].toInt() and 1 != 0
        }

        override fun timeAt(data: ByteArray, at: Int, end: Int): Long {
            if (at + headerSize > end || byte(data, at) != (if (hasVideo) 9 else 8)) return -1
            // The number of the stream is always 0; no frame is empty
            if (number(data, at + 8, 3) != 0L || number(data, at + 1, 3) < 6) return -1
            val first = byte(data, at + 11)
            if (hasVideo) {
                val isEnhanced = first and 0x80 != 0
                if (first shr 4 and 7 != 1) return -1
                // Not the headers of the codec, they come without a picture
                if (!isEnhanced && (first and 0xF == 7 || first and 0xF == 12) && byte(data, at + 12) != 1) return -1
                if (!isEnhanced && first and 0xF !in 2..12) return -1
                if (isEnhanced && (first and 0xF != 1 && first and 0xF != 3)) return -1
            } else if (first shr 4 == 10 && byte(data, at + 12) != 1) return -1
            return (number(data, at + 4, 3) or (byte(data, at + 7).toLong() shl 24)) * 1000
        }
    }
}
