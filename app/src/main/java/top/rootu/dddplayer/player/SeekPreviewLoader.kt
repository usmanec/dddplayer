package top.rootu.dddplayer.player

import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.SparseArray
import androidx.media3.datasource.HttpDataSource
import top.rootu.dddplayer.logic.PreviewGrid
import top.rootu.dddplayer.logic.SeekPreviewLogic
import top.rootu.dddplayer.logic.StereoFormatLogic
import top.rootu.dddplayer.model.StereoInputType
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Film strip around the seek target: frames are at their number * [intervalMs]. [target] is the frame in the middle, [zoom] is
 * how many frames one tile stands for while the user is seeking fast. A frame that is not loaded yet is null; [isRepeated] means
 * that its picture belongs to a neighbour: the video has no keyframe of its own there.
 */
class SeekPreview(
    val target: Float, val zoom: Float, val last: Int, val intervalMs: Long, val frame: (Int) -> Bitmap?, val isRepeated: (Int) -> Boolean
)

/**
 * Collects small frames of a video while it plays, so that a seek only has to draw them.
 * Pieces of video are downloaded several at a time, one decoder takes them in turn.
 * Public methods and [onPreview] are for the main thread.
 */
class SeekPreviewLoader(private val onPreview: (SeekPreview) -> Unit) {

    class Request(
        val uri: Uri,
        /** The same for all the qualities of a video. */
        val mediaId: String,
        val stereoType: StereoInputType,
        val intervalMs: Long,
        val positionMs: Long,
        val center: Int,
        val last: Int,
        val loading: SeekPreviewLogic.Loading,
        /** To be added to the times of the frames the player has loaded; null if it cannot be told where they belong. */
        val loadedOffsetUs: Long?,
        /** False if frames far from the playing position are too expensive to load in advance. */
        val wholeVideo: Boolean,
        /** How many frames are seen on each side of the target. */
        val sideFrames: Int,
        /** How many pictures may be kept, [SeekPreviewLogic.FRAME_LIMITS]. */
        val maxFrames: Int,
        /** Null if this video cannot give frames: the strip then shows only the times. */
        val createSource: () -> PreviewSource?
    )

    private val downloads = executor("SeekPreviewLoad", DOWNLOADS)
    private val decoding = executor("SeekPreviewDecode", 1)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val decoder = KeyframeDecoder()
    private val restDecoder = Runnable { decoding.execute(decoder::rest) }

    // Main thread
    private var video: SeekPreviewVideo? = null
    private var shown: Request? = null
    private var lastRequestAt = 0L
    private var isMoving = false
    private var lastPositionMs = 0L
    // Frames a second, smoothed
    private var pace = 0f
    private val loadNeighbours = Runnable {
        isMoving = false
        pace = 0f
        publish()
        shown?.let { load(videoFor(it), it, SeekPreviewLogic.window(it.center, it.last, side = it.sideFrames), isUrgent = true) }
        decoding.execute(::decodeDownloaded)
    }

    // One after another from the target on, as if playback had begun there
    private val loadGently = Runnable {
        shown?.let { load(videoFor(it), it, (it.center..minOf(it.center + SeekPreviewLogic.SIDE_FRAMES, it.last)).toList(), isUrgent = true, isGentle = true) }
    }

    // Guarded by lock
    private val lock = Any()
    private var queue: List<Int> = emptyList()
    private var queueVideo: SeekPreviewVideo? = null
    private var center = 0
    // How far from it a frame is still on the screen
    private var reach = 0
    private var urgent = false

    /** The strip is on the screen: its frames are needed now. */
    val isUrgent: Boolean get() = synchronized(lock) { urgent }
    private var workers = 0

