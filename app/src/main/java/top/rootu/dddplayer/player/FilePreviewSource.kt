package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.avi.AviExtractor
import androidx.media3.extractor.avi.LenientAviExtractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.IOException
import kotlin.math.abs

/**
 * Keyframes of a video file (MP4, MKV, WebM and others with an index), for seek previews. Media3's extractor finds them,
 * so only the index and the frames themselves are read, over a connection of its own.
 */
class FilePreviewSource(private val createSource: () -> DataSource, private val uri: Uri) : PreviewSource {

    // Guarded by this: the extractor has one position in the file
    private val output = KeyframeOutput()
    private var extractor: Extractor? = null
    private var seekMap: SeekMap? = null
    private var length = C.LENGTH_UNSET.toLong()

    @Synchronized
    override fun read(positionMs: Long, isNeeded: () -> Boolean): Keyframe? {
        // It may have been waiting for the previous frame
        if (!isNeeded()) throw PreviewNotNeededException()
        val extractor = extractor ?: open()
        val points = (seekMap ?: throw UnsupportedPreviewException("No index")).getSeekPoints(positionMs * 1000)
        val point = if (abs(points.second.timeUs - positionMs * 1000) < abs(points.first.timeUs - positionMs * 1000)) points.second
        else points.first
        output.reset()
        extractor.seek(point.position, point.timeUs)
        run(extractor, point.position) {
            if (!isNeeded()) throw PreviewNotNeededException()
            output.keyframe != null
        }
        return output.keyframe
    }

    /** Finds out what the file is and where its index is. */
    private fun open(): Extractor {
        checkRanges()
        val candidates = DefaultExtractorsFactory().setTextTrackTranscodingEnabled(false)
            .setSubtitleParserFactory(SubtitleParser.Factory.UNSUPPORTED).createExtractors(uri, emptyMap())
            .map { if (it.underlyingImplementation is AviExtractor) LenientAviExtractor(true) else SeekableExtractor.wrap(it, canJump = true) }
        val found = withInput(0) { input ->
            candidates.firstOrNull { candidate ->
                try {
                    candidate.sniff(input)
                } catch (_: java.io.EOFException) {
                    false
                } finally {
                    input.resetPeekPosition()
                }
            }
        } ?: throw UnsupportedPreviewException("Unknown container")
        found.init(output)
        run(found, 0) { output.seekMap != null && output.hasVideo }
        val map = output.seekMap
        if (map == null || !map.isSeekable) throw UnsupportedPreviewException("No index")
        seekMap = map
        extractor = found
        return found
    }

    /** A server without ranges would send the file from its beginning for every frame. */
    private fun checkRanges() {
        val source = createSource()
        try {
            val rest = source.open(DataSpec.Builder().setUri(uri).setPosition(1).build())
            val headers = source.responseHeaders
            fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
            val isHttp = source.uri?.scheme?.startsWith("http", ignoreCase = true) == true
            if (rest == C.LENGTH_UNSET.toLong() || isHttp && header("Content-Range") == null) throw UnsupportedPreviewException("No ranges")
            // It would download whole pieces of the torrent for a frame, instead of what is being watched
            if (header("Server")?.contains("TorrServer", ignoreCase = true) == true) throw UnsupportedPreviewException("TorrServer")
            length = rest + 1
        } finally {
            close(source)
        }
    }

    private fun run(extractor: Extractor, from: Long, isDone: () -> Boolean) {
        val holder = PositionHolder()
        var position = from
        var left = MAX_BYTES
        repeat(MAX_SEEKS) {
            var next = -1L
            withInput(position) { input ->
                val start = input.position
                while (!isDone()) {
                    when (extractor.read(input, holder)) {
                        Extractor.RESULT_SEEK -> {
                            next = holder.position
                            break
                        }
                        Extractor.RESULT_END_OF_INPUT -> return@withInput
                    }
                    if (input.position - start > left) throw UnsupportedPreviewException("Too much data for a frame")
                }
                left -= input.position - start
            }
            if (next < 0) return
            position = next
        }
    }

    private fun <T> withInput(position: Long, block: (ExtractorInput) -> T): T {
        val source = createSource()
        try {
            source.open(DataSpec.Builder().setUri(uri).setPosition(position).build())
            return block(DefaultExtractorInput(source as DataReader, position, length))
        } finally {
            close(source)
        }
    }

    private fun close(source: DataSource) {
        try {
            source.close()
        } catch (_: IOException) {
        }
    }

    @Synchronized
    override fun release() {
        extractor?.release()
        extractor = null
    }

    private companion object {
        // The index of a long 4K film takes up to 20 MB
        const val MAX_BYTES = 32L * 1024 * 1024
        const val MAX_SEEKS = 30
    }
}
