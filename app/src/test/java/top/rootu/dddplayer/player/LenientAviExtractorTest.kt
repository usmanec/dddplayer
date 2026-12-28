package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.avi.LenientAviExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
class LenientAviExtractorTest {

    private fun ints(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { values.forEach { putInt(it) } }.array()

    private fun fourCc(id: String) = id.toByteArray(Charsets.ISO_8859_1)

    /** A chunk with the padding byte that its size does not include. */
    private fun chunk(id: String, body: ByteArray) =
        fourCc(id) + ints(body.size) + body + ByteArray(body.size and 1)

    private fun list(type: String, vararg children: ByteArray) =
        chunk("LIST", fourCc(type) + children.fold(ByteArray(0)) { all, child -> all + child })

    private fun streamHeader(type: String) =
        chunk("strh", fourCc(type) + ints(0, 0, 0, 0, 1, 25, 0, FRAMES, 0, 0, 0, 0, 0))

    private fun videoStream(vararg extra: ByteArray) = list(
        "strl", streamHeader("vids"),
        chunk("strf", ints(40, 640, 480, 0) + fourCc("XVID") + ints(0, 0, 0, 0, 0)), *extra
    )

    private val audioStream = list(
        "strl", streamHeader("auds"),
        // MP3, stereo, 48 kHz
        chunk("strf", ints(0x00020055, 48_000, 16_000, 1, 0))
    )

    /** Everything before the body of `movi`. */
    private fun headers(moviSize: Int, vararg streams: ByteArray) =
        fourCc("RIFF") + ints(0) + fourCc("AVI ") +
            list("hdrl", chunk("avih", ints(40_000, 0, 0, 0x10, FRAMES, 0, streams.size, 0, 640, 480, 0, 0, 0, 0)), *streams) +
            chunk("JUNK", ByteArray(3)) +
            fourCc("LIST") + ints(moviSize) + fourCc("movi")

    private fun indexEntry(offset: Long) = fourCc("00dc") + ints(0x10, offset.toInt(), 4)

    private val frame = chunk("00dc", byteArrayOf(1, 2, 3, 4))

    /** A file made of parts at their positions, with zeros in between. */
    private class SparseFile(val parts: Map<Long, ByteArray>) {
        val length = parts.maxOf { it.key + it.value.size }

        fun input(from: Long): DefaultExtractorInput {
            // The same requirement as in DataSpec
            require(from in 0..length) { "position $from" }
            var position = from
            val reader = DataReader { target, offset, count ->
                if (position == length) return@DataReader C.RESULT_END_OF_INPUT
                val read = minOf(count.toLong(), length - position).toInt()
                for (i in 0 until read) {
                    val at = position + i
                    val part = parts.entries.firstOrNull { at >= it.key && at < it.key + it.value.size }
                    target[offset + i] = part?.let { it.value[(at - it.key).toInt()] } ?: 0
                }
                position += read
                read
            }
            return DefaultExtractorInput(reader, from, length)
        }
    }

    private class Output : ExtractorOutput {
        val formats = mutableListOf<Format>()
        val sampleTimes = mutableListOf<Long>()
        val sampleFlags = mutableListOf<Int>()
        lateinit var map: SeekMap

        override fun track(id: Int, type: Int): TrackOutput = object : TrackOutput {
            override fun format(format: Format) {
                formats += format
            }

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) =
                input.read(ByteArray(length), 0, length)

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = data.skipBytes(length)

            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                sampleTimes += timeUs
                sampleFlags += flags
            }
        }

        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) {
            map = seekMap
        }
    }

    private fun Extractor.readAll(file: SparseFile, from: Long = 0) {
        val holder = PositionHolder()
        var input = file.input(from)
        while (true) {
            when (read(input, holder)) {
                Extractor.RESULT_SEEK -> input = file.input(holder.position)
                Extractor.RESULT_END_OF_INPUT -> return
            }
        }
    }

    private fun smallFile(vararg streams: ByteArray, index: ByteArray): SparseFile {
        val movi = frame + frame
        return SparseFile(mapOf(0L to headers(4 + movi.size, *streams) + movi + chunk("idx1", index)))
    }

    private val smallIndex = indexEntry(4) + indexEntry(4L + frame.size)

    @Test
    fun `padding after a stream name of an odd size does not shift the headers`() {
        val name = chunk("strn", "Movie".toByteArray())
        val file = smallFile(videoStream(name, chunk("JUNK", ByteArray(16))), audioStream, index = smallIndex)
        val output = Output()
        LenientAviExtractor().apply { init(output) }.readAll(file)

        assertEquals(listOf("video/mp4v-es", "audio/mpeg"), output.formats.map { it.sampleMimeType })
        assertEquals("Movie", output.formats.first().label)
        assertEquals(listOf(0L, 40_000L), output.sampleTimes)
    }

    @Test
    fun `odd stream name without padding is read too`() {
        val name = fourCc("strn") + ints(5) + "Movie".toByteArray()
        val output = Output()
        LenientAviExtractor().apply { init(output) }
            .readAll(smallFile(videoStream(name, chunk("JUNK", ByteArray(17))), audioStream, index = smallIndex))

        assertEquals(2, output.formats.size)
        assertEquals("Movie", output.formats.first().label)
        assertEquals(listOf(0L, 40_000L), output.sampleTimes)
    }

    @Test
    fun `track without index entries makes the file unseekable but playable`() {
        for (index in listOf(ByteArray(0), smallIndex)) {
            val output = Output()
            LenientAviExtractor().apply { init(output) }.readAll(smallFile(videoStream(), audioStream, index = index))

            assertFalse(output.map.isSeekable)
            assertEquals(2, output.sampleTimes.size)
            // Otherwise SampleQueue drops the whole video
            assertEquals(C.BUFFER_FLAG_KEY_FRAME, output.sampleFlags.first())
        }
    }

    @Test
    fun `movi over 2 GB is read and seekable`() {
        val junkSize = 3_000_000_000L
        // frame, 3 GB of JUNK, frame
        val moviSize = 4 + frame.size + 8 + junkSize + frame.size
        val head = headers(moviSize.toInt(), videoStream()) + frame + fourCc("JUNK") + ints(junkSize.toInt())
        val second = head.size + junkSize
        val index = indexEntry(4) + indexEntry(4 + frame.size + 8 + junkSize)
        val file = SparseFile(mapOf(0L to head, second to frame + chunk("idx1", index)))
        val output = Output()
        val extractor = LenientAviExtractor().apply { init(output) }
        extractor.readAll(file)

        assertEquals(listOf(0L, 40_000L), output.sampleTimes)
        val point = output.map.getSeekPoints(40_000).first
        assertEquals(second, point.position)
        output.sampleTimes.clear()
        extractor.seek(point.position, point.timeUs)
        extractor.readAll(file, point.position)
        assertEquals(listOf(40_000L), output.sampleTimes)
    }

    private companion object {
        const val FRAMES = 2
    }
}