    /** The video itself needs the processor, see [SeekPreviewLogic.PlayerLoad]: frames wait until the strip is open. */
    @Volatile
    var isPlayerBusy = true
        set(value) {
            val isOver = field && !value
            field = value
            if (!isOver) return
            // Unlike with a hardware decoder, there is room for them again
            if (!decoder.isHardware) synchronized(lock) { queueVideo?.hasDropped = false }
            decoding.execute(::decodeDownloaded)
        }
    private val downloaded = LinkedHashMap<Int, Keyframe>()
    // From the player, of a video whose strip is not made yet: the duration is not known, or the next one is being loaded
    private val loadedEarly = ArrayDeque<Pair<Uri, Keyframe>>()

    /** Shows the strip at once, with what is already loaded. */
    fun request(request: Request) {
        val video = videoFor(request)
        shown = request
        mainHandler.removeCallbacks(restDecoder)
        // While the strip is running past, only what is near the target is worth loading; the rest waits until it stops
        val now = SystemClock.uptimeMillis()
        val passedMs = now - lastRequestAt
        isMoving = passedMs < SETTLE_MS
        if (isMoving) {
            val current = abs(request.positionMs - lastPositionMs) * 1000f / request.intervalMs / passedMs.coerceAtLeast(1)
            pace += (current - pace) * PACE_SMOOTHING
        } else {
            pace = 0f
        }
        lastRequestAt = now
        lastPositionMs = request.positionMs
        val stride = SeekPreviewLogic.stride(SeekPreviewLogic.zoom(pace))
        publish()
        val window = SeekPreviewLogic.window(request.center, request.last, stride, request.sideFrames)
        load(video, request, if (isMoving) window.take(MOVING_FRAMES) else window, isUrgent = true, stride)
        decoding.execute(::decodeDownloaded)
        mainHandler.removeCallbacks(loadNeighbours)
        if (isMoving) mainHandler.postDelayed(loadNeighbours, SETTLE_MS)
        mainHandler.removeCallbacks(loadGently)
        if (request.loading == SeekPreviewLogic.Loading.GENTLE) mainHandler.postDelayed(loadGently, GENTLE_SETTLE_MS)
    }

    /** A keyframe the player has loaded for itself. Any thread. */
    fun offer(uri: Uri, keyframe: Keyframe) {
        synchronized(lock) {
            loadedEarly += uri to keyframe
            while (loadedEarly.sumOf { it.second.data.size } > MAX_WAITING_BYTES) loadedEarly.removeFirst()
        }
        takeLoaded()
    }

    private fun takeLoaded() {
        synchronized(lock) {
            val video = queueVideo ?: return
            val (own, others) = loadedEarly.partition { it.first == video.uri }
            if (own.isEmpty()) return
            loadedEarly.clear()
            loadedEarly += others
            for ((_, keyframe) in own) for ((number, frame) in video.place(keyframe)) if (video.claimLoaded(number)) downloaded[number] = frame
            // They wait as they are if only a hardware decoder can do them
            while (downloaded.size > 1 && downloaded.values.sumOf { it.data.size } > MAX_WAITING_BYTES) {
                val farthest = downloaded.keys.maxBy { abs(it - center) }
                downloaded.remove(farthest)
                video.unclaim(farthest)
                video.hasDropped = true
            }
        }
        decoding.execute(::decodeDownloaded)
    }

    /** Loads the frames of the whole video little by little. */
    fun prefetch(request: Request) {
        if (shown != null) return
        load(videoFor(request), request, SeekPreviewLogic.loadOrder(request.center, request.last, request.wholeVideo, request.maxFrames), isUrgent = false)
    }

    /** The strip is hidden. */
    fun cancel() {
        shown = null
        mainHandler.removeCallbacks(loadNeighbours)
        mainHandler.removeCallbacks(loadGently)
        synchronized(lock) {
            queue = emptyList()
            urgent = false
        }
        decoding.execute(::decodeDownloaded)
        // It takes longer to make than to decode a frame: it stays for a while in case the user seeks again
        mainHandler.removeCallbacks(restDecoder)
        mainHandler.postDelayed(restDecoder, DECODER_REST_MS)
    }

