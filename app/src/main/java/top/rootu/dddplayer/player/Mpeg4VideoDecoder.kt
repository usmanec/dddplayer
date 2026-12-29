package top.rootu.dddplayer.player

import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.VideoDecoderOutputBuffer
import top.rootu.dddplayer.logic.FrameTimestamps
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/**
 * MPEG-4 Part 2 on the bundled FFmpeg (ffmpeg/jni/ffmpeg_video_jni.cc in libffmpegJNI, the caller loads it).
 * shortcut: the last frame of a stream with B-frames is not shown (SimpleDecoder has no drain at the end),
 * write a full Decoder if someone needs it.
 */
@Suppress("UNCHECKED_CAST") // SimpleDecoder wants arrays of nulls and fills them itself
@UnstableApi
class Mpeg4VideoDecoder private constructor(
    extraData: ByteArray?,
    outputs: Array<VideoDecoderOutputBuffer>
) : SimpleDecoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException>(
    arrayOfNulls<DecoderInputBuffer>(INPUT_BUFFERS) as Array<DecoderInputBuffer>, outputs
) {
    constructor(extraData: ByteArray?) : this(
        extraData, arrayOfNulls<VideoDecoderOutputBuffer>(OUTPUT_BUFFERS) as Array<VideoDecoderOutputBuffer>
    )

    // SimpleDecoder reorders its array, so keep our own list to free the frames left at release
    private val allOutputs = outputs.toList()
    private val timestamps = FrameTimestamps()
    private var handle = nativeInit(extraData)
    private var packetsWithoutFrame = 0
    private var hasFrames = false

    init {
        if (handle == 0L) {
            super.release()
            throw DecoderException("Failed to initialize FFmpeg MPEG-4 decoder")
        }
    }

    override fun getName() = NAME

    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)

    override fun createOutputBuffer() = VideoDecoderOutputBuffer(::releaseOutputBuffer)

    override fun createUnexpectedDecodeException(error: Throwable) = DecoderException("Unexpected decode error", error)

    override fun decode(
        inputBuffer: DecoderInputBuffer, outputBuffer: VideoDecoderOutputBuffer, reset: Boolean
    ): DecoderException? {
        if (reset) {
            nativeFlush(handle)
            timestamps.clear()
        }
        val data = inputBuffer.data!!
        timestamps.onInput(inputBuffer.timeUs)
        val frame = nativeDecode(handle, data, data.limit())
        val delay = nativeGetDelay(handle)
        if (frame == 0L) {
            timestamps.onNoOutput(delay)
            outputBuffer.shouldBeSkipped = true
            // Damaged places are skipped, but a stream that gives nothing at all would load forever
            return if (!hasFrames && ++packetsWithoutFrame > MAX_PACKETS_WITHOUT_FRAME) {
                DecoderException("No frames in MPEG-4 stream")
            } else null
        }
        hasFrames = true
        outputBuffer.decoderPrivate = frame
        outputBuffer.init(timestamps.onOutput(delay) ?: inputBuffer.timeUs, C.VIDEO_OUTPUT_MODE_SURFACE_YUV, null)
        // The base renderer reports square pixels, so the width carries the pixel aspect ratio
        val pixelRatio = inputBuffer.format?.pixelWidthHeightRatio?.takeIf { it.isFinite() && it > 0f } ?: 1f
        outputBuffer.initForPrivateFrame((nativeFrameWidth(frame) * pixelRatio).roundToInt(), nativeFrameHeight(frame))
        outputBuffer.format = inputBuffer.format
        outputBuffer.shouldBeSkipped = !isAtLeastOutputStartTimeUs(outputBuffer.timeUs)
        return null
    }

    fun renderToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        if (!nativeRender(handle, outputBuffer.decoderPrivate, surface)) {
            throw DecoderException("Failed to render MPEG-4 frame to surface")
        }
    }

    override fun releaseOutputBuffer(outputBuffer: VideoDecoderOutputBuffer) {
        freeFrame(outputBuffer)
        super.releaseOutputBuffer(outputBuffer)
    }

    override fun release() {
        super.release()
        allOutputs.forEach(::freeFrame)
        if (handle != 0L) nativeRelease(handle)
        handle = 0
    }

    private fun freeFrame(buffer: VideoDecoderOutputBuffer) {
        if (buffer.decoderPrivate != 0L) nativeReleaseFrame(buffer.decoderPrivate)
        buffer.decoderPrivate = 0
    }

    private external fun nativeInit(extraData: ByteArray?): Long
    private external fun nativeDecode(handle: Long, data: ByteBuffer, size: Int): Long
    private external fun nativeGetDelay(handle: Long): Int
    private external fun nativeFlush(handle: Long)
    private external fun nativeRelease(handle: Long)
    private external fun nativeFrameWidth(frame: Long): Int
    private external fun nativeFrameHeight(frame: Long): Int
    private external fun nativeReleaseFrame(frame: Long)
    private external fun nativeRender(handle: Long, frame: Long, surface: Surface): Boolean

    companion object {
        const val NAME = "ffmpegMpeg4"
        private const val MAX_PACKETS_WITHOUT_FRAME = 100
        private const val INPUT_BUFFERS = 4
        private const val OUTPUT_BUFFERS = 4
    }
}
