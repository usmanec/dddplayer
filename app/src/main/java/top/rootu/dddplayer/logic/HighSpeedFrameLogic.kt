package top.rootu.dddplayer.logic

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Плавное видео на ускорении: 60 к/с на 2x - это 120 декодированных кадров в секунду, слабые
 * ТВ-боксы (Amlogic S905X4) не успевают и сбрасывают кадры пачками. Ограничиваем частоту
 * кадров на экране, разрешение не трогаем. Включается и ужесточается только когда плеер теряет
 * кадры ([DropDetector]): легкие файлы, которые бокс тянет, остаются на 60 к/с.
 */
object HighSpeedFrameLogic {

    /**
     * Ступени ограничения, когда частота видео неизвестна; 60 - первая на ускорении всегда. Экран 60 Гц больше 60 к/с не покажет, но без ограничения декодер на 2x разбирает
     * все 120: на 60 у H.264 лишние кадры отбрасываются до декодера, нагрузка вдвое меньше, на экране то же.
     */
    val CAP_LEVELS = floatArrayOf(60f, 45f, 30f, 24f)

    /**
     * Бюджет декодирования: доля кадров, которую успеваем декодировать, копится покадрово
     * (в порядке декодирования). Сверх бюджета выкидываются только неопорные кадры. Для AV1: там по сетке
     * [ShowGrid] декодеру оставалось больше работы (4K на 2x: 30-37 к/с против 60).
     */
    class DecodeBudget {
        private var budget = 0f

        /** @return true - кадр можно не декодировать */
        fun shouldSkip(speed: Float, frameRate: Float, maxFps: Float, isKeyFrame: Boolean, isNonReference: () -> Boolean): Boolean {
            if (frameRate <= 0f) {
                budget = 0f
                return false
            }
            // Без ограничения сверху: на 1 и выше кадр всегда декодируется, остаток переносится
            budget += maxFps / (frameRate * speed)
            if (budget >= 1f || isKeyFrame || !isNonReference()) {
                budget = maxOf(budget - 1f, -1f)
                return false
            }
            return true
        }
    }

    /**
     * Ровная сетка показа ([maxFps] на экране): на каждый шаг один кадр. Такие кадры декодируем, остальные неопорные
     * пропускаем. Для H.264 и HEVC: [DecodeBudget] выкидывал соседние с опорными кадры подряд, и показ шел
     * неровно (H.264 на 60: 40 к/с вместо 60, HEVC 4K на 45: 23 к/с).
     * Отсчет от первого кадра после старта или перемотки. При показе через кадр сетка переезжает на
     * опорные кадры: они декодируются всегда, и стоя мимо них она не дала бы декодеру никакой экономии.
     */
    class ShowGrid {
        private var anchorUs: Long? = null
        private var missedReferences = 0
        private var movedAtUs = Long.MIN_VALUE

        fun reset() {
            anchorUs = null
            missedReferences = 0
            movedAtUs = Long.MIN_VALUE
        }

        /** Частота кадров неизвестна - true (ничего не пропускаем). */
        fun contains(ptsUs: Long, speed: Float, maxFps: Float, frameRate: Float): Boolean {
            val anchor = anchorUs ?: ptsUs.also { anchorUs = it }
            if (frameRate <= 0f) return true
            // Дробные: на округленном до микросекунды шаге сетка за четверть часа уползает на полкадра
            val slotUs = 1_000_000.0 * speed / maxFps
            val frameUs = 1_000_000.0 / frameRate
            if (slotUs <= frameUs * 1.001) return true
            // 0.625, а не полкадра: на 1.25x и 1.5x кадры стоят точно на половинах и четвертях, а метки MKV дрожат на 1 мс
            return (ptsUs - anchor + 0.625 * frameUs).mod(slotUs) < frameUs
        }

