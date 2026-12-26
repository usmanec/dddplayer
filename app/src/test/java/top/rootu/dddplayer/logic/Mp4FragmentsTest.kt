package top.rootu.dddplayer.logic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Mp4FragmentsTest {

    private fun ints(vararg v: Int) = ByteArray(v.size * 4) { (v[it / 4] shr (24 - it % 4 * 8)).toByte() }
    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { a, b -> a + b }
        return ints(body.size + 8) + type.toByteArray() + body
    }

    private fun trak(id: Int, kind: String, timescale: Int) = box("trak", box("tkhd", ints(0, 0, 0, id)),
        box("mdia", box("mdhd", ints(0, 0, 0, timescale)), box("hdlr", ints(0, 0), kind.toByteArray())))

    private val init = box("ftyp", ints(0)) + box("moov", trak(1, "soun", 48_000), trak(2, "vide", 1_000),
        box("mvex", box("trex", ints(0, 1, 1, 0, 0, 0)), box("trex", ints(0, 2, 1, 40, 0, 0x10000))))

    @Test
    fun `video track of the init segment`() {
        val track = Mp4Fragments.parseInit(init)!!
        assertEquals(2, track.id)
        assertEquals(1_000L, track.timescale)
        assertEquals(40, track.duration)
        assertNull(Mp4Fragments.parseInit(box("moov", trak(1, "soun", 48_000))))
    }

    @Test
    fun `keyframes are found inside a long segment`() {
        val track = Mp4Fragments.parseInit(init)!!
        val moof = box("moof", box("mfhd", ints(0, 1)),
            box("traf", box("tfhd", ints(0x020000, 1)), box("tfdt", ints(0, 0)), box("trun", ints(0x201, 1, 0, 9))),
            box("traf", box("tfhd", ints(0x020000, 2)), box("tfdt", ints(0, 5_000)),
                // Two runs: first sample flags in one, flags of every sample in the other
                box("trun", ints(0x205, 3, 1_000, 0x02000000, 300, 10, 20)),
                box("trun", ints(0x601, 2, 9_000, 50, 0x10000, 400, 0x02000000))))
        val fragment = Mp4Fragments.parseMoof(ByteArray(3) + moof, 3, track)!!
        assertEquals(5_000_000L, fragment.startUs)
        assertEquals(5_200_000L, fragment.endUs)
        assertEquals(listOf(Triple(5_000_000L, 1_000L, 300), Triple(5_160_000L, 9_050L, 400)),
            fragment.keyframes.map { Triple(it.timeUs, it.offset, it.size) })
    }

    @Test
    fun `a fragment of one keyframe describes itself`() {
        val track = Mp4Fragments.parseInit(init)!!
        val sample = ByteArray(123) { it.toByte() }
        val bytes = Mp4Fragments.single(track, sample)
        val only = Mp4Fragments.parseMoof(bytes, 0, track)!!.keyframes.single()
        assertArrayEquals(sample, bytes.copyOfRange(only.offset.toInt(), only.offset.toInt() + only.size))
        assertEquals(bytes.size, only.offset.toInt() + only.size)
    }

    @Test
    fun `broken tables give nothing`() {
        val track = Mp4Fragments.parseInit(init)!!
        assertNull(Mp4Fragments.parseMoof(ByteArray(20), 0, track))
        val huge = box("moof", box("traf", box("tfhd", ints(0x020000, 2)), box("tfdt", ints(0, 0)), box("trun", ints(0x201, Int.MAX_VALUE, 0))))
        assertNull(Mp4Fragments.parseMoof(huge, 0, track))
        // Nothing is stated for each sample, so the table itself is short
        val endless = box("moof", box("traf", box("tfhd", ints(0x020000, 2)), box("tfdt", ints(0, 0)), box("trun", ints(0x1, Int.MAX_VALUE, 0))))
        assertNull(Mp4Fragments.parseMoof(endless, 0, track))
    }
}
