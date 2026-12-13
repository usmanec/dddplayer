package top.rootu.dddplayer.logic

import androidx.media3.common.MimeTypes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AviAudioReframerTest {

    // Valid AC-3 syncframe: 48 kHz (fscod=00), 384 kbps (frmsizecod=0x1C -> 1536 bytes), bsid=8, 2/0 stereo
    private fun makeAc3Frame(marker: Byte): ByteArray {
        val frame = ByteArray(1536) { marker }
        frame[0] = 0x0B
        frame[1] = 0x77
        frame[2] = 0x00 // crc1
        frame[3] = 0x00
        frame[4] = 0x1C // fscod=0 (48kHz), frmsizecod=28 (384 kbps -> 1536 bytes)
        frame[5] = 0x40 // bsid=8 (standard AC-3), bsmod=0
        frame[6] = 0x40 // acmod=2 (stereo)
        return frame
    }

    // Valid MPEG-1 Layer III frame: 48 kHz, 192 kbps, no padding -> 144 * 192000 / 48000 = 576 bytes, 1152 samples
    private fun makeMp3Frame(marker: Byte): ByteArray {
        val frame = ByteArray(576) { marker }
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFB.toByte() // MPEG-1, Layer III, no CRC
        frame[2] = 0xB4.toByte() // bitrate_index=11 (192 kbps), sample_rate_index=1 (48 kHz), padding=0
        frame[3] = 0x00
        return frame
    }

    @Test
    fun `ac3 frames split across unaligned AVI chunks are reassembled with accurate timestamps`() {
        val reframer = AviAudioReframer(MimeTypes.AUDIO_AC3, expectedSampleRate = 48_000)
        val f1 = makeAc3Frame(0x11)
        val f2 = makeAc3Frame(0x22)
        val f3 = makeAc3Frame(0x33)
        val f4 = makeAc3Frame(0x44)
        val stream = f1 + f2 + f3 + f4

        val emitted = mutableListOf<Pair<ByteArray, Long>>()
        // Feed in 500-byte unaligned chunks (like CBR AVI muxer chunks)
        var offset = 0
        while (offset < stream.size) {
            val len = minOf(500, stream.size - offset)
            val approxChunkTimeUs = (offset.toLong() * 1_000_000L) / 48_000L
            reframer.feed(stream, offset, len, approxChunkTimeUs) { frame, _, timeUs ->
                emitted.add(frame to timeUs)
            }
            offset += len
        }

        assertEquals(4, emitted.size)
        assertArrayEquals(f1, emitted[0].first)
        assertArrayEquals(f2, emitted[1].first)
        assertArrayEquals(f3, emitted[2].first)
        assertArrayEquals(f4, emitted[3].first)

        // 1536 samples @ 48 kHz = 32,000 us per frame
        assertEquals(0L, emitted[0].second)
        assertEquals(32_000L, emitted[1].second)
        assertEquals(64_000L, emitted[2].second)
        assertEquals(96_000L, emitted[3].second)
    }

    @Test
    fun `skips mid-frame garbage and false syncword after seek before locking on`() {
        val reframer = AviAudioReframer(MimeTypes.AUDIO_AC3, expectedSampleRate = 48_000)
        val garbage = ByteArray(100) { 0x55 }
        // Inject a false AC-3 syncword inside garbage
        garbage[20] = 0x0B
        garbage[21] = 0x77
        garbage[24] = 0x1C
        garbage[25] = 0x40

        val f1 = makeAc3Frame(0x01)
        val f2 = makeAc3Frame(0x02)
        val f3 = makeAc3Frame(0x03)
        val stream = garbage + f1 + f2 + f3

        val emitted = mutableListOf<ByteArray>()
        reframer.feed(stream, 0, stream.size, 10_000_000L) { frame, _, _ ->
            emitted.add(frame)
        }

        assertEquals(3, emitted.size)
        assertArrayEquals(f1, emitted[0])
        assertArrayEquals(f2, emitted[1])
        assertArrayEquals(f3, emitted[2])
    }

    @Test
    fun `mp3 frames split across chunks with leading garbage are reframed cleanly`() {
        val reframer = AviAudioReframer(MimeTypes.AUDIO_MPEG, expectedSampleRate = 48_000)
        val garbage = ByteArray(50) { 0x2A }
        // False MPEG header in garbage
        garbage[10] = 0xFF.toByte()
        garbage[11] = 0xFB.toByte()
        garbage[12] = 0xB4.toByte()

        val f1 = makeMp3Frame(0x01)
        val f2 = makeMp3Frame(0x02)
        val f3 = makeMp3Frame(0x03)
        val stream = garbage + f1 + f2 + f3

        val emitted = mutableListOf<Pair<ByteArray, Long>>()
        var offset = 0
        while (offset < stream.size) {
            val len = minOf(300, stream.size - offset)
            reframer.feed(stream, offset, len, 5_000_000L) { frame, _, timeUs ->
                emitted.add(frame to timeUs)
            }
            offset += len
        }

        assertEquals(3, emitted.size)
        assertArrayEquals(f1, emitted[0].first)
        assertArrayEquals(f2, emitted[1].first)
        assertArrayEquals(f3, emitted[2].first)
        // 1152 samples @ 48 kHz = 24,000 us per frame
        assertEquals(5_000_000L, emitted[0].second)
        assertEquals(5_024_000L, emitted[1].second)
        assertEquals(5_048_000L, emitted[2].second)
    }

    @Test
    fun `reset discards partial tail and re-anchors timestamps after seek`() {
        val reframer = AviAudioReframer(MimeTypes.AUDIO_AC3, expectedSampleRate = 48_000)
        val f1 = makeAc3Frame(0x01)
        val f2 = makeAc3Frame(0x02)

        val emitted = mutableListOf<Long>()
        // Feed partial frame, then seek (reset)
        reframer.feed(f1, 0, 700, 1_000_000L) { _, _, t -> emitted.add(t) }
        assertTrue(emitted.isEmpty())

        reframer.reset()
        val afterSeek = f1 + f2
        reframer.feed(afterSeek, 0, afterSeek.size, 50_000_000L) { _, _, t -> emitted.add(t) }
        assertEquals(listOf(50_000_000L, 50_032_000L), emitted)
    }

    @Test
    fun `isSupported covers framed AVI audio codecs only`() {
        assertTrue(AviAudioReframer.isSupported(MimeTypes.AUDIO_AC3))
        assertTrue(AviAudioReframer.isSupported(MimeTypes.AUDIO_E_AC3))
        assertTrue(AviAudioReframer.isSupported(MimeTypes.AUDIO_MPEG))
        assertTrue(AviAudioReframer.isSupported(MimeTypes.AUDIO_DTS))
        assertFalse(AviAudioReframer.isSupported(MimeTypes.AUDIO_RAW))
        assertFalse(AviAudioReframer.isSupported(MimeTypes.AUDIO_AAC))
        assertFalse(AviAudioReframer.isSupported(null))
    }
}
