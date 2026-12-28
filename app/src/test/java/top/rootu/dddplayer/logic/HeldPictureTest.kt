package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeldPictureTest {
    private val held = HeldPicture()

    @Test
    fun `a step changes the picture at once, a held button three times a second`() {
        held.update(10, 1, 1_000, { true })
        held.update(11, 1, 1_016, { true })
        assertEquals(11, held.number)
        val shown = mutableSetOf<Int>()
        for (i in 0 until 60) {
            held.update(11 + i, 4, 1_016L + i * 16, { it % 4 == 0 })
            shown += held.number
        }
        assertTrue("$shown", shown.size in 3..4)
        // Released: the exact one, without waiting
        held.update(70, 1, 1_980, { true })
        assertEquals(70, held.number)
    }

    @Test
    fun `without a frame the old one is dimmed and then goes away`() {
        held.update(10, 1, 1_000, { true })
        assertTrue(held.update(50, 1, 1_100, { false }))
        assertTrue(held.isDim)
        assertEquals(10, held.number)
        assertFalse(held.update(50, 1, 1_600, { false }))
        assertEquals(-1, held.number)
        held.update(50, 1, 1_700, { it == 50 })
        assertEquals(50, held.number)
        assertFalse(held.isDim)
    }
}
