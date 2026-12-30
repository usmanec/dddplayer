package top.rootu.dddplayer.player

import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
class DelayedAudioSinkTest {
    private fun sinkAt(positionUs: Long): DelayedAudioSink = DelayedAudioSink(
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AudioSink::class.java)) { _, _, _ -> positionUs } as AudioSink
    )

    @Test
    fun `position is shifted by the delay`() {
        val sink = sinkAt(1_000_000L)
        assertEquals(1_000_000L, sink.getCurrentPositionUs(false))
        sink.delayUs = 150_000L
        assertEquals(1_150_000L, sink.getCurrentPositionUs(false))
        sink.delayUs = -150_000L
        assertEquals(850_000L, sink.getCurrentPositionUs(false))
    }

    @Test
    fun `unset position stays unset`() {
        val sink = sinkAt(AudioSink.CURRENT_POSITION_NOT_SET)
        sink.delayUs = 150_000L
        assertEquals(AudioSink.CURRENT_POSITION_NOT_SET, sink.getCurrentPositionUs(false))
    }
}
