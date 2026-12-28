package top.rootu.dddplayer.logic

import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Плавное видео на ускорении: 60 к/с на 2x - это 120 декодированных кадров в секунду, слабые
 * ТВ-боксы (Amlogic S905X4) не успевают и сбрасывают кадры пачками. Ограничиваем частоту
 * кадров на экране, разрешение не трогаем. Включается и ужесточается только когда плеер теряет
 * кадры ([DropDetector]): легкие файлы, которые бокс тянет, остаются на 60 к/с.
 */
object HighSpeedFrameLogic {

    /**
     * Ступени ограничения. Экран 60 Гц больше 60 к/с не покажет, но без ограничения декодер на 2x разбирает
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
     * Ступень ограничения из [CAP_LEVELS]. На ускорении сразу 60: экран 60 Гц больше не покажет, а декодеру
     * легче. На 1x и медленнее сначала без ограничения, ступень - вдвое реже, но не ниже [MIN_FPS]: показ через
     * кадр ровный, а 45 из 60 дергались бы; фильмы 24-30 к/с не трогаем.
     * Каждый раз, когда за окно [WINDOW_MS] выброшено [DROPS] кадров и больше, опускается на следующую.
     * С ограничением сбросов нет, поэтому обратно (до 60) поднимаемся пробой: через [PROBE_MIN_MS] на ступень
     * выше. Пошли сбросы - сразу назад, а следующая проба вдвое позже (до [PROBE_MAX_MS]); продержались
     * [PROBE_OK_MS] - ступень остается.
     * Первые [GRACE_MS] после старта, перемотки или смены скорости сбросы не считаются: там они бывают
     * и на легких файлах. После смены ступени - [SETTLE_MS]: декодер еще дорабатывает старую очередь,
     * и без паузы ступени проскакивались бы.
     */
    class DropDetector {
        private var speed = 1f
        private var level = 0
        private var windowStartMs = -1L
        private var windowStartDrops = 0
        private var graceUntilMs = -1L
        private var probeDelayMs = PROBE_MIN_MS
        private var nextProbeMs = Long.MAX_VALUE
        private var probeStartMs = -1L

        /** Старт или перемотка: ступень сохраняется, сбросы снова не считаются [GRACE_MS]. */
        fun onPositionReset(nowMs: Long) {
            windowStartMs = -1
            graceUntilMs = nowMs + GRACE_MS
        }

        /**
         * @param frameRate частота видео; 0 - неизвестна (на 1x тогда без ограничения)
         * @return предел к/с на экране, 0 - без ограничения
         */
        fun capFps(speed: Float, nowMs: Long, droppedTotal: Int, frameRate: Float): Float {
            if (speed != this.speed) {
                this.speed = speed
                level = 0
                probeDelayMs = PROBE_MIN_MS
                nextProbeMs = Long.MAX_VALUE
                probeStartMs = -1
                onPositionReset(nowMs)
            }
            // Ступень могла остаться от ролика 120 к/с: для 60 к/с она слишком низкая
            while (speed <= 1f && level > 1 && frameRate > 0f && frameRate * speed / (1 shl level) < MIN_FPS) level--
            if (nowMs < graceUntilMs) return cap(frameRate * speed)
            if (windowStartMs < 0 || nowMs - windowStartMs > WINDOW_MS) startWindow(nowMs, droppedTotal)

            if (droppedTotal - windowStartDrops >= DROPS) {
                if (probeStartMs >= 0) {
                    // Проба не удалась
                    probeStartMs = -1
                    probeDelayMs = minOf(probeDelayMs * 2, PROBE_MAX_MS)
                }
                if (canStepDown(frameRate * speed)) level++
                nextProbeMs = nowMs + probeDelayMs
                // Новая ступень оценивается с чистого окна после паузы
                windowStartMs = -1
                graceUntilMs = nowMs + SETTLE_MS
            } else if (probeStartMs >= 0 && nowMs - probeStartMs >= PROBE_OK_MS) {
                probeStartMs = -1
                probeDelayMs = PROBE_MIN_MS
                nextProbeMs = if (level == 0) Long.MAX_VALUE else nowMs + probeDelayMs
            } else if (level > 0 && probeStartMs < 0 && nowMs >= nextProbeMs) {
                level--
                probeStartMs = nowMs
                startWindow(nowMs, droppedTotal)
            }
            return cap(frameRate * speed)
        }

        private fun startWindow(nowMs: Long, droppedTotal: Int) {
            windowStartMs = nowMs
            windowStartDrops = droppedTotal
        }

        private fun canStepDown(fullFps: Float): Boolean =
            if (speed > 1f) level < CAP_LEVELS.size - 1 else fullFps / (2 shl level) >= MIN_FPS

        private fun cap(fullFps: Float): Float {
            if (speed > 1f) return CAP_LEVELS[level]
            // Ступень могла остаться от другого видео: фильм 24-30 к/с после ролика 60 к/с не режем
            val fps = fullFps / (1 shl level)
            return if (level > 0 && fps >= MIN_FPS) fps else 0f
        }

        private companion object {
            const val GRACE_MS = 5000L
            const val SETTLE_MS = 2000L
            const val WINDOW_MS = 2000L
            const val DROPS = 10
            const val MIN_FPS = 20f
            const val PROBE_MIN_MS = 30_000L
            const val PROBE_MAX_MS = 120_000L
            const val PROBE_OK_MS = 10_000L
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
