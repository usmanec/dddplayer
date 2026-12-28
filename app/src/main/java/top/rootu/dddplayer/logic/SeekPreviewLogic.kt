package top.rootu.dddplayer.logic

import kotlin.math.abs

/** Which moments the film strip of seek previews shows. Frames sit on a fixed grid, so they are reused as the strip moves. */
object SeekPreviewLogic {
    /** Frames on each side of the seek target. */
    const val SIDE_FRAMES = 3

    /** The strip goes from edge to edge: this many cover half of a 16:9 screen beside the middle one. */
    const val STRIP_SIDE_FRAMES = 5

    // Closer frames would often be the same keyframe
    private const val MIN_INTERVAL_MS = 5_000L
    /** How many frames may be kept in memory, 180 KB each: the user chooses. */
    val FRAME_LIMITS = listOf(50, 100, 200)
    const val FRAME_BYTES = 400 * 225 * 2
    // More frames a second than this only flicker, so the strip is zoomed out
    private const val CALM_PACE = 5f
    private const val MAX_ZOOM = 32f

    /** Where frames come from besides what the player loads for itself: that is free and always used. */
    enum class Loading {
        /** Nowhere: no requests for previews at all. */
        NONE,
        /** After the user has stopped: one piece after another from the target on, asked for the way the player does it. */
        GENTLE,
        /** The whole video little by little while it plays, and the strip at once. */
        FULL
    }

    /**
     * Alloha's video goes through the server of LampaX or of Lampa's plugin (/play.m3u8). It watches what a viewer asks for and
     * closes the session of one who takes pieces from all over the episode, so it has a switch of its own.
     */
    fun loading(scheme: String?, path: String?, online: Boolean, alloha: Boolean): Loading = when {
        !isOnline(scheme) -> Loading.FULL
        path == "/play.m3u8" -> if (alloha) Loading.GENTLE else Loading.NONE
        else -> if (online) Loading.FULL else Loading.NONE
    }

    /**
     * Whether the box is busy with the video itself, so that previews made in advance would cost it frames: 4K at 60 on S905X4
     * lost up to 60 frames a second to them. Then they are made only when the user seeks.
     */
    class PlayerLoad {
        private var startedMs = -1L
        private var startDecoded = 0
        private var startDropped = 0
        private var busyUntilMs = 0L
        private var isHeavy = true

        /** The counts are of the whole playback; [pixels] of one frame. Called several times a second. */
        fun isBusy(nowMs: Long, decoded: Int, dropped: Int, pixels: Int): Boolean {
            val passedMs = nowMs - startedMs
            // Another video or decoder counts from zero
            if (startedMs < 0 || decoded < startDecoded || dropped < startDropped || passedMs > 3 * WINDOW_MS) {
                start(nowMs, decoded, dropped)
            } else if (passedMs >= WINDOW_MS) {
                isHeavy = (decoded - startDecoded) * 1000L / passedMs * pixels > BUSY_PIXELS_PER_SECOND
                if (dropped - startDropped >= DROPS) busyUntilMs = nowMs + REST_MS
                start(nowMs, decoded, dropped)
            }
            return isHeavy || nowMs < busyUntilMs
        }

        private fun start(nowMs: Long, decoded: Int, dropped: Int) {
            startedMs = nowMs
            startDecoded = decoded
            startDropped = dropped
        }

        private companion object {
            const val WINDOW_MS = 1000L
            const val DROPS = 5
            const val REST_MS = 5000L
            // 4K at 50 frames a second: a film at 2x (48) still leaves room
            const val BUSY_PIXELS_PER_SECOND = 415_000_000L
        }
    }

    /** Not a file of this device or of the home network (SMB). */
    fun isOnline(scheme: String?): Boolean = scheme?.lowercase() in ONLINE_SCHEMES

    private val ONLINE_SCHEMES = setOf("http", "https", TorBoxLogic.SCHEME, TorrentLogic.SCHEME, "magnet")

    /** One press of the remote moves the strip by exactly one frame. */
    fun intervalMs(seekStepMs: Int): Long = maxOf(seekStepMs.toLong(), MIN_INTERVAL_MS)

    /** Every which frame is loaded in advance, a power of two: all of them for an episode, one in a minute or so for a long film. */
    fun prefetchStep(last: Int, maxFrames: Int = FRAME_LIMITS.last()): Int {
        var step = 1
        // The rest is for those around the playing position
        while (last / step > maxFrames * 3 / 4) step *= 2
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
    fun window(center: Int, last: Int, stride: Int = 1, side: Int = SIDE_FRAMES): List<Int> {
        val middle = (center + stride / 2) / stride * stride
        return (-side..side).map { middle + it * stride }.filter { it in 0..last }.sortedBy { abs(it - center) }
    }

    /**
     * What to load in advance, the most useful first: the strip around [center], then the video roughly, then in more detail.
     * The rough frames are those that stay on the strip when it is zoomed out.
     */
    fun loadOrder(center: Int, last: Int, wholeVideo: Boolean = true, maxFrames: Int = FRAME_LIMITS.last()): List<Int> {
        val step = prefetchStep(last, maxFrames)
        return (0..last).filter { abs(it - center) <= SIDE_FRAMES + 2 || wholeVideo && it % step == 0 }.sortedWith(compareBy({
            if (abs(it - center) <= SIDE_FRAMES + 2) 0
            else MAX_ZOOM.toInt() / (if (it == 0) MAX_ZOOM.toInt() else minOf(Integer.lowestOneBit(it), MAX_ZOOM.toInt()))
        }, { abs(it - center) }))
    }
}

/**
 * Gives every tile of the strip the nearest of the keyframes that come one after another from the player's loading. A tile is
 * ready when a keyframe at or after it has come.
 */
class PreviewGrid<T>(intervalMs: Long) {
    private val intervalUs = intervalMs * 1000
    private var previous: Pair<Long, T>? = null

    /** @param follows false after a seek: what is between this keyframe and the one before was not loaded */
    fun add(timeUs: Long, frame: T, follows: Boolean): List<Pair<Int, T>> {
        val before = previous
        previous = timeUs to frame
        val last = (timeUs / intervalUs).toInt()
        if (before == null || !follows || timeUs < before.first) {
            return if (timeUs - last * intervalUs <= intervalUs / 2) listOf(last to frame) else emptyList()
        }
        return ((before.first / intervalUs).toInt() + 1..last).map {
            val tileUs = it * intervalUs
            it to if (tileUs - before.first <= timeUs - tileUs) before.second else frame
        }
    }
}
