package top.rootu.dddplayer.player

import android.content.Context
import android.content.IntentFilter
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
 * On some firmwares (e.g. Amlogic / Android 9), switching the display refresh rate drops the active
 * HDMI bitstream output: either AudioTrack.write() fails with ERROR_DEAD_OBJECT or
 * AudioCapabilitiesReceiver receives an HDMI unplug event (directLevel=0) while playback is paused
 * during AFR, leaving AudioTrackAudioOutputProvider stuck on stereo PCM with no follow-up plug event.
 *
 * This wrapper catches both recoverable WriteException on non-PCM outputs and delegate capability
 * drops to non-direct support, verifies bitstream support and probes AudioTrack on a fresh delegate,
 * swaps out the poisoned delegate, and notifies onFormatSupportChanged() so Media3 restores the
 * passthrough renderer in-place without recreating ExoPlayer or rebuffering video.
 */
@OptIn(UnstableApi::class)
internal class DirectAudioRecoveryProvider @VisibleForTesting constructor(
    private val createDelegate: () -> AudioOutputProvider,
    private val probeOutput: (OutputConfig) -> Boolean = { config ->
        probeAudioTrack(null, config) { Log.i(TAG, it) }
    },
    private val scheduler: Scheduler = LooperScheduler(),
    private val retryDelaysMs: LongArray = DEFAULT_RETRY_DELAYS_MS,
    private val settleDelayMs: Long = SETTLE_DELAY_MS,
    private val onLog: ((String) -> Unit)? = null,
    private val readHdmiPlugState: (() -> String?)? = null
) : AudioOutputProvider {

    internal interface Scheduler {
        fun bindLooper() {}
        fun postDelayed(delayMs: Long, task: Runnable)
        fun cancelAll()
    }

    private var delegate: AudioOutputProvider = createDelegate()
    private var clock: Clock = Clock.DEFAULT
    private val listeners = mutableListOf<AudioOutputProvider.Listener>()
    private val delegateListener = AudioOutputProvider.Listener {
        scheduler.bindLooper()
        val formatConfig = lastDirectFormatConfig
        if (formatConfig != null) {
            val level = runCatching { delegate.getFormatSupport(formatConfig).supportLevel }.getOrNull()
            val hdmiSuffix = readHdmiPlugState?.invoke()?.let { " hdmiPlug=($it)" }.orEmpty()
            log("delegate formatSupportChanged (directLevel=$level)$hdmiSuffix")
            if (level == AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY) {
                cancelPending()
            } else if (level != null) {
                onDirectSupportLost()
            }
        } else {
            log("delegate formatSupportChanged")
        }
        notifyFormatSupportChanged()
    }
    private var delegateListenerAttached = false

    private var lastDirectFormatConfig: FormatConfig? = null
    @Volatile
    private var released = false
    @Volatile
    private var paused = false
    private var recoveryScheduled = false
    private var recoveryAttempts = 0

    override fun getFormatSupport(formatConfig: FormatConfig): FormatSupport =
        delegate.getFormatSupport(formatConfig)

    override fun getOutputConfig(formatConfig: FormatConfig): OutputConfig {
        scheduler.bindLooper()
        val config = delegate.getOutputConfig(formatConfig)
        if (formatConfig.format.sampleMimeType != MimeTypes.AUDIO_RAW &&
            !Util.isEncodingLinearPcm(config.encoding)
        ) {
            val changed = lastDirectFormatConfig != formatConfig
            lastDirectFormatConfig = formatConfig
            if (changed) {
                log(
                    "direct config enc=${config.encoding} rate=${config.sampleRate} " +
                        "ch=0x${config.channelMask.toString(16)} buf=${config.bufferSize} " +
                        "tunnel=${config.isTunneling} sid=${config.audioSessionId}"
                )
            }
        }
        return config
    }

    override fun getAudioOutput(config: OutputConfig): AudioOutput {
        scheduler.bindLooper()
        val output = delegate.getAudioOutput(config)
        if (Util.isEncodingLinearPcm(config.encoding)) return output
        // Direct output opened again: drop any pending retry, but keep the attempt count until the
        // first successful write so a permanently broken output cannot loop forever.
        cancelPending()
        return DirectMonitoringAudioOutput(output)
    }

    override fun addListener(listener: AudioOutputProvider.Listener) {
        scheduler.bindLooper()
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

    /**
     * Pauses recovery while the player is in the background (e.g. Global Settings) so pending
     * timers do not probe AudioTrack off-screen. Call [retryRecoveryIfNeeded] on foreground resume.
     */
    fun pauseRecovery() {
        paused = true
        if (released) return
        scheduler.postDelayed(0L, Runnable {
            if (paused) cancelPending()
        })
    }

    /**
     * Resumes recovery on the playback thread (e.g. after returning from Global Settings or
     * background) and restarts attempts if the delegate is still degraded.
     */
    fun retryRecoveryIfNeeded() {
        paused = false
        if (released) return
        scheduler.postDelayed(0L, Runnable {
            if (released || paused || recoveryScheduled) return@Runnable
            val formatConfig = lastDirectFormatConfig ?: return@Runnable
            val level = runCatching { delegate.getFormatSupport(formatConfig).supportLevel }.getOrNull()
            if (level != null && level != AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY) {
                log("foreground resume with degraded direct support (level=$level), restarting recovery")
                recoveryAttempts = 0
                scheduleNextAttempt()
            }
        })
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        onLog?.invoke(message)
    }

    private fun logWarn(message: String, tr: Throwable? = null) {
        if (tr != null) Log.w(TAG, message, tr) else Log.w(TAG, message)
        val suffix = tr?.let { " (${it.javaClass.simpleName}: ${it.message})" }.orEmpty()
        onLog?.invoke("$message$suffix")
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

    private fun onDirectSupportLost() {
        scheduler.bindLooper()
        if (released || paused || lastDirectFormatConfig == null || recoveryScheduled) return
        // Cancel any stale settle callback from a just-finished recovery before scheduling a retry.
        scheduler.cancelAll()
        scheduleNextAttempt()
    }

    private fun scheduleNextAttempt() {
        if (released || paused || recoveryScheduled) return
        if (recoveryAttempts >= retryDelaysMs.size) {
            logWarn("Passthrough recovery attempts exhausted ($recoveryAttempts)")
            return
        }
        val delayMs = retryDelaysMs[recoveryAttempts]
        recoveryAttempts++
        recoveryScheduled = true
        log("Scheduling passthrough recovery #$recoveryAttempts in ${delayMs}ms")
        scheduler.postDelayed(delayMs, Runnable { attemptRecovery() })
    }

    private fun attemptRecovery() {
        recoveryScheduled = false
        if (released || paused) return
        val formatConfig = lastDirectFormatConfig ?: return

        val fresh = createDelegate()
        fresh.setClock(clock)
        val probeConfig = try {
            val support = fresh.getFormatSupport(formatConfig)
            if (support.supportLevel != AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY) {
                val hdmiSuffix = readHdmiPlugState?.invoke()?.let { " hdmiPlug=($it)" }.orEmpty()
                log(
                    "Passthrough recovery #$recoveryAttempts: output does not support direct format " +
                        "(level=${support.supportLevel})$hdmiSuffix"
                )
                fresh.release()
                scheduleNextAttempt()
                return
            }
            fresh.getOutputConfig(formatConfig)
        } catch (e: Exception) {
            logWarn("Passthrough recovery #$recoveryAttempts: format check failed", e)
            fresh.release()
            scheduleNextAttempt()
            return
        }

        if (!probeOutput(probeConfig)) {
            log("Passthrough recovery #$recoveryAttempts: AudioTrack probe failed")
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

        log("Passthrough recovery #$recoveryAttempts succeeded, requesting track reselection")
        if (settleDelayMs > 0L) {
            scheduler.postDelayed(settleDelayMs, Runnable {
                if (!released && !paused) notifyFormatSupportChanged()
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
                log("Direct AudioTrack write failed (code=${e.errorCode}, recoverable=${e.isRecoverable})")
                if (e.isRecoverable) {
                    onDirectSupportLost()
                }
                throw e
            }
        }
    }

    private class LooperScheduler : Scheduler {
        @Volatile
        private var handler: Handler? = null

        override fun bindLooper() {
            if (handler == null) {
                Looper.myLooper()?.let { handler = Handler(it) }
            }
        }

        override fun postDelayed(delayMs: Long, task: Runnable) {
            handler?.postDelayed(task, delayMs)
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

        fun wrap(
            context: Context,
            createDelegate: () -> AudioOutputProvider,
            onLog: ((String) -> Unit)? = null
        ): DirectAudioRecoveryProvider {
            val appContext = context.applicationContext
            val logFn: (String) -> Unit = { msg ->
                Log.i(TAG, msg)
                onLog?.invoke(msg)
            }
            return DirectAudioRecoveryProvider(
                createDelegate = createDelegate,
                probeOutput = { config -> probeAudioTrack(appContext, config, logFn) },
                onLog = onLog,
                readHdmiPlugState = { readStickyHdmiPlugState(appContext) }
            )
        }

        private fun readStickyHdmiPlugState(context: Context): String = runCatching {
            val intent = context.registerReceiver(null, IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG))
                ?: return@runCatching "null"
            val state = intent.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, -1)
            val encs = intent.getIntArrayExtra(AudioManager.EXTRA_ENCODINGS)
                ?.joinToString(separator = ",", prefix = "[", postfix = "]")
                ?: "none"
            "state=$state encs=$encs"
        }.getOrElse { "err:${it.javaClass.simpleName}" }

        /**
         * Resolves whether the probe AudioTrack should request HW A/V sync and which session ID to use.
         * Passing AUDIO_SESSION_ID_GENERATE (0) with FLAG_HW_AV_SYNC can be rejected by Android/HAL,
         * so allocate a fresh dedicated session ID (avoiding the video decoder's active tunneling session).
         */
        @VisibleForTesting
        internal fun resolveProbeTunnelingSession(
            isTunneling: Boolean,
            configSessionId: Int,
            generateSessionId: () -> Int
        ): Pair<Boolean, Int> {
            if (!isTunneling) return false to AudioManager.AUDIO_SESSION_ID_GENERATE
            val generated = generateSessionId()
            return when {
                generated > 0 -> true to generated
                configSessionId > 0 -> true to configSessionId
                else -> false to AudioManager.AUDIO_SESSION_ID_GENERATE
            }
        }

        private fun probeAudioTrack(
            context: Context?,
            config: OutputConfig,
            onLog: (String) -> Unit
        ): Boolean {
            var track: AudioTrack? = null
            val (useTunneling, sessionId) = resolveProbeTunnelingSession(
                isTunneling = config.isTunneling,
                configSessionId = config.audioSessionId,
                generateSessionId = {
                    val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    am?.generateAudioSessionId() ?: AudioManager.ERROR
                }
            )
            return try {
                @Suppress("WrongConstant")
                val audioFormat = AudioFormat.Builder()
                    .setSampleRate(config.sampleRate)
                    .setChannelMask(config.channelMask)
                    .setEncoding(config.encoding)
                    .build()
                val attributes = if (useTunneling) {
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
                    .setSessionId(sessionId)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    builder.setOffloadedPlayback(config.isOffload)
                }
                track = builder.build()
                val ok = track.state == AudioTrack.STATE_INITIALIZED
                if (!ok) {
                    onLog(
                        "probe state=${track.state} enc=${config.encoding} rate=${config.sampleRate} " +
                            "ch=0x${config.channelMask.toString(16)} tunnel=$useTunneling sid=$sessionId"
                    )
                }
                ok
            } catch (e: Exception) {
                onLog(
                    "probe failed (${e.javaClass.simpleName}: ${e.message}) " +
                        "enc=${config.encoding} rate=${config.sampleRate} " +
                        "ch=0x${config.channelMask.toString(16)} tunnel=$useTunneling sid=$sessionId"
                )
                false
            } finally {
                runCatching { track?.release() }
            }
        }
    }
}