        /**
         * Опорный кадр на входе декодера. Одиночные промахи обычны (IBBP), три подряд - сетка стоит мимо.
         * При шаге в 3 кадра и больше промахи подряд обычны на любой сетке, поэтому ее не трогаем.
         */
        fun onReference(ptsUs: Long, speed: Float, maxFps: Float, frameRate: Float) {
            if (anchorUs == null) anchorUs = ptsUs
            if (abs(frameRate * speed / maxFps - 2f) >= WHOLE_STEP) return
            if (contains(ptsUs, speed, maxFps, frameRate)) {
                missedReferences = 0
            } else if (++missedReferences >= 3) {
                anchorUs = ptsUs
                missedReferences = 0
            }
        }

        /**
         * Кадр попал на то же обновление экрана, что и предыдущий, и не показан. При шаге меньше двух кадров сдвигаем
         * сетку так, чтобы пропускала именно его: без этого 60 к/с на 1.25x давали 45, 50 или 60 - как повезет
         * с началом. Не чаще раза в секунду: на экране 50 Гц такие совпадения будут всегда.
         */
        fun onSameRefresh(ptsUs: Long, speed: Float, maxFps: Float, frameRate: Float) {
            if (maxFps <= 0f || !isFractionalStep(speed, maxFps, frameRate)) return
            if (movedAtUs != Long.MIN_VALUE && ptsUs - movedAtUs in 0..1_000_000) return
            val step = (frameRate * speed / maxFps).toDouble()
            val skipped = (1..MAX_SKIPPED_INDEX).firstOrNull { (it + 0.625).mod(step) >= 1 } ?: return
            anchorUs = ptsUs - (skipped * 1_000_000.0 / frameRate).toLong()
            movedAtUs = ptsUs
        }

        /**
         * Пропустить кадр на выходе: слишком близко к предыдущему показанному. 0.9 - запас на дрожание меток.
         * Когда шаг меньше двух кадров, кадры на сетке показываем и ближе: по одному расстоянию
         * 60 к/с на 1.25x (75 на экране) превращались в 37 вместо 60. На больших шагах расстояние ровнее сетки.
         */
        fun shouldSkipOutput(speed: Float, maxFps: Float, frameRate: Float, lastShownPtsUs: Long?, ptsUs: Long): Boolean {
            if (lastShownPtsUs == null) return false
            val gapUs = ptsUs - lastShownPtsUs
            if (gapUs < 0 || gapUs >= 0.9f * 1_000_000 * speed / maxFps) return false
            return !isFractionalStep(speed, maxFps, frameRate) || !contains(ptsUs, speed, maxFps, frameRate)
        }

        /** Шаг от одного до двух кадров; при неизвестной частоте - нет. */
        private fun isFractionalStep(speed: Float, maxFps: Float, frameRate: Float): Boolean =
            frameRate * speed / maxFps in 1f + WHOLE_STEP..2f - WHOLE_STEP

        private companion object {
            const val MAX_SKIPPED_INDEX = 20

            /** На столько кадров шаг может отличаться от целого (59.94 вместо 60) */
            const val WHOLE_STEP = 0.05f
        }
    }

    /**
     * Догоняет звук, когда декодер не успевает и опорные кадры: отстали, а ключевой кадр вот-вот должен быть на экране -
     * пропускаем хвост перед ним. Media3 делает это сам, но поздно (отстав на 500 мс и уже пройдя ключевой) и со сбросом
     * декодера, что стоит еще кадров.
     */
    class CatchUp {
        private var lateUs = 0L
        private var skipped = false
        private var discardBeforeUs: Long? = null

        fun reset() {
            lateUs = 0
            skipped = false
            discardBeforeUs = null
        }

        /** Показан кадр, опоздавший на [lateUs] (по меткам видео). */
        fun onShown(lateUs: Long) {
            this.lateUs = lateUs
        }

        /** До какого места видео искать ключевой кадр, null - не отстали. */
        fun targetUs(positionUs: Long, speed: Float): Long? =
            if (lateUs > LATE_US * speed) positionUs + (DECODE_AHEAD_US * speed).toLong() else null

        /** Очередь перешла к ключевому кадру. */
        fun onSkipped() {
            skipped = true
            lateUs = 0
        }

