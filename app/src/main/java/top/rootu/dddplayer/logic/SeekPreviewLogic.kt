package top.rootu.dddplayer.logic

import kotlin.math.abs

/** Which moments the film strip of seek previews shows. Frames sit on a fixed grid, so they are reused as the strip moves. */
object SeekPreviewLogic {
    /** Frames on each side of the seek target. */
    const val SIDE_FRAMES = 3

    // Closer frames would often be the same keyframe
    private const val MIN_INTERVAL_MS = 5_000L
    /** Frames kept in memory. */
    const val MAX_FRAMES = 200
    // How many are loaded in advance; a longer video gets rarer ones
    private const val PREFETCH_FRAMES = 150
    // More frames a second than this only flicker, so the strip is zoomed out
    private const val CALM_PACE = 5f
    private const val MAX_ZOOM = 32f

    /**
     * Whether frames may be loaded before anyone seeks. Not from Alloha, whose video goes through the server of LampaX or of
     * Lampa's plugin (/play.m3u8): it watches what a viewer asks for and closes the session of one who takes pieces from all
     * over the episode. The strip itself still loads its frames.
     */
    fun mayPrefetch(path: String?): Boolean = path != "/play.m3u8"

    /** One press of the remote moves the strip by exactly one frame. */
    fun intervalMs(seekStepMs: Int): Long = maxOf(seekStepMs.toLong(), MIN_INTERVAL_MS)

    /** Every which frame is loaded in advance, a power of two: all of them for an episode, one in a minute or so for a long film. */
    fun prefetchStep(last: Int): Int {
        var step = 1
        while (last / step > PREFETCH_FRAMES) step *= 2
        return step
    }

    /** How many frames of the grid one tile of the strip stands for when [pace] frames go by in a second. 1 when it stands. */
    fun zoom(pace: Float): Float = (pace / CALM_PACE).coerceIn(1f, MAX_ZOOM)

    /** Only the frames with numbers divisible by this are on the strip at such a [zoom]: 1, 2, 4... */
    fun stride(zoom: Float): Int = Integer.highestOneBit(zoom.toInt().coerceAtLeast(1))

    fun lastFrame(durationMs: Long, intervalMs: Long): Int = ((durationMs - 1).coerceAtLeast(0) / intervalMs).toInt()

    fun frameAt(positionMs: Long, durationMs: Long, intervalMs: Long): Int =
        ((positionMs + intervalMs / 2) / intervalMs).toInt().coerceIn(0, lastFrame(durationMs, intervalMs))

    /** Frames of the strip, from [center] to the edges: in this order they are loaded. */
    fun window(center: Int, last: Int, stride: Int = 1): List<Int> {
        val middle = (center + stride / 2) / stride * stride
        return (-SIDE_FRAMES..SIDE_FRAMES).map { middle + it * stride }.filter { it in 0..last }.sortedBy { abs(it - center) }
    }

    /**
     * What to load in advance, the most useful first: the strip around [center], then the video roughly, then in more detail.
     * The rough frames are those that stay on the strip when it is zoomed out.
     */
    fun loadOrder(center: Int, last: Int, wholeVideo: Boolean = true): List<Int> {
        val step = prefetchStep(last)
        return (0..last).filter { abs(it - center) <= SIDE_FRAMES + 2 || wholeVideo && it % step == 0 }.sortedWith(compareBy({
            if (abs(it - center) <= SIDE_FRAMES + 2) 0
            else MAX_ZOOM.toInt() / (if (it == 0) MAX_ZOOM.toInt() else minOf(Integer.lowestOneBit(it), MAX_ZOOM.toInt()))
        }, { abs(it - center) }))
    }
}
