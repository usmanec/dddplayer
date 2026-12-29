package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameTimestampsTest {
    private val times = FrameTimestamps()

    /** Feeds packets (time to "gave a frame") and collects the times of the frames. */
    private fun run(delay: Int, vararg packets: Pair<Long, Boolean>): List<Long?> = packets.mapNotNull { (time, hasFrame) ->
        times.onInput(time)
        if (hasFrame) listOf(times.onOutput(delay)) else { times.onNoOutput(delay); null }
    }.flatten()

    @Test
    fun `no B-frames keep their own times`() =
        assertEquals(listOf<Long?>(0, 40, 80), run(0, 0L to true, 40L to true, 80L to true))

    @Test
    fun `AVI decode-order times go to frames one by one`() =
        assertEquals(listOf<Long?>(0, 40, 80), run(1, 0L to false, 40L to true, 80L to true, 120L to true))

    @Test
    fun `MP4 presentation times are sorted`() =
        assertEquals(listOf<Long?>(0, 40, 80, 120), run(1, 0L to false, 120L to true, 40L to true, 80L to true, 240L to true))

    @Test
    fun `empty packet does not delay later frames`() =
        assertEquals(listOf<Long?>(0, 80, 120), run(1, 0L to false, 40L to true, 80L to false, 120L to true, 160L to true))
}
