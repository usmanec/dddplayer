package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SmoothValueTest {
    @Test
    fun `repeated presses are one smooth movement without a step back`() {
        val smooth = SmoothValue(170f, 0.003f)
        val steps = mutableListOf<Float>()
        var goal = 0f
        for (frame in 0 until 200) {
            // A held button: 10 presses, one in 6 frames
            if (frame < 60 && frame % 6 == 0) goal++
            val before = smooth.value
            smooth.moveTo(goal, 16)
            steps += smooth.value - before
        }
        assertEquals(10f, smooth.value, 0f)
        assertTrue(steps.all { it >= 0f })
        // The old strip went a fifth of a tile in the first frame after a press
        assertTrue(steps.zipWithNext { a, b -> abs(b - a) }.max() < 0.05f)
    }

    @Test
    fun `it arrives and stops`() {
        val smooth = SmoothValue(170f, 0.003f)
        var frames = 0
        while (smooth.moveTo(1f, 16)) frames++
        assertEquals(1f, smooth.value, 0f)
        assertTrue("$frames", frames in 10..60)
    }
}
