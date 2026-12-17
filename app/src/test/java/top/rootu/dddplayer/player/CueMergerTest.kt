package top.rootu.dddplayer.player

import androidx.media3.common.text.Cue
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CueMergerTest {

    private fun cue(text: String) = Cue.Builder().setText(text).build()

    @Test
    fun `one slot passes unchanged`() {
        val main = listOf(cue("a"), cue("b"))
        assertEquals(main, CueMerger.mergeCues(listOf(main, emptyList())))
    }

    @Test
    fun `bottom cues of several slots stack with the main one at the bottom`() {
        val placed = Cue.Builder().setText("top").setLine(0f, Cue.LINE_TYPE_NUMBER).build()
        val merged = CueMerger.mergeCues(listOf(listOf(cue("main")), listOf(cue("extra"), placed), listOf(cue("third"))))
        assertEquals(2, merged.size)
        assertEquals(placed, merged[0])
        assertEquals("third\nextra\nmain", merged[1].text.toString())
    }

    @Test
    fun `ssa bottom cues are merged too`() {
        val ssa = Cue.Builder().setText("ssa").setLine(0.95f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_END).build()
        val merged = CueMerger.mergeCues(listOf(listOf(ssa), listOf(cue("srt"))))
        assertEquals(1, merged.size)
        assertEquals("srt\nssa", merged[0].text.toString())
        assertEquals(0.95f, merged[0].line)
    }
}
