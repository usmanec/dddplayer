package top.rootu.dddplayer.logic

import java.util.PriorityQueue

/**
 * Frame times for a decoder that reorders B-frames. AVI gives samples decode-order times, MP4 and MKV
 * presentation times; in both cases the next shown frame gets the earliest time still waiting.
 */
class FrameTimestamps {
    private val pending = PriorityQueue<Long>()

    fun onInput(timeUs: Long) {
        pending.add(timeUs)
    }

    /** Time of the frame the decoder has just returned; [delay] - frames it still holds back. */
    fun onOutput(delay: Int): Long? = pending.poll().also { trim(delay) }

    /** The packet gave no frame: an empty one must not shift the times of all later frames. */
    fun onNoOutput(delay: Int) = trim(delay)

    fun clear() = pending.clear()

    private fun trim(delay: Int) {
        while (pending.size > delay) pending.poll()
    }
}