    /** The player is not on the screen: its frames stay, those of the buffer would not come again. */
    fun rest() {
        cancel()
        decoding.execute(decoder::release)
    }

    /** Drops the frames and the decoder. */
    fun close() {
        synchronized(lock) { loadedEarly.clear() }
        closeVideo()
    }

    private fun closeVideo() {
        shown = null
        mainHandler.removeCallbacks(loadNeighbours)
        mainHandler.removeCallbacks(loadGently)
        val old = video
        video = null
        synchronized(lock) {
            queue = emptyList()
            queueVideo = null
            downloaded.clear()
        }
        decoding.execute { decoder.release() }
        downloads.execute { old?.release() }
    }

    fun release() {
        close()
        downloads.shutdown()
        decoding.shutdown()
    }

    /**
     * Where to go for the user to see exactly the picture that is in the middle of the strip, null if it is not loaded.
     * Never against the direction of the seek.
     */
    fun shownPositionMs(positionMs: Long, fromMs: Long): Long? {
        val request = shown ?: return null
        val video = video ?: return null
        val number = request.center
        if (video.frame(number) == null || video.isRepeated(number)) return null
        val timeMs = video.timeMs(number) ?: return null
        // Where keyframes are minutes apart the exact moment matters more than the picture
        if (abs(timeMs - positionMs) > maxOf(request.intervalMs, MAX_SHIFT_MS)) return null
        return timeMs.takeIf { if (positionMs >= fromMs) it > fromMs else it < fromMs }
    }

    private fun videoFor(request: Request): SeekPreviewVideo =
        video?.takeIf { it.matches(request) } ?: run {
            val old = video?.takeIf { it.hasSamePictures(request) }
            closeVideo()
            SeekPreviewVideo(request).also {
                if (old != null) it.adopt(old)
                video = it
            }
        }

    /** Nothing but the player's own frames if the video is not to be loaded this way. */
    private fun load(video: SeekPreviewVideo, request: Request, numbers: List<Int>, isUrgent: Boolean, stride: Int = 1, isGentle: Boolean = false) {
        val isAllowed = request.loading == if (isGentle) SeekPreviewLogic.Loading.GENTLE else SeekPreviewLogic.Loading.FULL
        synchronized(lock) {
            queueVideo = video
            center = request.center
            reach = request.sideFrames * stride
            urgent = isUrgent
            queue = if (isAllowed) numbers.filter { video.needs(it) } else emptyList()
            val wanted = minOf(if (isUrgent && !isGentle) DOWNLOADS else 1, queue.size)
            while (workers < wanted) {
                workers++
                downloads.execute(::work)
            }
        }
        takeLoaded()
    }

    /** During a seek a frame that has left the screen only stands in the way of those that are on it. */
    private fun isNeeded(video: SeekPreviewVideo, number: Int): Boolean = synchronized(lock) {
        queueVideo === video && (!urgent || abs(number - center) <= reach)
    }

    private fun work() {
        while (true) {
            var video: SeekPreviewVideo? = null
            var number = -1
            synchronized(lock) {
                val current = queueVideo
                // What waits for a hardware decoder is kept as it is, but not without end
                val isFull = !urgent && (current?.hasDropped == true || downloaded.values.sumOf { it.data.size } > MAX_WAITING_BYTES)
                val next = if (current == null || current.unsupported || isFull || (!urgent && workers > 1)) null
                else queue.firstOrNull { (urgent || current.isWorthPrefetching(it, center)) && current.claim(it) }
                if (current == null || next == null) {
                    workers--
                    return
                }
                queue = queue - next
                video = current
                number = next
            }
            val loading = video ?: return
            val keyframe = loading.download(number) { isNeeded(loading, number) }
            if (keyframe != null) {
                synchronized(lock) { if (queueVideo === loading) downloaded[number] = keyframe }
                // The next piece is downloaded meanwhile
                decoding.execute(::decodeDownloaded)
            }
            if (keyframe == null) continue
            // The server must not see a flood of requests, and the player needs the network too
            var waited = 0L
            while (waited < BACKGROUND_PAUSE_MS && synchronized(lock) { !urgent }) {
                Thread.sleep(50)
                waited += 50
            }
        }
    }

