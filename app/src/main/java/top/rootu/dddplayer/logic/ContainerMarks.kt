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

    /** The first mark that is wholly within [from]..[end], -1 if there is none. */
    fun find(data: ByteArray, from: Int, end: Int): Int = (from..end - headerSize).firstOrNull { timeAt(data, it, end) >= 0 } ?: -1

    protected fun byte(data: ByteArray, at: Int) = data[at].toInt() and 0xFF

    protected fun number(data: ByteArray, at: Int, size: Int): Long {
        var value = 0L
        for (i in at until at + size) value = value shl 8 or byte(data, i).toLong()
        return value
    }

    class Matroska : ContainerMarks() {
        private var scaleNs = 1_000_000L

        override val headerSize = 32

        override fun readHead(head: ByteArray, size: Int) {
            // TimestampScale: 2A D7 B1, one byte of length, the number
            for (i in 0 until size - 12) {
                if (head[i] != 0x2A.toByte() || number(head, i, 3) != 0x2AD7B1L) continue
                val length = byte(head, i + 3) and 0x7F
                if (byte(head, i + 3) < 0x80 || length !in 1..8) continue
                scaleNs = number(head, i + 4, length).takeIf { it in 1..1_000_000_000 } ?: scaleNs
                return
            }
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

        override val headerSize = 128

        override fun readHead(head: ByteArray, size: Int) {
            boxes(head, 0, size, "moov") { from, to ->
                boxes(head, from, to, "trak") { trackFrom, trackTo ->
                    var id = 0
                    boxes(head, trackFrom, trackTo, "tkhd") { at, _ -> id = number(head, at + if (head[at] == 1.toByte()) 20 else 12, 4).toInt() }
                    boxes(head, trackFrom, trackTo, "mdia") { mediaFrom, mediaTo ->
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
            val timescale = timescales[number(data, track + 20, 4).toInt()] ?: return -1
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
