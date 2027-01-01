package top.rootu.dddplayer.ui.view

import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TouchSeekBarTest {
    private val bar = TouchSeekBar(RuntimeEnvironment.getApplication())
    private var starts = 0
    private var stops = 0

    @Before
    fun setUp() {
        bar.max = 1000
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(50, View.MeasureSpec.EXACTLY)
        )
        bar.layout(0, 0, 1000, 50)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(seekBar: SeekBar?) { starts++ }
            override fun onStopTrackingTouch(seekBar: SeekBar?) { stops++ }
        })
    }

    private fun send(action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(0, 0, action, x, y, 0)
        bar.onTouchEvent(event)
        event.recycle()
    }

    @Test
    fun `swipe up does not seek`() {
        send(MotionEvent.ACTION_DOWN, 500f, 25f)
        send(MotionEvent.ACTION_MOVE, 505f, -100f)
        send(MotionEvent.ACTION_MOVE, 800f, -110f)
        send(MotionEvent.ACTION_UP, 800f, -110f)
        assertEquals(0, starts)
        assertEquals(0, bar.progress)
    }

    @Test
    fun `touch taken by the system does not seek`() {
        send(MotionEvent.ACTION_DOWN, 500f, 25f)
        send(MotionEvent.ACTION_CANCEL, 500f, 25f)
        assertEquals(0, starts)
        assertEquals(0, bar.progress)
    }

    @Test
    fun `drag taken by the system is marked as cancelled`() {
        send(MotionEvent.ACTION_DOWN, 200f, 25f)
        send(MotionEvent.ACTION_MOVE, 500f, 30f)
        assertFalse(bar.isCancelled)
        send(MotionEvent.ACTION_CANCEL, 500f, 30f)
        assertEquals(1 to 1, starts to stops)
        assertTrue(bar.isCancelled)
    }

    @Test
    fun `tap seeks`() {
        send(MotionEvent.ACTION_DOWN, 500f, 25f)
        assertEquals(0, starts)
        send(MotionEvent.ACTION_UP, 500f, 25f)
        assertEquals(1 to 1, starts to stops)
        assertTrue(bar.progress in 400..600)
    }

    @Test
    fun `horizontal drag seeks`() {
        send(MotionEvent.ACTION_DOWN, 200f, 25f)
        send(MotionEvent.ACTION_MOVE, 500f, 30f)
        send(MotionEvent.ACTION_MOVE, 800f, 90f)
        send(MotionEvent.ACTION_UP, 800f, 90f)
        assertEquals(1 to 1, starts to stops)
        assertTrue(bar.progress in 700..900)
    }
}