        /** Кадр не декодировать: он показывается раньше ключевого, к которому перешли, и ссылается на пропущенные. */
        fun shouldDiscard(ptsUs: Long, isKeyFrame: Boolean): Boolean {
            if (isKeyFrame) {
                discardBeforeUs = ptsUs.takeIf { skipped }
                skipped = false
            }
            return discardBeforeUs?.let { ptsUs < it } == true
        }

        private companion object {
            const val LATE_US = 60_000L

            /** Столько ключевой кадр идет от очереди до экрана: перед ним в декодере еще около десятка (замер на S905X4) */
            const val DECODE_AHEAD_US = 300_000L
        }
    }

    /** Ступени, с которых начинать такие видео: по виду видео и числу кадров в секунду на экране без ограничения. */
    interface LevelMemory {
        fun recall(kind: String, fps: Int): Int
        fun remember(kind: String, fps: Int, level: Int)
    }

    /**
     * Ступень ограничения. На ускорении сразу 60: экран 60 Гц больше не покажет, а декодеру легче; на 1x и
     * медленнее сначала без ограничения. Ниже - каждый второй кадр, третий и так далее, но не реже [MIN_FPS]: такой
     * показ ровный, а 45 из 60 дергались бы. Фильмы 24-30 к/с на 1x поэтому не трогаем. Частота неизвестна -
     * ступени [CAP_LEVELS] (на 1x без ограничения).
     *
     * Опускаемся, когда [BAD_WINDOWS] окна [WINDOW_MS] подряд выброшено [DROPS] кадров и больше: один рывок, даже на границе двух окон,
     * (сборка мусора, фоновая работа бокса) не повод полминуты показывать половину кадров. Первые [GRACE_MS] после
     * старта, перемотки или смены скорости сбросы не считаются: 4K на S905X4 в это время дергается и там, где
     * дальше идет ровно. Если за окно выброшено [COLLAPSE_DROPS] и больше, декодер не тянет совсем (4K60 на 2x):
     * опускаемся сразу на две ступени, не дожидаясь. Сбросы при этом должны идти хотя бы [COLLAPSE_MS]: после одной
     * заминки Media3 перескакивает на ключевой кадр и записывает в сбросы сразу всё до него.
     * Последняя ступень, [onlyReferences]: декодируются одни опорные кадры и показываются даже с опозданием.
     * Когда декодер медленнее и их (H.264 4K60 на 2x: 50 в секунду, S905X4 успевает около 40), плеер иначе выбрасывал
     * каждый опоздавший, и на экран попадало 7-9 к/с. Отставание снимается перед ключевыми кадрами, см. PlayerVideoRenderer.
     * С ограничением сбросов нет, поэтому обратно поднимаемся пробой: через [PROBE_MIN_MS] на ступень
     * выше. Пошли сбросы - сразу назад, а следующая проба вдвое позже (до [PROBE_MAX_MS]); продержались
     * [PROBE_OK_MS] - ступень остается.
     * После смены ступени - [SETTLE_MS] (после завала [COLLAPSE_MS]): декодер еще дорабатывает старую очередь, и без паузы ступени проскакивались бы.
     *
     * Ступень, на которую упали после завала, запоминается ([memory]): следующее такое видео начинается сразу с нее, без
     * рывков первых секунд, а выше поднимается теми же пробами. На старте нужен запас: 4K60 на 2x шло и на ступени выше, но
     * начатое с нее захлебывалось. Поэтому же держим запас в одну ступень: поднялись пробой - запомненное поднимаем следом.
     * Завал посреди видео ([START_MS]) о старте ничего не говорит, а одиночный мог быть случайным (переключились с 4K, и
     * приставка еще освобождала декодер): он записывается с минусом и действует, если повторился при следующем старте.
     */
    class DropDetector(private val memory: LevelMemory? = null) {
        private var speed = 1f
        private var level = 0
        private var windowStartMs = -1L
        private var windowStartDrops = 0
        private var badWindows = 0
        private var lastDropped = 0
        private var firstDropMs = -1L
        private var graceUntilMs = -1L
        private var settleUntilMs = -1L
        private var probeDelayMs = PROBE_MIN_MS
        private var nextProbeMs = Long.MAX_VALUE
        private var probeStartMs = -1L

