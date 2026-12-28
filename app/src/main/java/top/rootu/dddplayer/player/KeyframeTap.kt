package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.exoplayer.source.chunk.ChunkExtractor
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.text.SubtitleParser
import java.io.EOFException
import kotlin.math.abs

/** Is given the video samples of one video that the player loads for itself, on its loading thread. */
class KeyframeListener(
    private val onKeyframe: (Keyframe) -> Unit,
    /** Live streams have no previews: nothing to copy */
    val isWanted: () -> Boolean = { true }
) {
    private var lastUs = C.TIME_UNSET
    private var isRun = false

    fun onSample(timeUs: Long, keyframe: Keyframe?) {
        // Frames may come a little out of order; anything farther is a seek
        if (lastUs == C.TIME_UNSET || abs(timeUs - lastUs) > MAX_STEP_US) isRun = false
        lastUs = timeUs
        if (keyframe == null) return
        onKeyframe(Keyframe(keyframe.format, keyframe.data, keyframe.timeUs, follows = isRun))
        isRun = true
    }

    private companion object {
        const val MAX_STEP_US = 1_500_000L
    }
}

/**
 * Passes everything on to the player's buffer and copies the video keyframes on the way: previews of what is loaded anyway,
 * without a single request. Here the samples are already decrypted and have their times. Nothing that goes wrong with a copy
 * may stop the playing video.
 */
class KeyframeTap(private val delegate: TrackOutput, private val listener: KeyframeListener) : TrackOutput {
    private var format: Format? = null
    // From the start: the first frame of a TS begins before its format is known
    private var samples: SampleBuffer? = SampleBuffer(256 * 1024)
    private val passed = ParsableByteArray()

    /** Before going to another place in the file. */
    fun clear() {
        samples?.clear()
    }

    override fun durationUs(durationUs: Long) = delegate.durationUs(durationUs)

    override fun format(format: Format) {
        this.format = format
        if (!MimeTypes.isVideo(format.sampleMimeType)) samples = null
        delegate.format(format)
    }

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        val count = minOf(length, MAX_READ_BYTES)
        val samples = reserved(count) ?: return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
        val start = samples.size
        val read = samples.read(input, count)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return read
            throw EOFException()
        }
        passed.reset(samples.data, start + read)
        passed.position = start
        delegate.sampleData(passed, read, sampleDataPart)
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        val start = data.position
        reserved(length)?.append(data, length)
        data.position = start
        delegate.sampleData(data, length, sampleDataPart)
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        val format = format ?: return
        // Side data (HDR10+ in WebM) stands around the frame itself: the decoder would not understand it
        val isWanted = flags and C.BUFFER_FLAG_KEY_FRAME != 0 && flags and C.BUFFER_FLAG_HAS_SUPPLEMENTAL_DATA == 0 &&
            cryptoData == null && size <= MAX_FRAME_BYTES
        val data = orGiveUp { samples?.take(size, offset, isWanted) }
        listener.onSample(timeUs, data?.let { Keyframe(format, it, timeUs) })
    }

    private fun reserved(length: Int): SampleBuffer? = orGiveUp {
        samples?.also {
            // A broken stream may never get its format, and then nothing is taken out
            if (!listener.isWanted() || it.size > 2 * MAX_FRAME_BYTES) it.clear()
        }?.takeIf { listener.isWanted() }?.also { it.reserve(length) }
    }

    /** The memory is needed for the video itself. */
    private fun <T> orGiveUp(block: () -> T?): T? = try {
        block()
    } catch (_: OutOfMemoryError) {
        samples = null
        format = null
        null
    }

    private companion object {
        const val MAX_READ_BYTES = 64 * 1024
        const val MAX_FRAME_BYTES = 4 * 1024 * 1024
    }
}

/** Bytes of the samples that are not finished yet. */
internal class SampleBuffer(capacity: Int) {
    var data = ByteArray(capacity)
        private set
    var size = 0
        private set

    fun clear() {
        size = 0
    }

    fun reserve(length: Int) {
        if (size + length > data.size) data = data.copyOf(maxOf(size + length, data.size * 2))
    }

    fun read(input: DataReader, length: Int): Int {
        reserve(length)
        return input.read(data, size, length).also { if (it > 0) size += it }
    }

    fun append(from: ParsableByteArray, length: Int) {
        reserve(length)
        from.readBytes(data, size, length)
        size += length
    }

    /** The sample of [size] bytes that ends [offset] bytes ago, if it is [wanted] and whole. What belongs to the next one stays. */
    fun take(size: Int, offset: Int, wanted: Boolean): ByteArray? {
        val end = this.size - offset
        // The sample began before the copying did: all that is here belongs to the next ones
        if (end < 0) return null
        val sample = if (wanted && end >= size) data.copyOfRange(end - size, end) else null
        System.arraycopy(data, end, data, 0, offset)
        this.size = offset
        return sample
    }
}

