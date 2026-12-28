package top.rootu.dddplayer.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class HighSpeedFrameLogicTest {

    private fun avc(vararg bytes: Int): ByteBuffer = ByteBuffer.wrap(ByteArray(bytes.size) { bytes[it].toByte() })

    @Test
    fun `non reference slice after SEI`() {
        // SEI (0x06), затем слайс с nal_ref_idc = 0 (0x01)
        val data = avc(0, 0, 0, 1, 0x06, 0x05, 0x80, 0, 0, 1, 0x01, 0x9A)
        assertTrue(HighSpeedFrameLogic.isNonReferenceAvcFrame(data, data.limit()))
    }

    @Test
    fun `reference slice and IDR are kept`() {
        val ref = avc(0, 0, 0, 1, 0x41, 0x9A)
        val idr = avc(0, 0, 1, 0x65, 0x88)
        assertFalse(HighSpeedFrameLogic.isNonReferenceAvcFrame(ref, ref.limit()))
        assertFalse(HighSpeedFrameLogic.isNonReferenceAvcFrame(idr, idr.limit()))
    }

    @Test
    fun `output capped also at 1x`() {
        // 60 к/с на 2x: кадры через 16.7 мс, порог 40 мс - показываем каждый третий
        assertTrue(HighSpeedFrameLogic.ShowGrid().shouldSkipOutput(2f, 45f, 0f, 0, 16_667))
        assertFalse(HighSpeedFrameLogic.ShowGrid().shouldSkipOutput(2f, 45f, 0f, 0, 50_000))
        assertTrue(HighSpeedFrameLogic.ShowGrid().shouldSkipOutput(1f, 45f, 0f, 0, 16_667))
        assertFalse(HighSpeedFrameLogic.ShowGrid().shouldSkipOutput(1f, 60f, 0f, 0, 16_667))
        assertFalse(HighSpeedFrameLogic.ShowGrid().shouldSkipOutput(2f, 45f, 0f, null, 16_667))
        // 25 к/с на 2x (50 на экране) не режем
        assertFalse(HighSpeedFrameLogic.ShowGrid().shouldSkipOutput(2f, 45f, 0f, 0, 40_000))
    }

    @Test
    fun `decode budget keeps about 45 fps`() {
        val budget = HighSpeedFrameLogic.DecodeBudget()
        // 60 к/с на 2x, все кадры неопорные: декодируем 45 из 120
        val decoded = (0 until 1200).count { !budget.shouldSkip(2f, 60f, 45f, false) { true } }
        assertEquals(450f, decoded.toFloat(), 2f)
        // На 1x с пределом выше частоты видео ничего не выкидываем
        assertFalse(HighSpeedFrameLogic.DecodeBudget().shouldSkip(1f, 30f, 45f, false) { true })
    }

    @Test
    fun `show grid keeps evenly spaced frames`() {
        fun onGrid(fps: Float, speed: Float, cap: Float): List<Int> =
            HighSpeedFrameLogic.ShowGrid().let { grid -> (0 until 1200).filter { grid.contains((it * 1_000_000L / fps).toLong(), speed, cap, fps) } }
        // 60 к/с на 2x, предел 60: каждый второй кадр
        val at60 = onGrid(60f, 2f, 60f)
        assertEquals(600, at60.size)
        assertTrue(at60.zipWithNext().all { (a, b) -> b - a == 2 })
        // Предел 45: около 45 из 120, шаг 2-3 кадра
        val at45 = onGrid(60f, 2f, 45f)
        assertEquals(450f, at45.size.toFloat(), 5f)
        assertTrue(at45.zipWithNext().all { (a, b) -> b - a in 2..3 })
        // 30 к/с на 2x (60 на экране) и 1x - не режем
        assertEquals(1200, onGrid(30f, 2f, 60f).size)
        // Частота неизвестна - не режем
        assertTrue(HighSpeedFrameLogic.ShowGrid().contains(12_345, 2f, 60f, 0f))
    }

    @Test
    fun `frame rate estimated from decode order timestamps`() {
        val estimator = HighSpeedFrameLogic.FrameRateEstimator()
        // 60 к/с, пары кадров переставлены как при B-кадрах
        (0 until 120).forEach { i -> estimator.onInput(((i xor 1) * 16_667).toLong()) }
        assertEquals(60f, estimator.fps, 1f)
        // Перемотка внутри пачки не портит оценку
        (0 until 60).forEach { i -> estimator.onInput(if (i == 30) 900_000_000L else (i * 16_667).toLong()) }
        assertEquals(60f, estimator.fps, 1f)
    }

    @Test
    fun `cap starts at 60 and steps down on drops`() {
        val detector = HighSpeedFrameLogic.DropDetector()
        // На 1x без ограничения
        assertEquals(0f, detector.capFps(1f, 0, 0, 60f))
        // На ускорении сразу 60; сбросы на старте (первые 5 с) не считаются
        assertEquals(60f, detector.capFps(2f, 0, 0, 60f))
        assertEquals(60f, detector.capFps(2f, 4000, 15, 60f))
        // Редкие сбросы (2 за окно) - остаемся на 60
        assertEquals(60f, detector.capFps(2f, 5000, 15, 60f))
        assertEquals(60f, detector.capFps(2f, 5500, 17, 60f))
        assertEquals(60f, detector.capFps(2f, 6000, 19, 60f))
        // 10 сбросов за окно - 45
        assertEquals(45f, detector.capFps(2f, 6500, 29, 60f))
        // 2 с после смены ступени сбросы (хвост старой очереди) не считаются
        assertEquals(45f, detector.capFps(2f, 7500, 60, 60f))
        // Дальше снова сбросы - 30, 24 и ниже не идем
        assertEquals(45f, detector.capFps(2f, 8600, 60, 60f))
        assertEquals(30f, detector.capFps(2f, 9000, 70, 60f))
        assertEquals(30f, detector.capFps(2f, 11_500, 80, 60f))
        assertEquals(24f, detector.capFps(2f, 12_000, 90, 60f))
        assertEquals(24f, detector.capFps(2f, 14_500, 90, 60f))
        assertEquals(24f, detector.capFps(2f, 15_000, 100, 60f))
        // Перемотка ступень не сбрасывает
        detector.onPositionReset(20_000)
        assertEquals(24f, detector.capFps(2f, 20_500, 200, 60f))
        // Смена скорости - снова 60
        assertEquals(60f, detector.capFps(1.5f, 21_000, 200, 60f))
        assertEquals(0f, detector.capFps(1f, 22_000, 300, 60f))
    }

    /** Номера декодированных и показанных кадров, как в PlayerVideoRenderer. */
    private fun play(
        fps: Float, speed: Float, cap: Float, ptsUs: (Int) -> Long = { (it * 1_000_000L / fps).toLong() },
        frames: Int = 1200, reference: (Int) -> Boolean = { false }
    ): Pair<List<Int>, List<Int>> {
        val grid = HighSpeedFrameLogic.ShowGrid()
        val decoded = mutableListOf<Int>()
        val shown = mutableListOf<Int>()
        var last: Long? = null
        for (i in 0 until frames) {
            val pts = ptsUs(i)
            if (reference(i)) grid.onReference(pts, speed, cap, fps)
            else if (!grid.contains(pts, speed, cap, fps)) continue
            decoded += i
            if (grid.shouldSkipOutput(speed, cap, fps, last, pts)) continue
            shown += i
            last = pts
        }
        return decoded to shown
    }

    @Test
    fun `cap shows as many frames as it promises`() {
        val offset = 1_000_000_000_000L // так сдвигает метки Media3
        // Метки: точные и округленные до 1 мс (MKV)
        for (pts in listOf<(Int) -> Long>({ offset + it * 1_000_000L / 60 }, { offset + Math.round(it * 1000.0 / 60) * 1000 })) {
            for ((speed, cap) in listOf(1.25f to 60f, 1.5f to 60f, 1.75f to 60f, 2f to 60f, 2f to 30f, 1f to 30f)) {
                val expected = 1200 * cap / (60 * speed)
                assertEquals("$speed $cap", expected, play(60f, speed, cap, pts).second.size.toFloat(), 3f)
                assertEquals("$speed $cap все опорные", expected, play(60f, speed, cap, pts) { true }.second.size.toFloat(), 3f)
            }
        }
        // 1x, половина: ровно через кадр
        assertTrue(play(60f, 1f, 30f).second.zipWithNext().all { (a, b) -> b - a == 2 })
    }

    @Test
    fun `fractional step fills every screen refresh`() {
        for (speed in listOf(1.25f, 1.5f, 1.75f)) for (phase in 0 until 10) {
            val grid = HighSpeedFrameLogic.ShowGrid()
            var last: Long? = null
            var refreshes = 0
            var lastRefresh = -1L
            for (i in 0 until 1200) {
                val pts = Math.round(i * 1000.0 / 60) * 1000
                if (!grid.contains(pts, speed, 60f, 60f) || grid.shouldSkipOutput(speed, 60f, 60f, last, pts)) continue
                last = pts
                // Экран 60 Гц: кадр уходит на ближайшее обновление, второй на то же обновление не показывается
                val refresh = Math.floor(pts / speed * 60 / 1e6 + phase / 10.0).toLong()
                if (refresh == lastRefresh) grid.onSameRefresh(pts, speed, 60f, 60f) else refreshes++
                lastRefresh = refresh
            }
            val all = 1200 / speed
            assertTrue("$speed, фаза $phase: $refreshes из $all", refreshes > all * 0.93)
        }
    }

    @Test
    fun `big steps stay even with b pyramid in decode order`() {
        for ((fps, cap, step) in listOf(Triple(60f, 24f, 5), Triple(60f, 30f, 4), Triple(50f, 45f, 2), Triple(50f, 24f, 4))) {
            val grid = HighSpeedFrameLogic.ShowGrid()
            fun pts(i: Int) = (i * 1_000_000L / fps).toLong()
            val order = listOf(0) + (0 until 300).flatMap { g -> listOf(4, 2, 1, 3).map { g * 4 + it } }
            val decoded = order.filter {
                if (it % 2 == 0) true.also { _ -> grid.onReference(pts(it), 2f, cap, fps) } else grid.contains(pts(it), 2f, cap, fps)
            }.sorted()
            val shown = mutableListOf<Int>()
            decoded.forEach { if (!grid.shouldSkipOutput(2f, cap, fps, shown.lastOrNull()?.let(::pts), pts(it))) shown += it }
            assertTrue("$fps $cap $shown", shown.zipWithNext().all { (a, b) -> b - a == step })
        }
    }

    @Test
    fun `half rate spares the decoder wherever references stand`() {
        // B-пирамида: опорный каждый второй кадр, со смены сцены (кадр 301) - нечетные
        val (decoded, shown) = play(60f, 1f, 30f) { if (it < 301) it % 2 == 0 else it % 2 == 1 }
        assertEquals(600f, decoded.size.toFloat(), 10f)
        assertEquals(600f, shown.size.toFloat(), 10f)
        // IBBP: опорный каждый третий, сетка не прыгает
        assertTrue(play(60f, 1f, 30f) { it % 3 == 0 }.second.zipWithNext().all { (a, b) -> b - a == 2 })
        // Видео 59.94, а оценка по меткам дает 60: сетка не отстает от опорных
        val drift = play(60f, 1f, 30f, { Math.round(it * 1001.0 / 60) * 1000 }, 60_000) { it % 2 == 0 }
        assertEquals(30_000f, drift.first.size.toFloat(), 1500f)
    }

    @Test
    fun `whole step stays even for hours`() {
        // 59.94 к/с, метки MKV округлены до 1 мс, все кадры доходят до выхода
        val fps = 60_000 / 1001f
        for ((speed, cap) in listOf(1f to fps / 2, 2f to 60f)) {
            val grid = HighSpeedFrameLogic.ShowGrid()
            var last: Long? = null
            var lastIndex = 0
            for (i in 0 until 2 * 3600 * 60) {
                val pts = Math.round(i * 1001.0 / 60) * 1000
                if (grid.shouldSkipOutput(speed, cap, fps, last, pts)) continue
                if (last != null) assertEquals("speed $speed, frame $i", 2, i - lastIndex)
                last = pts
                lastIndex = i
            }
        }
        // До декодера: сетка половины тоже не уползает
        val grid = HighSpeedFrameLogic.ShowGrid()
        val kept = (0 until 2 * 3600 * 60).filter {
            grid.contains(Math.round(it * 1001.0 / 60) * 1000, 1f, fps / 2, fps)
        }
        assertTrue(kept.zipWithNext().all { (a, b) -> b - a == 2 })
    }

    @Test
    fun `frame rate estimate survives deep reordering`() {
        for ((fps, group) in listOf(60f to 8, 60f to 16, 50f to 16, 24f to 4)) {
            val estimator = HighSpeedFrameLogic.FrameRateEstimator()
            // Группа: сначала последний кадр, потом остальные; метки округлены до 1 мс
            (0 until 600).forEach { i ->
                val frame = i / group * group + (i % group + group - 1) % group
                estimator.onInput(Math.round(frame * 1000.0 / fps) * 1000)
                if (i >= 60) assertEquals(fps, estimator.fps, 0f)
            }
        }
    }

    @Test
    fun `at 1x cap is half the rate and only after drops`() {
        fun afterDrops(fps: Float, speed: Float = 1f): Float {
            val detector = HighSpeedFrameLogic.DropDetector()
            assertEquals(0f, detector.capFps(speed, 0, 0, fps))
            detector.onPositionReset(0)
            assertEquals(0f, detector.capFps(speed, 4000, 50, fps))
            assertEquals(0f, detector.capFps(speed, 5000, 50, fps))
            return detector.capFps(speed, 6000, 60, fps)
        }
        assertEquals(30f, afterDrops(60f))
        assertEquals(25f, afterDrops(50f))
        assertEquals(60f, afterDrops(120f))
        // Фильмы и неизвестная частота - без ограничения
        assertEquals(0f, afterDrops(24f))
        assertEquals(0f, afterDrops(30f))
        assertEquals(0f, afterDrops(0f))
        assertEquals(0f, afterDrops(60f, 0.5f))
    }

    @Test
    fun `at 1x half rate holds and probes back`() {
        val detector = HighSpeedFrameLogic.DropDetector()
        detector.onPositionReset(0)
        detector.capFps(1f, 5000, 0, 60f)
        assertEquals(30f, detector.capFps(1f, 6000, 10, 60f))
        // Ниже не опускаемся
        assertEquals(30f, detector.capFps(1f, 8500, 10, 60f))
        assertEquals(30f, detector.capFps(1f, 9000, 40, 60f))
        // Следующее видео - фильм: ступень от прошлого на него не действует
        assertEquals(0f, detector.capFps(1f, 9500, 40, 30f))
        assertEquals(0f, detector.capFps(1f, 9500, 40, 25f))
        // Ступень от 120 к/с (30 из 120) не мешает ролику 60 к/с
        val fast = HighSpeedFrameLogic.DropDetector()
        fast.onPositionReset(0)
        fast.capFps(1f, 5000, 0, 120f)
        assertEquals(60f, fast.capFps(1f, 6000, 10, 120f))
        fast.capFps(1f, 8500, 10, 120f)
        assertEquals(30f, fast.capFps(1f, 9000, 20, 120f))
        assertEquals(30f, fast.capFps(1f, 9500, 20, 60f))
        // Проба через 30 с: снова без ограничения
        assertEquals(30f, detector.capFps(1f, 38_000, 40, 60f))
        assertEquals(0f, detector.capFps(1f, 39_500, 40, 60f))
    }

    @Test
    fun `probe goes back up to 60 and backs off after failure`() {
        val detector = HighSpeedFrameLogic.DropDetector()
        var t = 0L
        var drops = 0
        fun step(newDrops: Int = 0): Float { t += 500; drops += newDrops; return detector.capFps(2f, t, drops, 60f) }
        detector.capFps(2f, t, drops, 60f)
        repeat(10) { assertEquals(60f, step()) } // пауза после старта
        assertEquals(45f, step(10))
        repeat(4) { assertEquals(45f, step()) } // пауза после смены ступени
        assertEquals(30f, step(10))
        // Через 30 с проба на 45; сбросы - назад на 30
        repeat(59) { assertEquals(30f, step()) }
        assertEquals(45f, step())
        assertEquals(30f, step(10))
        // Следующая проба только через 60 с; продержались 10 с - остаемся на 45
        repeat(119) { assertEquals(30f, step()) }
        assertEquals(45f, step())
        repeat(20) { assertEquals(45f, step()) }
        // Через 30 с проба на 60 и удачная; выше 60 не пробуем
        repeat(59) { assertEquals(45f, step()) }
        assertEquals(60f, step())
        repeat(300) { assertEquals(60f, step()) }
    }

    @Test
    fun `hevc non reference slice on top temporal layer`() {
        // AUD (35), затем TRAIL_N (0), TemporalId 0
        val trailN = avc(0, 0, 0, 1, 0x46, 0x01, 0x50, 0, 0, 1, 0x00, 0x01, 0xAF)
        val header = HighSpeedFrameLogic.hevcSliceHeader(trailN, trailN.limit())
        assertEquals(0 shl 8, header)
        assertTrue(HighSpeedFrameLogic.isNonReferenceHevc(header, 0))
        // Тот же кадр, но в потоке есть слой выше: на него могут ссылаться
        assertFalse(HighSpeedFrameLogic.isNonReferenceHevc(header, 1))
        // TRAIL_R (1) и IDR_W_RADL (19) - опорные
        val trailR = avc(0, 0, 1, 0x02, 0x01, 0xAF)
        val idr = avc(0, 0, 1, 0x26, 0x01, 0xAF)
        assertFalse(HighSpeedFrameLogic.isNonReferenceHevc(HighSpeedFrameLogic.hevcSliceHeader(trailR, trailR.limit()), 0))
        assertFalse(HighSpeedFrameLogic.isNonReferenceHevc(HighSpeedFrameLogic.hevcSliceHeader(idr, idr.limit()), 0))
        // TemporalId 1 (nuh_temporal_id_plus1 = 2)
        val tsaN = avc(0, 0, 1, 0x04, 0x02, 0xAF)
        val tsaHeader = HighSpeedFrameLogic.hevcSliceHeader(tsaN, tsaN.limit())
        assertEquals((2 shl 8) or 1, tsaHeader)
        assertTrue(HighSpeedFrameLogic.isNonReferenceHevc(tsaHeader, 1))
    }
}
