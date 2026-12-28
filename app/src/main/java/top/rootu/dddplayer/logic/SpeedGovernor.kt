package top.rootu.dddplayer.logic

/**
 * Придерживает ускорение, когда декодер не успевает даже опорные кадры (H.264 4K60 на 2x у S905X4): выкинуть больше
 * нечего, и видео либо отставало бы от звука, либо перескакивало на ключевой кадр, теряя секунды сцены.
 * Отстает и не догоняет - скорость ниже, не отстает - обратно к выбранной: быстро почти до той, на которой
 * отстал ([failed]), дальше понемногу. Ниже 1x не опускается.
 */
class SpeedGovernor {
    private var requested = 1f
    private var factor = 1f
    private var windowStartMs = -1L
    private var lateSumMs = 0L
    private var frames = 0
    private var calmSinceMs = -1L
    private var lastLateMs = 0L
    private var failed = 1f
    private var slowing = false

    /** Скорость сейчас ниже выбранной. */
    val isHolding: Boolean get() = factor < 1f

    /** Другое видео или рендерер выключен. @return выбранная скорость, если ее надо вернуть плееру */
    fun release(): Float? {
        val held = isHolding
        factor = 1f
        failed = 1f
        slowing = false
        onPositionReset()
        return requested.takeIf { held }
    }

    /** Старт или перемотка: скорость сохраняется, отставание считается заново. */
    fun onPositionReset() {
        windowStartMs = -1
        calmSinceMs = -1
        lastLateMs = 0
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
            release()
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
        // Новая скорость слышна не сразу (звук уже в буфере), и отставание уходит постепенно: пока уходит, ниже не надо
        val catchingUp = late < lastLateMs - CATCH_UP_MS
        lastLateMs = late
        val nearFailed = factor > failed - NEAR
        val next = when {
            active && late > LATE_MS && !catchingUp -> {
                // Глубже MAX_DROP за раз - только если и там не догоняет: иначе скорость заметно качается
                if (!slowing || factor <= failed - MAX_DROP) failed = factor
                slowing = true
                maxOf(factor - if (late > VERY_LATE_MS) 2 * DOWN else DOWN, failed - MAX_DROP, 1f / requested)
            }
            factor < 1f && calmSinceMs >= 0 && nowMs - calmSinceMs >= (if (nearFailed) CALM_MS else FAST_CALM_MS) -> {
                calmSinceMs = nowMs
                slowing = false
                minOf(factor + if (nearFailed) UP else FAST_UP, 1f)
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
        const val CALM_MS = 6000L
        const val DOWN = 0.06f
        const val MAX_DROP = 0.24f
        const val UP = 0.03f
        const val CATCH_UP_MS = 30L
        const val NEAR = 0.12f
        const val FAST_CALM_MS = 500L
        const val FAST_UP = 0.06f
    }
}
