package top.rootu.dddplayer.player

import android.media.AudioFormat
import android.media.AudioManager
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

        fun notifySupportChanged() {
            listeners.toList().forEach { it.onFormatSupportChanged() }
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
                            // Simulate Media3: onRecoverableWriteError drops capabilities to stereo PCM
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

        // First attempt at 500 ms: fresh delegate and AudioTrack probe succeed
        assertEquals(500L, scheduler.runNext())
        assertTrue(delegates[0].released)
        assertFalse(delegates[1].released)
        assertEquals(0, formatChanges)

        // After the settle delay for closing the probe track, notify ExoPlayer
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

        // Attempt #1: probe fails, temporary delegate is released, retry scheduled
        assertEquals(500L, scheduler.runNext())
        assertTrue(delegates[1].released)
        assertFalse(delegates[0].released)
        assertEquals(0, formatChanges)

        // Attempt #2: probe passes, delegate is swapped, listener notified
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

        // 1st death (initial AFR) -> recovers
        var output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        shouldFail = true
        assertThrows(AudioOutput.WriteException::class.java) { output.write(sampleBuffer(), 1, 0L) }
        assertEquals(500L, scheduler.runNext())
        assertEquals(1, formatChanges)

        // Playback succeeds after recovery (resets retry counter)
        shouldFail = false
        output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        assertTrue(output.write(sampleBuffer(), 1, 1000L))

        // 2nd death (e.g. returning from Global Settings) -> recovers again starting from the first delay
        shouldFail = true
        assertThrows(AudioOutput.WriteException::class.java) { output.write(sampleBuffer(), 1, 2000L) }
        assertEquals(500L, scheduler.runNext())
        assertEquals(2, formatChanges)

        // If the recovered track dies immediately without a successful write, retries stay capped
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

    @Test
    fun retryRecoveryIfNeededRestartsAfterRetriesExhausted() {
        val scheduler = FakeScheduler()
        val delegates = mutableListOf<FakeDelegate>()
        var hdmiReady = false
        val logs = mutableListOf<String>()
        val provider = DirectAudioRecoveryProvider(
            createDelegate = {
                val supports = delegates.isEmpty() || hdmiReady
                FakeDelegate(supportsDirect = supports) { d, _ ->
                    FakeAudioOutput {
                        d.supportsDirect = false
                        throw AudioOutput.WriteException(-6, true)
                    }
                }.also { delegates += it }
            },
            probeOutput = { true },
            scheduler = scheduler,
            retryDelaysMs = longArrayOf(500L, 1000L),
            settleDelayMs = 0L,
            onLog = { logs += it }
        )

        var formatChanges = 0
        provider.addListener { formatChanges++ }
        val ac3 = ac3FormatConfig()
        val output = provider.getAudioOutput(provider.getOutputConfig(ac3))
        assertThrows(AudioOutput.WriteException::class.java) { output.write(sampleBuffer(), 1, 0L) }

        // Exhaust all retries while HDMI is still unavailable (e.g. while in Global Settings)
        assertEquals(500L, scheduler.runNext())
        assertEquals(1000L, scheduler.runNext())
        assertTrue(scheduler.scheduled.isEmpty())
        assertEquals(0, formatChanges)

        // User returns to foreground: HDMI is ready again, retryRecoveryIfNeeded restarts recovery
        hdmiReady = true
        provider.retryRecoveryIfNeeded()
        assertEquals(0L, scheduler.runNext())
        assertEquals(500L, scheduler.runNext())
        assertEquals(1, formatChanges)
        assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, provider.getFormatSupport(ac3).supportLevel)
        assertTrue(logs.any { it.contains("foreground resume") })
        assertTrue(logs.any { it.contains("succeeded") })
    }

    @Test
    fun retryRecoveryIfNeededIsNoOpWhenDirectAlreadySupported() {
        val scheduler = FakeScheduler()
        val provider = DirectAudioRecoveryProvider(
            createDelegate = { FakeDelegate(supportsDirect = true) },
            probeOutput = { true },
            scheduler = scheduler
        )
        provider.getAudioOutput(provider.getOutputConfig(ac3FormatConfig()))

        provider.retryRecoveryIfNeeded()
        assertEquals(0L, scheduler.runNext())
        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun resolveProbeTunnelingSessionUsesFreshGeneratedSessionId() {
        assertEquals(
            false to AudioManager.AUDIO_SESSION_ID_GENERATE,
            DirectAudioRecoveryProvider.resolveProbeTunnelingSession(
                isTunneling = false,
                configSessionId = 42,
                generateSessionId = { 99 }
            )
        )
        assertEquals(
            true to 99,
            DirectAudioRecoveryProvider.resolveProbeTunnelingSession(
                isTunneling = true,
                configSessionId = 42,
                generateSessionId = { 99 }
            )
        )
        assertEquals(
            true to 42,
            DirectAudioRecoveryProvider.resolveProbeTunnelingSession(
                isTunneling = true,
                configSessionId = 42,
                generateSessionId = { AudioManager.ERROR }
            )
        )
        assertEquals(
            false to AudioManager.AUDIO_SESSION_ID_GENERATE,
            DirectAudioRecoveryProvider.resolveProbeTunnelingSession(
                isTunneling = true,
                configSessionId = AudioManager.AUDIO_SESSION_ID_GENERATE,
                generateSessionId = { AudioManager.ERROR }
            )
        )
    }

    @Test
    fun recoversPassthroughAfterDelegateSupportDropWithoutWriteError() {
        val scheduler = FakeScheduler()
        val delegates = mutableListOf<FakeDelegate>()
        val logs = mutableListOf<String>()
        val provider = DirectAudioRecoveryProvider(
            createDelegate = { FakeDelegate(supportsDirect = true).also { delegates += it } },
            probeOutput = { true },
            scheduler = scheduler,
            retryDelaysMs = longArrayOf(500L, 1000L),
            settleDelayMs = 50L,
            onLog = { logs += it },
            readHdmiPlugState = { "state=1 encs=[2,5]" }
        )

        var formatChanges = 0
        provider.addListener { formatChanges++ }
        val ac3 = ac3FormatConfig()
        provider.getAudioOutput(provider.getOutputConfig(ac3))

        // Simulate Amlogic AFR while paused: delegate drops support to 0 without a WriteException
        delegates[0].supportsDirect = false
        delegates[0].notifySupportChanged()
        assertEquals(1, formatChanges)
        assertEquals(1, scheduler.scheduled.size)
        assertTrue(logs.any { it.contains("directLevel=0") && it.contains("hdmiPlug=(state=1 encs=[2,5])") })

        // Attempt #1 at 500 ms swaps delegate, then settle delay triggers reselection
        assertEquals(500L, scheduler.runNext())
        assertTrue(delegates[0].released)
        assertFalse(delegates[1].released)
        assertEquals(50L, scheduler.runNext())
        assertEquals(2, formatChanges)
        assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, provider.getFormatSupport(ac3).supportLevel)
    }

    @Test
    fun retriesAgainWhenFreshDelegateDropsSupportImmediatelyAfterRecovery() {
        val scheduler = FakeScheduler()
        val delegates = mutableListOf<FakeDelegate>()
        val provider = DirectAudioRecoveryProvider(
            createDelegate = { FakeDelegate(supportsDirect = true).also { delegates += it } },
            probeOutput = { true },
            scheduler = scheduler,
            retryDelaysMs = longArrayOf(500L, 1000L),
            settleDelayMs = 50L
        )

        var formatChanges = 0
        provider.addListener { formatChanges++ }
        val ac3 = ac3FormatConfig()
        provider.getAudioOutput(provider.getOutputConfig(ac3))

        // Initial drop schedules #1 at 500 ms
        delegates[0].supportsDirect = false
        delegates[0].notifySupportChanged()
        assertEquals(1, formatChanges)

        // #1 succeeds and schedules the 50 ms settle notification
        assertEquals(500L, scheduler.runNext())
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(50L, scheduler.scheduled.first().first)

        // Before the 50 ms settle fires, HDMI switches again and drops fresh delegate (delegates[1])
        delegates[1].supportsDirect = false
        delegates[1].notifySupportChanged()
        assertEquals(2, formatChanges)
        // Stale 50 ms settle must be replaced by retry #2 at 1000 ms
        assertEquals(1, scheduler.scheduled.size)
        assertEquals(1000L, scheduler.runNext())
        assertTrue(delegates[1].released)
        assertFalse(delegates[2].released)
        assertEquals(50L, scheduler.runNext())
        assertEquals(3, formatChanges)
        assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, provider.getFormatSupport(ac3).supportLevel)
    }

    @Test
    fun nativeDelegateRestorationCancelsPendingRecovery() {
        val scheduler = FakeScheduler()
        val delegates = mutableListOf<FakeDelegate>()
        val provider = DirectAudioRecoveryProvider(
            createDelegate = { FakeDelegate(supportsDirect = true).also { delegates += it } },
            probeOutput = { true },
            scheduler = scheduler,
            retryDelaysMs = longArrayOf(500L, 1000L),
            settleDelayMs = 0L
        )

        var formatChanges = 0
        provider.addListener { formatChanges++ }
        val ac3 = ac3FormatConfig()
        provider.getAudioOutput(provider.getOutputConfig(ac3))

        // Transient drop schedules recovery
        delegates[0].supportsDirect = false
        delegates[0].notifySupportChanged()
        assertEquals(1, scheduler.scheduled.size)

        // OS restores HDMI natively before 500 ms elapses -> cancels recovery cleanly
        delegates[0].supportsDirect = true
        delegates[0].notifySupportChanged()
        assertTrue(scheduler.scheduled.isEmpty())
        assertEquals(1, delegates.size)
        assertEquals(2, formatChanges)
    }

    @Test
    fun pauseRecoveryCancelsPendingAndBlocksBackgroundRetriesUntilResume() {
        val scheduler = FakeScheduler()
        val delegates = mutableListOf<FakeDelegate>()
        val provider = DirectAudioRecoveryProvider(
            createDelegate = { FakeDelegate(supportsDirect = true).also { delegates += it } },
            probeOutput = { true },
            scheduler = scheduler,
            retryDelaysMs = longArrayOf(500L, 1000L),
            settleDelayMs = 0L
        )

        var formatChanges = 0
        provider.addListener { formatChanges++ }
        val ac3 = ac3FormatConfig()
        provider.getAudioOutput(provider.getOutputConfig(ac3))

        // Support drops moments before onStop() (entering Global Settings)
        delegates[0].supportsDirect = false
        delegates[0].notifySupportChanged()
        assertEquals(1, scheduler.scheduled.size)

        // onStop() pauses recovery -> cancels pending timer (queued at 0 ms)
        provider.pauseRecovery()
        assertEquals(500L, scheduler.scheduled.first().first)
        // Even if the already-queued 500 ms task ran before the 0 ms cancel, paused flag blocks it
        assertEquals(500L, scheduler.runNext())
        assertEquals(1, delegates.size)
        assertEquals(0L, scheduler.runNext())
        assertTrue(scheduler.scheduled.isEmpty())

        // Additional drop while in background does not schedule any retry
        delegates[0].notifySupportChanged()
        assertTrue(scheduler.scheduled.isEmpty())

        // Returning to foreground unpauses and restarts recovery from the first delay
        provider.retryRecoveryIfNeeded()
        assertEquals(0L, scheduler.runNext())
        assertEquals(500L, scheduler.runNext())
        assertEquals(2, delegates.size)
        assertTrue(delegates[0].released)
        assertEquals(AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY, provider.getFormatSupport(ac3).supportLevel)
    }
}