        /** Для какого видео ступень уже взята из [memory] и когда. */
        private var kind: String? = null
        private var kindFps = 0
        private var recalledMs = 0L
        private var isStarting = false
        private var knownAtStart = 0
        private var pausedAtMs = -1L

        /** Декодировать только опорные кадры и показывать опоздавшие, предел частоты тогда 60. */
        var onlyReferences = false
            private set

        /** Старт или перемотка: ступень сохраняется, сбросы снова не считаются [GRACE_MS]. */
        fun onPositionReset(nowMs: Long) {
            // Отсчитанное заново уже считается от этого времени
            if (pausedAtMs >= 0) {
                onResumed(nowMs)
                pausedAtMs = nowMs
            }
            windowStartMs = -1
            badWindows = 0
            graceUntilMs = nowMs + GRACE_MS
            // Рывки после перемотки пробу не проваливают: она начнется заново
            if (probeStartMs >= 0) probeStartMs = graceUntilMs
        }

        /** Другая скорость или другое видео: ступени заново. */
        fun reset(nowMs: Long) {
            level = 0
            onlyReferences = false
            probeDelayMs = PROBE_MIN_MS
            nextProbeMs = Long.MAX_VALUE
            probeStartMs = -1
            settleUntilMs = -1
            kind = null
            onPositionReset(nowMs)
        }

        fun onPaused(nowMs: Long) {
            pausedAtMs = nowMs
        }

        /** Воспроизведение стояло: проба за это время ничего не доказала. */
        fun onResumed(nowMs: Long) {
            if (pausedAtMs < 0) return
            val pausedMs = nowMs - pausedAtMs
            pausedAtMs = -1
            if (nextProbeMs != Long.MAX_VALUE) nextProbeMs += pausedMs
            if (probeStartMs >= 0) probeStartMs += pausedMs
            recalledMs += pausedMs
            windowStartMs = -1
        }

        private fun recall(nowMs: Long, fullFps: Float, kind: String) {
            this.kind = kind
            kindFps = fullFps.roundToInt()
            recalledMs = nowMs
            isStarting = true
            val known = memory?.recall(kind, kindFps) ?: 0
            knownAtStart = known
            if (known <= level || !exists(known, fullFps)) return
            level = known
            onlyReferences = cap(level, fullFps) == null
            // Запомненное могло устареть: первая проба скоро и с последней ступени
            nextProbeMs = nowMs + probeDelayMs
        }

        /** С последней ступени потери видны сразу, пробуем реже. */
        private fun probeDelay(): Long = if (onlyReferences) PROBE_MAX_MS else probeDelayMs

        /**
         * @param frameRate частота видео; 0 - неизвестна (на 1x тогда без ограничения)
         * @param kind формат и размер видео; null - еще неизвестны
         * @param isPlaying на паузе ступень не меняется
         * @return предел к/с на экране, 0 - без ограничения
         */
        fun capFps(
            speed: Float, nowMs: Long, droppedTotal: Int, frameRate: Float, kind: String? = "", isPlaying: Boolean = true
        ): Float {
            if (speed != this.speed) {
                this.speed = speed
                reset(nowMs)
            }
            val fullFps = frameRate * speed
            // Оценка частоты по меткам немного дрожит, это не другое видео
            if (kind != null && fullFps > 0f && (kind != this.kind || abs(fullFps - kindFps) > kindFps * 0.1f)) {
                if (this.kind != null) reset(nowMs)
                recall(nowMs, fullFps, kind)
            }
            // Ступень могла остаться от прошлого видео, где кадров в секунду больше
            if (fullFps > 0f) while (level > 0 && !(cap(level, fullFps) != null || onlyReferences && exists(level, fullFps))) level--
            if (isPlaying) update(nowMs, droppedTotal, fullFps)
            onlyReferences = level > 0 && cap(level, fullFps) == null && exists(level, fullFps)
            return if (onlyReferences) CAP_LEVELS[0] else cap(level, fullFps) ?: 0f
        }

