package top.rootu.dddplayer.player

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo as AndroidCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil

/**
 * One decoder for all the frames: making a new one takes longer than decoding. A software one is preferred:
 * it is about as fast for a single frame, and a second hardware one may get in the way of the playing video (on Amlogic boxes
 * the sound path depends on the state of the video decoder). A hardware one gets a low priority, so the system can take it away.
 * HEVC has a software decoder of our own: that of Android cannot do 10 bits, and for a second hardware one there is not always
 * enough memory (on S905X4 with 4K it hung for 24 s and gave nothing).
 * One thread only.
 */
class KeyframeDecoder {

    private var codec: MediaCodec? = null
    private var format: Format? = null
    // The next frame needs a new decoder
    private var isTired = false
    private var type = ""

    // Decoders of the current type that have not failed yet, software ones first
    private var candidates: List<MediaCodecInfo> = emptyList()

    /** Of the own decoder of HEVC, in a row. */
    private var ownFailures = 0

    /** Set at the first frame of a video that only a hardware decoder can handle. */
    @Volatile
    var isHardware = false
        private set

    /**
     * The frame scaled down to fit [maxWidth] x [maxHeight]. Throws if no decoder can do it.
     * Null if only a hardware decoder is left and it is not allowed now.
     */
    fun decode(keyframe: Keyframe, maxWidth: Int, maxHeight: Int, allowHardware: Boolean): Bitmap? {
        val mime = decoderType(keyframe.format)
        if (mime != type) {
            release()
            type = mime
            ownFailures = 0
            val format = keyframe.format.buildUpon().setSampleMimeType(mime)
                .setCodecs(keyframe.format.codecs.takeIf { mime == keyframe.format.sampleMimeType }).build()
            // Those that can do the profile go first. The size and the rate do not count:
            // software H.264 says no to 4K and to 60 fps, but does one frame in 0.3 s, and it may work in advance
            val anySize = format.buildUpon().setWidth(Format.NO_VALUE).setHeight(Format.NO_VALUE).setFrameRate(Format.NO_VALUE.toFloat()).build()
            candidates = MediaCodecUtil.getDecoderInfos(mime, false, false)
                .sortedWith(compareBy({ !it.isFormatSupported(anySize) }, { it.hardwareAccelerated }))
        }
        if (mime == MimeTypes.VIDEO_H265 && ownFailures < MAX_OWN_FAILURES && HevcKeyframeJni.isAvailable) {
            isHardware = false
            val picture = HevcKeyframeJni.picture(keyframe.format.initializationData, keyframe.data, maxWidth, maxHeight, isUrgent = allowHardware)
            ownFailures = if (picture == null) ownFailures + 1 else 0
            if (picture != null) return picture
            // One broken frame is no reason to go over to a hardware decoder
            if (ownFailures < MAX_OWN_FAILURES) throw IllegalStateException("No picture")
        }
        while (true) {
            val info = candidates.firstOrNull() ?: throw IllegalStateException("No decoder for $mime")
            isHardware = info.hardwareAccelerated
            if (isHardware && !allowHardware) return null
            // The system may have taken the decoder away for the player: a new one is worth a try
            repeat(2) {
                try {
                    return decodeWith(info.name, keyframe, maxWidth, maxHeight) ?: throw IllegalStateException("No picture")
                } catch (e: Exception) {
                    Log.w(TAG, "${info.name} failed: $e")
                    releaseCodec()
                } catch (e: OutOfMemoryError) {
                    releaseCodec()
                    throw e
                }
            }
            candidates = candidates.drop(1)
        }
    }

