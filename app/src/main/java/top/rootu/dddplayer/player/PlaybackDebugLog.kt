package top.rootu.dddplayer.player

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import top.rootu.dddplayer.BuildConfig
import top.rootu.dddplayer.logic.PlaybackLogLogic
import top.rootu.dddplayer.utils.MediaFormatHelper
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал воспроизведения в текстовый файл: устройство, формат, раз в секунду
 * кадры, опоздание, буфер, загрузка процессора по потокам, частоты, температура, память, плюс события и итог.
 * По нему видно, во что упирается видео, без пересказа пользователя. Пишется на главном потоке раз в секунду:
 * чтение /proc и одна строка в файл занимают миллисекунды.
 */
@OptIn(UnstableApi::class)
class PlaybackDebugLog(
    private val context: Context,
    private val player: ExoPlayer,
    private val settingsLine: String,
    private val av1Renderer: () -> Av1LightRenderer?
) : AnalyticsListener {

    private val handler = Handler(Looper.getMainLooper())
    private var out: PrintWriter? = null
    private var file: File? = null
    private val startMs = SystemClock.elapsedRealtime()
    private val clockTicks = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1)
    private val cores = Runtime.getRuntime().availableProcessors()

    private var lastSampleMs = 0L
    private var lastShown = 0L
    private var lastDropped = 0L
    private var lastSkipped = 0L
    private var lastCpu: Pair<Long, Long>? = null
    private var lastThreads = emptyMap<Int, PlaybackLogLogic.TaskStat>()
    private var rowsSinceHeader = 0

    // Итог
    private var seconds = 0
    private var shown = 0L
    private var dropped = 0L
    private var skipped = 0L
    private var cpuSum = 0
    private var cpuRows = 0
    private var cpuMax = -1
    private var threadMaxName: String? = null
    private var threadMaxPercent = 0
    private var maxFreq = 0
    private var minSeenFreq = 0
    private var maxTemp = 0
    private var rebufferings = 0
    private var rebufferStartMs = 0L
    private var rebufferMs = 0L
    private var audioUnderruns = 0
    private var contentFps = 0f

    private val sampler = object : Runnable {
        override fun run() {
            runCatching { sample() }.onFailure { Log.w(TAG, "sample", it) }
            handler.postDelayed(this, 1000)
        }
    }

    fun start() {
        val f = openFile() ?: return
        file = f
        out = PrintWriter(f.bufferedWriter(), true)
        write("DDD Player Plus ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}), журнал воспроизведения")
        write("Начало: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        write("")
        runCatching { writeDevice() }.onFailure { write("Устройство: ошибка ${it.message}") }
        write("== Настройки")
        write(settingsLine)
        write("")
        // Видео допишется в onMediaItemTransition: журнал запускается до setMediaSources
        player.addAnalyticsListener(this)
        maxFreq = readMaxFreqs().maxOrNull() ?: 0
        lastSampleMs = SystemClock.elapsedRealtime()
        lastCpu = readCpu()
        lastThreads = readThreads()
        handler.postDelayed(sampler, 1000)
    }

    fun finish() {
        handler.removeCallbacks(sampler)
        player.removeAnalyticsListener(this)
        val w = out ?: return
        if (rebufferStartMs > 0) rebufferMs += SystemClock.elapsedRealtime() - rebufferStartMs
        write("")
        write("== Итог")
        val totals = PlaybackLogLogic.Totals(
            seconds = seconds,
            contentFps = if (contentFps > 0) contentFps else if (seconds > 0) (shown + dropped + skipped).toFloat() / seconds else 0f, shown = shown, dropped = dropped, skipped = skipped,
            rebufferings = rebufferings, rebufferSeconds = (rebufferMs / 1000).toInt(), audioUnderruns = audioUnderruns,
            maxCpuBusyPercent = cpuMax, avgCpuBusyPercent = if (cpuRows > 0) cpuSum / cpuRows else -1,
            busiestThread = threadMaxName, busiestThreadPercent = threadMaxPercent, cores = cores,
            maxFreqMhz = maxFreq, minSeenFreqMhz = minSeenFreq, maxTempC = maxTemp
        )
        write("Воспроизведение: $seconds с, показано $shown, выброшено $dropped, не декодировано $skipped")
        // Частота не указана (часто в MKV): все кадры, что прошли через декодер, за время игры
        if (totals.contentFps <= 0f && seconds > 0) write("Частота видео не указана, по кадрам ~%.1f к/с".format(Locale.US, (shown + dropped + skipped).toFloat() / seconds))
        PlaybackLogLogic.hints(totals).forEach { write("- $it") }
        Av1Tuning.info()?.let { write("dav1d: кадров с зерном ${it[0]}, потоков ${threads(it[1])}, кадров в работе ${it[2]}, ${it[4]} бит") }
        write("Конец: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        w.close()
        out = null
        file?.let { f ->
            Toast.makeText(context, "Журнал: ${f.absolutePath}", Toast.LENGTH_LONG).show()
        }
    }

    private fun write(line: String) {
        out?.println(line)
    }

    private fun threads(n: Int) = if (n > 0) n.toString() else "авто по ядрам ($cores)"

    private fun elapsed(): String = "%6.1f".format(Locale.US, (SystemClock.elapsedRealtime() - startMs) / 1000f)

    private fun event(text: String) = write("! ${elapsed()} с  $text")

    /** Appends a custom diagnostic event line from any thread. */
    fun logEvent(text: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            event(text)
        } else {
            handler.post { event(text) }
        }
    }

    // --- файл ---

    private fun openFile(): File? {
        val name = "ddd-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        // Download/DDD-logs виден в любом файловом менеджере; если писать туда нельзя - папка приложения
        val dirs = listOfNotNull(
            runCatching { File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DDD-logs") }.getOrNull(),
            context.getExternalFilesDir("logs"),
            File(context.filesDir, "logs")
        )
        for (dir in dirs) {
            val f = File(dir, name)
            val ok = runCatching { dir.mkdirs(); f.createNewFile() || f.exists() }.getOrDefault(false) && f.canWrite()
            if (ok) {
                prune(dir)
                return f
            }
        }
        Log.w(TAG, "no writable log dir")
        return null
    }

    private fun prune(dir: File) {
        dir.listFiles { f -> f.name.startsWith("ddd-") && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.name }?.drop(MAX_FILES)?.forEach { it.delete() }
    }

    // --- шапка ---

    private fun writeDevice() {
        write("== Устройство")
        write("Модель: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), плата ${Build.BOARD}, hardware ${Build.HARDWARE}")
        if (Build.VERSION.SDK_INT >= 31) write("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        write("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), прошивка ${Build.DISPLAY}")
        write("ABI: ${Build.SUPPORTED_ABIS.joinToString()}, процесс ${if (Process.is64Bit()) "64" else "32"}-бит")
        val cpuinfo = runCatching { File("/proc/cpuinfo").readLines() }.getOrDefault(emptyList())
        fun field(key: String) = cpuinfo.filter { it.startsWith(key) }.map { it.substringAfter(':').trim() }.distinct()
        write("CPU: ядер $cores, части ${field("CPU part").joinToString()}, ${field("Hardware").joinToString().ifEmpty { "-" }}")
        write("CPU возможности: ${field("Features").firstOrNull() ?: "-"}")
        val freqs = readMaxFreqs()
        write("CPU макс. частоты, МГц: ${freqs.joinToString().ifEmpty { "нет доступа" }}; губернатор: ${readText("/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor") ?: "-"}")
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        write("Память: всего ${mi.totalMem shr 20} МБ, свободно ${mi.availMem shr 20} МБ, lowRam=${am.isLowRamDevice}, куча ${Runtime.getRuntime().maxMemory() shr 20} МБ")
        @Suppress("DEPRECATION")
        val display = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
        val mode = display.mode
        write("Экран: ${mode.physicalWidth}x${mode.physicalHeight} ${"%.2f".format(Locale.US, mode.refreshRate)} Гц")
        val av1 = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals("video/av01", true) } }
            .map { it.name + describeAv1(it) }
        write("Декодеры AV1 в системе: ${av1.joinToString().ifEmpty { "нет (только встроенный dav1d)" }}")
        write("")
    }

    private fun describeAv1(info: MediaCodecInfo): String = runCatching {
        val caps = info.getCapabilitiesForType("video/av01").videoCapabilities
        val hw = if (Build.VERSION.SDK_INT >= 29) (if (info.isHardwareAccelerated) " аппаратный" else " программный") else ""
        "$hw до ${caps.supportedWidths.upper}x${caps.supportedHeights.upper}"
    }.getOrDefault("")

    private fun writeItem(item: MediaItem) {
        val uri = item.localConfiguration?.uri
        // Адрес в журнал не пишем целиком: в нем бывают токены. Хватает схемы, хоста и имени файла
        val where = when (uri?.scheme) {
            null -> "-"
            "http", "https" -> "${uri.scheme}://${uri.host}/…/${uri.lastPathSegment ?: ""}"
            "magnet" -> "magnet"
            else -> "${uri.scheme}: ${uri.lastPathSegment ?: ""}"
        }
        write("== Видео: ${item.mediaMetadata.title ?: uri?.lastPathSegment ?: "-"}")
        write("Источник: $where")
        writeColumns()
    }

    private fun writeColumns() {
        write("  время  позиция сост  показ выбр проп  облегч  опозд ср/макс мс  буфер с  CPU всего%  прил%  потоки (% ядра)  частоты МГц  t°C  своб МБ")
        rowsSinceHeader = 0
    }

    // --- раз в секунду ---

    private fun sample() {
        val now = SystemClock.elapsedRealtime()
        val dtSec = ((now - lastSampleMs) / 1000f).coerceAtLeast(0.001f)
        lastSampleMs = now
        val counters = player.videoDecoderCounters?.also { it.ensureUpdated() }
        val s = counters?.renderedOutputBufferCount?.toLong() ?: 0
        val d = counters?.droppedBufferCount?.toLong() ?: 0
        val k = counters?.skippedInputBufferCount?.toLong() ?: 0
        // Счетчики обнуляются при новом декодере (следующее видео, смена дорожки): тогда разница - само значение
        val ds = if (s >= lastShown) s - lastShown else s
        val dd = if (d >= lastDropped) d - lastDropped else d
        val dk = if (k >= lastSkipped) k - lastSkipped else k
        lastShown = s; lastDropped = d; lastSkipped = k
        val state = when (player.playbackState) {
            Player.STATE_BUFFERING -> "буф"
            Player.STATE_ENDED -> "конец"
            Player.STATE_IDLE -> "стоп"
            else -> if (player.isPlaying) "игра" else "пауза"
        }
        if (player.isPlaying) {
            seconds++
            shown += ds; dropped += dd; skipped += dk
        }
        val renderer = av1Renderer()
        val (lateAvg, lateMax) = renderer?.takeLateness() ?: (0 to 0)
        val light = when {
            renderer == null -> "-"
            renderer.stage >= 3 -> "голый" // третья ступень: без фильтров совсем
            renderer.stage == 2 -> "глуб" // вторая ступень: еще и без CDEF/restoration
            renderer.isLight -> "да"
            else -> "нет"
        }
        val buffer = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0) / 1000f

        val cpu = readCpu()
        val cpuBusy = lastCpu?.let { a -> cpu?.let { b ->
            val total = b.second - a.second
            if (total > 0) ((b.first - a.first) * 100 / total).toInt() else null
        } }
        lastCpu = cpu
        val threads = readThreads()
        val perName = HashMap<String, Long>()
        threads.forEach { (tid, v) ->
            val before = lastThreads[tid]?.total ?: v.total
            perName[v.name] = (perName[v.name] ?: 0) + (v.total - before).coerceAtLeast(0)
        }
        lastThreads = threads
        fun pct(ticks: Long) = (ticks * 100 / clockTicks / dtSec).toInt()
        val appPct = pct(perName.values.sum())
        val top = perName.entries.sortedByDescending { it.value }.take(4).filter { it.value > 0 }
        val topText = top.joinToString(" ") { "${it.key.take(14)}:${pct(it.value)}" }
        // Самый загруженный отдельный поток (не пул): упор в один поток видно по нему
        threads.forEach { (tid, v) ->
            val before = lastThreadSingle[tid] ?: v.total
            val p = pct(v.total - before)
            if (player.isPlaying && p > threadMaxPercent) { threadMaxPercent = p; threadMaxName = v.name }
        }
        // На паузе окно горячего потока начинается заново, иначе пауза размоет проценты
        if (player.isPlaying) runCatching { sampleHot(threads, lastThreadSingle, now) }.onFailure { Log.w(TAG, "hot", it) }
        else hotStart = emptyMap()
        lastThreadSingle = threads.mapValues { it.value.total }

        val freqs = readCurFreqs()
        val temp = readMaxTemp()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val freeMb = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem shr 20
        if (player.isPlaying) {
            if (cpuBusy != null) { cpuSum += cpuBusy; cpuRows++; cpuMax = maxOf(cpuMax, cpuBusy) }
            freqs.minOrNull()?.let { if (minSeenFreq == 0 || it < minSeenFreq) minSeenFreq = it }
            if (temp > maxTemp) maxTemp = temp
        }
        if (rowsSinceHeader >= 30) writeColumns()
        rowsSinceHeader++
        write(
            "%s  %7.1f %-5s %5d %4d %4d  %-6s %5d/%-5d       %6.1f   %8s  %5d  %s  %s  %s  %d".format(
                Locale.US, elapsed(), player.currentPosition / 1000f, state, ds, dd, dk, light, lateAvg, lateMax, buffer,
                cpuBusy?.toString() ?: "-", appPct, topText.ifEmpty { "-" }, freqs.joinToString(",").ifEmpty { "-" },
                if (temp > 0) temp.toString() else "-", freeMb
            )
        )
    }

    private var lastThreadSingle = emptyMap<Int, Long>()

    // --- самый горячий поток (кроме пула dav1d) ---
    // Раз в 10 с: где он тратит время (свой код или ядро системы), в каком состоянии и на чем ждет, как часто
    // засыпает. По этому видно, крутится ли он вхолостую (так было с AudioTrack на Hi3798MV200).

    private class Hot {
        val samples = HashMap<String, Int>()
        // Где поток был в момент замера: "функция <- откуда вызвана"
        val places = HashMap<String, Int>()
        var switches0: Pair<Long, Long>? = null
        var switches: Pair<Long, Long>? = null
        var firstMs = 0L
        var lastMs = 0L
    }

    private val hot = HashMap<Int, Hot>()
    private var hotStart = emptyMap<Int, PlaybackLogLogic.TaskStat>()
    private var hotStartMs = 0L

    private fun sampleHot(threads: Map<Int, PlaybackLogLogic.TaskStat>, before: Map<Int, Long>, now: Long) {
        if (hotStart.isEmpty()) { hotStart = threads; hotStartMs = now; return }
        val tid = threads.entries.filter { !it.value.name.startsWith("dav1d") }
            .maxByOrNull { it.value.total - (before[it.key] ?: it.value.total) }?.key ?: return
        val dir = "/proc/self/task/$tid"
        val h = hot.getOrPut(tid) { Hot() }
        val state = threads[tid]?.state ?: '?'
        val wchan = readText("$dir/wchan")?.ifEmpty { null } ?: "-"
        // Номер системного вызова, в котором поток сейчас; "running" - работает в своем коде
        val syscall = readText("$dir/syscall")?.substringBefore(' ')?.ifEmpty { null } ?: "-"
        h.samples.merge("$state $wchan sc=$syscall", 1, Int::plus)
        // Адрес снимаем только у по-настоящему загруженного потока: сигнал чужому потоку - вмешательство
        val loadPct = ((threads[tid]?.total ?: 0) - (before[tid] ?: 0)) * 100 / clockTicks
        if (loadPct >= HOT_MIN_PERCENT) {
            Av1Tuning.sampleThread(tid)?.let { h.places.merge("${it[0]} <- ${it[1]}", 1, Int::plus) }
        }
        readText("$dir/status")?.let { PlaybackLogLogic.parseCtxtSwitches(it) }?.let {
            if (h.switches0 == null) { h.switches0 = it; h.firstMs = now }
            h.switches = it
            h.lastMs = now
        }
        if (now - hotStartMs < HOT_WINDOW_MS) return
        reportHot(threads, now)
        hot.clear()
        hotStart = threads
        hotStartMs = now
    }

    private fun reportHot(threads: Map<Int, PlaybackLogLogic.TaskStat>, now: Long) {
        val sec = (now - hotStartMs) / 1000f
        fun pct(ticks: Long) = (ticks * 100 / clockTicks / sec).toInt()
        val (tid, t) = threads.entries.filter { !it.value.name.startsWith("dav1d") }
            .maxByOrNull { it.value.total - (hotStart[it.key]?.total ?: it.value.total) }?.toPair() ?: return
        val start = hotStart[tid] ?: return
        val total = pct(t.total - start.total)
        if (total < HOT_MIN_PERCENT) return
        val h = hot[tid]
        val samples = h?.samples?.entries?.sortedByDescending { it.value }?.take(3)
            ?.joinToString(", ") { "${it.key} x${it.value}" } ?: "-"
        val switches = h?.let { s ->
            val a = s.switches0
            val b = s.switches
            val dt = (s.lastMs - s.firstMs) / 1000f
            if (a != null && b != null && dt > 0) {
                "добров. %.0f/с, принуд. %.0f/с".format(Locale.US, (b.first - a.first) / dt, (b.second - a.second) / dt)
            } else null
        } ?: "-"
        event(
            "горячий поток ${t.name} ($tid): $total% ядра (свой код ${pct(t.utime - start.utime)}%, " +
                "ядро системы ${pct(t.stime - start.stime)}%); состояние, ожидание, вызов: $samples; переключения $switches"
        )
        h?.places?.takeIf { it.isNotEmpty() }?.let { places ->
            val total = places.values.sum()
            places.entries.sortedByDescending { it.value }.take(3)
                .forEach { event("  где: ${it.key} (${it.value} из $total)") }
        }
    }

    // --- /proc и /sys ---

    private fun readText(path: String): String? = runCatching { File(path).readText().trim() }.getOrNull()

    /** /proc/stat недоступен приложениям с Android 8: тогда null. */
    private fun readCpu(): Pair<Long, Long>? =
        runCatching { File("/proc/stat").bufferedReader().use { it.readLine() } }.getOrNull()
            ?.let { PlaybackLogLogic.parseProcStatCpu(it) }

    private fun readThreads(): Map<Int, PlaybackLogLogic.TaskStat> {
        val tasks = File("/proc/self/task").listFiles() ?: return emptyMap()
        val map = HashMap<Int, PlaybackLogLogic.TaskStat>()
        for (t in tasks) {
            val tid = t.name.toIntOrNull() ?: continue
            val stat = readText("${t.path}/stat") ?: continue
            PlaybackLogLogic.parseTaskStat(stat)?.let { map[tid] = it }
        }
        return map
    }

    private fun readMaxFreqs(): List<Int> = (0 until cores).mapNotNull {
        readText("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq")?.toIntOrNull()?.div(1000)
    }

    private fun readCurFreqs(): List<Int> = (0 until cores).mapNotNull {
        readText("/sys/devices/system/cpu/cpu$it/cpufreq/scaling_cur_freq")?.toIntOrNull()?.div(1000)
    }

    /** Наибольшая температура среди датчиков; значения в милли- или целых градусах. */
    private fun readMaxTemp(): Int {
        val zones = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") } ?: return 0
        return zones.mapNotNull { readText("${it.path}/temp")?.toIntOrNull() }
            .map { if (it > 1000) it / 1000 else it }
            .filter { it in 1..150 }
            .maxOrNull() ?: 0
    }

    // --- события ---

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) {
        val now = SystemClock.elapsedRealtime()
        if (state == Player.STATE_BUFFERING && player.playWhenReady && seconds > 0) {
            rebufferings++
            rebufferStartMs = now
            event("буферизация (ждем данные), буфер ${(player.bufferedPosition - player.currentPosition) / 1000f} с")
        } else if (rebufferStartMs > 0 && state != Player.STATE_BUFFERING) {
            rebufferMs += now - rebufferStartMs
            event("буферизация кончилась через ${(now - rebufferStartMs) / 1000f} с")
            rebufferStartMs = 0
        }
        if (state == Player.STATE_ENDED) event("конец видео")
    }

    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) {
        event("ошибка: ${error.errorCodeName}: ${error.message}; причина: ${error.cause}")
    }

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long
    ) {
        val queue = av1Renderer()?.let { ", запас кадров ${it.queueFrames}" } ?: ""
        val info = if (decoderName.contains("dav1d", true)) Av1Tuning.info()?.let { " (потоков ${threads(it[1])}, кадров в работе ${it[2]}, фильтры ${it[3]}$queue)" } ?: "" else ""
        event("видеодекодер: $decoderName, запуск $initializationDurationMs мс$info")
    }

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long
    ) = event("аудиодекодер: $decoderName")

    override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, evaluation: DecoderReuseEvaluation?) {
        if (format.frameRate > 0) contentFps = format.frameRate
        val color = format.colorInfo
        val bits = color?.lumaBitdepth?.takeIf { it > 0 }?.let { "$it бит" } ?: "? бит"
        event(
            "видео: ${format.sampleMimeType} ${format.codecs ?: ""} ${format.width}x${format.height} " +
                "${if (format.frameRate > 0) "%.3f к/с".format(Locale.US, format.frameRate) else "к/с ?"} $bits " +
                "битрейт ${if (format.bitrate > 0) "${format.bitrate / 1000} кбит/с" else "?"} цвет ${color?.toLogString() ?: "-"}"
        )
    }

    override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, evaluation: DecoderReuseEvaluation?) =
        event("звук: ${format.sampleMimeType} ${format.channelCount} кан. ${format.sampleRate} Гц ${format.language ?: ""}")

    override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
        audioUnderruns++
        event("звук прервался: буфер $bufferSizeMs мс, данных не было $elapsedSinceLastFeedMs мс")
    }

    override fun onAudioTrackInitialized(
        eventTime: AnalyticsListener.EventTime,
        audioTrackConfig: AudioSink.AudioTrackConfig
    ) {
        val enc = MediaFormatHelper.getAudioCodecName(audioTrackConfig.encoding)
        val ch = MediaFormatHelper.getChannelConfigString(audioTrackConfig.channelConfig)
        event(
            "AudioTrack init: $enc $ch (enc=${audioTrackConfig.encoding}, ${audioTrackConfig.sampleRate} Гц, " +
                "buf=${audioTrackConfig.bufferSize}, tunnel=${audioTrackConfig.tunneling}, offload=${audioTrackConfig.offload})"
        )
    }

    override fun onAudioTrackReleased(
        eventTime: AnalyticsListener.EventTime,
        audioTrackConfig: AudioSink.AudioTrackConfig
    ) {
        val enc = MediaFormatHelper.getAudioCodecName(audioTrackConfig.encoding)
        event("AudioTrack release: $enc (enc=${audioTrackConfig.encoding}, tunnel=${audioTrackConfig.tunneling})")
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        event("AudioSink error: ${audioSinkError.javaClass.simpleName}: ${audioSinkError.message}")
    }

    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime, oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
            event("перемотка ${oldPosition.positionMs / 1000f} -> ${newPosition.positionMs / 1000f} с")
        }
    }

    override fun onMediaItemTransition(eventTime: AnalyticsListener.EventTime, mediaItem: MediaItem?, reason: Int) {
        mediaItem?.let { write(""); writeItem(it) }
    }

    override fun onVideoSizeChanged(eventTime: AnalyticsListener.EventTime, videoSize: androidx.media3.common.VideoSize) =
        event("размер кадра ${videoSize.width}x${videoSize.height}")

    override fun onSurfaceSizeChanged(eventTime: AnalyticsListener.EventTime, width: Int, height: Int) =
        event("поверхность вывода ${width}x$height")

    private companion object {
        const val TAG = "PlaybackDebugLog"
        const val HOT_WINDOW_MS = 10_000L
        const val HOT_MIN_PERCENT = 30
        const val MAX_FILES = 20
    }
}
