package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.Clock
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.extractor.text.CueEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DelayedTextRendererTest {
    private val offsetUs = 1_000_000_000_000L
    private var shown = ""

    /** Видео 10 с, одна реплика с 5-й по 60-ю секунду: дольше самого видео. */
    private fun renderer(delayMs: Long): DelayedTextRenderer {
        val output = object : TextOutput {
            @Deprecated("Deprecated in Java")
            override fun onCues(cues: List<Cue>) = Unit
            override fun onCues(cueGroup: CueGroup) {
                shown = cueGroup.cues.joinToString { it.text.toString() }
            }
        }
        val timeline = SinglePeriodTimeline(10_000_000L, true, false, false, null, MediaItem.EMPTY)
        val format = Format.Builder().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES)
            .setCueReplacementBehavior(Format.CUE_REPLACEMENT_BEHAVIOR_MERGE).build()
        return DelayedTextRenderer(TextRenderer(output, null)).apply {
            delayUs = delayMs * 1000
            init(0, PlayerId.UNSET, Clock.DEFAULT)
            setTimeline(timeline)
            enable(
                RendererConfiguration.DEFAULT, arrayOf(format), OneCueStream(), offsetUs, false, true,
                offsetUs, offsetUs, MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0))
            )
            start()
            setCurrentStreamFinal()
        }
    }

    private fun DelayedTextRenderer.renderAt(ms: Long): String {
        repeat(3) { render(offsetUs + ms * 1000, 0L) }
        return shown
    }

    @Test
    fun `cue is shifted by the delay`() {
        renderer(0).run { assertEquals("", renderAt(4_900)); assertEquals("cue", renderAt(5_000)) }
        shown = ""
        renderer(2_000).run { assertEquals("", renderAt(6_900)); assertEquals("cue", renderAt(7_000)) }
        shown = ""
        renderer(-2_000).run { assertEquals("", renderAt(2_900)); assertEquals("cue", renderAt(3_000)) }
    }

    @Test
    fun `cue longer than the video ends with the video at any delay`() {
        for (delayMs in listOf(0L, 2_000L, -2_000L, 15_000L)) {
            val renderer = renderer(delayMs)
            renderer.renderAt(9_900)
            assertFalse("delay $delayMs", renderer.isEnded)
            renderer.renderAt(10_000)
            assertTrue("delay $delayMs", renderer.isEnded)
        }
    }

    private class OneCueStream : SampleStream {
        private var read = false
        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun skipData(positionUs: Long) = 0
        override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            if (read) {
                buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
            } else {
                read = true
                val data = CueEncoder().encode(listOf(Cue.Builder().setText("cue").build()), 55_000_000L)
                buffer.ensureSpaceForWrite(data.size)
                buffer.data!!.put(data)
                buffer.timeUs = 5_000_000L
            }
            return C.RESULT_BUFFER_READ
        }
    }
}
