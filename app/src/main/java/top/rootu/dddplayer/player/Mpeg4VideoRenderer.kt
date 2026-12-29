package top.rootu.dddplayer.player

import android.os.Handler
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

/** MPEG-4 Part 2 (XviD, DivX) through [Mpeg4VideoDecoder] when no hardware decoder can play it. */
@UnstableApi
class Mpeg4VideoRenderer(
    allowedJoiningTimeMs: Long,
    eventHandler: Handler?,
    eventListener: VideoRendererEventListener?,
    maxDroppedFramesToNotify: Int
) : DecoderVideoRenderer(allowedJoiningTimeMs, eventHandler, eventListener, maxDroppedFramesToNotify) {

    private var decoder: Mpeg4VideoDecoder? = null

    override fun getName() = "Mpeg4VideoRenderer"

    override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
        when {
            !supports(format.sampleMimeType) -> C.FORMAT_UNSUPPORTED_TYPE
            format.cryptoType != C.CRYPTO_TYPE_NONE -> C.FORMAT_UNSUPPORTED_DRM
            else -> C.FORMAT_HANDLED
        }
    )

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Mpeg4VideoDecoder =
        Mpeg4VideoDecoder(format.initializationData.firstOrNull()).also { decoder = it }

    override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        decoder!!.renderToSurface(outputBuffer, surface)
        outputBuffer.release()
    }

    // The only output is a surface, the base class drops frames for anything else
    override fun setDecoderOutputMode(outputMode: Int) = Unit

    override fun releaseDecoder() {
        super.releaseDecoder()
        decoder = null
    }

    companion object {
        fun supports(mimeType: String?): Boolean =
            mimeType == MimeTypes.VIDEO_MP4V && runCatching { FfmpegLibrary.isAvailable() }.getOrDefault(false)
    }
}
