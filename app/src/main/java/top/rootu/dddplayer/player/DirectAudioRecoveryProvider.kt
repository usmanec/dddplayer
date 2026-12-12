package top.rootu.dddplayer.player

import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioOutputProvider.FormatConfig
import androidx.media3.exoplayer.audio.AudioOutputProvider.FormatSupport
import androidx.media3.exoplayer.audio.AudioOutputProvider.OutputConfig
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import java.nio.ByteBuffer

/**
 * Recovers bitstream passthrough after an AudioTrack dies during an HDMI mode switch (AFR).
 *
 * On some firmwares (e.g. Amlogic / Android 9), switching the display refresh rate closes the active
 * direct AudioTrack so write() returns ERROR_DEAD_OBJECT. AudioTrackAudioOutputProvider then overrides
 * audioCapabilities to stereo PCM and waits for a new HDMI event that these firmwares never send.
 *
 * This wrapper catches recoverable WriteException on non-PCM outputs, verifies bitstream support and
 * probes AudioTrack on a fresh delegate, swaps out the poisoned delegate, and notifies
 * onFormatSupportChanged() so Media3 restores the passthrough renderer in-place without recreating
 * ExoPlayer or rebuffering video.
 */
@OptIn(UnstableApi::class)
internal class DirectAudioRecoveryProvider @VisibleForTesting constructor(
    private val createDelegate: () -> AudioOutputProvider,
    private val probeOutput: (OutputConfig) -> Boolean = ::probeAudioTrack,
    private val scheduler: Scheduler = LooperScheduler(),
    private val retryDelaysMs: LongArray = DEFAULT_RETRY_DELAYS_MS,
    private val settleDelayMs: Long = SETTLE_DELAY_MS
) : AudioOutputProvider {

    internal interface Scheduler {
        fun postDelayed(delayMs: Long, task: Runnable)
        fun cancelAll()
    }

    private var delegate: AudioOutputProvider = createDelegate()
    private var clock: Clock = Clock.DEFAULT
    private val listeners = mutableListOf<AudioOutputProvider.Listener>()
    private val delegateListener = AudioOutputProvider.Listener { notifyFormatSupportChanged() }
    private var delegateListenerAttached = false

    private var lastDirectFormatConfig: FormatConfig? = null
    private var released = false
    private var recoveryScheduled = false
    private var recoveryAttempts = 0

    override fun getFormatSupport(formatConfig: FormatConfig): FormatSupport =
        delegate.getFormatSupport(formatConfig)

    override fun getOutputConfig(formatConfig: FormatConfig): OutputConfig {
        val config = delegate.getOutputConfig(formatConfig)
        if (formatConfig.format.sampleMimeType != MimeTypes.AUDIO_RAW &&
            !Util.isEncodingLinearPcm(config.encoding)
        ) {
            lastDirectFormatConfig = formatConfig
        }
        return config
    }

    override fun getAudioOutput(config: OutputConfig): AudioOutput {
        val output = delegate.getAudioOutput(config)
        if (Util.isEncodingLinearPcm(config.encoding)) return output
        // Direct output opened again: drop any pending retry, but keep the attempt count until the
        // first successful write so a permanently broken output cannot loop forever.
        cancelPending()
        return DirectMonitoringAudioOutput(output)
    }

    override fun addListener(listener: AudioOutputProvider.Listener) {
        if (listener !in listeners) listeners.add(listener)
        attachDelegateListenerIfNeeded()
    }

    override fun removeListener(listener: AudioOutputProvider.Listener) {
        listeners.remove(listener)
        if (listeners.isEmpty() && delegateListenerAttached) {
            delegate.removeListener(delegateListener)
            delegateListenerAttached = false
        }
    }

    override fun setClock(clock: Clock) {
        this.clock = clock
        delegate.setClock(clock)
    }

    override fun release() {
        released = true
        cancelPending()
        if (delegateListenerAttached) {
            delegate.removeListener(delegateListener)
            delegateListenerAttached = false
        }
        listeners.clear()
        delegate.release()
    }

    private fun attachDelegateListenerIfNeeded() {
        if (!delegateListenerAttached && listeners.isNotEmpty()) {
            delegate.addListener(delegateListener)
            delegateListenerAttached = true
        }
    }

    private fun notifyFormatSupportChanged() {
        listeners.toList().forEach { it.onFormatSupportChanged() }
    }

    private fun cancelPending() {
        scheduler.cancelAll()
        recoveryScheduled = false
    }

    private fun onDirectWriteDead() {
        if (released || lastDirectFormatConfig == null || recoveryScheduled) return
        scheduleNextAttempt()
    }

    private fun scheduleNextAttempt() {
        if (released || recoveryScheduled) return
        if (recoveryAttempts >= retryDelaysMs.size) {
            Log.w(TAG, "Direct AudioTrack dead, recovery attempts exhausted ($recoveryAttempts)")
            return
        }
        val delayMs = retryDelaysMs[recoveryAttempts]
        recoveryAttempts++
        recoveryScheduled = true
        Log.i(TAG, "Direct AudioTrack dead, scheduling passthrough recovery #$recoveryAttempts in ${delayMs}ms")
        scheduler.postDelayed(delayMs, Runnable { attemptRecovery() })
    }

    private fun attemptRecovery() {
        recoveryScheduled = false
        if (released) return
        val formatConfig = lastDirectFormatConfig ?: return

        val fresh = createDelegate()
        fresh.setClock(clock)
        val probeConfig = try {
            val support = fresh.getFormatSupport(formatConfig)
            if (support.supportLevel != AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY) {
                Log.i(
                    TAG,
                    "Passthrough recovery #$recoveryAttempts: output does not support direct format (level=${support.supportLevel})"
                )
                fresh.release()
                scheduleNextAttempt()
                return
            }
            fresh.getOutputConfig(formatConfig)
        } catch (e: Exception) {
            Log.w(TAG, "Passthrough recovery #$recoveryAttempts: format check failed", e)
            fresh.release()
            scheduleNextAttempt()
            return
        }

        if (!probeOutput(probeConfig)) {
            Log.i(TAG, "Passthrough recovery #$recoveryAttempts: AudioTrack probe failed")
            fresh.release()
            scheduleNextAttempt()
            return
        }

        // Probe passed: swap out the poisoned delegate and ask ExoPlayer to reselect the renderer.
        val old = delegate
        if (delegateListenerAttached) {
            old.removeListener(delegateListener)
            delegateListenerAttached = false
        }
        old.release()
        delegate = fresh
        attachDelegateListenerIfNeeded()

        Log.i(TAG, "Passthrough recovery #$recoveryAttempts succeeded, requesting track reselection")
        if (settleDelayMs > 0L) {
            scheduler.postDelayed(settleDelayMs, Runnable {
                if (!released) notifyFormatSupportChanged()
            })
        } else {
            notifyFormatSupportChanged()
        }
    }

    private inner class DirectMonitoringAudioOutput(
        output: AudioOutput
    ) : ForwardingAudioOutput(output) {
        private var wroteSuccessfully = false

        override fun write(
            buffer: ByteBuffer,
            encodedAccessUnitCount: Int,
            presentationTimeUs: Long
        ): Boolean {
            val before = buffer.remaining()
            return try {
                val handled = super.write(buffer, encodedAccessUnitCount, presentationTimeUs)
                if (!wroteSuccessfully && (handled || buffer.remaining() < before)) {
                    wroteSuccessfully = true
                    recoveryAttempts = 0
                }
                handled
            } catch (e: AudioOutput.WriteException) {
                if (e.isRecoverable) {
                    onDirectWriteDead()
                }
                throw e
            }
        }
    }

    private class LooperScheduler : Scheduler {
        private var handler: Handler? = null

        override fun postDelayed(delayMs: Long, task: Runnable) {
            val h = handler ?: Looper.myLooper()?.let { Handler(it) }?.also { handler = it } ?: return
            h.postDelayed(task, delayMs)
        }

        override fun cancelAll() {
            handler?.removeCallbacksAndMessages(null)
        }
    }

    companion object {
        private const val TAG = "DirectAudioRecovery"
        // First probe after 500 ms (matching Vimu's reopen delay), with backoff for slower TVs.
        private val DEFAULT_RETRY_DELAYS_MS = longArrayOf(500L, 1000L, 2000L, 3000L)
        // Brief pause after probe track release() so AudioFlinger finishes closing DirectOutputThread.
        private const val SETTLE_DELAY_MS = 50L

        fun wrap(createDelegate: () -> AudioOutputProvider): AudioOutputProvider =
            DirectAudioRecoveryProvider(createDelegate = createDelegate)

        private fun probeAudioTrack(config: OutputConfig): Boolean {
            var track: AudioTrack? = null
            return try {
                @Suppress("WrongConstant")
                val audioFormat = AudioFormat.Builder()
                    .setSampleRate(config.sampleRate)
                    .setChannelMask(config.channelMask)
                    .setEncoding(config.encoding)
                    .build()
                val attributes = if (config.isTunneling) {
                    PlatformAudioAttributes.Builder()
                        .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MOVIE)
                        .setFlags(PlatformAudioAttributes.FLAG_HW_AV_SYNC)
                        .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                        .build()
                } else {
                    config.audioAttributes.platformAudioAttributes
                }
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(audioFormat)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(config.bufferSize)
                    .setSessionId(AudioManager.AUDIO_SESSION_ID_GENERATE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    builder.setOffloadedPlayback(config.isOffload)
                }
                track = builder.build()
                track.state == AudioTrack.STATE_INITIALIZED
            } catch (e: Exception) {
                Log.d(TAG, "AudioTrack probe failed: ${e.message}")
                false
            } finally {
                runCatching { track?.release() }
            }
        }
    }
}
