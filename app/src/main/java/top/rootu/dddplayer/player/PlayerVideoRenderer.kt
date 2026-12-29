package top.rootu.dddplayer.player

import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.Av1SampleDependencyParser
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.DolbyVisionLogic
import top.rootu.dddplayer.logic.HighSpeedFrameLogic
import java.nio.ByteBuffer

/**
 * Видеорендерер плеера (MediaCodec) с параметрами как в DefaultRenderersFactory и двумя поправками:
 *
 * - [mapDvToHevc] - режим совместимости Dolby Vision (подмена декодера DV на HEVC). Селектор декодеров видит
 *   только MIME-тип, поэтому профиль проверяется здесь: потоки без совместимого слоя HEVC (профиль 5 и др.)
 *   получают обычный выбор декодера вместо подмены;
 * - декодеры HiSilicon не умеют менять поверхность на ходу: после ухода в настройки (декодер переключен на
 *   временную поверхность) возврат на SurfaceView падал в setOutputSurface ("cannot change usage"),
 *   оверлей оставался зеленым. Для них декодер пересоздается при смене поверхности (штатный обход Media3);
 * - частота на экране ограничена: в авто - ступенями ([HighSpeedFrameLogic.DropDetector]), когда плеер
 *   начал терять кадры, или фиксированным пределом из настроек (он действует и на 1x);
 *   у H.264, HEVC и AV1 лишние неопорные кадры не декодируются (60 к/с на 2x лагало на слабых боксах),
 *   см. [HighSpeedFrameLogic].
 */