        private fun update(nowMs: Long, droppedTotal: Int, fullFps: Float) {
            if (nowMs < settleUntilMs) return
            if (windowStartMs < 0) startWindow(nowMs, droppedTotal)
            if (isStarting && nowMs - recalledMs >= START_MS) {
                isStarting = false
                // Начали без запаса и не захлебнулись
                if (knownAtStart < 0) kind?.let { if (memory?.recall(it, kindFps) == knownAtStart) memory.remember(it, kindFps, 0) }
            }
            val drops = droppedTotal - windowStartDrops
            val dropping = droppedTotal > lastDropped
            lastDropped = droppedTotal
            if (dropping && firstDropMs < 0) firstDropMs = nowMs
            val probing = probeStartMs >= 0
            when {
                dropping && drops >= COLLAPSE_DROPS && nowMs - firstDropMs >= COLLAPSE_MS -> stepDown(2, nowMs, fullFps)
                probing && drops >= DROPS && nowMs >= probeStartMs -> stepDown(1, nowMs, fullFps)
                probing && nowMs - probeStartMs >= PROBE_OK_MS -> {
                    probeStartMs = -1
                    kind?.let {
                        val start = if (level == 0) 0 else level + 1
                        if ((memory?.recall(it, kindFps) ?: 0) > start) memory?.remember(it, kindFps, start)
                    }
                    probeDelayMs = PROBE_MIN_MS
                    nextProbeMs = if (level == 0) Long.MAX_VALUE else nowMs + probeDelay()
                }
                !probing && level > 0 && nowMs >= maxOf(nextProbeMs, graceUntilMs) -> {
                    level--
                    probeStartMs = nowMs
                    badWindows = 0
                    startWindow(nowMs, droppedTotal)
                }
                nowMs - windowStartMs >= WINDOW_MS -> {
                    badWindows = if (drops >= DROPS && nowMs >= graceUntilMs) badWindows + 1 else 0
                    startWindow(nowMs, droppedTotal)
                    if (badWindows >= BAD_WINDOWS) stepDown(1, nowMs, fullFps)
                }
            }
        }

        private fun stepDown(steps: Int, nowMs: Long, fullFps: Float) {
            if (probeStartMs >= 0) {
                // Проба не удалась
                probeStartMs = -1
                probeDelayMs = minOf(probeDelayMs * 2, PROBE_MAX_MS)
            }
            repeat(steps) { if (exists(level + 1, fullFps)) level++ }
            if (steps > 1 && isStarting) kind?.let { memory?.remember(it, kindFps, if (knownAtStart != 0) level else -level) }
            onlyReferences = level > 0 && cap(level, fullFps) == null
            nextProbeMs = nowMs + probeDelay()
            // Новая ступень оценивается с чистого окна после паузы
            windowStartMs = -1
            badWindows = 0
            settleUntilMs = nowMs + if (steps > 1) COLLAPSE_MS else SETTLE_MS
        }

        private fun startWindow(nowMs: Long, droppedTotal: Int) {
            windowStartMs = nowMs
            windowStartDrops = droppedTotal
            lastDropped = droppedTotal
            firstDropMs = -1
        }

        /** Ступень с пределом или следующая за последней такой - одни опорные. Фильмам 24-30 к/с на 1x она не положена. */
        private fun exists(level: Int, fullFps: Float): Boolean =
            cap(level, fullFps) != null || level > 1 && cap(level - 1, fullFps) != null

        /** @param fullFps кадров в секунду на экране без ограничения. @return null - такой ступени нет */
        private fun cap(level: Int, fullFps: Float): Float? {
            if (level == 0) return if (speed > 1f) CAP_LEVELS[0] else 0f
            if (fullFps <= 0f) return if (speed > 1f) CAP_LEVELS.getOrNull(level) else null
            // На ускорении первая ступень - уже ниже 60
            var every = 2
            while (speed > 1f && fullFps / every > CAP_LEVELS[0] * 0.95f) every++
            return (fullFps / (every + level - 1)).takeIf { it >= MIN_FPS }
        }