    /** What is on the screen goes first, the nearest to the target; passed frames wait until the strip is closed. */
    private fun decodeDownloaded() {
        while (true) {
            var video: SeekPreviewVideo? = null
            var number = -1
            var keyframe: Keyframe? = null
            synchronized(lock) {
                // A hardware decoder works only while the strip is open: until then the frames wait as they are
                val nearest = if (!urgent && (decoder.isHardware || isPlayerBusy)) null
                else downloaded.keys.filter { !urgent || abs(it - center) <= reach }.minByOrNull { abs(it - center) }
                number = nearest ?: return
                keyframe = downloaded.remove(number)
                video = queueVideo
            }
            val current = video ?: return
            val waiting = keyframe ?: return
            Process.setThreadPriority(if (isUrgent) Process.THREAD_PRIORITY_DEFAULT else LOW_PRIORITY)
            if (!current.decode(number, waiting, decoder) { isUrgent }) {
                synchronized(lock) { if (queueVideo === current) downloaded[number] = waiting }
                return
            }
            mainHandler.post { if (this.video === current) publish() }
            // A whole buffer comes at once, while the player is starting: it needs the processor more
            if (!isUrgent) Thread.sleep(DECODING_PAUSE_MS)
        }
    }

    private fun publish() {
        val request = shown ?: return
        val video = video ?: return
        // Always a whole tile: between them the strip would step back when it stops
        onPreview(SeekPreview(request.center.toFloat(), SeekPreviewLogic.zoom(pace), request.last, request.intervalMs, video::frame, video::isRepeated))
    }

    private fun executor(name: String, threads: Int) = ThreadPoolExecutor(
        threads, threads, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), { lowPriorityThread(name, it) },
        // A download may end after the player is closed: its frame is of no use then
        ThreadPoolExecutor.DiscardPolicy()
    )

    private fun lowPriorityThread(name: String, work: Runnable) = Thread({
        // Below the interface and playback, but not in the background group: that one hardly gets any time
        Process.setThreadPriority(LOW_PRIORITY)
        work.run()
    }, name)

    private companion object {
        // One frame takes 0.15 s, four at once 0.8 s each: the network is the limit
        const val DOWNLOADS = 2
        const val LOW_PRIORITY = Process.THREAD_PRIORITY_DEFAULT + 5
        const val DECODING_PAUSE_MS = 100L
        const val BACKGROUND_PAUSE_MS = 500L
        // Longer than between the steps of a held button
        const val SETTLE_MS = 180L
        // The user has stopped to look, not only paused between presses
        const val GENTLE_SETTLE_MS = 700L
        const val MOVING_FRAMES = 3
        const val MAX_SHIFT_MS = 10_000L
        const val DECODER_REST_MS = 10_000L
        const val MAX_WAITING_BYTES = 8 * 1024 * 1024
        const val PACE_SMOOTHING = 0.3f
    }
}

/** Frames of one video. */
private class SeekPreviewVideo(private val request: SeekPreviewLoader.Request) {

    private val source: PreviewSource? = request.createSource()

    // Guarded by frames. Null is a frame that is loading or did not load: it is not asked for again
    private val frames = SparseArray<Bitmap?>()
    private val times = SparseArray<Long>()
    private val failuresInRow = AtomicInteger()
    private val grid = PreviewGrid<Keyframe>(request.intervalMs)

    val uri: Uri get() = request.uri

    /** There was no room for the frames that wait for a hardware decoder: loading more in advance would only go round. */
    @Volatile
    var hasDropped = false

    /** No decoder can do this video, or there is no memory for it. */
    @Volatile
    private var undecodable = false

