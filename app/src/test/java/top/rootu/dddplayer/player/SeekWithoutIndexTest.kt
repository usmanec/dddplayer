package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.avi.AviExtractor
import androidx.media3.extractor.avi.LenientAviExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** Real files of 90 s: 10 frames a second, a keyframe every 3 s, sound beside. */
@RunWith(RobolectricTestRunner::class)
class SeekWithoutIndexTest {

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private class Sample(val timeUs: Long, val isKey: Boolean, val hash: Int)

    private class Output : ExtractorOutput {
        val tracks = HashMap<Int, Int>()
        val samples = HashMap<Int, MutableList<Sample>>()
        val maps = ArrayList<SeekMap>()
        val map get() = maps.last()

        override fun track(id: Int, type: Int): TrackOutput {
            tracks[type] = id
            return object : TrackOutput {
                private val bytes = java.io.ByteArrayOutputStream()
                override fun format(format: Format) = Unit
                override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                    val data = ByteArray(length)
                    val read = input.read(data, 0, length)
                    if (read == C.RESULT_END_OF_INPUT && !allowEndOfInput) throw EOFException()
                    if (read > 0) bytes.write(data, 0, read)
                    return read
                }
                override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                    bytes.write(data.data, data.position, length)
                    data.skipBytes(length)
                }
                override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                    val all = bytes.toByteArray()
                    val end = all.size - offset
                    val sample = all.copyOfRange(maxOf(0, end - size), end)
                    samples.getOrPut(type) { ArrayList() } += Sample(timeUs, flags and C.BUFFER_FLAG_KEY_FRAME != 0, sample.contentHashCode())
                    bytes.reset()
                    bytes.write(all, end, offset)
                }
            }
        }
        override fun endTracks() = Unit
        override fun seekMap(seekMap: SeekMap) { maps += seekMap }
        val video get() = samples[C.TRACK_TYPE_VIDEO].orEmpty()
        val audio get() = samples[C.TRACK_TYPE_AUDIO].orEmpty()
    }

    private class Reader(val data: ByteArray, canJump: Boolean = true, isLengthKnown: Boolean = true) {
        val output = Output()
        val opened = ArrayList<Long>()
        private val length = if (isLengthKnown) data.size.toLong() else C.LENGTH_UNSET.toLong()
        var bytesRead = 0L
        private val extractor: Extractor = DefaultExtractorsFactory().createExtractors()
            .map { if (it.underlyingImplementation is AviExtractor) AviAudioReframingExtractorWrapper(LenientAviExtractor(canJump)) else SeekableExtractor.wrap(it, canJump) }
            .first { try { it.sniff(input(0)) } catch (_: EOFException) { false } }
            .apply { init(output) }

        private fun input(from: Long): DefaultExtractorInput {
            require(from in 0..data.size) { "position $from of ${data.size}" }
            var position = from.toInt()
            return DefaultExtractorInput({ target, offset, count ->
                val read = minOf(count, data.size - position)
                if (read == 0 && count > 0) C.RESULT_END_OF_INPUT else {
                    data.copyInto(target, offset, position, position + read)
                    position += read
                    bytesRead += read
                    read
                }
            }, from, length)
        }

        fun read(from: Long = 0, until: () -> Boolean = { false }) {
            val holder = PositionHolder()
            var input = input(from)
            opened += from
            while (!until()) when (extractor.read(input, holder)) {
                Extractor.RESULT_SEEK -> {
                    input = input(holder.position)
                    opened += holder.position
                }
                Extractor.RESULT_END_OF_INPUT -> return
            }
        }

        /** As the player does it. */
        fun seek(timeUs: Long, until: () -> Boolean) {
            output.samples.clear()
            opened.clear()
            bytesRead = 0
            val position = output.map.getSeekPoints(timeUs).first.position
            extractor.seek(position, timeUs)
            read(position, until)
        }
    }

    private fun file(name: String) = javaClass.getResourceAsStream("/unindexed/$name")!!.readBytes()

    /** Every seek lands at a keyframe near the target, and the sound is that of the picture. */
    private fun check(name: String, data: ByteArray, durationS: Int, isExact: Boolean = true) {
        val whole = Reader(data).apply { read() }
        assertTrue("$name plays", whole.output.video.size > durationS * 10 * 0.97)
        // Of the same sound over and over only those that are met once tell the time
        fun once(samples: List<Sample>) = samples.groupBy { it.hash }.values.filter { it.size == 1 }.associate { it[0].hash to it[0] }
        val frames = once(whole.output.video)
        val sounds = once(whole.output.audio)

        val reader = Reader(data)
        reader.read { reader.output.maps.isNotEmpty() && reader.output.video.isNotEmpty() && reader.output.audio.isNotEmpty() }
        assertTrue("$name can be seeked", reader.output.map.isSeekable)
        val endUs = whole.output.video.last().timeUs
        assertEquals("$name: duration", endUs / 1e6, reader.output.map.durationUs / 1e6, if (isExact) 4.0 else endUs / 1e6 * 0.15)
        for (second in listOf(40, 4, 3, 1, 0, durationS - 5, 21, 22, 23, 55, 56, durationS / 2)) {
            val targetUs = second * 1_000_000L
            reader.seek(targetUs) { reader.output.video.any { it.isKey } && reader.output.audio.count { it.hash in sounds } >= 1 }
            val key = reader.output.video.firstOrNull { it.isKey } ?: if (second >= durationS - 5) continue else error("$name at $second: no keyframe")
            val real = frames.getValue(key.hash)
            val report = "$name at $second: frame of ${real.timeUs / 1e6} is given for ${key.timeUs / 1e6}"
            if (isExact) {
                assertEquals(report, real.timeUs, key.timeUs)
                // Not after the target (frames are shown 0.2 s later than decoded): the picture would stand still while the sound goes on
                assertTrue(report, key.timeUs <= targetUs + 300_000 && targetUs - key.timeUs <= 8_000_000)
            } else {
                assertTrue(report, abs(real.timeUs - targetUs) <= 12_000_000)
                assertTrue(report, abs(key.timeUs - targetUs) <= 3_000_000)
            }
            // How far the sound is from the picture, compared with the same places played from the beginning
            val sound = reader.output.audio.firstOrNull { it.hash in sounds } ?: error("$report, no sound")
            val shift = (sound.timeUs - key.timeUs) - (sounds.getValue(sound.hash).timeUs - real.timeUs)
            assertTrue("$report, the sound is off by ${shift / 1000} ms", abs(shift) <= 400_000)
        }
    }

    private fun ByteArray.part(share: Double) = copyOf((size * share).toInt())

    @Test
    fun `Matroska of an unfinished recording`() = check("live.mkv", file("live.mkv"), 90)

    @Test
    fun `Matroska broken off before its index`() = check("full.mkv", file("full.mkv").part(0.66), 59)

    @Test
    fun `fragmented MP4`() = check("frag.mp4", file("frag.mp4"), 90)

    @Test
    fun `fragmented MP4 broken off`() = check("frag.mp4", file("frag.mp4").part(0.66), 59)

    @Test
    fun `FLV`() = check("plain.flv", file("plain.flv"), 90)

    @Test
    fun `FLV broken off`() = check("plain.flv", file("plain.flv").part(0.66), 59)

    @Test
    fun `AVI broken off`() = check("full.avi", file("full.avi").part(0.66), 59, isExact = false)

    @Test
    fun `AVI of an unfinished recording`() {
        val data = file("full.avi").part(0.66)
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun find(id: String, from: Int = 0) = (from until data.size - 4).first { at -> id.indices.all { data[at + it] == id[it].code.toByte() } }
        // Sizes and numbers of frames are written when a recording ends
        buffer.putInt(4, 0)
        buffer.putInt(find("movi") - 4, 0)
        buffer.putInt(find("avih") + 8 + 16, 0)
        val first = find("strh")
        buffer.putInt(first + 8 + 32, 0)
        buffer.putInt(find("strh", first + 4) + 8 + 32, 0)
        check("unfinished.avi", data, 59, isExact = false)
    }

    @Test
    fun `AVI whose sound is not in the index`() {
        val data = file("full.avi")
        val index = (data.size - 8 downTo 0).first { data[it] == 'i'.code.toByte() && data[it + 1] == 'd'.code.toByte() && data[it + 2] == 'x'.code.toByte() }
        for (at in index + 8..data.size - 16 step 16) if (data[at + 1] == '1'.code.toByte()) data[at + 1] = '7'.code.toByte()
        check("noaudioindex.avi", data, 90)
    }

    @Test
    fun `files with an index are read as before`() {
        for (name in listOf("full.mkv", "full.avi")) {
            val reader = Reader(file(name))
            reader.read()
            assertEquals(1, reader.output.maps.size)
            assertTrue(reader.output.map.isSeekable)
            check(name, file(name), 90)
        }
    }

    @Test
    fun `no jumps where the server cannot do them`() {
        for (reader in listOf(Reader(file("live.mkv"), canJump = false), Reader(file("live.mkv"), isLengthKnown = false), Reader(file("plain.flv"), isLengthKnown = false))) {
            reader.read()
            assertFalse(reader.output.map.isSeekable)
            assertEquals(listOf(0L), reader.opened)
            assertTrue(reader.output.video.size > 880)
        }
    }

    /** Big files of one's own: SEEK_FILES=folder. Prints how much is read for a seek. */
    @Test
    fun `files from a folder`() {
        val folder = System.getenv("SEEK_FILES") ?: return
        val report = StringBuilder()
        for (file in File(folder).listFiles()!!.sorted()) try {
            val data = file.readBytes()
            val whole = Reader(data).apply { read() }
            val frames = whole.output.video.associateBy { it.hash }
            val reader = Reader(data)
            reader.read { reader.output.maps.isNotEmpty() && reader.output.video.isNotEmpty() }
            report.append("${file.name}: ${data.size shr 20} MB, ${reader.output.map.isSeekable}, ${reader.output.map.durationUs / 1000} ms, start ${reader.bytesRead shr 10} KB ${reader.opened}\n")
            for (percent in listOf(50, 10, 90, 1)) {
                val target = reader.output.map.durationUs * percent / 100
                reader.seek(target) { reader.output.video.any { it.isKey } }
                val key = reader.output.video.firstOrNull { it.isKey }
                report.append("   ${target / 1000}: frame ${key?.let { frames[it.hash]?.timeUs?.div(1000) }} as ${key?.timeUs?.div(1000)}, ${reader.bytesRead shr 10} KB in ${reader.opened.size} requests\n")
            }
        } catch (e: Exception) {
            report.append("${file.name}: $e ${e.stackTrace.take(4)}\n")
        }
        File(folder, "../report.txt").writeText(report.toString())
    }

    @Test
    fun `an index that is itself cut off`() {
        for (name in listOf("full.mkv", "full.avi")) {
            val data = file(name)
            check(name, data.copyOf(data.size - if (name == "full.mkv") 150 else 2_000), 90)
        }
    }

    @Test
    fun `times that do not begin with zero`() {
        // A recording of a stream that had been on for ten hours
        val data = file("plain.flv")
        val shiftMs = 36_000_000
        var at = 13
        while (at + 11 < data.size) {
            fun number(from: Int, count: Int) = (from until from + count).fold(0) { all, i -> (all shl 8) or (data[i].toInt() and 0xFF) }
            val time = number(at + 4, 3) + shiftMs
            data[at + 4] = (time shr 16).toByte(); data[at + 5] = (time shr 8).toByte(); data[at + 6] = time.toByte(); data[at + 7] = (time ushr 24).toByte()
            at += 11 + number(at + 1, 3) + 4
        }
        check("ten hours.flv", data, 90)
    }

    @Test
    fun `a jump takes few requests`() {
        for (name in listOf("live.mkv", "frag.mp4", "plain.flv")) {
            val reader = Reader(file(name)).apply { read() }
            for (second in 0..85 step 5) {
                reader.seek(second * 1_000_000L) { reader.output.video.any { it.isKey } }
                assertTrue("$name at $second: ${reader.opened}", reader.opened.size <= 6)
            }
        }
    }
}
