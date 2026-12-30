package top.rootu.dddplayer.player

import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

/**
 * Задержка звука: часы плеера идут по позиции sink, поэтому сдвиг позиции на delay сдвигает картинку
 * относительно звука. Положительная задержка - звук позже картинки, отрицательная - раньше.
 */
class DelayedAudioSink(sink: AudioSink) : ForwardingAudioSink(sink) {
    @Volatile var delayUs: Long = 0L

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val positionUs = super.getCurrentPositionUs(sourceEnded)
        return if (positionUs == AudioSink.CURRENT_POSITION_NOT_SET) positionUs else positionUs + delayUs
    }
}
