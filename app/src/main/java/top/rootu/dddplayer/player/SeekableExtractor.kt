package top.rootu.dddplayer.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.extractor.BinarySearchSeeker
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.flv.FlvExtractor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import top.rootu.dddplayer.logic.ContainerMarks
import java.io.EOFException

/**
 * Makes files without an index seekable: a download that was broken off, a recording that was not finished, FLV, fragmented MP4.
 * Media3 plays them, but any seek starts them over; a Matroska file whose index is cut off does not even open.
 * A file with an index goes through untouched.
 */
class SeekableExtractor private constructor(private val delegate: Extractor, private val marks: ContainerMarks) : Extractor {

    private lateinit var output: ExtractorOutput
    private var isHeadRead = false
    private var seeker: BinarySearchSeeker? = null
    // The delegate has said that the file cannot be seeked
    private var unseekable: SeekMap? = null
    private var isMapGiven = false
    private var tail: Tail? = null
    // After a jump: up to the next mark
    private var isAligning = false
    private val block = ByteArray(BLOCK)

    /** Looks for the last mark: how long the file really is. */
    private class Tail(val resumeAt: Long, var from: Long) {
        var lastTimeUs = -1L
        var lastPosition = 0L
        var isStarted = false
    }

    override fun init(output: ExtractorOutput) {
        this.output = output
        delegate.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int): TrackOutput = output.track(id, type)
            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) {
                if (seekMap.isSeekable || isMapGiven) {
                    isMapGiven = true
                    if (seeker == null) output.seekMap(seekMap)
                } else unseekable = seekMap
            }
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (!isHeadRead && input.position == 0L) {
            isHeadRead = true
            val size = peek(input, block, HEAD)
            marks.readHead(block, size)
        }
        tail?.let { return readTail(it, input, seekPosition) }
        val seeker = seeker
        if (seeker != null && seeker.isSeeking) return seeker.handlePendingSeek(input, seekPosition)
        if (isAligning) return align(input)

        val result = try {
            delegate.read(input, seekPosition)
        } catch (e: EOFException) {
            // The last frame of a broken off file is cut: that is the end, not an error
            if (input.length == C.LENGTH_UNSET.toLong() || input.length - input.position > MAX_LAST_FRAME) throw e
            Extractor.RESULT_END_OF_INPUT
        }
        if (result == Extractor.RESULT_SEEK && input.length != C.LENGTH_UNSET.toLong() && seekPosition.position >= input.length &&
            delegate.underlyingImplementation is MatroskaExtractor) giveEmptyCues(seekPosition)
        val map = unseekable ?: return result
        unseekable = null
        if (input.length == C.LENGTH_UNSET.toLong() || result == Extractor.RESULT_END_OF_INPUT) {
            giveMap(map)
            return result
        }
        val resumeAt = if (result == Extractor.RESULT_SEEK) seekPosition.position else input.position
        tail = Tail(resumeAt, maxOf(0, input.length - FIRST_TAIL))
        seekPosition.position = tail!!.from
        return Extractor.RESULT_SEEK
    }

    private fun giveMap(map: SeekMap) {
        isMapGiven = true
        output.seekMap(map)
    }

    private fun readTail(tail: Tail, input: ExtractorInput, seekPosition: PositionHolder): Int {
        val size = peek(input, block, BLOCK)
        var at = marks.find(block, 0, size)
        while (at >= 0) {
            tail.lastTimeUs = marks.timeAt(block, at, size)
            tail.lastPosition = input.position + at
            at = marks.find(block, at + 1, size)
        }
        if (size == BLOCK) {
            input.skipFully(BLOCK - marks.headerSize)
            return Extractor.RESULT_CONTINUE
        }
        val searched = input.length - tail.from
        if (tail.lastTimeUs <= 0 && tail.from > 0 && searched < MAX_TAIL) {
            tail.from = maxOf(0, input.length - searched * 4)
            seekPosition.position = tail.from
            return Extractor.RESULT_SEEK
        }
        this.tail = null
        if (tail.lastTimeUs > 0) {
            // What follows the last mark goes on at the same rate
            val durationUs = (tail.lastTimeUs * (input.length.toDouble() / tail.lastPosition)).toLong()
            val seeker = MarkSeeker(marks, durationUs, minOf(tail.resumeAt, tail.lastPosition), input.length)
            this.seeker = seeker
            giveMap(seeker.seekMap)
        } else giveMap(SeekMap.Unseekable(C.TIME_UNSET))
        seekPosition.position = tail.resumeAt
        return Extractor.RESULT_SEEK
    }

    /** The search ends at a mark or, near the beginning, a little before the first one. */
    private fun align(input: ExtractorInput): Int {
        val size = peek(input, block, BLOCK)
        val at = marks.find(block, 0, size)
        if (at < 0) {
            if (size < BLOCK) return Extractor.RESULT_END_OF_INPUT
            input.skipFully(BLOCK - marks.headerSize)
        } else {
            input.skipFully(at)
            isAligning = false
        }
        return Extractor.RESULT_CONTINUE
    }

    /** The index is said to be past the end of the file: the delegate gets an empty one and goes back to the video. */
    private fun giveEmptyCues(seekPosition: PositionHolder) {
        val cues = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B, 0x80.toByte())
        var read = 0
        val reader = DataReader { target, offset, length ->
            val count = minOf(length, cues.size - read)
            if (count == 0) C.RESULT_END_OF_INPUT else {
                cues.copyInto(target, offset, read, read + count)
                read += count
                count
            }
        }
        val input = DefaultExtractorInput(reader, seekPosition.position, seekPosition.position + cues.size)
        repeat(4) { if (delegate.read(input, seekPosition) == Extractor.RESULT_SEEK) return }
        throw EOFException("The index is cut off")
    }

    override fun seek(position: Long, timeUs: Long) {
        tail = null
        val seeker = seeker
        if (seeker != null) {
            seeker.setSeekTargetUs(timeUs)
            isAligning = true
        }
        // Zero would mean the beginning of the file, with its headers
        delegate.seek(if (seeker != null) maxOf(position, 1) else position, timeUs)
    }

    override fun sniff(input: ExtractorInput): Boolean = delegate.sniff(input)
    override fun getSniffFailureDetails() = delegate.sniffFailureDetails
    override fun release() = delegate.release()
    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation

    private class MarkSeeker(marks: ContainerMarks, durationUs: Long, from: Long, length: Long) : BinarySearchSeeker(
        DefaultSeekTimestampConverter(), Search(marks, durationUs), durationUs, 0, durationUs, from, length, 0,
        (length / 200).coerceIn(4L * 1024, 4L * 1024 * 1024).toInt()
    ) {
        private class Search(private val marks: ContainerMarks, private val endUs: Long) : TimestampSeeker {
            private val block = ByteArray(BLOCK)

            override fun searchForTimestamp(input: ExtractorInput, targetTimestamp: Long): TimestampSearchResult {
                val from = input.position
                while (true) {
                    val size = peek(input, block, BLOCK)
                    val at = marks.find(block, 0, size)
                    if (at >= 0) {
                        val timeUs = marks.timeAt(block, at, size)
                        val position = input.position + at
                        return when {
                            timeUs > targetTimestamp -> TimestampSearchResult.overestimatedResult(timeUs, from)
                            targetTimestamp - timeUs <= CLOSE_US -> TimestampSearchResult.targetFoundResult(position)
                            else -> TimestampSearchResult.underestimatedResult(timeUs, position)
                        }
                    }
                    // Nothing up to the end: the place is after the last mark
                    if (size < BLOCK) return TimestampSearchResult.overestimatedResult(endUs, from)
                    input.skipFully(BLOCK - marks.headerSize)
                }
            }
        }
    }

    companion object {
        private const val BLOCK = 64 * 1024
        private const val HEAD = 64 * 1024
        private const val FIRST_TAIL = 2L * 1024 * 1024
        private const val MAX_TAIL = 32L * 1024 * 1024
        private const val MAX_LAST_FRAME = 32L * 1024 * 1024
        // What is between the mark and the target is decoded, but not shown
        private const val CLOSE_US = 5_000_000L

        /** As much of [size] as there is, without moving on. */
        private fun peek(input: ExtractorInput, into: ByteArray, size: Int): Int {
            input.resetPeekPosition()
            var count = 0
            while (count < size) {
                val read = input.peek(into, count, size - count)
                if (read == C.RESULT_END_OF_INPUT) break
                count += read
            }
            input.resetPeekPosition()
            return count
        }

        /** @param canJump false for a server that sends files only from the beginning: every jump would read it whole */
        fun wrap(extractor: Extractor, canJump: Boolean): Extractor = if (!canJump) extractor else when (extractor.underlyingImplementation) {
            is MatroskaExtractor -> SeekableExtractor(extractor, ContainerMarks.Matroska())
            is FragmentedMp4Extractor -> SeekableExtractor(extractor, ContainerMarks.FragmentedMp4())
            is FlvExtractor -> SeekableExtractor(extractor, ContainerMarks.Flv())
            else -> extractor
        }
    }
}
