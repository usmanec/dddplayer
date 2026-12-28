package top.rootu.dddplayer.logic

/**
 * Придерживает ускорение, когда декодер не успевает даже опорные кадры (H.264 4K60 на 2x у S905X4): выкинуть больше
 * нечего, и видео либо отставало бы от звука, либо перескакивало на ключевой кадр, теряя секунды сцены.
 * Отстает - скорость ниже, не отстает [CALM_MS] - понемногу обратно к выбранной. Ниже 1x не опускается.
 */
class SpeedGovernor {
    private var requested = 1f
    private var factor = 1f
    private var windowStartMs = -1L
    private var lateSumMs = 0L
    private var frames = 0
    private var calmSinceMs = -1L

    /** Скорость сейчас ниже выбранной. */
    val isHolding: Boolean get() = factor < 1f

    /** Старт или перемотка: скорость сохраняется, отставание считается заново. */
    fun onPositionReset() {
        windowStartMs = -1
        calmSinceMs = -1
    }

    /**
     * Показан кадр.
     * @param lateMs на сколько он опоздал (отрицательное - рано)
     * @param active декодируются только опорные кадры; иначе есть что выкинуть, и скорость только возвращается
     * @return новая скорость или null, если менять не надо
     */
    fun onFrame(requested: Float, lateMs: Long, nowMs: Long, active: Boolean): Float? {
        if (requested != this.requested) {
            // Выбранную скорость плееру уже поставили
            this.requested = requested
            factor = 1f
            onPositionReset()
        }
        if (requested <= 1f) return null
        if (windowStartMs < 0) {
            windowStartMs = nowMs
            lateSumMs = 0
            frames = 0
        }
        lateSumMs += lateMs
        frames++
        if (nowMs - windowStartMs < WINDOW_MS) return null
        val late = lateSumMs / frames
        windowStartMs = -1
        if (late > CALM_LATE_MS) calmSinceMs = -1 else if (calmSinceMs < 0) calmSinceMs = nowMs
        val next = when {
            active && late > LATE_MS -> maxOf(factor - if (late > VERY_LATE_MS) 2 * DOWN else DOWN, 1f / requested)
            factor < 1f && calmSinceMs >= 0 && nowMs - calmSinceMs >= CALM_MS -> {
                calmSinceMs = nowMs
                minOf(factor + UP, 1f)
            }
            else -> factor
        }
        if (next == factor) return null
        factor = next
        return requested * factor
    }

    private companion object {
        const val WINDOW_MS = 500L
        const val LATE_MS = 60L
        const val VERY_LATE_MS = 150L
        const val CALM_LATE_MS = 20L
        const val CALM_MS = 3000L
        const val DOWN = 0.06f
        const val UP = 0.03f
    }
}
