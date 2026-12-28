package top.rootu.dddplayer.ui.view

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.SparseArray
import android.util.TypedValue
import android.view.View
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.HeldPicture
import top.rootu.dddplayer.logic.SeekPreviewLogic
import top.rootu.dddplayer.logic.SmoothValue
import top.rootu.dddplayer.player.SeekPreview
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow

/**
 * Frames around the seek target, in one of three looks ([style]): a single frame, a frame with two small neighbours, both of
 * them still, or a film strip. The strip slides to a new target and zooms out while the user is seeking fast;
 * its middle frame is bigger, frames fade in when they are loaded, where there is no frame only a small time is shown.
 * Drawn at the bottom of the view.
 */
class SeekPreviewStrip @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val emptyPaint = Paint().apply { color = Color.rgb(38, 40, 44) }
    // A thin edge around each frame, and nothing behind them: the video stays seen
    private val outlinePaint = Paint().apply { color = Color.BLACK }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sp(18f)
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        setShadowLayer(3 * density, 0f, 0f, Color.BLACK)
    }
    private val emptyTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 255, 255, 255)
        textSize = sp(11f)
        textAlign = Paint.Align.CENTER
        setShadowLayer(3 * density, 0f, 0f, Color.BLACK)
    }
    private val bigTimePaint = Paint(textPaint).apply { textSize = sp(22f) }
    private val detailsPaint = Paint(textPaint).apply {
        color = Color.argb(200, 255, 255, 255)
        textSize = sp(13f)
        isFakeBoldText = false
    }
    private val tile = RectF()
    private val picture = RectF()

    private var preview: SeekPreview? = null
    // Of the last frame seen: the tiles keep their shape while new frames are loading
    private var aspect = 16f / 9
    // Frame number in the middle of the screen, on its way to the target
    private val position = SmoothValue(SLIDE_MS, 0.003f)
    // Binary logarithm of how many frames one tile stands for
    private val zoomLog = SmoothValue(ZOOM_MS, 0.005f)
    // From a thin line of times (0) to the full height (1): it opens when there is a frame to show
    private val opening = SmoothValue(OPEN_MS, 0.005f)
    private var lastDrawAt = 0L
    // When each frame was first drawn, 0 if it was there from the start
    private val shownAt = SparseArray<Long>()

    private val held = HeldPicture()

    /** One of [SettingsRepository].PREVIEW_* */
    var style = SettingsRepository.PREVIEW_SINGLE

    private var time = ""
    private var details = ""

    fun setLabel(time: String, details: String) {
        this.time = time
        this.details = details
        invalidate()
    }

    fun setPreview(value: SeekPreview?) {
        val old = preview
        preview = value
        if (value == null) {
            shownAt.clear()
            held.clear()
        } else if (old == null || old.intervalMs != value.intervalMs) {
            // The strip opens in its place, with the loaded frames already on it
            position.jumpTo(value.target)
            zoomLog.jumpTo(0f)
            opening.jumpTo(if (hasFrames(value)) 1f else 0f)
            lastDrawAt = 0L
            shownAt.clear()
            for (i in value.target.toInt() - DRAWN_SIDE..value.target.toInt() + DRAWN_SIDE) if (value.frame(i) != null) shownAt.put(i, 0L)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val preview = preview ?: return
        // The time of the screen's frame, not of this call: the steps are even then
        val now = drawingTime
        if (style == SettingsRepository.PREVIEW_STRIP) drawStrip(canvas, preview, now) else drawStill(canvas, preview, now)
    }

    /** Nothing moves: the frame of the target changes in its place, with the neighbours at its sides if they are wanted. */
    private fun drawStill(canvas: Canvas, preview: SeekPreview, now: Long) {
        val target = preview.target.toInt()
        val stride = SeekPreviewLogic.stride(preview.zoom)
        val isWaiting = held.update(target, stride, now) { preview.frame(it) != null }

        val detailsY = height - GAP_DP * density - detailsPaint.descent()
        val timeY = detailsY + detailsPaint.ascent() - 2 * density - bigTimePaint.descent()
        val bottom = timeY + bigTimePaint.ascent() - 2 * density
        val withSides = style == SettingsRepository.PREVIEW_SIDES
        val frame = preview.frame(held.number)
        if (frame != null) {
            aspect = (frame.width.toFloat() / frame.height).coerceIn(1f, 2.4f)
            val frameWidth = (if (withSides) SIDES_CENTER_DP else SINGLE_DP) * density
            val frameHeight = frameWidth / WIDEST_USUAL
            drawStillFrame(canvas, frame, width / 2f, bottom - frameHeight / 2, frameWidth, frameHeight, if (held.isDim) DIM_ALPHA else 255)
            if (withSides && !held.isDim) for (side in intArrayOf(-1, 1)) {
                val neighbour = preview.frame(held.number + side * stride) ?: continue
                val sideWidth = SIDE_DP * density
                val x = width / 2f + side * (frameWidth / 2 + SIDE_GAP_DP * density + sideWidth / 2)
                drawStillFrame(canvas, neighbour, x, bottom - frameHeight / 2, sideWidth, sideWidth / WIDEST_USUAL, SIDE_ALPHA)
            }
        }
        canvas.drawText(time, width / 2f, timeY, bigTimePaint)
        canvas.drawText(details, width / 2f, detailsY, detailsPaint)
        if (isWaiting) postInvalidateOnAnimation()
    }

    private fun drawStillFrame(canvas: Canvas, frame: Bitmap, x: Float, y: Float, maxWidth: Float, maxHeight: Float, alpha: Int) {
        val scale = minOf(maxWidth / frame.width, maxHeight / frame.height)
        picture.set(x - frame.width * scale / 2, y - frame.height * scale / 2, x + frame.width * scale / 2, y + frame.height * scale / 2)
        drawOutline(canvas, picture, 1f)
        // A dim frame is dark, the video does not show through it
        outlinePaint.alpha = 255
        canvas.drawRect(picture, outlinePaint)
        framePaint.alpha = alpha
        canvas.drawBitmap(frame, null, picture, framePaint)
    }

    private fun drawOutline(canvas: Canvas, frame: RectF, alpha: Float) {
        val edge = OUTLINE_DP * density
        outlinePaint.alpha = (OUTLINE_ALPHA * alpha).toInt()
        canvas.drawRect(frame.left - edge, frame.top - edge, frame.right + edge, frame.bottom + edge, outlinePaint)
    }

    private fun drawStrip(canvas: Canvas, preview: SeekPreview, now: Long) {
        var animating = move(preview, now)
        val position = position.value
        val zoomLog = zoomLog.value
        val opening = opening.value

        // At zoom 1 every frame has its tile; on the way to 2 every other one is squeezed out between its neighbours, and so on.
        // The tiles that stay keep their pictures, so it looks like zooming a time line
        val zoom = 2f.pow(zoomLog)
        val stride = SeekPreviewLogic.stride(zoom + 0.001f)
        val squeezed = (2f * stride / zoom - 1f).coerceIn(0f, 1f)

        val first = ((position - DRAWN_SIDE * zoom) / stride).toInt().coerceAtLeast(0)
        val last = ((position + DRAWN_SIDE * zoom) / stride).toInt().coerceAtMost(preview.last / stride)
        (first..last).firstNotNullOfOrNull { preview.frame(it * stride) }
            ?.let { aspect = (it.width.toFloat() / it.height).coerceIn(1f, 2.4f) }

        val centerWidth = CENTER_WIDTH_DP * density
        val sideWidth = centerWidth * SIDE_SCALE
        val gap = GAP_DP * density
        val fullHeight = CENTER_WIDTH_DP * density / aspect
        val stripHeight = THIN_HEIGHT_DP * density + (fullHeight - THIN_HEIGHT_DP * density) * opening
        val centerY = height - gap - stripHeight / 2

        // Only as wide as the frames that are loaded for it: those that slide farther go under the edge
        val halfStrip = centerWidth / 2 + SeekPreviewLogic.SIDE_FRAMES * (sideWidth + gap) + OUTLINE_DP * density
        canvas.save()
        canvas.clipRect(width / 2f - halfStrip, 0f, width / 2f + halfStrip, height.toFloat())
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
        canvas.restore()
        canvas.drawText("$time  $details", width / 2f, centerY - stripHeight / 2 - gap - textPaint.descent() - 2 * density, textPaint)
        if (animating) postInvalidateOnAnimation()
    }

    /** Draws the frame in [tile]; a squeezed tile shows the middle of it. True while it is fading in. */
    private fun drawTile(canvas: Canvas, preview: SeekPreview, number: Int, frameWidth: Float, now: Long): Boolean {
        val frame = preview.frame(number)
        val alpha = if (frame == null) 0f else fade(number, now)
        if (frame != null) drawOutline(canvas, tile, alpha)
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
        val isZooming = zoomLog.moveTo(log2(preview.zoom), passedMs)
        val isOpening = opening.moveTo(if (hasFrames(preview)) 1f else 0f, passedMs)
        // A long jump starts closer: flying over minutes of video only tires the eyes
        position.keepWithin(preview.target, DRAWN_SIDE * 2f.pow(zoomLog.value))
        val isSliding = position.moveTo(preview.target, passedMs)

        val isMoving = isZooming || isOpening || isSliding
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
        const val CENTER_WIDTH_DP = 128
        const val SIDE_SCALE = 0.64f
        const val GAP_DP = 6
        const val OUTLINE_DP = 2
        const val OUTLINE_ALPHA = 160

        // The still ones
        const val SINGLE_DP = 192
        const val SIDES_CENTER_DP = 160
        const val SIDE_DP = 88
        const val SIDE_GAP_DP = 12
        const val SIDE_ALPHA = 140
        const val DIM_ALPHA = 100
        // The place for a frame does not change with its shape: the time below must not jump
        const val WIDEST_USUAL = 16f / 9
        const val THIN_HEIGHT_DP = 16
        // Tiles on each side that may be on the screen, also while it slides
        const val DRAWN_SIDE = 5
        const val SLIDE_MS = 170f
        const val ZOOM_MS = 400f
        const val OPEN_MS = 250f
        const val FADE_MS = 180f
        const val REPEATED_ALPHA = 60
    }
}
