package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import top.rootu.dddplayer.logic.SeekPreviewLogic.Loading

class SeekPreviewLogicTest {

    @Test
    fun `one press of the remote is one frame`() {
        assertEquals(5_000L, SeekPreviewLogic.intervalMs(5_000))
        assertEquals(30_000L, SeekPreviewLogic.intervalMs(30_000))
        assertEquals(5_000L, SeekPreviewLogic.intervalMs(500))
    }

    @Test
    fun `a long film is loaded in advance more roughly`() {
        // 10 minutes by 5 seconds: all the frames; 3 hours: about one in a minute
        assertEquals(1, SeekPreviewLogic.prefetchStep(119))
        val last = SeekPreviewLogic.lastFrame(10_800_000, 5_000)
        val order = SeekPreviewLogic.loadOrder(center = 1000, last = last)
        assertTrue(order.size < 170)
        assertEquals(1000, order.first())
    }

    @Test
    fun `window is centered on the nearest frame and stays inside the video`() {
        fun window(target: Long) = SeekPreviewLogic.window(
            SeekPreviewLogic.frameAt(target, 100_000, 10_000), SeekPreviewLogic.lastFrame(100_000, 10_000)
        )
        assertEquals(listOf(5, 4, 6, 3, 7, 2, 8), window(46_000))
        assertEquals(listOf(0, 1, 2, 3), window(4_000))
        assertEquals(listOf(9, 8, 7, 6), window(100_000))
    }

    @Test
    fun `the strip loads first, then the frames that stay when it is zoomed out`() {
        val order = SeekPreviewLogic.loadOrder(center = 10, last = 40)
        assertEquals(listOf(10, 9, 11, 8, 12, 7, 13, 6, 14, 5, 15), order.take(11))
        assertEquals(listOf(0, 32, 16, 24, 40), order.drop(11).take(5))
        assertEquals((0..40).toList(), order.sorted())
    }

    @Test
    fun `fast seeking zooms the strip out by powers of two`() {
        assertEquals(1f, SeekPreviewLogic.zoom(3f))
        assertEquals(1, SeekPreviewLogic.stride(1.9f))
        assertEquals(4, SeekPreviewLogic.stride(SeekPreviewLogic.zoom(35f)))
        assertEquals(32, SeekPreviewLogic.stride(SeekPreviewLogic.zoom(10_000f)))
        assertEquals(listOf(48, 52, 44, 56, 40, 60, 36), SeekPreviewLogic.window(center = 49, last = 100, stride = 4))
    }

    @Test
    fun `online video is loaded for previews only by its switch, Alloha only by its own`() {
        fun loading(scheme: String, path: String, online: Boolean = false, alloha: Boolean = false) =
            SeekPreviewLogic.loading(scheme, path, online, alloha)
        for (scheme in listOf("http", "HTTPS", "torbox", "torrent")) {
            assertEquals(Loading.NONE, loading(scheme, "/v.mkv", alloha = true))
            assertEquals(Loading.FULL, loading(scheme, "/v.mkv", online = true))
        }
        assertEquals(Loading.NONE, loading("http", "/play.m3u8", online = true))
        assertEquals(Loading.GENTLE, loading("http", "/play.m3u8", alloha = true))
        for (scheme in listOf("file", "content", "smb")) assertEquals(Loading.FULL, loading(scheme, "/v.mkv"))
    }

    @Test
    fun `tiles get the nearest of the keyframes loaded in a row`() {
        val grid = PreviewGrid<String>(5_000)
        fun add(second: Double, name: String, follows: Boolean = true) = grid.add((second * 1_000_000).toLong(), name, follows)
        assertEquals(listOf(0 to "a"), add(0.0, "a"))
        assertEquals(emptyList<Any>(), add(4.0, "b"))
        assertEquals(listOf(1 to "b"), add(8.0, "c"))
        // Nothing between 8 and 21: 10 is nearer to c, 15 and 20 to d
        assertEquals(listOf(2 to "c", 3 to "d", 4 to "d"), add(21.0, "d"))
        // A seek forward and one back: nothing is made up in between
        assertEquals(listOf(20 to "e"), add(101.0, "e", follows = false))
        assertEquals(emptyList<Any>(), add(49.0, "f", follows = false))
        assertEquals(listOf(10 to "f"), add(52.0, "g"))
    }
}
