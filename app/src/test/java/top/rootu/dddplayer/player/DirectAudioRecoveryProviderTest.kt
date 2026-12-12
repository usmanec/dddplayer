package top.rootu.dddplayer.player

import android.media.AudioFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioOutputProvider.FormatConfig
import androidx.media3.exoplayer.audio.AudioOutputProvider.FormatSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider.OutputConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class DirectAudioRecoveryProviderTest {

    private class FakeScheduler : DirectAudioRecoveryProvider.Scheduler {
        val scheduled = ArrayDeque<Pair<Long, Runnable>>()

        override fun postDelayed(delayMs: Long, task: Runnable) {
            scheduled.addLast(delayMs to task)
        }

        override fun cancelAll() {
            scheduled.clear()
        }

        fun runNext(): Long {
            val (delay, task) = scheduled.removeFirst()
            task.run()
            return delay
        }
    }

    private class FakeAudioOutput(
        private val onWrite: (ByteBuffer) -> Boolean
    ) : AudioOutput {
        override fun play() {}
        override fun pause() {}
        override fun write(buffer: ByteBuffer, encodedAccessUnitCount: Int, presentationTimeUs: Long): Boolean =
            onWrite(buffer)
        override fun flush() {}
        override fun stop() {}
        override fun release() {}
        override fun setVolume(volume: Float) {}
        override fun isOffloadedPlayback(): Boolean = false
        override fun getAudioSessionId(): Int = 1
        override fun getSampleRate(): Int = 48_000
        override fun getBufferSizeInFrames(): Long = 1024L
        override fun getPositionUs(): Long = 0L
        override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT
        override fun isStalled(): Boolean = false
        override fun addListener(listener: AudioOutput.Listener) {}
        override fun removeListener(listener: AudioOutput.Listener) {}
        override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {}
        override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) {}
        override fun setOffloadEndOfStream() {}
        override fun attachAuxEffect(effectId: Int) {}
        override fun setAuxEffectSendLevel(level: Float) {}
        override fun setPreferredDevice(preferredDevice: android.media.AudioDeviceInfo?) {}
    }

    private class FakeDelegate(
        var supportsDirect: Boolean = true,
        private val outputFactory: (FakeDelegate, OutputConfig) -> AudioOutput = { d, _ ->
            FakeAudioOutput { buf ->
                buf.position(buf.limit())
                true
            }
        }
    ) : AudioOutputProvider {
        var released = false
        var clockSet: Clock? = null
        val listeners = mutableListOf<AudioOutputProvider.Listener>()

        override fun getFormatSupport(formatConfig: FormatConfig): FormatSupport {
            val level = if (formatConfig.format.sampleMimeType == MimeTypes.AUDIO_RAW || supportsDirect) {
                AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY
            } else {
                AudioOutputProvider.FORMAT_UNSUPPORTED
            }
            return FormatSupport.Builder().setFormatSupportLevel(level).build()
        }

        override fun getOutputConfig(formatConfig: FormatConfig): OutputConfig {
            val isPcm = formatConfig.format.sampleMimeType == MimeTypes.AUDIO_RAW
            return OutputConfig.Builder()
                .setSampleRate(48_000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
                .setEncoding(if (isPcm) C.ENCODING_PCM_16BIT else C.ENCODING_AC3)
                .setBufferSize(16_384)
                .build()
        }

        override fun getAudioOutput(config: OutputConfig): AudioOutput = outputFactory(this, config)

        override fun addListener(listener: AudioOutputProvider.Listener) {
            listeners += listener
        }

        override fun removeListener(listener: AudioOutputProvider.Listener) {
            listeners -= listener
        }

        override fun setClock(clock: Clock) {
            clockSet = clock
        }

        override fun release() {
            released = true
        }
    }

    private fun ac3FormatConfig(): FormatConfig = FormatConfig.Builder(
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(6)
            .setSampleRate(48_000)
            .build()
    ).build()

    private fun pcmFormatConfig(): FormatConfig = FormatConfig.Builder(
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_16BIT)
            .setChannelCount(2)
            .setSampleRate(48_000)
            .build()
    ).build()

    private fun sampleBuffer(): ByteBuffer = ByteBuffer.wrap(ByteArray(16))

    @Test
    fun recoversPassthroughAfterRecoverableWriteError() {
        val scheduler = FakeScheduler()
        val delegates = mutableListOf<FakeDelegate>()
        var failNextWrite = false
        val provider = DirectAudioRecoveryProvider(
            createDelegate = {
                FakeDelegate(supportsDirect = true) { d, _ ->
                    FakeAudioOutput { buf ->
                        if (failNextWrite) {
                            failNextWrite = false
                            // Имитируем Media3: onRecoverableWriteError сбрасывает capabilities до PCM
                            d.supportsDirect = false
                            throw AudioOutput.WriteException(-6, true)
                        }
                        buf.position(buf.limit())
                        true
                    }
                }.also { delegates += it }
            },
            probeOutput = { true },
            scheduler = scheduler,
            retryDelaysMs = longArrayOf(500L, 1000L),
            settleDelayMs = 50L
        )

        var formatChanges = 0
        provider.addListener { formatChanges++ }

        val ac3 = ac3FormatConfig()
        val output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        assertTrue(output.write(sampleBuffer(), 1, 0L))

        failNextWrite = true
        assertThrows(AudioOutput.WriteException::class.java) {
            output.write(sampleBuffer(), 1, 1000L)
        }
        assertEquals(AudioOutputProvider.FORMAT_UNSUPPORTED, provider.getFormatSupport(ac3).supportLevel)
        assertEquals(1, scheduler.scheduled.size)

        // Первая попытка через 500 мс: свежий провайдер и проба проходят
        assertEquals(500L, scheduler.runNext())
        assertTrue(delegates[0].released)
        assertFalse(delegates[1].released)
        assertEquals(0, formatChanges)

        // После короткой паузы на закрытие пробного трека уведомляем ExoPlayer
        assertEquals(50L, scheduler.runNext())
        assertEquals(1, formatChanges)
        assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, provider.getFormatSupport(ac3).supportLevel)
    }

    @Test
    fun retriesWhenProbeFailsUntilHdmiReady() {
        val scheduler = FakeScheduler()
        val delegates = mutableListOf<FakeDelegate>()
        var probeCalls = 0
        val provider = DirectAudioRecoveryProvider(
            createDelegate = {
                FakeDelegate(supportsDirect = true) { d, _ ->
                    FakeAudioOutput {
                        d.supportsDirect = false
                        throw AudioOutput.WriteException(-32, true)
                    }
                }.also { delegates += it }
            },
            probeOutput = { ++probeCalls >= 2 },
            scheduler = scheduler,
            retryDelaysMs = longArrayOf(500L, 1000L, 2000L),
            settleDelayMs = 0L
        )

        var formatChanges = 0
        provider.addListener { formatChanges++ }
        val ac3 = ac3FormatConfig()
        val output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        assertThrows(AudioOutput.WriteException::class.java) {
            output.write(sampleBuffer(), 1, 0L)
        }

        // Попытка #1: проба не прошла, временный провайдер освобожден, запланирован повтор
        assertEquals(500L, scheduler.runNext())
        assertTrue(delegates[1].released)
        assertFalse(delegates[0].released)
        assertEquals(0, formatChanges)

        // Попытка #2: проба прошла, провайдер заменен, уведомление отправлено
        assertEquals(1000L, scheduler.runNext())
        assertTrue(delegates[0].released)
        assertFalse(delegates[2].released)
        assertEquals(1, formatChanges)
        assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, provider.getFormatSupport(ac3).supportLevel)
    }

    @Test
    fun stopsAfterExhaustingRetriesWhenOutputNoLongerSupportsDirect() {
        val scheduler = FakeScheduler()
        val delegates = mutableListOf<FakeDelegate>()
        val provider = DirectAudioRecoveryProvider(
            createDelegate = {
                val isInitial = delegates.isEmpty()
                FakeDelegate(supportsDirect = isInitial) { d, _ ->
                    FakeAudioOutput {
                        d.supportsDirect = false
                        throw AudioOutput.WriteException(-6, true)
                    }
                }.also { delegates += it }
            },
            probeOutput = { true },
            scheduler = scheduler,
            retryDelaysMs = longArrayOf(500L, 1000L),
            settleDelayMs = 0L
        )

        var formatChanges = 0
        provider.addListener { formatChanges++ }
        val ac3 = ac3FormatConfig()
        val output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        assertThrows(AudioOutput.WriteException::class.java) {
            output.write(sampleBuffer(), 1, 0L)
        }

        assertEquals(500L, scheduler.runNext())
        assertEquals(1000L, scheduler.runNext())
        assertTrue(scheduler.scheduled.isEmpty())
        assertEquals(0, formatChanges)
        assertFalse(delegates[0].released)
        assertTrue(delegates[1].released)
        assertTrue(delegates[2].released)
    }

    @Test
    fun nonRecoverableAndPcmWriteErrorsDoNotScheduleRecovery() {
        val scheduler = FakeScheduler()
        var recoverable = false
        val provider = DirectAudioRecoveryProvider(
            createDelegate = {
                FakeDelegate { _, _ ->
                    FakeAudioOutput { throw AudioOutput.WriteException(-22, recoverable) }
                }
            },
            probeOutput = { true },
            scheduler = scheduler
        )

        val ac3Output = provider.getAudioOutput(provider.getOutputConfig(ac3FormatConfig()))
        assertThrows(AudioOutput.WriteException::class.java) {
            ac3Output.write(sampleBuffer(), 1, 0L)
        }
        assertTrue(scheduler.scheduled.isEmpty())

        recoverable = true
        val pcmOutput = provider.getAudioOutput(provider.getOutputConfig(pcmFormatConfig()))
        assertThrows(AudioOutput.WriteException::class.java) {
            pcmOutput.write(sampleBuffer(), 1, 0L)
        }
        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun recoversAgainAfterSuccessfulWriteButCapsConsecutiveFailures() {
        val scheduler = FakeScheduler()
        var shouldFail = false
        val provider = DirectAudioRecoveryProvider(
            createDelegate = {
                FakeDelegate(supportsDirect = true) { d, _ ->
                    FakeAudioOutput { buf ->
                        if (shouldFail) {
                            d.supportsDirect = false
                            throw AudioOutput.WriteException(-6, true)
                        }
                        buf.position(buf.limit())
                        true
                    }
                }
            },
            probeOutput = { true },
            scheduler = scheduler,
            retryDelaysMs = longArrayOf(500L, 1000L),
            settleDelayMs = 0L
        )

        var formatChanges = 0
        provider.addListener { formatChanges++ }
        val ac3 = ac3FormatConfig()

        // 1-й обрыв (старт видео с AFR) -> восстановление
        var output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        shouldFail = true
        assertThrows(AudioOutput.WriteException::class.java) { output.write(sampleBuffer(), 1, 0L) }
        assertEquals(500L, scheduler.runNext())
        assertEquals(1, formatChanges)

        // После восстановления звук играет (успешная запись сбрасывает счетчик попыток)
        shouldFail = false
        output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        assertTrue(output.write(sampleBuffer(), 1, 1000L))

        // 2-й обрыв (например, возврат из глобальных настроек) -> снова восстанавливается с первой задержки
        shouldFail = true
        assertThrows(AudioOutput.WriteException::class.java) { output.write(sampleBuffer(), 1, 2000L) }
        assertEquals(500L, scheduler.runNext())
        assertEquals(2, formatChanges)

        // Если после восстановления трек сразу падает без единой успешной записи — лимит не сбрасывается
        output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        assertThrows(AudioOutput.WriteException::class.java) { output.write(sampleBuffer(), 1, 3000L) }
        assertEquals(1000L, scheduler.runNext())
        assertEquals(3, formatChanges)

        output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        assertThrows(AudioOutput.WriteException::class.java) { output.write(sampleBuffer(), 1, 4000L) }
        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun releaseCancelsPendingRecovery() {
        val scheduler = FakeScheduler()
        val delegates = mutableListOf<FakeDelegate>()
        val provider = DirectAudioRecoveryProvider(
            createDelegate = {
                FakeDelegate { d, _ ->
                    FakeAudioOutput {
                        d.supportsDirect = false
                        throw AudioOutput.WriteException(-6, true)
                    }
                }.also { delegates += it }
            },
            probeOutput = { true },
            scheduler = scheduler
        )

        val output = provider.getAudioOutput(provider.getOutputConfig(ac3FormatConfig()))
        assertThrows(AudioOutput.WriteException::class.java) { output.write(sampleBuffer(), 1, 0L) }
        assertEquals(1, scheduler.scheduled.size)

        provider.release()
        assertTrue(scheduler.scheduled.isEmpty())
        assertTrue(delegates[0].released)
    }
}