    @Volatile
    private var averageCost = 0

    /** Only the times are shown. */
    @Volatile
    var unsupported = source == null
        private set

    fun matches(other: SeekPreviewLoader.Request) = hasSamePictures(other) && request.uri == other.uri && request.loading == other.loading &&
        request.maxFrames == other.maxFrames

    /** Another quality or another way of loading at most. */
    fun hasSamePictures(other: SeekPreviewLoader.Request) = request.mediaId == other.mediaId &&
        request.stereoType == other.stereoType && request.intervalMs == other.intervalMs && request.last == other.last

    /** Takes over the frames that are ready. */
    fun adopt(old: SeekPreviewVideo) = synchronized(old.frames) {
        for (i in 0 until old.frames.size()) {
            val number = old.frames.keyAt(i)
            val frame = old.frames.valueAt(i) ?: continue
            frames.put(number, frame)
            times.put(number, old.times.get(number))
        }
        trim(request.center)
    }

    /** Which tiles a keyframe of the player's own loading is for. They come one after another. */
    fun place(keyframe: Keyframe): List<Pair<Int, Keyframe>> {
        val offsetUs = request.loadedOffsetUs
        if (offsetUs == null || undecodable) return emptyList()
        val timeUs = keyframe.timeUs + offsetUs
        if (timeUs < 0) return emptyList()
        val moved = if (offsetUs == 0L) keyframe else Keyframe(keyframe.format, keyframe.data, timeUs)
        return grid.add(timeUs, moved, keyframe.follows).filter { it.first <= request.last }
    }

    /** The player's own frame is welcome also where a download has failed. */
    fun claimLoaded(number: Int): Boolean = synchronized(frames) {
        (frames.get(number) == null).also { if (it) frames.put(number, null) }
    }

    fun unclaim(number: Int) = synchronized(frames) { frames.remove(number) }

    fun needs(number: Int): Boolean = synchronized(frames) { frames.indexOfKey(number) < 0 }

    /** Where keyframes are far from the beginnings of segments every frame costs half a segment: only rare ones are taken then. */
    fun isWorthPrefetching(number: Int, center: Int): Boolean =
        averageCost < HEAVY_FRAME_BYTES || abs(number - center) <= SeekPreviewLogic.SIDE_FRAMES + 2 || number % HEAVY_STEP == 0

    /** True if nobody has taken this frame yet. */
    fun claim(number: Int): Boolean = synchronized(frames) {
        (frames.indexOfKey(number) < 0).also { if (it) frames.put(number, null) }
    }

    fun frame(number: Int): Bitmap? = synchronized(frames) { frames.get(number) }

    /** Rounded up, so that a seek there begins with this very keyframe and not with the one before it. */
    fun timeMs(number: Int): Long? = synchronized(frames) { times.get(number) }?.let { (it + 999) / 1000 }

    fun isRepeated(number: Int): Boolean {
        val timeMs = timeMs(number) ?: return false
        // Not the nearest tile to its own picture, and the nearest one shows it too
        val owner = ((timeMs + request.intervalMs / 2) / request.intervalMs).toInt()
        return owner != number && timeMs(owner) == timeMs
    }

    /** Drops the frames farthest from [number] when there are too many, but not those loaded in advance: they would load again. */
    private fun trim(number: Int) = synchronized(frames) {
        val step = SeekPreviewLogic.prefetchStep(request.last, request.maxFrames)
        // Those that are still waiting take no memory for pictures
        val ready = (0 until frames.size()).map { frames.keyAt(it) }.filter { frames.get(it) != null }
        ready.filter { it % step != 0 && it != number }.sortedByDescending { abs(it - number) }
            .take((ready.size - request.maxFrames).coerceAtLeast(0)).forEach(frames::remove)
    }

