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
    private var probe: Probe? = null
    // After a jump: up to the next mark
    private var isAligning = false
    private var cuesAt = -1L
    private val block = ByteArray(BLOCK)

    /** Looks for the first and the last mark: where the media begins and how long it really is. */
    private class Probe(val resumeAt: Long, val hasDuration: Boolean) {
        var firstTimeUs = -1L
        var firstPosition = -1L
        var tailFrom = -1L
        var lastTimeUs = -1L
        var lastPosition = 0L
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
            marks.readHead(block, peek(input, block, BLOCK))
            isHeadRead = true
        }
        probe?.let { return if (it.firstTimeUs < 0) findFirst(it, input, seekPosition) else findLast(it, input, seekPosition) }
        val seeker = seeker
        if (seeker != null && seeker.isSeeking) return seeker.handlePendingSeek(input, seekPosition)
        if (isAligning) return align(input)

        if (cuesAt >= 0 && input.position == cuesAt) {
            cuesAt = -1
            val size = peek(input, block, 16)
            val cues = ContainerMarks.Matroska().element(block, 0, size)
            if (input.length != C.LENGTH_UNSET.toLong() && (cues == null || cues.end != Long.MAX_VALUE && input.position + cues.end > input.length)) {
                seekPosition.position = input.position
                giveEmptyCues(seekPosition)
                return startProbe(input, Extractor.RESULT_SEEK, seekPosition)
            }
        }
        val result = try {
            delegate.read(input, seekPosition)
        } catch (e: EOFException) {
            // The last frame of a broken off file is cut: that is the end, not an error
            if (input.length == C.LENGTH_UNSET.toLong() || input.length - input.position > MAX_LAST_FRAME) throw e
            Extractor.RESULT_END_OF_INPUT
        }
        if (result == Extractor.RESULT_SEEK && !isMapGiven && unseekable == null && delegate.underlyingImplementation is MatroskaExtractor) {
            // To the index, which the file may not have to the end
            if (input.length != C.LENGTH_UNSET.toLong() && seekPosition.position >= input.length) giveEmptyCues(seekPosition)
            else cuesAt = seekPosition.position
        }
        return startProbe(input, result, seekPosition)
    }

    /** If the delegate has just said that the file cannot be seeked. */
    private fun startProbe(input: ExtractorInput, result: Int, seekPosition: PositionHolder): Int {
        val map = unseekable ?: return result
        unseekable = null
        if (input.length == C.LENGTH_UNSET.toLong() || result == Extractor.RESULT_END_OF_INPUT) {
            giveMap(map)
            return result
        }
        probe = Probe(if (result == Extractor.RESULT_SEEK) seekPosition.position else input.position, map.durationUs != C.TIME_UNSET)
        seekPosition.position = 0
        return Extractor.RESULT_SEEK
    }

    private fun giveMap(map: SeekMap) {
        isMapGiven = true
        output.seekMap(map)
    }

    private fun findFirst(probe: Probe, input: ExtractorInput, seekPosition: PositionHolder): Int {
        val size = peek(input, block, BLOCK)
        val at = marks.find(block, 0, size)
        if (at >= 0) {
            probe.firstTimeUs = marks.timeAt(block, at, size)
            probe.firstPosition = input.position + at
            probe.tailFrom = maxOf(0, input.length - FIRST_TAIL)
            seekPosition.position = probe.tailFrom
            return Extractor.RESULT_SEEK
        }
        if (size < BLOCK || input.position > probe.resumeAt + MAX_BEFORE_FIRST) return finish(probe, null, seekPosition)
        input.skipFully(BLOCK - marks.headerSize)
        return Extractor.RESULT_CONTINUE
    }

    private fun findLast(probe: Probe, input: ExtractorInput, seekPosition: PositionHolder): Int {
        val size = peek(input, block, BLOCK)
        var at = marks.find(block, 0, size)
        while (at >= 0) {
            probe.lastTimeUs = marks.timeAt(block, at, size)
            probe.lastPosition = input.position + at
            at = marks.find(block, at + 1, size)
        }
        if (size == BLOCK) {
            input.skipFully(BLOCK - marks.headerSize)
            return Extractor.RESULT_CONTINUE
        }
        val searched = input.length - probe.tailFrom
        if (probe.lastTimeUs < 0 && probe.tailFrom > 0 && searched < MAX_TAIL) {
            probe.tailFrom = maxOf(0, input.length - searched * 4)
            seekPosition.position = probe.tailFrom
            return Extractor.RESULT_SEEK
        }
        if (probe.lastTimeUs <= probe.firstTimeUs) return finish(probe, null, seekPosition)
        // The extractor counts the time of FLV from the first tag if the header does not tell the duration
        val offsetUs = if (marks is ContainerMarks.Flv && !probe.hasDuration) probe.firstTimeUs else 0L
        // What follows the last mark goes on at the same rate
        val rate = (probe.lastTimeUs - probe.firstTimeUs).toDouble() / (probe.lastPosition - probe.firstPosition)
        val endUs = probe.lastTimeUs + (rate * (input.length - probe.lastPosition)).toLong()
        return finish(probe, MarkSeeker(marks, offsetUs, probe.firstTimeUs - offsetUs, endUs - offsetUs, probe.firstPosition, input.length), seekPosition)
    }

    private fun finish(probe: Probe, seeker: MarkSeeker?, seekPosition: PositionHolder): Int {
        this.probe = null
        this.seeker = seeker
        giveMap(seeker?.seekMap ?: SeekMap.Unseekable(C.TIME_UNSET))
        seekPosition.position = probe.resumeAt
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
        probe = null
        cuesAt = -1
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

    private class MarkSeeker(marks: ContainerMarks, offsetUs: Long, fromUs: Long, endUs: Long, from: Long, length: Long) : BinarySearchSeeker(
        DefaultSeekTimestampConverter(), Search(marks, offsetUs, endUs, length.toDouble() / (endUs - fromUs)), endUs, fromUs, endUs, from, length, 0,
        (length / 200).coerceIn(4L * 1024, 4L * 1024 * 1024).toInt()
    ) {
        /** @param offsetUs what the extractor takes off the times in the file */
        private class Search(private val marks: ContainerMarks, private val offsetUs: Long, private val endUs: Long, private val bytesPerUs: Double) :
            TimestampSeeker {
            private val block = ByteArray(BLOCK)
            private var closeUs = CLOSE_US
            private var stepUs = CLOSE_US

            override fun searchForTimestamp(input: ExtractorInput, targetTimestamp: Long): TimestampSearchResult {
                val from = input.position
                while (true) {
                    val size = peek(input, block, BLOCK)
                    val at = marks.find(block, 0, size)
                    if (at >= 0) {
                        val timeUs = marks.timeAt(block, at, size) - offsetUs
                        val position = input.position + at
                        if (timeUs > targetTimestamp) return TimestampSearchResult.overestimatedResult(timeUs, from)
                        if (targetTimestamp - timeUs > closeUs) return TimestampSearchResult.underestimatedResult(timeUs, position)
                        input.skipFully(at)
                        val keyframe = lastKeyframe(input, position, targetTimestamp)
                        if (keyframe >= 0) return TimestampSearchResult.targetFoundResult(keyframe)
                        // The group of frames began earlier: a step back, longer every time
                        val earlierUs = timeUs - stepUs
                        closeUs = targetTimestamp - earlierUs + CLOSE_US
                        val earlier = position - (stepUs * bytesPerUs).toLong()
                        stepUs *= 2
                        return TimestampSearchResult.overestimatedResult(earlierUs, maxOf(earlier, 0))
                    }
                    // Nothing up to the end: the place is after the last mark
                    if (size < BLOCK) return TimestampSearchResult.overestimatedResult(endUs, from)
                    input.skipFully(BLOCK - marks.headerSize)
                }
            }

            override fun onSeekFinished() {
                closeUs = CLOSE_US
                stepUs = CLOSE_US
            }

            /** The last mark up to the target with a video keyframe in it, -1 if there is none from here on. */
            private fun lastKeyframe(input: ExtractorInput, from: Long, targetUs: Long): Long {
                val matroska = (marks as? ContainerMarks.Matroska)?.takeIf { it.hasKeyframesInside } ?: return from
                var found = -1L
                var clusterUs = 0L
                var cluster = from
                while (input.position - from < MAX_SCAN) {
                    val size = peek(input, block, HEADERS)
                    val element = matroska.element(block, 0, size) ?: break
                    val timeUs = if (size >= matroska.headerSize) matroska.timeAt(block, 0, size) else -1
                    if (timeUs >= 0) {
                        if (timeUs > targetUs) break
                        clusterUs = timeUs
                        cluster = input.position
                        input.skipFully(element.body)
                        continue
                    }
                    val keyframeUs = matroska.keyframeUs(block, element, size)
                    if (keyframeUs != null) {
                        if (clusterUs + keyframeUs > targetUs) break
                        found = cluster
                    }
                    if (element.end > MAX_SCAN || input.position + element.end > input.length) break
                    input.skipFully(element.end.toInt())
                }
                return found
            }
        }
    }

    companion object {
        private const val BLOCK = 64 * 1024
        private const val HEADERS = 1024
        private const val MAX_SCAN = 64L * 1024 * 1024
        // The extractor has already gone into the media when it says that there is no index
        private const val MAX_BEFORE_FIRST = 2L * 1024 * 1024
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
