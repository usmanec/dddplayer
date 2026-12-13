package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import top.rootu.dddplayer.logic.AviAudioReframer
import java.io.EOFException
import java.io.IOException

/**
 * Intercepts compressed audio tracks from `AviExtractor` and re-frames raw `01wb` chunks
 * through [AviAudioReframer] so `FfmpegAudioDecoder` and passthrough sinks always receive
 * complete, sync-aligned frames.
 */
@UnstableApi
class AviAudioReframingTrackOutput(
    private val delegate: TrackOutput
) : TrackOutput {

    private var reframer: AviAudioReframer? = null
    private var chunkBuffer = ByteArray(INITIAL_CHUNK_CAPACITY)
    private var chunkSize = 0
    private val emitScratch = ParsableByteArray()

    fun resetBufferedData() {
        chunkSize = 0
        reframer?.reset()
    }

    override fun format(format: Format) {
        reframer = if (AviAudioReframer.isSupported(format.sampleMimeType)) {
            AviAudioReframer(format.sampleMimeType!!, format.sampleRate)
        } else {
            null
        }
        chunkSize = 0
        delegate.format(format)
    }

    @Throws(IOException::class)
    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int
    ): Int {
        if (reframer == null) {
            return delegate.sampleData(input, length, allowEndOfInput, sampleDataPart)
        }
        ensureChunkCapacity(chunkSize + length)
        val read = input.read(chunkBuffer, chunkSize, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        chunkSize += read
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (reframer == null) {
            delegate.sampleData(data, length, sampleDataPart)
            return
        }
        ensureChunkCapacity(chunkSize + length)
        data.readBytes(chunkBuffer, chunkSize, length)
        chunkSize += length
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?
    ) {
        val active = reframer
        if (active == null) {
            delegate.sampleMetadata(timeUs, flags, size, offset, cryptoData)
            return
        }
        val available = chunkSize
        val start = (available - offset - size).coerceAtLeast(0)
        val count = size.coerceAtMost((available - start).coerceAtLeast(0))
        if (count > 0) {
            active.feed(chunkBuffer, start, count, timeUs) { frame, frameSize, frameTimeUs ->
                emitScratch.reset(frame, frameSize)
                delegate.sampleData(emitScratch, frameSize)
                delegate.sampleMetadata(frameTimeUs, C.BUFFER_FLAG_KEY_FRAME, frameSize, 0, null)
            }
        }
        chunkSize = 0
    }

    private fun ensureChunkCapacity(needed: Int) {
        if (needed <= chunkBuffer.size) return
        var newCap = chunkBuffer.size.coerceAtLeast(INITIAL_CHUNK_CAPACITY)
        while (newCap < needed) newCap *= 2
        chunkBuffer = chunkBuffer.copyOf(newCap)
    }

    private companion object {
        const val INITIAL_CHUNK_CAPACITY = 16 * 1024
    }
}

/** Wraps `AviExtractor` so its audio tracks pass through [AviAudioReframingTrackOutput]. */
@UnstableApi
class AviAudioReframingExtractorWrapper(private val delegate: Extractor) : Extractor {

    private val trackOutputs = mutableListOf<AviAudioReframingTrackOutput>()

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)

    override fun init(output: ExtractorOutput) {
        delegate.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput {
                val original = output.track(id, type)
                if (type != C.TRACK_TYPE_AUDIO) return original
                return AviAudioReframingTrackOutput(original).also { trackOutputs.add(it) }
            }

            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) = output.seekMap(seekMap)
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int =
        delegate.read(input, seekPosition)

    override fun seek(position: Long, timeUs: Long) {
        trackOutputs.forEach { it.resetBufferedData() }
        delegate.seek(position, timeUs)
    }

    override fun release() = delegate.release()

    override fun getSniffFailureDetails() = delegate.sniffFailureDetails

    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
}
