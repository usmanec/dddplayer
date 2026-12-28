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

    /** The picture scaled down to fit [maxWidth] x [maxHeight], null if it cannot be done. */
    fun picture(headers: List<ByteArray>, frame: ByteArray, maxWidth: Int, maxHeight: Int): Bitmap? {
        if (!isAvailable) return null
        val data = ByteArray(headers.sumOf { it.size } + frame.size)
        var size = 0
        for (part in headers + frame) {
            part.copyInto(data, size)
            size += part.size
        }
        // Width, height, pixels
        val result = decode(data, maxWidth, maxHeight) ?: return null
        return Bitmap.createBitmap(result, 2, result[0], result[0], result[1], Bitmap.Config.RGB_565)
    }

    private external fun decode(data: ByteArray, maxWidth: Int, maxHeight: Int): IntArray?
}
