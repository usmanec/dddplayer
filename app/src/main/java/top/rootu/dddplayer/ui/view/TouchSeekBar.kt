package top.rootu.dddplayer.ui.view

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.SeekBar
import kotlin.math.abs

/**
 * SeekBar, который перематывает только по тапу или горизонтальному движению пальца.
 * Обычный SeekBar прыгает сразу при касании, в том числе от свайпа к "Домой", начатого на полосе.
 */
class TouchSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.seekBarStyle
) : SeekBar(context, attrs, defStyleAttr) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var ignored = false

    /** В onStopTrackingTouch true, если жест забрала система: перематывать некуда. */
    var isCancelled = false
        private set

    /** Палец на полосе, но еще не перематывает (true), или ушел, не перемотав (false). */
    var onIdleTouch: ((Boolean) -> Unit)? = null

    @SuppressLint("ClickableViewAccessibility") // клик обрабатывает super
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                dragging = false
                ignored = false
                isCancelled = false
                onIdleTouch?.invoke(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> if (!dragging) {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (dy > touchSlop && dy > dx) ignored = true
                if (ignored || dx <= touchSlop) return true
                startDragging(event)
            }
            MotionEvent.ACTION_UP -> {
                if (ignored) {
                    onIdleTouch?.invoke(false)
                    return true
                }
                if (!dragging) startDragging(event)
            }
            MotionEvent.ACTION_CANCEL -> {
                isCancelled = true
                if (!dragging) {
                    onIdleTouch?.invoke(false)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    // Настоящее касание отдаем SeekBar только теперь, с ACTION_DOWN в текущей точке
    private fun startDragging(event: MotionEvent) {
        dragging = true
        val down = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_DOWN }
        super.onTouchEvent(down)
        down.recycle()
    }
}