        private companion object {
            const val GRACE_MS = 10_000L
            const val SETTLE_MS = 2000L
            const val WINDOW_MS = 2000L
            const val DROPS = 10
            const val BAD_WINDOWS = 3
            const val COLLAPSE_DROPS = 80
            const val COLLAPSE_MS = 1000L
            const val MIN_FPS = 22f
            const val PROBE_MIN_MS = 30_000L
            const val PROBE_MAX_MS = 120_000L
            const val PROBE_OK_MS = 10_000L
            const val START_MS = 20_000L
        }
    }

    /**
     * Частота кадров по меткам входных буферов, когда контейнер ее не указал (MKV без DefaultDuration).
     * Метки идут в порядке декодирования (B-кадры): пачку из [BATCH] сортируем и берем средний промежуток без
     * дыр на краях пачки. Близкое к обычной частоте округляем до нее: от дрожания оценки сбивалась бы сетка показа.
     */
    class FrameRateEstimator {
        var fps = 0f
            private set
        private var count = 0
        private val times = LongArray(BATCH)

        fun onInput(timeUs: Long) {
            times[count++] = timeUs
            if (count < BATCH) return
            count = 0
            times.sort()
            val gaps = LongArray(BATCH - 1) { times[it + 1] - times[it] }.filter { it > 0 }.sorted()
            if (gaps.isEmpty()) return
            val usual = gaps.filter { it < gaps[gaps.size / 2] * 1.5 }
            // Больше 0.1 с между кадрами - не видео, а чушь после перемотки
            if (usual.average() > 100_000) return
            val measured = (1_000_000 / usual.average()).toFloat()
            fps = USUAL_FPS.firstOrNull { abs(it - measured) < it * 0.015f } ?: measured
        }

        private companion object {
            const val BATCH = 60
            val USUAL_FPS = floatArrayOf(24f, 25f, 30f, 48f, 50f, 60f, 120f)
        }
    }

    /** Данные сэмпла в Annex-B (стартовые коды, экстракторы Media3 переводят в него). Смотрим первый слайс (тип 1 или 5). */
    fun isNonReferenceAvcFrame(data: ByteBuffer, end: Int): Boolean {
        val i = firstNal(data, end) { val type = it and 0x1F; type == 1 || type == 5 }
        return i >= 0 && (data.get(i).toInt() and 0x60) == 0
    }

    /** Первый слайс HEVC (VCL, тип до 31): (тип NAL shl 8) or TemporalId, -1 - не найден. */
    fun hevcSliceHeader(data: ByteBuffer, end: Int): Int {
        val i = firstNal(data, end) { (it shr 1) and 0x3F < 32 }
        if (i < 0 || i + 1 >= end) return -1
        val type = (data.get(i).toInt() shr 1) and 0x3F
        val temporalId = (data.get(i + 1).toInt() and 0x07) - 1
        return (type shl 8) or (temporalId and 0xFF)
    }

    /**
     * Неопорный кадр HEVC (как NalUnitUtil в Media3): тип "_N" (TRAIL_N, TSA_N, RADL_N, RASL_N... - четные до 14)
     * на верхнем временном слое. Такие кадры x265 дает для "листовых" B-кадров.
     */
    fun isNonReferenceHevc(header: Int, maxTemporalId: Int): Boolean {
        val type = header shr 8
        return type <= 14 && type % 2 == 0 && (header and 0xFF) == maxTemporalId
    }

    /** Индекс заголовка первого NAL после стартового кода, для которого [match] истинно; -1 - нет. */
    private inline fun firstNal(data: ByteBuffer, end: Int, match: (Int) -> Boolean): Int {
        var zeros = 0
        for (i in 0 until end) {
            val b = data.get(i).toInt() and 0xFF
            if (b == 0) {
                zeros++
                continue
            }
            if (b == 1 && zeros >= 2 && i + 1 < end && match(data.get(i + 1).toInt() and 0xFF)) return i + 1
            zeros = 0
        }
        return -1
    }
}