@UnstableApi
class PlayerVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val mapDvToHevc: Boolean,
    /** Предел частоты кадров из настроек: авто ([HighSpeedFrameLogic.DropDetector]), выкл или фиксированный предел */
    private val speedFps: Int,
    /** Декодеры, упавшие в ходе декодирования текущего видео (в отличие от configure, сам Media3 их не обходит) */
    private val excludedDecoders: Set<String> = emptySet(),
    private val settings: SettingsRepository
) : MediaCodecVideoRenderer(builder) {

    override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int =
        super.supportsFormat(selectorFor(mediaCodecSelector, format), format)

    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean
    ): List<MediaCodecInfo> =
        super.getDecoderInfos(selectorFor(mediaCodecSelector, format), format, requiresSecureDecoder)

    private fun selectorFor(selector: MediaCodecSelector, format: Format): MediaCodecSelector {
        val base = if (mapDvToHevc && format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
            !DolbyVisionLogic.canPlayAsHevc(format.codecs)
        ) {
            MediaCodecSelector.DEFAULT
        } else {
            selector
        }
        // Android's software MPEG-4 decoder knows only Simple Profile and dies on usual XviD/DivX files:
        // hardware goes first, then the built-in FFmpeg (Mpeg4VideoRenderer). It cannot rotate, so rotated phone
        // clips (they are Simple Profile) stay with the system
        val skipSoftware = format.rotationDegrees == 0 && Mpeg4VideoRenderer.supports(format.sampleMimeType)
        if (excludedDecoders.isEmpty() && !skipSoftware) return base
        return MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            base.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                .filter { it.name !in excludedDecoders && !(skipSoftware && it.softwareOnly) }
        }
    }

    override fun onDisabled() {
        try {
            super.onDisabled()
        } catch (_: IllegalStateException) {
            // При падении декодера на первых кадрах flush() внутри onDisabled бросает IllegalStateException
            // раньше вызова releaseCodec(), оставляя мертвый кодек и Surface занятыми
            releaseCodec()
        }
    }

    private var videoFormat: Format? = null
    private val dropDetector = HighSpeedFrameLogic.DropDetector(object : HighSpeedFrameLogic.LevelMemory {
        override fun recall(kind: String, fps: Int): Int = settings.getFrameLevel("$kind $fps")
        override fun remember(kind: String, fps: Int, level: Int) = settings.setFrameLevel("$kind $fps", level)
    })

    // Формат того, что сейчас в декодере: новый приходит раньше, чем доиграют кадры старого
    private var kindFormat: Format? = null
    private var kind: String? = null
    private val showGrid = HighSpeedFrameLogic.ShowGrid()
    private val decodeBudget = HighSpeedFrameLogic.DecodeBudget()
    private var frameRateEstimator = HighSpeedFrameLogic.FrameRateEstimator()
    private var lastShownPtsUs: Long? = null
    private val catchUp = HighSpeedFrameLogic.CatchUp()
    private var hevcMaxTemporalId = 0

    /** В видео встретились кадры, которые можно не декодировать */
    private var hasNonReference = false
    private val av1Parser = Av1SampleDependencyParser()
    private var av1KeepBytes = 0

    // Media3 в видеорендерере вызывает только этот хук (shouldSkipDecoderInputBuffer не используется)
    override fun shouldDiscardDecoderInputBuffer(buffer: DecoderInputBuffer): Boolean {
        val format = codecInputFormat
        val data = buffer.data
        frameRateEstimator.onInput(buffer.timeUs)
        if (catchUp.shouldDiscard(buffer.timeUs, buffer.isKeyFrame)) {
            buffer.clear()
            decoderCounters.skippedInputBufferCount++
            return true
        }
        // Слои HEVC отслеживаем по всем кадрам: кадр "_N" неопорный только на верхнем слое
        val hevcHeader = if (format?.sampleMimeType == MimeTypes.VIDEO_H265 && data != null) {
            HighSpeedFrameLogic.hevcSliceHeader(data, data.position()).also {
                if (it >= 0) hevcMaxTemporalId = maxOf(hevcMaxTemporalId, it and 0xFF)
            }
        } else -1
        if (!hasNonReference && format != null && !buffer.isEncrypted && data != null) {
            hasNonReference = format.sampleMimeType == MimeTypes.VIDEO_AV1 || isNonReference(format, data, hevcHeader)
        }
        val frameRate = frameRate()
        val capFps = capFps()
        av1KeepBytes = 0
        if (capFps > 0 && format != null && !buffer.isEncrypted && data != null &&
            shouldSkipFrame(buffer, format, data, hevcHeader, capFps, frameRate)
        ) {
            // AV1: опорную часть сэмпла оставляем в буфере, следующий сэмпл допишется за ней (как в Media3)
            if (av1KeepBytes > 0) data.position(av1KeepBytes) else buffer.clear()
            decoderCounters.skippedInputBufferCount++
            return true
        }
        return super.shouldDiscardDecoderInputBuffer(buffer)
    }

    /** H.264 и HEVC - кадры по ровной сетке показа, AV1 - по бюджету (так ровнее по замерам, см. [HighSpeedFrameLogic]). */
    private fun shouldSkipFrame(
        buffer: DecoderInputBuffer, format: Format, data: ByteBuffer, hevcHeader: Int, capFps: Float, frameRate: Float
    ): Boolean =
        if (dropDetector.onlyReferences) {
            !buffer.isKeyFrame && isNonReference(format, data, hevcHeader)
        } else if (format.sampleMimeType != MimeTypes.VIDEO_AV1) {
            val droppable = !buffer.isKeyFrame && isNonReference(format, data, hevcHeader)
            if (!droppable) showGrid.onReference(buffer.timeUs, playbackSpeed, capFps, frameRate)
            droppable && !showGrid.contains(buffer.timeUs, playbackSpeed, capFps, frameRate)
        } else {
            decodeBudget.shouldSkip(playbackSpeed, frameRate, capFps, buffer.isKeyFrame) {
                isNonReference(format, data, hevcHeader)
            }
        }

    private fun isNonReference(format: Format, data: ByteBuffer, hevcHeader: Int): Boolean = when (format.sampleMimeType) {
        MimeTypes.VIDEO_H264 -> HighSpeedFrameLogic.isNonReferenceAvcFrame(data, data.position())
        MimeTypes.VIDEO_H265 -> hevcHeader >= 0 && HighSpeedFrameLogic.isNonReferenceHevc(
            hevcHeader, if (format.maxSubLayers > 0) format.maxSubLayers - 1 else hevcMaxTemporalId
        )
        // Сэмпл AV1 (temporal unit) часто несет и опорный кадр, и неопорный показываемый. Парсер Media3 дает
        // длину без неопорной части: 0 - выкидываем весь сэмпл, иначе обрезаем, если следующий сэмпл поместится
        MimeTypes.VIDEO_AV1 -> {
            val limit = av1Parser.sampleLimitAfterSkippingNonReferenceFrame(data.asReadOnlyBuffer().flip() as ByteBuffer, false)
            av1KeepBytes = limit
            limit == 0 || (limit < data.position() && limit.toLong() + maxInputSize(format) < data.capacity())
        }
        else -> false
    }

    /** Наибольший размер сэмпла, как codecMaxValues.inputSize в Media3; неизвестен - Int.MAX_VALUE (не обрезаем). */
    private fun maxInputSize(format: Format): Long {
        val size = if (format.maxInputSize > 0) format.maxInputSize else codecInfo?.let { getMaxInputSize(it, format) } ?: -1
        return if (size > 0) size.toLong() else Int.MAX_VALUE.toLong()
    }

    override fun onQueueInputBuffer(buffer: DecoderInputBuffer) {
        // Парсеру AV1 нужны заголовки последовательности, они в ключевых кадрах
        val data = buffer.data
        if (codecInputFormat?.sampleMimeType == MimeTypes.VIDEO_AV1 && buffer.isKeyFrame && data != null) {
            av1Parser.queueInputBuffer(data)
        }
        super.onQueueInputBuffer(buffer)
    }

    override fun processOutputBuffer(
        positionUs: Long,
        elapsedRealtimeUs: Long,
        codec: MediaCodecAdapter?,
        buffer: ByteBuffer?,
        bufferIndex: Int,
        bufferFlags: Int,
        sampleCount: Int,
        bufferPresentationTimeUs: Long,
        isDecodeOnlyBuffer: Boolean,
        isLastBuffer: Boolean,
        format: Format
    ): Boolean {
        val capFps = capFps()
        if (capFps > 0 && codec != null && !isDecodeOnlyBuffer && !isLastBuffer &&
            showGrid.shouldSkipOutput(playbackSpeed, capFps, frameRate(), lastShownPtsUs, bufferPresentationTimeUs)
        ) {
            skipOutputBuffer(codec, bufferIndex, bufferPresentationTimeUs)
            return true
        }
        val skippedBefore = decoderCounters.skippedOutputBufferCount
        val processed = super.processOutputBuffer(
            positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags, sampleCount,
            bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format
        )
        if (processed) {
            lastShownPtsUs = bufferPresentationTimeUs
            catchUp.onShown(positionUs - bufferPresentationTimeUs)
        }
        if (!isDecodeOnlyBuffer && decoderCounters.skippedOutputBufferCount > skippedBefore) {
            showGrid.onSameRefresh(bufferPresentationTimeUs, playbackSpeed, capFps, frameRate())
        }
        return processed
    }

    // Декодер не успевает и опорные кадры: лучше показать с опозданием, а догонять перед ключевыми, см. CatchUp
    override fun shouldDropOutputBuffer(earlyUs: Long, elapsedRealtimeUs: Long, isLastBuffer: Boolean): Boolean =
        !dropDetector.onlyReferences && super.shouldDropOutputBuffer(earlyUs, elapsedRealtimeUs, isLastBuffer)

    override fun shouldDropBuffersToKeyframe(earlyUs: Long, elapsedRealtimeUs: Long, isLastBuffer: Boolean): Boolean =
        !dropDetector.onlyReferences && super.shouldDropBuffersToKeyframe(earlyUs, elapsedRealtimeUs, isLastBuffer)

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        if (dropDetector.onlyReferences && state == STATE_STARTED) {
            catchUp.targetUs(positionUs, playbackSpeed)?.let { if (skipSource(it) > 0) catchUp.onSkipped() }
        }
        super.render(positionUs, elapsedRealtimeUs)
    }

    override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
        val old = videoFormat
        val evaluation = super.onInputFormatChanged(formatHolder)
        val new = formatHolder.format
        videoFormat = new
        // Другое видео или качество: ступень от прежнего ему не нужна
        if (old != null && new != null &&
            (old.width != new.width || old.height != new.height || old.sampleMimeType != new.sampleMimeType || old.frameRate != new.frameRate)
        ) {
            dropDetector.reset(SystemClock.elapsedRealtime())
            frameRateEstimator = HighSpeedFrameLogic.FrameRateEstimator()
            hevcMaxTemporalId = 0
        }
        return evaluation
    }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamWasReset: Boolean) {
        super.onPositionReset(positionUs, joining, sampleStreamWasReset)
        dropDetector.onPositionReset(SystemClock.elapsedRealtime())
        catchUp.reset()
        av1Parser.reset()
        hasNonReference = false
        showGrid.reset()
    }

    /** В MKV частота кадров часто не указана - тогда по меткам. */
    private fun frameRate(): Float = codecInputFormat?.frameRate?.takeIf { it > 0 && it < 1000 } ?: frameRateEstimator.fps

    private fun kind(): String? {
        val format = codecInputFormat
        if (format !== kindFormat) {
            kindFormat = format
            kind = format?.let { "${it.sampleMimeType} ${it.width}x${it.height}" }
        }
        return kind
    }

    override fun onStarted() {
        super.onStarted()
        dropDetector.onResumed(SystemClock.elapsedRealtime())
    }

    override fun onStopped() {
        dropDetector.onPaused(SystemClock.elapsedRealtime())
        super.onStopped()
    }

    private fun capFps(): Float = when {
        speedFps == SettingsRepository.SPEED_FPS_AUTO ->
            dropDetector.capFps(
                playbackSpeed, SystemClock.elapsedRealtime(), decoderCounters.droppedBufferCount,
                // На 1x режем, только если это облегчит декодер: иначе он все равно разбирает все кадры
                if (playbackSpeed > 1f || hasNonReference) frameRate() else 0f,
                kind(), state == STATE_STARTED
            )
        speedFps > 0 -> speedFps.toFloat()
        else -> 0f
    }

    override fun codecNeedsSetOutputSurfaceWorkaround(name: String): Boolean =
        name.startsWith(HISILICON_DECODER_PREFIX) || super.codecNeedsSetOutputSurfaceWorkaround(name)

    private companion object {
        const val HISILICON_DECODER_PREFIX = "OMX.hisi."
    }
}
