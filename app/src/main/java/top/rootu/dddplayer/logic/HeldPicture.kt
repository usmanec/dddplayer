package top.rootu.dddplayer.logic

/**
 * Which frame a preview that stays in its place shows. It changes at once when the user steps, but not more often than the eye
 * can follow while a button is held. A missing frame dims the old one for a moment: it must not pass for the new place.
 */
class HeldPicture {
    /** Number of the frame, -1 if there is nothing to show. */
    var number = -1
        private set
    var isDim = false
        private set
    private var changedAt = 0L
    private var missingSince = 0L

    fun clear() {
        number = -1
        isDim = false
        missingSince = 0L
    }

    /**
     * @param stride how many frames go by between two that are loaded while seeking fast, 1 when the user is not
     * @return true if it has to be asked again soon
     */
    fun update(target: Int, stride: Int, now: Long, hasFrame: (Int) -> Boolean): Boolean {
        val nearest = (0 until stride).firstNotNullOfOrNull { step -> listOf(target - step, target + step).firstOrNull(hasFrame) }
        if (nearest == null) {
            if (number < 0) return false
            if (missingSince == 0L) missingSince = now
            if (now - missingSince >= DIM_MS) clear() else isDim = true
            return number >= 0
        }
        missingSince = 0L
        isDim = false
        if (nearest == number) return false
        if (number >= 0 && stride > 1 && now - changedAt < CALM_MS) return true
        number = nearest
        changedAt = now
        return false
    }

    private companion object {
        const val CALM_MS = 330L
        const val DIM_MS = 400L
    }
}
