package top.rootu.dddplayer.ui.view

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.TimeAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import coil.dispose
import coil.load
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale
import coil.transform.CircleCropTransformation
import coil.transform.RoundedCornersTransformation
import top.rootu.dddplayer.R
import top.rootu.dddplayer.logic.MusicTrack
import top.rootu.dddplayer.utils.isTv
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Показывается, когда видео нет: обложка трека с вращающейся пластинкой на размытом фоне.
 * Перенесено из https://github.com/yuliskov/SmartTube/pull/6715 (MusicCoverView).
 */
class MusicCoverView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    private val background = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setColorFilter(Color.argb(150, 0, 0, 0))
    }
    private val art = FrameLayout(context).apply { clipChildren = false }
    private val vinyl = VinylLayout(context).apply { setLayerType(LAYER_TYPE_HARDWARE, null) } // вращается готовая текстура
    private val label = ImageView(context)
    private val coverBackground = GradientDrawable().apply { setColor(Color.rgb(32, 32, 32)) }
    private val cover = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = coverBackground // прозрачный логотип не должен показывать пластинку под собой
    }
    private val text = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val title = createText(Color.WHITE)
    private val artist = createText(Color.argb(180, 255, 255, 255))
    private val spin = TimeAnimator().apply { setTimeListener { _, _, deltaMs -> spin(deltaMs) } }
    private val drift = ObjectAnimator.ofPropertyValuesHolder(
        background,
        PropertyValuesHolder.ofFloat(SCALE_X, 1.2f, 1.6f),
        PropertyValuesHolder.ofFloat(SCALE_Y, 1.2f, 1.6f),
        PropertyValuesHolder.ofFloat(ROTATION, -4f, 4f)
    ).apply {
        duration = 20_000
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        interpolator = AccelerateDecelerateInterpolator()
    }
    private var track: MusicTrack? = null
    private var isPlaying = false
    private var spinSpeed = 0f
    private var coverSize = 0

    init {
        setBackgroundColor(Color.BLACK)
        addView(background, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        vinyl.addView(label)
        art.addView(vinyl)
        art.addView(cover)
        addView(art)
        text.addView(title)
        text.addView(artist)
        addView(text)
    }

    /** @param track null прячет обложку */
    fun update(track: MusicTrack?, isPlaying: Boolean) {
        if (track == null) {
            hide()
            return
        }
        isVisible = true
        if (track != this.track) {
            val isNew = track.id != this.track?.id
            val isNewArtwork = isNew || !track.hasSameArtwork(this.track)
            this.track = track
            title.text = track.title
            artist.text = track.artist
            artist.isVisible = !track.artist.isNullOrBlank()
            if (isNewArtwork) loadCover(track)
            if (isNew) animateNewTrack()
        }
        setPlaying(isPlaying)
    }

    private fun hide() {
        if (!isVisible) return
        isVisible = false
        stopAnimations()
        listOf(background, cover, label).forEach {
            it.dispose()
            it.setImageDrawable(null)
        }
        track = null
        isPlaying = false
    }

    private fun loadCover(track: MusicTrack) {
        // Крошечная картинка при растяжении на экран размывается
        load(background, track, BLUR_PX) {}
        load(cover, track, COVER_PX) { transformations(RoundedCornersTransformation(COVER_PX / 30f)) }
        load(label, track, COVER_PX / 3) { transformations(CircleCropTransformation()) }
    }

    private fun load(view: ImageView, track: MusicTrack, sizePx: Int, block: ImageRequest.Builder.() -> Unit) {
        val request: ImageRequest.Builder.() -> Unit = {
            size(sizePx)
            scale(Scale.FILL)
            precision(Precision.EXACT)
            block()
        }
        // Каждый запрос читает свой буфер
        val data: Any = track.artworkData?.let { ByteBuffer.wrap(it) } ?: track.artworkUri ?: R.drawable.music_cover_default
        view.load(data) {
            request()
            listener(onError = { _, _ -> if (data != R.drawable.music_cover_default) view.load(R.drawable.music_cover_default, builder = request) })
        }
    }

    private fun animateNewTrack() {
        cover.scaleX = 0.7f
        cover.scaleY = 0.7f
        cover.alpha = 0f
        cover.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(SLIDE_MS).interpolator = OvershootInterpolator()
        text.alpha = 0f
        text.animate().alpha(1f).duration = SLIDE_MS
        // Пластинка нового трека выезжает из-за обложки
        isPlaying = false
        moveArt(false)
    }

    private fun setPlaying(playing: Boolean) {
        if (isPlaying == playing) return
        isPlaying = playing
        moveArt(true)
        updateAnimations()
    }

    private fun updateAnimations() {
        // В фоне ничего не анимируется (кнопка "Домой", фоновое воспроизведение)
        if (windowVisibility != VISIBLE || track == null) {
            spin.cancel()
            drift.pause()
            return
        }
        if (isPlaying) {
            if (!spin.isStarted) spin.start()
            if (drift.isPaused) drift.resume() else if (!drift.isStarted) drift.start()
        } else {
            drift.pause() // пластинка останавливается сама, по инерции
        }
    }

    /** Играет: пластинка выдвинута, обложка с ней по центру вместе. Пауза: по центру только обложка. */
    private fun moveArt(animated: Boolean) {
        val vinylX = if (isPlaying) coverSize * VINYL_SHIFT else 0f
        val artX = if (isPlaying) 0f else coverSize * VINYL_SHIFT / 2
        if (animated) {
            vinyl.animate().translationX(vinylX).setDuration(SLIDE_MS).interpolator = AccelerateDecelerateInterpolator()
            art.animate().translationX(artX).setDuration(SLIDE_MS).interpolator = AccelerateDecelerateInterpolator()
        } else {
            vinyl.animate().cancel()
            art.animate().cancel()
            vinyl.translationX = vinylX
            art.translationX = artX
        }
    }

    private fun spin(deltaMs: Long) {
        val targetSpeed = if (isPlaying) SPIN_DEG_PER_MS else 0f
        spinSpeed += (targetSpeed - spinSpeed) * min(1f, deltaMs / SPIN_INERTIA_MS)
        vinyl.rotation = (vinyl.rotation + spinSpeed * deltaMs) % 360
        if (!isPlaying && spinSpeed < SPIN_DEG_PER_MS / 50) {
            spinSpeed = 0f
            spin.cancel()
        }
    }

    private fun stopAnimations() {
        spin.cancel()
        spinSpeed = 0f
        drift.cancel()
        listOf(vinyl, art, cover, text).forEach { it.animate().cancel() }
    }

    @Suppress("SENSELESS_COMPARISON")
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (drift != null) updateAnimations() // на части устройств вызывается из конструктора родителя
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopAnimations() // бесконечные анимации удерживают вью
    }

    /** Все размеры зависят от вью: оно может быть в окне PiP или в вертикали. */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Свободное место справа от обложки - для пластинки
        // Телефон в горизонтали: меньше и выше, иначе элементы управления закрывают текст
        val compact = !context.isTv() && h < 480 * resources.displayMetrics.density
        val maxHeight = if (compact) h * 42 / 100 else h / 2
        coverSize = min(maxHeight, (w * 0.85f / (1 + VINYL_SHIFT)).roundToInt())
        val vinylSize = coverSize * 94 / 100
        // В горизонтали чуть выше середины: внизу элементы управления
        val top = when {
            coverSize < maxHeight -> (h - coverSize * 14 / 10) / 2
            compact -> (16 * resources.displayMetrics.density).roundToInt()
            else -> h * 13 / 100
        }

        coverBackground.cornerRadius = coverSize / 30f
        cover.layoutParams = LayoutParams(coverSize, coverSize, Gravity.LEFT or Gravity.CENTER_VERTICAL)
        vinyl.layoutParams = LayoutParams(vinylSize, vinylSize, Gravity.LEFT or Gravity.CENTER_VERTICAL).apply {
            leftMargin = (coverSize - vinylSize) / 2
        }
        label.layoutParams = LayoutParams(vinylSize / 3, vinylSize / 3, Gravity.CENTER)
        art.layoutParams = LayoutParams((coverSize * (1 + VINYL_SHIFT)).roundToInt(), coverSize, Gravity.CENTER_HORIZONTAL).apply {
            topMargin = top
        }
        text.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = top + coverSize * 11 / 10
            leftMargin = w / 8
            rightMargin = w / 8
        }
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, coverSize * 0.1f)
        artist.setTextSize(TypedValue.COMPLEX_UNIT_PX, coverSize * 0.064f)

        moveArt(false)
        post { requestLayout() } // параметры, измененные во время разметки, игнорируются
    }

    private fun createText(textColor: Int) = TextView(context).apply {
        setTextColor(textColor)
        gravity = Gravity.CENTER
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
    }

    private class VinylLayout(context: Context) : FrameLayout(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        init {
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            val center = width / 2f
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(16, 16, 16)
            canvas.drawCircle(center, center, center, paint)

            // Бороздки
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = max(1f, center / 200)
            paint.color = Color.rgb(42, 42, 42)
            var radius = 0.4f
            while (radius < 0.97f) {
                canvas.drawCircle(center, center, center * radius, paint)
                radius += 0.03f
            }

            // Блики: без них вращения не видно
            paint.style = Paint.Style.FILL
            paint.color = Color.argb(28, 255, 255, 255)
            canvas.drawArc(0f, 0f, width.toFloat(), height.toFloat(), 20f, 28f, true, paint)
            canvas.drawArc(0f, 0f, width.toFloat(), height.toFloat(), 200f, 28f, true, paint)
        }
    }

    private companion object {
        const val COVER_PX = 600
        const val BLUR_PX = 24
        const val SLIDE_MS = 900L
        const val VINYL_SHIFT = 0.45f // видимая часть пластинки относительно размера обложки
        const val SPIN_DEG_PER_MS = 0.06f // оборот за 6 с
        const val SPIN_INERTIA_MS = 500f
    }
}
