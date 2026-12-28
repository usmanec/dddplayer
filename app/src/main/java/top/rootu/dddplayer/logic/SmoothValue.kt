package top.rootu.dddplayer.logic

import kotlin.math.abs

/**
 * Follows a goal like a damped spring: it speeds up and slows down gradually and does not overshoot. A new goal on the way
 * changes the speed little by little, so repeated presses are one movement and not a row of jerks.
 */
class SmoothValue(private val timeMs: Float, private val tolerance: Float) {
    var value = 0f
        private set
    private var speed = 0f

    fun jumpTo(goal: Float) {
        value = goal
        speed = 0f
    }

    /** Not farther than [reach] from the goal; the speed stays. */
    fun keepWithin(goal: Float, reach: Float) {
        value = value.coerceIn(goal - reach, goal + reach)
    }

    /** False when it has arrived. */
    fun moveTo(goal: Float, passedMs: Long): Boolean {
        val passed = passedMs / timeMs * 2
        val decay = 1 / (1 + passed + 0.48f * passed * passed + 0.235f * passed * passed * passed)
        val distance = value - goal
        // Speed is per half of the time constant
        val step = (speed + distance) * passed
        speed = (speed - step) * decay
        val next = goal + (distance + step) * decay
        val hasPassed = distance != 0f && (next - goal) * distance < 0 && speed * distance < 0
        value = next
        if (hasPassed || abs(next - goal) < tolerance && abs(speed) < tolerance) {
            jumpTo(goal)
            return false
        }
        return true
    }
}
