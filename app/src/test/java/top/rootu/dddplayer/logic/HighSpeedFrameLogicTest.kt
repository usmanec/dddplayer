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

    /** Проигрывает секунды по полсекунды; [drops] - сбросов за секунду. */
    private class Player(val speed: Float, var fps: Float, memory: HighSpeedFrameLogic.LevelMemory? = null) {
        val detector = HighSpeedFrameLogic.DropDetector(memory)
        var now = 0L
        var dropped = 0
        init { detector.onPositionReset(0) }
        fun run(seconds: Int, drops: Int = 0): Float {
            var cap = 0f
            repeat(seconds * 2) {
                now += 500
                dropped += drops / 2
                cap = detector.capFps(speed, now, dropped, fps)
            }
            return cap
        }
    }

    @Test
    fun `steady drops step down evenly`() {
        fun levels(speed: Float, fps: Float): List<Float> {
            val player = Player(speed, fps)
            val caps = mutableListOf(player.run(9))
            repeat(60) { caps += player.run(1, 10) }
            assertEquals(caps.last() == 60f, player.detector.onlyReferences)
            return caps.filterIndexed { i, cap -> i == 0 || cap != caps[i - 1] }
        }
        // Последние 60 - одни опорные кадры
        assertEquals(listOf(60f, 40f, 30f, 24f, 60f), levels(2f, 60f))
        assertEquals(listOf(60f, 45f, 30f, 22.5f, 60f), levels(1.5f, 60f))
        assertEquals(listOf(60f, 37.5f, 25f, 60f), levels(1.25f, 60f))
        assertEquals(listOf(60f, 50f, 100 / 3f, 25f, 60f), levels(2f, 50f))
        assertEquals(listOf(60f, 24f, 60f), levels(2f, 24f))
        assertEquals(listOf(0f, 30f, 60f), levels(1f, 60f))
        assertEquals(listOf(0f, 25f, 60f), levels(1f, 50f))
        // Фильмы на 1x не трогаем
        assertEquals(listOf(0f), levels(1f, 30f))
        assertEquals(listOf(0f), levels(1f, 24f))
        // Частота неизвестна
        assertEquals(listOf(60f, 45f, 30f, 24f, 60f), levels(2f, 0f))
        assertEquals(listOf(0f), levels(1f, 0f))
    }

    @Test
    fun `a single burst or a rough start is not a reason to step down`() {
        for ((speed, cap) in listOf(1f to 0f, 1.25f to 60f)) {
            val player = Player(speed, 60f)
            // Как на S905X4: первые 8 с дергается, потом ровно, изредка рывок
            assertEquals(cap, player.run(8, 20))
            assertEquals(cap, player.run(10))
            assertEquals(cap, player.run(1, 40))
            assertEquals(cap, player.run(30))
        }
    }

    @Test
    fun `one long stall is not a collapse`() {
        for ((speed, cap) in listOf(1f to 0f, 1.25f to 60f)) {
            val player = Player(speed, 60f)
            assertEquals(cap, player.run(12))
            // Media3 сбросил разом всё до ключевого кадра
            player.dropped += 120
            assertEquals(cap, player.run(30))
        }
    }

    @Test
    fun `seek does not fail a probe`() {
        val player = Player(2f, 60f)
        player.run(3, 80)
        assertEquals(40f, player.run(31))
        player.detector.onPositionReset(player.now)
        assertEquals(40f, player.run(8, 20))
        // Проба идет заново и удается, следующая ступень - 60
        assertEquals(40f, player.run(10))
        assertEquals(60f, player.run(40))
    }

    @Test
    fun `collapse steps down at once even at the start`() {
        val player = Player(2f, 60f)
        assertEquals(30f, player.run(2, 80))
        // Хвост старой очереди ступень не роняет, перемотка ее не сбрасывает
        assertEquals(30f, player.run(1, 60))
        player.detector.onPositionReset(player.now)
        assertEquals(30f, player.run(5))
    }

    @Test
    fun `probe goes back up and backs off after failure`() {
        val player = Player(2f, 60f)
        assertEquals(30f, player.run(2, 80))
        assertEquals(30f, player.run(29))
        // Проба на 40, сбросы - сразу назад; следующая через минуту
        assertEquals(40f, player.run(1))
        assertEquals(30f, player.run(1, 20))
        assertEquals(30f, player.run(58))
        assertEquals(40f, player.run(12))
        // Удачная: через 30 с проба на 60, выше не пробуем
        assertEquals(60f, player.run(35))
        assertEquals(60f, player.run(200))
    }

    @Test
    fun `level left from another video does not outlive it`() {
        val player = Player(1f, 60f)
        player.run(10)
        assertEquals(30f, player.run(10, 20))
        player.fps = 24f
        assertEquals(0f, player.run(1))
        val fast = Player(1f, 120f)
        assertEquals(40f, fast.run(2, 80))
        fast.fps = 60f
        assertEquals(0f, fast.run(1))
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

    @Test
    fun `catches up before a keyframe that is due and only when late`() {
        val catchUp = HighSpeedFrameLogic.CatchUp()
        assertEquals(null, catchUp.targetUs(10_000_000, 2f))
        catchUp.onShown(100_000) // на 2x это 50 мс
        assertEquals(null, catchUp.targetUs(10_000_000, 2f))
        catchUp.onShown(130_000)
        assertEquals(10_600_000L, catchUp.targetUs(10_000_000, 2f))
        catchUp.onSkipped()
        assertEquals(null, catchUp.targetUs(10_000_000, 2f))
    }

    @Test
    fun `after a skip only frames shown before the keyframe are discarded`() {
        val catchUp = HighSpeedFrameLogic.CatchUp()
        assertFalse(catchUp.shouldDiscard(100, true))
        assertFalse(catchUp.shouldDiscard(50, false)) // ведущие кадры без пропуска целы
        catchUp.onSkipped()
        assertFalse(catchUp.shouldDiscard(500, true))
        assertTrue(catchUp.shouldDiscard(450, false))
        assertFalse(catchUp.shouldDiscard(550, false))
        // Следующий ключевой снимает границу, даже если метки пошли назад
        assertFalse(catchUp.shouldDiscard(300, true))
        assertFalse(catchUp.shouldDiscard(350, false))
        catchUp.onSkipped()
        catchUp.reset()
        assertFalse(catchUp.shouldDiscard(600, true))
        assertFalse(catchUp.shouldDiscard(550, false))
    }

    private class Memory : HashMap<Int, Int>(), HighSpeedFrameLogic.LevelMemory {
        val kinds = mutableSetOf<String>()
        override fun recall(kind: String, fps: Int): Int { kinds += kind; return get(fps) ?: 0 }
        override fun remember(kind: String, fps: Int, level: Int) { put(fps, level) }
    }

    @Test
    fun `a pause proves nothing and the step does not outlive its video`() {
        val memory = Memory()
        memory[120] = 2
        val player = Player(2f, 60f, memory)
        assertEquals(30f, player.run(25))
        player.detector.onPaused(player.now)
        // Пять минут паузы: кадр на экране рендерер все равно спрашивает
        repeat(600) { player.now += 500; assertEquals(30f, player.detector.capFps(2f, player.now, player.dropped, 60f, "", false)) }
        player.detector.onResumed(player.now)
        assertEquals(30f, player.run(3))
        assertEquals(40f, player.run(5))
        assertEquals(2, memory[120])
        // Другое видео без перемотки: своя ступень, а не прежняя
        memory.clear()
        assertEquals(60f, player.detector.capFps(2f, player.now, player.dropped, 60f, "другое"))
        assertEquals(setOf("", "другое"), memory.kinds)
    }

    @Test
    fun `a collapse in the middle does not make later starts worse and a deep step heals`() {
        val memory = Memory()
        memory[120] = 2
        val player = Player(2f, 60f, memory)
        player.run(25)
        player.run(3, 80)
        assertEquals(2, memory[120])
        // Запомнено слишком низко: одна удачная проба поднимает
        memory[120] = 4
        val deep = Player(2f, 60f, memory)
        assertTrue(deep.run(1) == 60f && deep.detector.onlyReferences)
        assertEquals(24f, deep.run(131))
        assertEquals(4, memory[120])
        assertEquals(30f, deep.run(45))
        assertEquals(3, memory[120])
    }

    @Test
    fun `a video starts from the step that saved the one before`() {
        val memory = Memory()
        // Обычное снижение не запоминается: старт оно не портило
        Player(2f, 60f, memory).also { it.run(10); it.run(8, 10) }
        assertEquals(0, memory.size)
        // Первый раз мог быть случайным, действует повторившийся
        assertEquals(30f, Player(2f, 60f, memory).run(2, 80))
        assertEquals(mapOf(120 to -2), memory.toMap())
        assertEquals(60f, Player(2f, 60f, memory).run(1))
        assertEquals(30f, Player(2f, 60f, memory).run(2, 80))
        assertEquals(mapOf(120 to 2), memory.toMap())

        val next = Player(2f, 60f, memory)
        assertEquals(30f, next.run(1))
        // Выше - обычными пробами; дошли до верха - запас на старте не нужен
        assertEquals(40f, next.run(35))
        assertEquals(2, memory[120])
        assertEquals(60f, next.run(60))
        assertEquals(0, memory[120])
        // Другая скорость - другое видео
        memory[120] = 2
        assertEquals(60f, Player(1.25f, 60f, memory).run(1))
    }

    @Test
    fun `the last step is remembered too`() {
        val memory = Memory()
        memory[75] = 3
        val player = Player(1.25f, 60f, memory)
        assertEquals(60f, player.run(1))
        assertTrue(player.detector.onlyReferences)
        // Частота станет известна не сразу
        val late = Player(1.25f, 0f, memory)
        late.run(1)
        late.fps = 60f
        late.run(1)
        assertTrue(late.detector.onlyReferences)
        // Такой ступени у этого видео нет
        memory[24] = 5
        assertEquals(0f, Player(1f, 24f, memory).run(5))
    }

    @Test
    fun `a seek at the end of a pause does not put the probe off`() {
        val player = Player(2f, 60f)
        player.run(3, 80)
        assertEquals(40f, player.run(31))
        player.detector.onPaused(player.now)
        player.now += 600_000
        player.detector.onPositionReset(player.now)
        player.now += 1000
        player.detector.onResumed(player.now)
        // Проба началась заново после перемотки и удалась, следующая - через полминуты
        assertEquals(40f, player.run(22))
        assertEquals(60f, player.run(40))
    }

    @Test
    fun `a single rough start is forgotten after a good one`() {
        val memory = Memory()
        Player(2f, 60f, memory).also { it.run(6, 80) } // два завала за один старт - все еще один раз
        assertTrue("${memory[120]}", memory.getValue(120) < 0)
        assertEquals(60f, Player(2f, 60f, memory).run(21))
        assertEquals(0, memory[120])
    }
}
