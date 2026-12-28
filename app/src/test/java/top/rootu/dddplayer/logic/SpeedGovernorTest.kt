package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedGovernorTest {

    /** Декодер дает [capacity] опорных кадров в секунду, на 1x их нужно [needed]. Возвращает отставание по секундам, мс. */
    private class Box(val requested: Float, var needed: Float, val capacity: Float) {
        val governor = SpeedGovernor()
        var speed = requested
        var late = 0f
        var now = 0L

        fun run(seconds: Int): List<Float> = (0 until seconds).map {
            repeat(50) {
                now += 20
                late = maxOf(-50f, late + 20f * (1 - capacity / (needed * speed)))
                governor.onFrame(requested, late.toLong(), now, true)?.let { speed = it }
            }
            late
        }
    }

    @Test
    fun `slows down until video keeps up with sound`() {
        // H.264 4K60 на S905X4: 50 опорных в секунду на 2x, успевает 41
        val box = Box(2f, 25f, 41f)
        val late = box.run(90)
        assertTrue("отставание $late", late.all { it < 300f })
        assertTrue("скорость ${box.speed}", box.speed in 1.4f..1.75f)
        // Сцена легче - обратно к выбранной
        box.needed = 15f
        box.run(90)
        assertEquals(2f, box.speed, 0f)
        assertFalse(box.governor.isHolding)
    }

    @Test
    fun `never below 1x and never touches normal speed`() {
        val box = Box(1.25f, 60f, 30f)
        box.run(30)
        assertEquals(1f, box.speed, 0.001f)
        val normal = Box(1f, 60f, 30f)
        normal.run(30)
        assertEquals(1f, normal.speed, 0f)
    }

    @Test
    fun `does not slow while there are frames to skip and forgets on another speed`() {
        val governor = SpeedGovernor()
        assertTrue((0L..10_000L step 20).all { governor.onFrame(2f, 300, it, false) == null })
        assertTrue((10_000L..12_000L step 20).any { governor.onFrame(2f, 300, it, true) != null })
        assertTrue(governor.isHolding)
        governor.onFrame(1.5f, 0, 12_020, true)
        assertFalse(governor.isHolding)
    }

    @Test
    fun `release gives the chosen speed back once`() {
        val box = Box(2f, 25f, 41f)
        assertEquals(null, box.governor.release())
        box.run(20)
        assertTrue(box.governor.isHolding)
        assertEquals(2f, box.governor.release())
        assertEquals(null, box.governor.release())
    }
}
