package top.rootu.dddplayer.player

import android.graphics.Bitmap
import android.util.Log

/** HEVC keyframes for previews, 10 bits too (libdddpreviewdec.so, sources in previewdec/jni). */
object HevcKeyframeJni {

    private val isAvailable: Boolean by lazy {
        runCatching { System.loadLibrary("dddpreviewdec") }
            .onFailure { Log.w("SeekPreview", "libdddpreviewdec not loaded: ${it.message}") }
            .isSuccess
    }

    /**
     * The picture scaled down to fit [maxWidth] x [maxHeight], null if it cannot be done. [isUrgent]: on all the cores, 4K takes
     * 0.3-0.4 s on S905X4 instead of 0.7.
     */
    fun picture(headers: List<ByteArray>, frame: ByteArray, maxWidth: Int, maxHeight: Int, isUrgent: Boolean): Bitmap? {
        if (!isAvailable) return null
        val data = ByteArray(headers.sumOf { it.size } + frame.size)
        var size = 0
        for (part in headers + frame) {
            part.copyInto(data, size)
            size += part.size
        }
        // Width, height, pixels
        val result = decode(data, maxWidth, maxHeight, if (isUrgent) Runtime.getRuntime().availableProcessors().coerceIn(1, 4) else 1) ?: return null
        return Bitmap.createBitmap(result, 2, result[0], result[0], result[1], Bitmap.Config.RGB_565)
    }

    private external fun decode(data: ByteArray, maxWidth: Int, maxHeight: Int, threads: Int): IntArray?
}