private class TapOutput(private val delegate: ExtractorOutput, private val listener: KeyframeListener) : ExtractorOutput {
    // The first video track: a second one is a cover or an enhancement layer
    private var video: Pair<Int, KeyframeTap>? = null

    fun clear() {
        video?.second?.clear()
    }

    override fun track(id: Int, type: Int): TrackOutput {
        val output = delegate.track(id, type)
        if (type != C.TRACK_TYPE_VIDEO) return output
        val (videoId, tap) = video ?: (id to KeyframeTap(output, listener)).also { video = it }
        return if (id == videoId) tap else output
    }
    override fun endTracks() = delegate.endTracks()
    override fun seekMap(seekMap: SeekMap) = delegate.seekMap(seekMap)
}

/** For files. */
class TapExtractor(private val delegate: Extractor, private val listener: KeyframeListener) : Extractor {
    private var output: TapOutput? = null

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)
    override fun getSniffFailureDetails() = delegate.sniffFailureDetails
    override fun init(output: ExtractorOutput) = delegate.init(TapOutput(output, listener).also { this.output = it })
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = delegate.read(input, seekPosition)
    override fun seek(position: Long, timeUs: Long) {
        output?.clear()
        delegate.seek(position, timeUs)
    }
    override fun release() = delegate.release()
    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}

/** For HLS. The settings of subtitles are passed on too: without that they are lost. */
class TapHlsExtractorFactory(private val delegate: HlsExtractorFactory, private val listener: KeyframeListener) : HlsExtractorFactory {

    override fun createExtractor(
        uri: Uri, format: Format, muxedCaptionFormats: List<Format>?, timestampAdjuster: TimestampAdjuster,
        responseHeaders: Map<String, List<String>>, sniffingExtractorInput: ExtractorInput, playerId: PlayerId
    ): HlsMediaChunkExtractor = ChunkTap(
        delegate.createExtractor(uri, format, muxedCaptionFormats, timestampAdjuster, responseHeaders, sniffingExtractorInput, playerId)
    )

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory) =
        apply { delegate.setSubtitleParserFactory(subtitleParserFactory) }
    override fun experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction: Boolean) =
        apply { delegate.experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction) }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int) =
        apply { delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies) }
    override fun getOutputTextFormat(sourceFormat: Format): Format = delegate.getOutputTextFormat(sourceFormat)

    private inner class ChunkTap(private val extractor: HlsMediaChunkExtractor) : HlsMediaChunkExtractor by extractor {
        override fun init(extractorOutput: ExtractorOutput) = extractor.init(TapOutput(extractorOutput, listener))
        override fun recreate(): HlsMediaChunkExtractor = ChunkTap(extractor.recreate())
    }
}

/** For DASH. */
class TapChunkExtractorFactory(private val delegate: ChunkExtractor.Factory, private val listener: KeyframeListener) : ChunkExtractor.Factory {

    override fun createProgressiveMediaExtractor(
        primaryTrackType: Int, representationFormat: Format, enableEventMessageTrack: Boolean, closedCaptionFormats: List<Format>,
        playerEmsgTrackOutput: TrackOutput?, playerId: PlayerId
    ): ChunkExtractor? {
        val extractor = delegate.createProgressiveMediaExtractor(
            primaryTrackType, representationFormat, enableEventMessageTrack, closedCaptionFormats, playerEmsgTrackOutput, playerId
        ) ?: return null
        return if (primaryTrackType == C.TRACK_TYPE_VIDEO) ChunkTap(extractor) else extractor
    }

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory) =
        apply { delegate.setSubtitleParserFactory(subtitleParserFactory) }
    override fun experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction: Boolean) =
        apply { delegate.experimentalParseSubtitlesDuringExtraction(parseSubtitlesDuringExtraction) }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int) =
        apply { delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies) }
    override fun getOutputTextFormat(sourceFormat: Format): Format = delegate.getOutputTextFormat(sourceFormat)

    private inner class ChunkTap(private val extractor: ChunkExtractor) : ChunkExtractor by extractor {
        override fun init(trackOutputProvider: ChunkExtractor.TrackOutputProvider?, startTimeUs: Long, endTimeUs: Long) {
            if (trackOutputProvider == null) return extractor.init(null, startTimeUs, endTimeUs)
            // Called for every chunk: nothing is left over from a chunk that was dropped halfway
            extractor.init({ id, type ->
                val output = trackOutputProvider.track(id, type)
                if (type == C.TRACK_TYPE_VIDEO) KeyframeTap(output, listener) else output
            }, startTimeUs, endTimeUs)
        }
    }
}