    /** The base layer of Dolby Vision is ordinary HEVC, that is enough for a small picture. */
    private fun decoderType(format: Format): String =
        if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION) MimeTypes.VIDEO_H265 else format.sampleMimeType.orEmpty()

    private fun decodeWith(name: String, keyframe: Keyframe, maxWidth: Int, maxHeight: Int): Bitmap? {
        val codec = codecFor(name, keyframe.format)
        var result: Bitmap? = null
        val isNal = type == MimeTypes.VIDEO_H264 || type == MimeTypes.VIDEO_H265
        val headers = if (isNal) keyframe.format.initializationData else emptyList()
        var queued = false
        var ended = false
        val info = MediaCodec.BufferInfo()
        val started = SystemClock.elapsedRealtime()
        val deadline = started + if (isHardware) TIMEOUT_MS else SOFTWARE_TIMEOUT_MS
        while (result == null) {
            if (SystemClock.elapsedRealtime() > deadline) throw IllegalStateException("Decoder is silent")
            if (!queued) {
                val index = codec.dequeueInputBuffer(WAIT_US)
                if (index >= 0) {
                    val buffer = codec.getInputBuffer(index) ?: throw IllegalStateException("No input buffer")
                    buffer.clear()
                    // After a flush some decoders have forgotten the headers they were configured with
                    headers.forEach(buffer::put)
                    buffer.put(keyframe.data)
                    // The end of the stream makes the decoder give the frame without waiting for the next ones
                    // Old decoders drop the frame if the end comes together with it
                    val endFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                    codec.queueInputBuffer(index, 0, buffer.position(), 0, MediaCodec.BUFFER_FLAG_KEY_FRAME or endFlag)
                    queued = true
                    ended = endFlag != 0
                }
            } else if (!ended) {
                val index = codec.dequeueInputBuffer(WAIT_US)
                if (index >= 0) {
                    codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    ended = true
                }
            }
            val index = codec.dequeueOutputBuffer(info, WAIT_US)
            if (index < 0) continue
            try {
                if (info.size > 0) result = codec.getOutputImage(index)?.use { toBitmap(it, maxWidth, maxHeight) }
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        // On Amlogic (2026-12-28) the frame after such a slow one never came, and a stuck decoder takes 2 s to replace
        isTired = isHardware && SystemClock.elapsedRealtime() - started > TIRED_MS
        // Old decoders give nothing after the end of a stream, not even after a flush
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) codec.flush() else releaseCodec()
        return result
    }

    private fun codecFor(name: String, format: Format): MediaCodec {
        val old = this.format
        codec?.let {
            if (!isTired && old != null && old.sampleMimeType == format.sampleMimeType && old.initializationDataEquals(format)) return it
        }
        releaseCodec()
        val mediaFormat = MediaFormatUtil.createMediaFormatFromFormat(format).apply {
            setString(MediaFormat.KEY_MIME, type)
            setInteger(MediaFormat.KEY_COLOR_FORMAT, AndroidCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) setInteger(MediaFormat.KEY_PRIORITY, 1)
            // A keyframe of a heavy stream may be larger than the default buffer
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
        }
        val created = MediaCodec.createByCodecName(name)
        codec = created
        this.format = format
        created.configure(mediaFormat, null, null, 0)
        created.start()
        Log.d(TAG, "decoder ${created.name} for ${format.width}x${format.height}")
        return created
    }

    /** Frees the decoder until the next frame, if it is a hardware one: the playing video must not share it for long. */
    fun rest() {
        if (isHardware) releaseCodec()
    }

    fun release() {
        releaseCodec()
        isHardware = false
        type = ""
        candidates = emptyList()
    }

    private fun releaseCodec() {
        val old = codec ?: return
        codec = null
        format = null
        isTired = false
        try {
            old.release()
        } catch (e: Exception) {
            Log.w(TAG, "Release failed: $e")
        }
    }

    /**
     * Whole rows are copied, and only those the small picture needs: the decoder's memory is slow to read byte by byte
     * (100 ms for a frame instead of 15).
     */
    private fun toBitmap(image: Image, maxWidth: Int, maxHeight: Int): Bitmap {
        val crop = image.cropRect
        val scale = minOf(1f, maxWidth.toFloat() / crop.width(), maxHeight.toFloat() / crop.height())
        val width = (crop.width() * scale).toInt().coerceAtLeast(1)
        val height = (crop.height() * scale).toInt().coerceAtLeast(1)
        val (yPlane, uPlane, vPlane) = image.planes
        // 10-bit planes keep the high byte second
        val highByte = if (yPlane.pixelStride == 2) 1 else 0
        val rowA = ByteArray(yPlane.rowStride)
        val rowB = ByteArray(yPlane.rowStride)
        val rowU = ByteArray(uPlane.rowStride)
        val rowV = ByteArray(vPlane.rowStride)
        val pixels = IntArray(width * height)
        // Where the columns are in a row; a neighbour is mixed in, so that thin lines do not turn into dots
        val left = IntArray(width) { (crop.left + it * crop.width() / width) * yPlane.pixelStride + highByte }
        val right = IntArray(width) { minOf(crop.left + it * crop.width() / width + 2, crop.right - 1) * yPlane.pixelStride + highByte }
        val columnU = IntArray(width) { (crop.left + it * crop.width() / width) / 2 * uPlane.pixelStride + highByte }
        val columnV = IntArray(width) { (crop.left + it * crop.width() / width) / 2 * vPlane.pixelStride + highByte }
        for (row in 0 until height) {
            val sourceRow = crop.top + row * crop.height() / height
            copyRow(yPlane, sourceRow, rowA)
            copyRow(yPlane, minOf(sourceRow + 2, crop.bottom - 1), rowB)
            copyRow(uPlane, sourceRow / 2, rowU)
            copyRow(vPlane, sourceRow / 2, rowV)
            for (x in 0 until width) {
                val luma = ((rowA[left[x]].toInt() and 0xFF) + (rowA[right[x]].toInt() and 0xFF) +
                    (rowB[left[x]].toInt() and 0xFF) + (rowB[right[x]].toInt() and 0xFF)) shr 2
                val cb = (rowU[columnU[x]].toInt() and 0xFF) - 128
                val cr = (rowV[columnV[x]].toInt() and 0xFF) - 128
                // BT.709, limited range
                val c = 1192 * (luma - 16)
                val r = ((c + 1836 * cr) shr 10).coerceIn(0, 255)
                val g = ((c - 546 * cr - 218 * cb) shr 10).coerceIn(0, 255)
                val b = ((c + 2163 * cb) shr 10).coerceIn(0, 255)
                pixels[row * width + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.RGB_565)
    }

    private fun copyRow(plane: Image.Plane, row: Int, into: ByteArray) {
        val buffer = plane.buffer
        buffer.position(row * plane.rowStride)
        // The last row of a plane may be shorter
        buffer.get(into, 0, minOf(into.size, buffer.remaining()))
    }

    private companion object {
        const val TAG = "SeekPreview"
        const val WAIT_US = 5_000L
        // Less than the loader allows in a row before it gives the video up
        const val MAX_OWN_FAILURES = 2
        // Long enough for a new decoder on a slow box, but a stuck one is started again soon
        const val TIMEOUT_MS = 800L
        // It never gets stuck, but may have to share the processor: 4K takes 0.3 s at best
        const val SOFTWARE_TIMEOUT_MS = 3000L
        // Usually 0.1-0.3 s
        const val TIRED_MS = 450L
        const val MAX_INPUT_BYTES = 4 * 1024 * 1024
    }
}