    /** Null if it did not load; it may be asked for again only if it was not needed any more. */
    fun download(number: Int, isNeeded: () -> Boolean): Keyframe? {
        val started = SystemClock.elapsedRealtime()
        return try {
            source?.read(number * request.intervalMs, isNeeded)
                .also { Log.d(TAG, "frame $number of ${request.last}: ${(it?.data?.size ?: 0) / 1024} of ${(it?.cost ?: 0) / 1024} KB, read in ${SystemClock.elapsedRealtime() - started} ms") }
                ?.also { averageCost = if (averageCost == 0) it.cost else (averageCost * 3 + it.cost) / 4 }
        } catch (_: PreviewNotNeededException) {
            Log.d(TAG, "frame $number: passed")
            synchronized(frames) { frames.remove(number) }
            null
        } catch (e: Exception) {
            Log.w(TAG, "No preview: $e")
            // The server refuses: asking on could cost the playing video its access
            if (e is UnsupportedPreviewException || request.loading == SeekPreviewLogic.Loading.GENTLE ||
                e is HttpDataSource.InvalidResponseCodeException && e.responseCode in REFUSALS) unsupported = true
            failed()
            null
        } catch (_: OutOfMemoryError) {
            outOfMemory()
        }
    }

    /** The memory is needed for the video itself. */
    private fun outOfMemory(): Nothing? {
        Log.w(TAG, "No memory for previews")
        unsupported = true
        undecodable = true
        return null
    }

    private fun failed() {
        if (failuresInRow.incrementAndGet() >= MAX_FAILURES_IN_ROW) unsupported = true
    }

    /** False if the frame has to wait until a hardware decoder is allowed. */
    fun decode(number: Int, keyframe: Keyframe, decoder: KeyframeDecoder, isUrgent: () -> Boolean): Boolean {
        val started = SystemClock.elapsedRealtime()
        // A side by side pair is cut in half, so it is asked for twice as large
        val factor = if (request.stereoType == StereoInputType.NONE) 1 else 2
        val frame = try {
            prepare(decoder.decode(keyframe, WIDTH * factor, HEIGHT * factor, isUrgent()) ?: return false)
        } catch (e: Exception) {
            Log.w(TAG, "No frame: $e")
            null
        } catch (_: OutOfMemoryError) {
            outOfMemory()
        }
        if (frame != null) {
            synchronized(frames) {
                frames.put(number, frame)
                times.put(number, keyframe.timeUs)
            }
            trim(number)
            failuresInRow.set(0)
        } else {
            failed()
            if (failuresInRow.get() >= MAX_FAILURES_IN_ROW) undecodable = true
        }
        Log.d(TAG, "frame $number: ${frame?.width}x${frame?.height}, decoded in ${SystemClock.elapsedRealtime() - started} ms")
        return true
    }

    /** One eye, small, two bytes per pixel. */
    private fun prepare(frame: Bitmap): Bitmap {
        if (request.stereoType == StereoInputType.NONE) return frame
        val eye = StereoFormatLogic.singleEye(request.stereoType, frame.width, frame.height)
        val scale = minOf(1f, WIDTH.toFloat() / eye.width, HEIGHT.toFloat() / eye.height)
        val cropped = Bitmap.createBitmap(frame, 0, 0, eye.cropWidth, eye.cropHeight)
        return Bitmap.createScaledBitmap(
            cropped, (eye.width * scale).toInt().coerceAtLeast(1), (eye.height * scale).toInt().coerceAtLeast(1), true
        )
    }

    fun release() {
        source?.release()
    }

    private companion object {
        const val TAG = "SeekPreview"
        // SeekPreviewLogic.FRAME_BYTES each
        const val WIDTH = 400
        const val HEIGHT = 225
        const val MAX_FAILURES_IN_ROW = 3
        const val HEAVY_FRAME_BYTES = 300 * 1024
        // One in 40 seconds with the usual step of 5; a power of two, like the frames of a zoomed out strip
        const val HEAVY_STEP = 8
        val REFUSALS = setOf(401, 403, 410, 429)
    }
}
