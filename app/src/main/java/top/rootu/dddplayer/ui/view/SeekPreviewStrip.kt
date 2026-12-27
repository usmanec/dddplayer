package top.rootu.dddplayer.ui.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.util.SparseArray
import android.util.TypedValue
import android.view.View
import top.rootu.dddplayer.logic.SeekPreviewLogic
import top.rootu.dddplayer.player.SeekPreview
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log2
import kotlin.math.pow

/**
 * Film strip across the screen: the frame at the seek target is bigger, in the middle, with the time above it.
 * It slides to a new target, zooms out while the user is seeking fast and back in when they slow down, and frames fade in
 * when they are loaded. Where there is no frame, only a small time is shown, and without a single one the strip is a thin line
 * of times. Drawn at the bottom of the view.
 */
class SeekPreviewStrip @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val emptyPaint = Paint().apply { color = Color.rgb(38, 40, 44) }
    private val backgroundPaint = Paint().apply { color = Color.argb(120, 0, 0, 0) }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sp(18f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(3 * density, 0f, 0f, Color.BLACK)
    }
    private val emptyTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        textSize = sp(11f)
        textAlign = Paint.Align.CENTER
    }
    private val tile = RectF()
    private val picture = RectF()

    private var preview: SeekPreview? = null
    // Of the last frame seen: the tiles keep their shape while new frames are loading
    private var aspect = 16f / 9
    // Frame number in the middle of the screen, on its way to the target
    private var position = 0f
    // Binary logarithm of how many frames one tile stands for
    private var zoomLog = 0f
    // From a thin line of times (0) to the full height (1): it opens when there is a frame to show
    private var opening = 0f
    private var lastDrawAt = 0L
    // When each frame was first drawn, 0 if it was there from the start
    private val shownAt = SparseArray<Long>()

    var label: String = ""
        set(value) {
            field = value
            invalidate()
        }

    fun setPreview(value: SeekPreview?) {
        val old = preview
        preview = value
        if (value == null) {
            shownAt.clear()
        } else if (old == null || old.intervalMs != value.intervalMs) {
            // The strip opens in its place, with the loaded frames already on it
            position = value.target
            zoomLog = 0f
            opening = if (hasFrames(value)) 1f else 0f
            lastDrawAt = 0L
            shownAt.clear()
            for (i in value.target.toInt() - DRAWN_SIDE..value.target.toInt() + DRAWN_SIDE) if (value.frame(i) != null) shownAt.put(i, 0L)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val preview = preview ?: return
        val now = SystemClock.uptimeMillis()
        var animating = move(preview, now)

        // At zoom 1 every frame has its tile; on the way to 2 every other one is squeezed out between its neighbours, and so on.
        // The tiles that stay keep their pictures, so it looks like zooming a time line
        val zoom = 2f.pow(zoomLog)
        val stride = SeekPreviewLogic.stride(zoom + 0.001f)
        val squeezed = (2f * stride / zoom - 1f).coerceIn(0f, 1f)

        val first = ((position - DRAWN_SIDE * zoom) / stride).toInt().coerceAtLeast(0)
        val last = ((position + DRAWN_SIDE * zoom) / stride).toInt().coerceAtMost(preview.last / stride)
        (first..last).firstNotNullOfOrNull { preview.frame(it * stride) }
            ?.let { aspect = (it.width.toFloat() / it.height).coerceIn(1f, 2.4f) }

        val scale = 1f - ZOOMED_OUT_SHRINK * (zoomLog / MAX_ZOOM_LOG).coerceIn(0f, 1f)
        val centerWidth = CENTER_WIDTH_DP * density * scale
        val sideWidth = centerWidth * SIDE_SCALE
        val gap = GAP_DP * density
        val fullHeight = CENTER_WIDTH_DP * density / aspect
        val stripHeight = THIN_HEIGHT_DP * density + (fullHeight - THIN_HEIGHT_DP * density) * opening
        val centerY = height - gap - stripHeight / 2

        canvas.drawRect(0f, centerY - stripHeight / 2 - gap, width.toFloat(), height.toFloat(), backgroundPaint)
        // From the edges to the middle: the big tile lies on top
        for (index in (first..last).sortedByDescending { abs(it * stride - position) }) {
            val number = index * stride
            val distance = (number - position) / zoom
            // The bigger one shrinks as it leaves the middle, so the size flows from tile to tile
            val near = minOf(abs(distance), 1f)
            val tileWidth = centerWidth + (sideWidth - centerWidth) * near
            val shift = near * ((centerWidth + sideWidth) / 2 + gap) + (abs(distance) - near) * (sideWidth + gap)
            val x = width / 2f + if (distance < 0) -shift else shift
            val halfWidth = tileWidth * (if (index % 2 == 0) 1f else squeezed) / 2
            if (halfWidth < 1f || x + halfWidth < 0 || x - halfWidth > width) continue
            tile.set(x - halfWidth, centerY - tileWidth / aspect / 2, x + halfWidth, centerY + tileWidth / aspect / 2)
            if (drawTile(canvas, preview, number, tileWidth, now)) animating = true
        }
        canvas.drawText(label, width / 2f, centerY - stripHeight / 2 - gap - textPaint.descent() - 2 * density, textPaint)
        if (animating) postInvalidateOnAnimation()
    }

    /** Draws the frame in [tile]; a squeezed tile shows the middle of it. True while it is fading in. */
    private fun drawTile(canvas: Canvas, preview: SeekPreview, number: Int, frameWidth: Float, now: Long): Boolean {
        val frame = preview.frame(number)
        val alpha = if (frame == null) 0f else fade(number, now)
        canvas.save()
        canvas.clipRect(tile)
        if (alpha < 1f) drawTime(canvas, preview, number, frameWidth)
        if (frame != null) {
            // The video has no picture of its own here: the same one again must not look like another moment
            val isRepeated = preview.isRepeated(number)
            emptyPaint.alpha = (alpha * 255).toInt()
            if (isRepeated) canvas.drawRect(tile, emptyPaint)
            framePaint.alpha = (alpha * if (isRepeated) REPEATED_ALPHA else 255).toInt()
            drawFrame(canvas, frame, frameWidth)
            if (isRepeated) drawTime(canvas, preview, number, frameWidth)
        }
        canvas.restore()
        return frame != null && alpha < 1f
    }

    private fun drawTime(canvas: Canvas, preview: SeekPreview, number: Int, frameWidth: Float) {
        if (tile.width() <= frameWidth / 2) return
        canvas.drawText(time(number * preview.intervalMs), tile.centerX(), tile.centerY() + emptyTextPaint.textSize / 3, emptyTextPaint)
    }

    private fun hasFrames(preview: SeekPreview): Boolean {
        val stride = SeekPreviewLogic.stride(preview.zoom)
        return SeekPreviewLogic.window(preview.target.toInt(), preview.last, stride).any { preview.frame(it) != null }
    }

    /** Moves the strip and its zoom a part of the way to where they should be: repeated presses only change the goal. */
    private fun move(preview: SeekPreview, now: Long): Boolean {
        val passedMs = if (lastDrawAt == 0L) 16L else (now - lastDrawAt).coerceIn(1L, 50L)
        lastDrawAt = now
        val goalLog = log2(preview.zoom)
        zoomLog += (goalLog - zoomLog) * (1f - exp(-passedMs / ZOOM_MS))
        if (abs(goalLog - zoomLog) < 0.01f) zoomLog = goalLog

        val goalOpening = if (hasFrames(preview)) 1f else 0f
        opening += (goalOpening - opening) * (1f - exp(-passedMs / ZOOM_MS))
        if (abs(goalOpening - opening) < 0.01f) opening = goalOpening

        // A long jump starts closer: flying over minutes of video only tires the eyes
        val reach = MAX_SLIDE * 2f.pow(zoomLog)
        position = position.coerceIn(preview.target - reach, preview.target + reach)
        position += (preview.target - position) * (1f - exp(-passedMs / SLIDE_MS))
        if (abs(preview.target - position) < 0.005f) position = preview.target

        val isMoving = zoomLog != goalLog || opening != goalOpening || position != preview.target
        if (!isMoving) lastDrawAt = 0L
        return isMoving
    }

    private fun fade(number: Int, now: Long): Float {
        val since = shownAt.get(number) ?: now.also { shownAt.put(number, it) }
        return if (since == 0L) 1f else ((now - since) / FADE_MS).coerceIn(0f, 1f)
    }

    /** Whole frame, without distortion, in the middle of [tile]; [frameWidth] is the width of the tile when it is not squeezed. */
    private fun drawFrame(canvas: Canvas, frame: Bitmap, frameWidth: Float) {
        val scale = minOf(frameWidth / frame.width, tile.height() / frame.height)
        val halfWidth = frame.width * scale / 2
        val halfHeight = frame.height * scale / 2
        picture.set(tile.centerX() - halfWidth, tile.centerY() - halfHeight, tile.centerX() + halfWidth, tile.centerY() + halfHeight)
        canvas.drawBitmap(frame, null, picture, framePaint)
    }

    private fun time(ms: Long): String {
        val seconds = ms / 1000
        return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
        else "%d:%02d".format(seconds / 60, seconds % 60)
    }

    private fun sp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    private companion object {
        const val CENTER_WIDTH_DP = 192
        const val SIDE_SCALE = 0.8f
        const val GAP_DP = 4
        const val THIN_HEIGHT_DP = 16
        // Tiles on each side that may be on the screen, also while it slides
        const val DRAWN_SIDE = 5
        const val MAX_SLIDE = 2.5f
        const val SLIDE_MS = 70f
        const val ZOOM_MS = 150f
        const val MAX_ZOOM_LOG = 5f
        const val ZOOMED_OUT_SHRINK = 0.2f
        const val FADE_MS = 180f
        const val REPEATED_ALPHA = 60
    }
}
