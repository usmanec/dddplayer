package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.dash.DashSegmentIndex
import androidx.media3.exoplayer.dash.DashUtil
import androidx.media3.exoplayer.dash.DashWrappingSegmentIndex
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.RangedUri
import androidx.media3.exoplayer.dash.manifest.Representation
import java.io.IOException

/**
 * Keyframes of a DASH video for seek previews, from its lightest quality: all of them are in one manifest,
 * and the player itself switches between them.
 */
class DashPreviewSource(private val createSource: () -> DataSource, private val manifest: DashManifest) : PreviewSource {

    private class Track(val representation: Representation, val index: DashSegmentIndex, val init: ByteArray, val durationUs: Long)

    private val fragments = FragmentKeyframes()

    // By number of the period; guarded by this
    private val tracks = HashMap<Int, Track>()

    override fun read(positionMs: Long, isNeeded: () -> Boolean): Keyframe? {
        val period = (manifest.periodCount - 1 downTo 0).firstOrNull { manifest.getPeriod(it).startMs <= positionMs } ?: 0
        val track = synchronized(this) { tracks[period] ?: load(period).also { tracks[period] = it } }
        val index = track.index
        val first = index.firstSegmentNum
        val count = index.getSegmentCount(track.durationUs)
        val timeUs = (positionMs - manifest.getPeriod(period).startMs) * 1000
        var number = index.getSegmentNum(timeUs, track.durationUs)
        val containing = if (count == DashSegmentIndex.INDEX_UNBOUNDED.toLong()) number else number.coerceIn(first, first + count - 1)
        val segment = index.getSegmentUrl(containing)
        fragments.read("$period/$containing", track.init, positionMs * 1000,
            manifest.getPeriod(period).startMs * 1000 + index.getTimeUs(containing), segment.length) { position, length ->
            open(track.representation, segment, ByteArray(0), isNeeded, position, length)
        }?.let { return it }

        // Not a fragmented MP4: the first keyframe of a segment has to do. The keyframe is at the beginning: the next segment may be closer
        if (timeUs - index.getTimeUs(number) > index.getDurationUs(number, track.durationUs) / 2) number++
        if (count != DashSegmentIndex.INDEX_UNBOUNDED.toLong()) number = number.coerceIn(first, first + count - 1)
        return open(track.representation, index.getSegmentUrl(number), track.init, isNeeded).use { piece ->
            KeyframeReader.read(piece)?.let {
                Keyframe(it.format, it.data, manifest.getPeriod(period).startMs * 1000 + index.getTimeUs(number), piece.bytesRead)
            }
        }
    }

    private fun load(period: Int): Track {
        val video = manifest.getPeriod(period).adaptationSets.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }
            ?: throw UnsupportedPreviewException("No video")
        val representation = video.representations.minByOrNull { if (it.format.bitrate > 0) it.format.bitrate else Int.MAX_VALUE }
            ?: throw UnsupportedPreviewException("No video")
        if (representation.format.drmInitData != null) throw UnsupportedPreviewException("DRM")
        val index = representation.index ?: withSource { DashUtil.loadChunkIndex(it, C.TRACK_TYPE_VIDEO, representation) }
            ?.let { DashWrappingSegmentIndex(it, representation.presentationTimeOffsetUs) }
            ?: throw UnsupportedPreviewException("No index")
        val init = representation.initializationUri?.let { uri ->
            withSource { source ->
                source.open(spec(representation, uri, MAX_INIT_BYTES))
                DataSourceUtil.readToEnd(source)
            }
        }
        return Track(representation, index, init ?: ByteArray(0), manifest.getPeriodDurationUs(period))
    }

    private fun open(
        representation: Representation, uri: RangedUri, init: ByteArray, isNeeded: () -> Boolean,
        position: Long = 0L, limit: Long = MAX_SEGMENT_BYTES
    ): VideoPiece {
        val source = createSource()
        try {
            val left = if (uri.length == C.LENGTH_UNSET.toLong()) uri.length else uri.length - position
            source.open(spec(representation, RangedUri(uri.resolveUriString(representation.baseUrls[0].url), uri.start + position, left), limit))
        } catch (e: IOException) {
            DataSourceUtil.closeQuietly(source)
            throw e
        }
        return VideoPiece(source, null, init, isNeeded)
    }

    private fun spec(representation: Representation, uri: RangedUri, limit: Long): DataSpec {
        val address: Uri = uri.resolveUri(representation.baseUrls[0].url)
        val length = if (uri.length == C.LENGTH_UNSET.toLong()) limit else minOf(uri.length, limit)
        return DataSpec.Builder().setUri(address).setPosition(uri.start).setLength(length).build()
    }

    private fun <T> withSource(block: (DataSource) -> T): T {
        val source = createSource()
        try {
            return block(source)
        } finally {
            DataSourceUtil.closeQuietly(source)
        }
    }

    private companion object {
        const val MAX_INIT_BYTES = 256L * 1024
        const val MAX_SEGMENT_BYTES = 4L * 1024 * 1024
    }
}
