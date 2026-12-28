package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.TrackOutput
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class KeyframeTapTest {
    private class Buffer : TrackOutput {
        var bytes = ByteArray(0)
        val samples = mutableListOf<List<Any>>()
        override fun format(format: Format) {}
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val part = ByteArray(length)
            val count = input.read(part, 0, length)
            if (count > 0) bytes += part.copyOf(count)
            return count
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            bytes += ByteArray(length).also { data.readBytes(it, 0, length) }
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            samples += listOf(timeUs, flags, size, offset)
        }
    }

    private class Bytes(private val bytes: ByteArray) : DataReader {
        private var position = 0
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position == bytes.size) return C.RESULT_END_OF_INPUT
            // By small pieces, as the network gives them
            val count = minOf(length, bytes.size - position, 50_000)
            bytes.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }
    }

    private fun bytes(size: Int, seed: Int) = ByteArray(size) { (it * 31 + seed).toByte() }

    private fun KeyframeTap.write(input: DataReader, size: Int) {
        var left = size
        while (left > 0) left -= sampleData(input, left, false, TrackOutput.SAMPLE_DATA_PART_MAIN)
    }

    private val video = Format.Builder().setSampleMimeType("video/avc").build()

    @Test
    fun `the player gets everything, the previews get whole keyframes`() {
        val buffer = Buffer()
        val taken = mutableListOf<Keyframe>()
        val tap = KeyframeTap(buffer, KeyframeListener(taken::add))
        val first = bytes(700_000, 1)
        val second = bytes(900, 2)
        val third = bytes(3_000, 3)
        // TS: the first frame begins before its format is known
        tap.write(Bytes(first), 1_000)
        tap.format(video)
        tap.write(Bytes(first.copyOfRange(1_000, first.size)), first.size - 1_000)
        tap.sampleMetadata(0, C.BUFFER_FLAG_KEY_FRAME, first.size, 0, null)
        // As in TS: a part of the third is written before the second is announced
        val joined = ParsableByteArray(second + third.copyOf(100))
        tap.sampleData(joined, 1_000, TrackOutput.SAMPLE_DATA_PART_MAIN)
        tap.sampleMetadata(40_000, 0, second.size, 100, null)
        tap.write(Bytes(third.copyOfRange(100, 3_000)), 2_900)
        tap.sampleMetadata(80_000, C.BUFFER_FLAG_KEY_FRAME, third.size, 0, null)

        assertArrayEquals(first + second + third, buffer.bytes)
        assertEquals(listOf(0L, 40_000L, 80_000L), buffer.samples.map { it[0] })
        assertEquals(listOf(0L, 80_000L), taken.map { it.timeUs })
        assertArrayEquals(first, taken[0].data)
        assertArrayEquals(third, taken[1].data)
    }

    @Test
    fun `nothing is taken from protected video and from what was dropped halfway`() {
        val taken = mutableListOf<Keyframe>()
        val tap = KeyframeTap(Buffer(), KeyframeListener(taken::add))
        tap.format(video)
        tap.write(Bytes(bytes(500, 1)), 500)
        tap.sampleMetadata(0, C.BUFFER_FLAG_KEY_FRAME, 500, 0, TrackOutput.CryptoData(C.CRYPTO_MODE_AES_CTR, ByteArray(16), 0, 0))
        tap.write(Bytes(bytes(500, 2)), 500)
        tap.clear()
        val next = bytes(400, 3)
        tap.write(Bytes(next), next.size)
        tap.sampleMetadata(1, C.BUFFER_FLAG_KEY_FRAME, next.size, 0, null)
        assertArrayEquals(next, taken.single().data)
    }

    @Test
    fun `a keyframe follows the one before only if everything between them was loaded`() {
        val taken = mutableListOf<Keyframe>()
        val listener = KeyframeListener(taken::add)
        fun load(seconds: IntRange) = seconds.forEach {
            val timeUs = it * 1_000_000L
            listener.onSample(timeUs, if (it % 4 == 0) Keyframe(video, ByteArray(1), timeUs) else null)
        }
        load(0..9)
        load(20..25)
        load(26..28)
        load(4..5)
        assertEquals(listOf(0 to false, 4 to true, 8 to true, 20 to false, 24 to true, 28 to true, 4 to false),
            taken.map { (it.timeUs / 1_000_000).toInt() to it.follows })
    }

    @Test
    fun `a sample whose beginning was missed does not spoil the next ones`() {
        val taken = mutableListOf<Keyframe>()
        val tap = KeyframeTap(Buffer(), KeyframeListener(taken::add))
        tap.format(video)
        tap.write(Bytes(bytes(500, 1)), 500)
        tap.clear()
        val next = bytes(300, 2)
        tap.write(Bytes(next.copyOf(200)), 200)
        // The announced sample ended before the 300 bytes that came last, of which only 200 are here
        tap.sampleMetadata(0, C.BUFFER_FLAG_KEY_FRAME, 400, 300, null)
        tap.write(Bytes(next.copyOfRange(200, 300)), 100)
        tap.sampleMetadata(1, C.BUFFER_FLAG_KEY_FRAME, next.size, 0, null)
        assertArrayEquals(next, taken.single().data)
    }

    @Test
    fun `side data and live streams give no keyframes, the player still gets everything`() {
        val buffer = Buffer()
        val taken = mutableListOf<Keyframe>()
        var isLive = false
        val tap = KeyframeTap(buffer, KeyframeListener(taken::add) { !isLive })
        tap.format(video)
        val frame = bytes(300, 1)
        tap.write(Bytes(frame), 300)
        tap.sampleMetadata(0, C.BUFFER_FLAG_KEY_FRAME or C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA, 300, 0, null)
        // Live is known in the middle of a frame
        tap.write(Bytes(frame), 100)
        isLive = true
        tap.write(Bytes(frame), 200)
        tap.sampleMetadata(1, C.BUFFER_FLAG_KEY_FRAME, 300, 0, null)
        isLive = false
        val next = bytes(300, 2)
        tap.write(Bytes(next), 300)
        tap.sampleMetadata(2, C.BUFFER_FLAG_KEY_FRAME, 300, 0, null)
        assertEquals(900, buffer.bytes.size)
        assertArrayEquals(next, taken.single().data)
    }

    @Test
    fun `a stream without a format does not fill the memory`() {
        val taken = mutableListOf<Keyframe>()
        val tap = KeyframeTap(Buffer(), KeyframeListener(taken::add))
        val piece = ByteArray(1024 * 1024)
        repeat(30) { tap.write(Bytes(piece), piece.size) }
        val samples = KeyframeTap::class.java.getDeclaredField("samples").apply { isAccessible = true }.get(tap) as SampleBuffer
        assertTrue("${samples.size}", samples.size <= 9 * 1024 * 1024)
    }
}
