package top.rootu.dddplayer.player

import android.content.Context
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider

/**
 * Android 6-7 в 32-битном процессе: служебный поток AudioTrack (libmedia) крутится вхолостую и занимает ядро
 * все время воспроизведения. Без событий он ждет INT64_MAX нс, а Condition::waitRelative прибавляет секунды
 * к 32-битному tv_sec: переполнение, срок ожидания в прошлом, поток сразу просыпается снова. Найдено
 * профилировщиком журнала на Hi3798MV200 (clock_gettime/__divdi3/pauseInternal в AudioTrackThread).
 * Период уведомлений о позиции дает потоку конечный срок (около 0,5 с). Слушателя нет, события пустые.
 * Только PCM: для проброса (direct) система период не принимает.
 */
@OptIn(UnstableApi::class)
object AudioTrackWakeFix {
    private const val TAG = "AudioTrackWakeFix"

    val needed = Build.VERSION.SDK_INT < Build.VERSION_CODES.O && !Process.is64Bit()

    fun wrap(provider: AudioOutputProvider): AudioOutputProvider =
        if (!needed) provider else object : ForwardingAudioOutputProvider(provider) {
            override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
                val output = super.getAudioOutput(config)
                (output as? AudioTrackAudioOutput)?.audioTrack?.let { track ->
                    val result = track.setPositionNotificationPeriod((track.sampleRate / 2).coerceAtLeast(1))
                    if (result != AudioTrack.SUCCESS) Log.w(TAG, "setPositionNotificationPeriod: $result")
                }
                return output
            }
        }

    /** Провайдер по умолчанию, как его строит DefaultAudioSink.Builder без своего провайдера. */
    fun defaultProvider(context: Context): AudioOutputProvider = wrap(AudioTrackAudioOutputProvider.Builder(context).build())
}
