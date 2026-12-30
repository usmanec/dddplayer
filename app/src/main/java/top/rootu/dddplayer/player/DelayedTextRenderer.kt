package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.text.TextRenderer

/**
 * Задержка субтитров: рендерер видит позицию на delay меньше, поэтому реплика появляется позже.
 * Отрицательная задержка - раньше.
 *
 * Конец потока ExoPlayer сообщает только самому [TextRenderer] (проверка instanceof), обертке - нет.
 * Без него реплика длиннее видео не дает плееру закончить, поэтому конец считаем здесь.
 *
 * Ограничение: после перемотки источник читает реплики с новой позиции, поэтому при положительной задержке
 * реплики из последних delay перед ней могут не показаться.
 */
class DelayedTextRenderer(private val renderer: TextRenderer) : ForwardingRenderer(renderer) {
    @Volatile var delayUs: Long = 0L

    private val period = Timeline.Period()
    private var timeline: Timeline = Timeline.EMPTY
    private var periodUid: Any? = null
    private var streamOffsetUs = 0L

    override fun setTimeline(timeline: Timeline) {
        this.timeline = timeline
        super.setTimeline(timeline)
    }

    override fun enable(
        configuration: RendererConfiguration,
        formats: Array<Format>,
        stream: SampleStream,
        positionUs: Long,
        joining: Boolean,
        mayRenderStartOfStream: Boolean,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId
    ) {
        periodUid = mediaPeriodId.periodUid
        streamOffsetUs = offsetUs
        super.enable(
            configuration, formats, stream, positionUs, joining, mayRenderStartOfStream,
            startPositionUs, offsetUs, mediaPeriodId
        )
    }

    override fun replaceStream(
        formats: Array<Format>,
        stream: SampleStream,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId
    ) {
        periodUid = mediaPeriodId.periodUid
        streamOffsetUs = offsetUs
        super.replaceStream(formats, stream, startPositionUs, offsetUs, mediaPeriodId)
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val delay = delayUs
        if (renderer.isCurrentStreamFinal) {
            val endUs = streamEndUs()
            // Сдвигаем и конец, чтобы при любой задержке субтитры заканчивались вместе с видео
            renderer.setFinalStreamEndPositionUs(if (endUs == C.TIME_UNSET) endUs else endUs - delay)
        }
        super.render(positionUs - delay, elapsedRealtimeUs)
    }

    private fun streamEndUs(): Long {
        val index = periodUid?.let { timeline.getIndexOfPeriod(it) } ?: C.INDEX_UNSET
        if (index == C.INDEX_UNSET) return C.TIME_UNSET
        val durationUs = timeline.getPeriod(index, period).durationUs
        return if (durationUs == C.TIME_UNSET) C.TIME_UNSET else streamOffsetUs + durationUs
    }
}
