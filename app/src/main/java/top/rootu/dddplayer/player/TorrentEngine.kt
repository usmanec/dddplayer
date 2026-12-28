package top.rootu.dddplayer.player

import android.content.Context
import android.os.Build
import android.util.Log
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.AlertListener
import org.libtorrent4j.Priority
import org.libtorrent4j.SessionHandle
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.Sha1Hash
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.TcpEndpoint
import org.libtorrent4j.alerts.Alert
import java.util.concurrent.ConcurrentHashMap
import java.util.BitSet
import org.libtorrent4j.alerts.PieceFinishedAlert
import org.libtorrent4j.alerts.HashFailedAlert
import org.libtorrent4j.alerts.BlockFinishedAlert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.AddTorrentAlert
import org.libtorrent4j.alerts.TorrentAlert
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.torrent_info
import top.rootu.dddplayer.logic.TorrentLogic
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.math.min

/**
 * Встроенный торрент-клиент (libtorrent4j), стриминг как в TorrServer: качаются только окна вокруг мест чтения
 * (64 МБ вперед) и начало/конец открытого файла, остальное не качается. Раздача одна, ее файлы лежат в кэше
 * и удаляются при закрытии плеера, открытии другой раздачи и при следующем запуске.
 */
object TorrentEngine {

    private const val TAG = "TorrentEngine"
    // Сколько ждать метаданные magnet (как TorrServer: минута + 30 с) и раздачу в сессии после добавления
    private const val METADATA_TIMEOUT_MS = 90_000L
    private const val ADD_TIMEOUT_MS = 10_000L
    private const val WAIT_STEP_MS = 200L
    private const val STALL_LOG_MS = 10_000L
    // Дедлайны кусков - по очереди, с шагом "сколько качается кусок" при скромных 2 МБ/с:
    // иначе все срочные куски качаются разом и первый готов, только когда скачаны все (кусок 16 МБ)
    private const val DEADLINE_SPEED_BYTES_PER_MS = 2L * 1024 * 1024 / 1000
    private const val MIN_DEADLINE_STEP_MS = 300
    private const val READ_CHUNK_BYTES = 256 * 1024
    // Блок libtorrent (default_block_size)
    private const val BLOCK_SIZE = 16 * 1024
    // У magnet число файлов до метаданных неизвестно: лишние приоритеты libtorrent отбросит
    private const val MAX_FILES = 65_536
    private const val TRACKERS_TIMEOUT_MS = 5_000
    // Часть пиров не отдает данные незнакомым клиентам: представляемся qBittorrent, как TorrServer
    private const val USER_AGENT = "qBittorrent/4.3.9"
    private const val PEER_FINGERPRINT = "-qB4390-"

    init {
        // libtorrent4j 2.x ждет от libc getifaddrs/freeifaddrs/__pwrite_chk (Android 7+): на Android 6 их дает
        // libtorrentshim (torrentshim/shim.c), загруженная до первого класса libtorrent4j
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            try {
                System.loadLibrary("torrentshim")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Torrent shim failed to load", e)
            }
        }
    }

    private lateinit var appContext: Context
    @Volatile
    private var session: SessionManager? = null
    private var saveDir: File? = null
    /**
     * Открытая раздача. [id] - экземпляр в сессии (torrent_handle.id): после пересоздания хеш тот же,
     * а алерты старого экземпляра - чужие. [trackers] - для пересоздания, [file] - файл, открытый последним.
     */
    internal class Torrent(val trackers: List<String>) {
        @Volatile
        var id = -1L
        var file: Int? = null
        // Блоки (16 КБ) недокачанных кусков, уже записанные на диск: плеер читает их сразу, не дожидаясь
        // всего куска и проверки хеша - как responsive-чтение TorrServer. Кусок 16 МБ иначе ждать десятки секунд
        val blocks = ConcurrentHashMap<Int, BitSet>()
        // Pieces with the frames of seek previews; guarded by wanted
        val previewPieces = HashMap<Int, PreviewWant>()
    }
    /** A piece asked for by [count] frames of seek previews. */
    internal class PreviewWant(var priority: Priority = Priority.LOW, var count: Int = 0)

    // Открытые раздачи по хешу (hex): у каждого плеера своя, плееры друг друга не вытесняют
    private val torrents = ConcurrentHashMap<String, Torrent>()
    private val magnets = ConcurrentHashMap<String, String>()
    @Volatile
    private var extraTrackers: List<String> = emptyList()

    // Куски, которые сейчас нужны открытым файлам, с приоритетом (окна чтения и концы файлов)
    private val wanted = HashMap<FileStream, List<Pair<IntRange, Priority>>>()
    // Сколько байт держать в окне при предзагрузке перед стартом (считает плеер), 0 - обычное окно
    @Volatile
    private var preloadBytes = 0L
    /** Окно загрузки впереди места чтения: объем буфера из настроек или 64 МБ в режиме "Авто". */
    @Volatile
    var windowBytes = TorrentLogic.DEFAULT_WINDOW_BYTES
    // Будит потоки, ждущие кусок, добавление раздачи или метаданные
    private val signal = Object()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    @Synchronized
    private fun session(): SessionManager = session ?: run {
        // Внутренний кэш, не externalCacheDir: /sdcard - это FUSE, и mmap-запись libtorrent роняет
        // FuseDaemon MediaProvider (Android 14 ATV), а вместе с ним система убивает плеер
        val dir = File(appContext.cacheDir, "torrents")
        // Файлы прошлого запуска не нужны: раздачу при необходимости откроем заново
        dir.deleteRecursively()
        dir.mkdirs()
        saveDir = dir
        // Свежий список публичных трекеров, как у TorrServer; не вышло - хватит встроенного
        thread(name = "TorrentTrackers", isDaemon = true) {
            extraTrackers = fetchTrackerList()
            // Первая раздача обычно добавлена раньше, чем пришел список: дополняем ее
            addTrackersToOpen(extraTrackers)
        }
        val settings = SettingsPack()
            .setString(settings_pack.string_types.user_agent.swigValue(), USER_AGENT)
        settings.setPeerFingerprint(PEER_FINGERPRINT.toByteArray())
        // Пока плеер не открыл файл, кусков не нужно ни одного: раздача "завершена", и libtorrent
        // рвет связь с сидами - потом пиров искать заново (0 пиров минуту после метаданных)
        settings.setBoolean(settings_pack.bool_types.close_redundant_connections.swigValue(), false)
        // Стриминг, как у сервера Stremio (тоже libtorrent): кусок 16 МБ качается блоками со всех пиров,
        // а не целиком у одного (whole_pieces_threshold 20 с по умолчанию), пиры подключаются быстро
        mapOf(
            settings_pack.int_types.whole_pieces_threshold to 1,
            settings_pack.int_types.connections_limit to 400,
            settings_pack.int_types.connection_speed to 200,
            settings_pack.int_types.torrent_connect_boost to 255,
            settings_pack.int_types.peer_connect_timeout to 7,
            settings_pack.int_types.min_reconnect_time to 1,
            settings_pack.int_types.request_timeout to 10,
            settings_pack.int_types.piece_timeout to 5,
            settings_pack.int_types.max_out_request_queue to 1500,
            settings_pack.int_types.max_queued_disk_bytes to 16 * 1024 * 1024
        ).forEach { (key, value) -> settings.setInteger(key.swigValue(), value) }
        settings.setBoolean(settings_pack.bool_types.smooth_connects.swigValue(), false)
        settings.setBoolean(settings_pack.bool_types.prioritize_partial_pieces.swigValue(), true)
        settings.setBoolean(settings_pack.bool_types.strict_end_game_mode.swigValue(), true)
        SessionManager(false).also { sm ->
            sm.addListener(object : AlertListener {
                override fun types(): IntArray = intArrayOf(
                    AlertType.PIECE_FINISHED.swig(), AlertType.ADD_TORRENT.swig(), AlertType.METADATA_RECEIVED.swig(),
                    AlertType.BLOCK_FINISHED.swig(), AlertType.HASH_FAILED.swig()
                )
                override fun alert(alert: Alert<*>) {
                    if (alert is AddTorrentAlert && alert.handle().isValid) {
                        torrents[alert.handle().infoHash().toHex()]?.takeIf { it.id == -1L }?.id = alert.handle().swig().id()
                    }
                    // Алерты удаленной раздачи приходят и после удаления (и после пересоздания с тем же хешем):
                    // раздачу ищем по экземпляру, у удаленной id - 0 и ее нет среди открытых
                    val torrent = (alert as? TorrentAlert<*>)?.takeIf { it !is AddTorrentAlert }?.let { a ->
                        val id = a.handle().swig().id()
                        torrents.values.firstOrNull { it.id == id }
                    }
                    if (torrent != null) when (alert) {
                        is BlockFinishedAlert -> torrent.blocks.getOrPut(alert.pieceIndex()) { BitSet() }
                            .let { synchronized(it) { it.set(alert.blockIndex()) } }
                        is PieceFinishedAlert -> {
                            torrent.blocks.remove(alert.pieceIndex())
                            // Кусок под чтением готов - открываем окно впереди
                            val streams = synchronized(wanted) { wanted.keys.filter { it.torrent === torrent } }
                            streams.forEach { it.onPieceFinished(alert.pieceIndex()) }
                        }
                        is HashFailedAlert -> torrent.blocks.remove(alert.pieceIndex())
                    }
                    synchronized(signal) { signal.notifyAll() }
                }
            })
            sm.start(SessionParams(settings))
            session = sm
        }
    }

    private fun fetchTrackerList(): List<String> = try {
        val connection = URL(TorrentLogic.TRACKERS_LIST_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = TRACKERS_TIMEOUT_MS
        connection.readTimeout = TRACKERS_TIMEOUT_MS
        connection.inputStream.bufferedReader().use { TorrentLogic.parseTrackerList(it.readText()) }
    } catch (e: Exception) {
        Log.w(TAG, "Trackers list: ${e.message}")
        emptyList()
    }

    /**
     * Добавляет magnet и ждет метаданные (DHT, трекеры) до [METADATA_TIMEOUT_MS].
     * Раздача добавляется один раз и сразу та, что будет играть: метаданные не качаются отдельной раздачей.
     */
    fun openMagnet(magnet: String): Pair<String, TorrentInfo> {
        val params = AddTorrentParams.parseMagnetUri(magnet)
        val hash = params.infoHashes.best.toHex()
        magnets[hash] = magnet // reopened with its own trackers when the file is read again after close()
        add(hash, params, MAX_FILES)
        return hash to awaitMetadata(awaitHandle(hash))
    }

    /** Добавляет раздачу из файла .torrent. */
    fun openTorrent(info: TorrentInfo): String {
        val hash = info.infoHash().toHex()
        add(hash, AddTorrentParams().apply { torrentInfo = info }, info.numFiles())
        return hash
    }

    /** Добавляет раздачу, ничего не качая (куски включает чтение). Уже открытая - не трогается. */
    @Synchronized
    private fun add(hash: String, params: AddTorrentParams, fileCount: Int) {
        val sm = session()
        if (torrents.containsKey(hash) && sm.find(Sha1Hash.parseHex(hash)) != null) return
        // Свой пустой каталог на экземпляр: файлы прошлого экземпляра удаляются асинхронно,
        // и в том же каталоге новый сначала проверял бы их хеши (CHECKING_FILES, десятки секунд без загрузки)
        params.savePath = File(saveDir!!, "${hash}_${System.currentTimeMillis()}").absolutePath
        params.trackers = (params.trackers + TorrentLogic.DEFAULT_TRACKERS + extraTrackers).distinct()
        params.filePriorities(Priority.array(Priority.IGNORE, fileCount))
        torrents[hash] = Torrent(params.trackers)
        SessionHandle(sm.swig()).asyncAddTorrent(params)
    }

    /**
     * Закрывает раздачу [hash] и удаляет ее файлы (плеер, открывший ее, закрыт).
     * Раздачи других плееров (например, нового поверх старого в PiP) не трогает.
     */
    @Synchronized
    fun close(hash: String) {
        session?.let { remove(it, hash) }
    }

    private fun remove(sm: SessionManager, hash: String) {
        val torrent = torrents.remove(hash) ?: return
        val sha = Sha1Hash.parseHex(hash)
        sm.find(sha)?.let { sm.remove(it, SessionHandle.DELETE_FILES) }
        synchronized(wanted) { wanted.keys.removeAll { it.torrent === torrent } }
        // Удаление асинхронное: пока старый экземпляр в сессии, добавление того же хеша отклоняется
        // как дубликат, а find() отдает умирающую раздачу - без пиров и с чужими кусками
        val start = System.currentTimeMillis()
        synchronized(signal) {
            while (sm.find(sha)?.isValid == true && System.currentTimeMillis() - start < ADD_TIMEOUT_MS) {
                signal.wait(WAIT_STEP_MS)
            }
        }
    }

    @Synchronized
    private fun addTrackersToOpen(trackers: List<String>) {
        torrents.keys.forEach { hash ->
            val handle = session?.find(Sha1Hash.parseHex(hash))?.takeIf { it.isValid } ?: return@forEach
            val known = handle.trackers().map { it.url() }.toSet()
            trackers.filter { it !in known }.forEach { handle.addTracker(AnnounceEntry(it)) }
        }
    }

    /**
     * Переход к другому файлу раздачи: куски прошлого больше не нужны. Удалить один файл libtorrent не умеет,
     * поэтому раздача пересоздается без файлов (метаданные уже есть). Прошлый файл, который еще читают
     * (плеер заранее открыл следующую серию), не трогаем - удалится на следующем переходе.
     * @return true - раздача пересоздана, нужен новый handle
     */
    @Synchronized
    private fun switchFile(hash: String, fileIndex: Int, info: TorrentInfo, handle: TorrentHandle): Boolean {
        val torrent = torrents[hash] ?: return false
        val previous = torrent.file
        torrent.file = fileIndex
        if (previous == null || previous == fileIndex) return false
        if (synchronized(wanted) { wanted.keys.any { it.torrent === torrent && it.fileIndex == previous } }) return false
        // Пиры - сразу к новой раздаче: иначе их искать заново (трекеры, DHT), минуты без данных
        val peers = handle.peerInfo().map { it.ip() }
        remove(session(), hash)
        add(hash, AddTorrentParams().apply { torrentInfo = info; trackers = torrent.trackers }, info.numFiles())
        torrents[hash]?.file = fileIndex
        val fresh = awaitHandle(hash)
        // ip() - "tcp://host:port" или "utp://[v6]:port": схему отрезаем
        peers.map { it.substringAfter("://") }.forEach { address ->
            val port = address.substringAfterLast(':').toIntOrNull() ?: return@forEach
            val host = address.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
            runCatching { fresh.swig().connect_peer(TcpEndpoint(host, port).swig()) }
        }
        return true
    }


    /**
     * Открывает файл раздачи для чтения. Раздачу из прошлого запуска (продолжить просмотр) ищет по хешу через DHT.
     */
    fun openFile(hash: String, fileIndex: Int): FileStream {
        // shortcut: без исходной ссылки (раздача из прошлого запуска) только DHT и общие трекеры
        if (!torrents.containsKey(hash)) openMagnet(magnets[hash] ?: TorrentLogic.magnetForHash(hash))
        var handle = awaitHandle(hash)
        val info = awaitMetadata(handle)
        if (fileIndex >= info.numFiles()) throw IOException("No file $fileIndex in torrent")
        if (switchFile(hash, fileIndex, info, handle)) handle = awaitHandle(hash).also { awaitMetadata(it) }
        // Куски файла с приоритетом 0 libtorrent пишет в .parts, а не в сам файл: файл включаем,
        // а что качать, решают приоритеты кусков (FileStream сразу их выставит)
        handle.filePriority(fileIndex, Priority.DEFAULT)
        val torrent = torrents[hash] ?: throw IOException("Torrent closed")
        return FileStream(handle, torrent, info, fileIndex, File(handle.savePath(), info.files().filePath(fileIndex)))
    }

    /**
     * Downloads a small file of an open torrent (a poster next to the video) without switching the played file.
     * Null if it is too big or did not arrive in [timeoutMs].
     */
    fun readSmallFile(hash: String, fileIndex: Int, timeoutMs: Long): ByteArray? {
        val handle = awaitHandle(hash)
        val info = awaitMetadata(handle)
        val torrent = torrents[hash] ?: return null
        val storage = info.files()
        val size = storage.fileSize(fileIndex)
        if (fileIndex >= info.numFiles() || size <= 0 || size > TorrentLogic.MAX_POSTER_BYTES) return null
        val path = File(handle.savePath(), storage.filePath(fileIndex))
        // Pieces of a priority-0 file go to .parts, not to the file (see openFile)
        handle.filePriority(fileIndex, Priority.DEFAULT)
        // The stream's edge ranges cover a small file whole, with top priority and deadlines
        val stream = FileStream(handle, torrent, info, fileIndex, path)
        try {
            val offset = storage.fileOffset(fileIndex)
            val pieces = TorrentLogic.pieceAt(offset, 0, info.pieceLength())..TorrentLogic.pieceAt(offset, size - 1, info.pieceLength())
            val end = System.currentTimeMillis() + timeoutMs
            synchronized(signal) {
                while (pieces.any { !handle.havePiece(it) }) {
                    if (!handle.isValid || System.currentTimeMillis() > end) return null
                    signal.wait(WAIT_STEP_MS)
                }
            }
            return path.readBytes()
        } finally {
            stream.close()
        }
    }

    /**
     * Reads parts of a torrent's file (a cover inside an MKV) without switching the played file.
     * [block] gets a reader of exact byte ranges; null if the reading takes longer than [timeoutMs].
     */
    fun <T> readFile(hash: String, fileIndex: Int, timeoutMs: Long, block: (size: Long, read: (Long, Int) -> ByteArray) -> T): T? {
        val handle = awaitHandle(hash)
        val info = awaitMetadata(handle)
        val torrent = torrents[hash] ?: return null
        if (fileIndex >= info.numFiles()) return null
        handle.filePriority(fileIndex, Priority.DEFAULT)
        val stream = FileStream(handle, torrent, info, fileIndex, File(handle.savePath(), info.files().filePath(fileIndex)))
        // FileStream.read waits for pieces as long as needed: a watchdog interrupts it after the timeout
        val reader = Thread.currentThread()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = thread(isDaemon = true, name = "torrent-read-timeout") {
            try { Thread.sleep(timeoutMs) } catch (_: InterruptedException) { return@thread }
            if (!done.get()) reader.interrupt()
        }
        try {
            return block(stream.size) { position, length ->
                val n = min(length.toLong(), stream.size - position).toInt().coerceAtLeast(0)
                val out = ByteArray(n)
                var got = 0
                while (got < n) {
                    val r = stream.read(out, got, n - got, position + got)
                    if (r <= 0) break
                    got += r
                }
                if (got == n) out else out.copyOf(got)
            }
        } catch (_: InterruptedException) {
            return null
        } finally {
            done.set(true)
            watchdog.interrupt()
            Thread.interrupted() // a late interrupt must not leak to the caller
            stream.close()
        }
    }

    /**
     * Состояние раздачи для экрана плеера: скорость (байт/с), пиры, скачано из файла и его размер,
     * скачано подряд от места просмотра.
     */
    data class Stats(
        val downloadRate: Long, val peers: Int, val fileDone: Long, val fileSize: Long, val readyAhead: Long
    )

    /** [positionMs] из [durationMs] - место просмотра: от него считается "скачано подряд" (длительность неизвестна - от начала). */
    // Под общей блокировкой с add/switchFile: torrentFile() не должен пережить удаление раздачи
    @Synchronized
    fun stats(hash: String, fileIndex: Int, positionMs: Long, durationMs: Long): Stats? {
        val sm = session ?: return null
        val handle = sm.find(Sha1Hash.parseHex(hash))?.takeIf { it.isValid } ?: return null
        val status = handle.status()
        if (!status.hasMetadata()) return null
        val info = handle.torrentFile() ?: return null
        if (fileIndex >= info.numFiles()) return null
        val done = handle.fileProgress().getOrNull(fileIndex) ?: 0L
        val storage = info.files()
        val size = storage.fileSize(fileIndex)
        val position = TorrentLogic.byteAt(positionMs, durationMs, size)
        val blocks = torrents[hash]?.blocks
        val ready = TorrentLogic.readyFrom(storage.fileOffset(fileIndex), position, size, info.pieceLength(), handle::havePiece, BLOCK_SIZE) { piece, block ->
            blocks?.get(piece)?.let { synchronized(it) { it.get(block) } } == true
        }
        return Stats(status.downloadPayloadRate().toLong(), status.numPeers(), done, size, ready)
    }

    /** A file of an open torrent for seek previews: read without a [FileStream], which would move the download window. */
    class PeekFile internal constructor(
        private val torrent: Torrent, private val handle: TorrentHandle, val path: File, val size: Long,
        private val fileOffset: Long, private val pieceLength: Int, private val numPieces: Int
    ) {
        fun pieceAt(position: Long): Int = TorrentLogic.pieceAt(fileOffset, position, pieceLength)

        /** How many bytes can be read at [position], 0 if it is not downloaded. */
        fun readyBytes(position: Long): Long {
            if (!handle.isValid) return 0L
            val piece = pieceAt(position)
            if (handle.havePiece(piece)) return TorrentLogic.bytesLeftInPiece(fileOffset, position, pieceLength)
            // As for the player: the blocks of an unfinished piece are on the disk already
            val inPiece = ((fileOffset + position) % pieceLength).toInt()
            val hasBlock = torrent.blocks[piece]?.let { synchronized(it) { it.get(inPiece / BLOCK_SIZE) } } == true
            return if (hasBlock) (BLOCK_SIZE - inPiece % BLOCK_SIZE).toLong() else 0L
        }

        /**
         * Asks for the piece at [position]. [isUrgent]: the user is looking at this place; see [hurry] for its turn among the
         * pieces of the player. Otherwise only if everything the player wants is downloaded.
         * False if the piece was not asked for. Null if it has to wait: with [isAlone] a piece does not share the speed with
         * another urgent one, except the piece at [instead] that it takes the place of.
         */
        fun want(position: Long, isUrgent: Boolean, isAlone: Boolean, instead: Long?): Boolean? {
            val piece = pieceAt(position)
            synchronized(wanted) {
                if (!isUrgent && !hasPieces(Priority.LOW)) return false
                val urgent = torrent.previewPieces.filterValues { it.priority != Priority.LOW }.keys
                if (isUrgent && isAlone && TorrentLogic.mustWait(piece, instead?.let(::pieceAt), urgent)) return null
                // Neighbouring frames are often in the same piece
                val want = torrent.previewPieces.getOrPut(piece) { PreviewWant() }
                want.count++
                if (isUrgent && want.priority == Priority.LOW) want.priority = Priority.DEFAULT
            }
            applyPriorities(torrent, handle, numPieces)
            return true
        }

        /**
         * While the user is looking puts the piece before those of the player if it has a reserve, and back behind them when it
         * is left without the piece it reads. To be called again and again: the player goes on meanwhile.
         */
        fun hurry(position: Long, isUrgent: Boolean) {
            val piece = pieceAt(position)
            synchronized(wanted) {
                val want = torrent.previewPieces[piece] ?: return
                val wasFirst = want.priority == Priority.TOP_PRIORITY
                val priority = when (TorrentLogic.previewTurn(isUrgent, wasFirst) { hasPieces(if (it) Priority.TOP_PRIORITY else Priority.DEFAULT) }) {
                    TorrentLogic.PreviewTurn.LAST -> Priority.LOW
                    TorrentLogic.PreviewTurn.FIRST -> Priority.TOP_PRIORITY
                    TorrentLogic.PreviewTurn.AFTER_PLAYER -> Priority.DEFAULT
                }
                if (priority == want.priority) return
                want.priority = priority
                if (wasFirst) dropDeadline(piece)
                if (applyPriorities(torrent, handle, numPieces) && priority == Priority.TOP_PRIORITY) handle.setPieceDeadline(piece, 0)
            }
        }

        fun forget(position: Long) {
            val piece = pieceAt(position)
            synchronized(wanted) {
                val want = torrent.previewPieces[piece] ?: return
                if (--want.count > 0) return
                torrent.previewPieces.remove(piece)
                if (want.priority == Priority.TOP_PRIORITY) dropDeadline(piece)
            }
            applyPriorities(torrent, handle, numPieces)
        }

        /** Not if the player itself has come to this piece: the deadline is its own by now. */
        private fun dropDeadline(piece: Int) {
            val isPlayers = streams().any { ranges -> ranges.any { (range, priority) -> priority != Priority.LOW && piece in range } }
            if (!isPlayers && handle.isValid && !handle.havePiece(piece)) handle.resetPieceDeadline(piece)
        }

        private fun streams() = wanted.filterKeys { it.torrent === torrent }.values

        /** Whether the player has all it wants with this priority or a higher one. */
        private fun hasPieces(from: Priority): Boolean = handle.isValid && streams().all { ranges ->
            ranges.all { (range, priority) -> priority.swig() < from.swig() || range.all { it >= numPieces || handle.havePiece(it) } }
        }
    }

    /** Null if the torrent is not open. */
    @Synchronized
    fun peek(hash: String, fileIndex: Int): PeekFile? {
        val torrent = torrents[hash] ?: return null
        val handle = session?.find(Sha1Hash.parseHex(hash))?.takeIf { it.isValid } ?: return null
        val info = handle.torrentFile() ?: return null
        if (fileIndex >= info.numFiles()) return null
        val storage = info.files()
        return PeekFile(
            torrent, handle, File(handle.savePath(), storage.filePath(fileIndex)), storage.fileSize(fileIndex),
            storage.fileOffset(fileIndex), info.pieceLength(), info.numPieces()
        )
    }

    /** Предзагрузка перед стартом: окно чтения растягивается до [bytes] (0 - обычное окно). */
    fun setPreload(bytes: Long) {
        if (preloadBytes == bytes) return
        preloadBytes = bytes
        val streams = synchronized(wanted) { wanted.keys.toList() }
        streams.forEach { it.refreshWindow() }
    }

    /** Нужные куски открытых файлов - на загрузку, остальные - не качать (как clearPriority в TorrServer). */
    private fun setWanted(stream: FileStream, ranges: List<Pair<IntRange, Priority>>?, handle: TorrentHandle, numPieces: Int) {
        synchronized(wanted) { if (ranges == null) wanted.remove(stream) else wanted[stream] = ranges }
        if (!applyPriorities(stream.torrent, handle, numPieces)) return
        // Пиры успели отключиться - сразу спрашиваем трекеры и DHT, а не ждем следующего анонса
        if (ranges != null && handle.status().numPeers() == 0) {
            handle.forceReannounce()
            handle.forceDHTAnnounce()
        }
    }

    private fun applyPriorities(torrent: Torrent, handle: TorrentHandle, numPieces: Int): Boolean {
        val priorities = Array(numPieces) { Priority.IGNORE }
        synchronized(wanted) {
            // Только потоки этой раздачи: у других плееров свои раздачи со своими кусками
            wanted.filterKeys { it.torrent === torrent }.values.forEach { list ->
                list.forEach { (r, prio) -> for (p in r) if (prio.swig() > priorities[p].swig()) priorities[p] = prio }
            }
            torrent.previewPieces.forEach { (p, want) ->
                val prio = want.priority
                if (p < numPieces && prio.swig() > priorities[p].swig()) priorities[p] = prio
            }
            if (!handle.isValid) return false
            // Under the lock: an older list applied after a newer one would leave the player without its pieces
            handle.prioritizePieces(priorities)
        }
        return true
    }

    // Раздача появляется в сессии асинхронно, после ADD_TORRENT
    private fun awaitHandle(hash: String): TorrentHandle {
        val sm = session()
        val sha = Sha1Hash.parseHex(hash)
        val start = System.currentTimeMillis()
        synchronized(signal) {
            while (true) {
                sm.find(sha)?.takeIf { it.isValid }?.let { return it }
                if (System.currentTimeMillis() - start > ADD_TIMEOUT_MS) throw IOException("Torrent was not added")
                signal.wait(WAIT_STEP_MS)
            }
        }
    }

    private fun awaitMetadata(handle: TorrentHandle): TorrentInfo {
        val start = System.currentTimeMillis()
        synchronized(signal) {
            while (!handle.status().hasMetadata()) {
                if (System.currentTimeMillis() - start > METADATA_TIMEOUT_MS) throw IOException("Torrent metadata not found")
                signal.wait(WAIT_STEP_MS)
            }
        }
        val shared = handle.torrentFile() ?: throw IOException("Torrent metadata not found")
        // torrentFile() - указатель внутрь раздачи: после ее удаления (переход к другому файлу, закрытие)
        // это освобожденная память и падение в JNI. Держим свою копию
        return TorrentInfo(torrent_info(shared.swig()))
    }

    /**
     * Чтение одного файла раздачи. Окно загрузки едет за местом чтения, куски сразу за ним - с дедлайнами.
     * Начало и конец файла качаются сразу при открытии: там заголовок и индекс контейнера.
     */
    class FileStream internal constructor(
        internal val handle: TorrentHandle,
        internal val torrent: Torrent,
        info: TorrentInfo,
        internal val fileIndex: Int,
        private val path: File
    ) : Closeable {

        private val storage = info.files()
        val size: Long = storage.fileSize(fileIndex)
        private val fileOffset = storage.fileOffset(fileIndex)
        private val pieceLength = info.pieceLength()
        private val numPieces = info.numPieces()
        private val lastPiece = if (size > 0) TorrentLogic.pieceAt(fileOffset, size - 1, pieceLength) else 0
        private val readahead = TorrentLogic.readaheadPieces(pieceLength)
        private val edges = TorrentLogic.edgeRanges(fileOffset, size, pieceLength)
        private var windowFrom = -1
        private var deadlines = IntRange.EMPTY
        private var file: RandomAccessFile? = null

        // Начало и конец файла - срочно: без заголовка и индекса плеер не стартует
        private val edgeWants = edges.map { it to Priority.TOP_PRIORITY }
        private val deadlineStep = maxOf(MIN_DEADLINE_STEP_MS, (pieceLength / DEADLINE_SPEED_BYTES_PER_MS).toInt())

        init {
            setWanted(this, edgeWants, handle, numPieces)
            // Начало (заголовок) и конец (индекс MKV/MP4) - параллельно: плееру нужны оба до первого кадра.
            // Начало срочнее с первого куска, конец - с последнего: индекс лежит в самом конце файла
            val head = edges.firstOrNull() ?: IntRange.EMPTY
            val tail = edges.getOrNull(1) ?: IntRange.EMPTY
            for (p in head) if (!handle.havePiece(p)) handle.setPieceDeadline(p, (p - head.first + 1) * deadlineStep)
            for (p in tail) if (!handle.havePiece(p)) handle.setPieceDeadline(p, (tail.last - p + 1) * deadlineStep)
        }

        /** Читает с [position] файла не дальше конца куска. Ждет кусок сколько нужно; отмена плеером - InterruptedException. */
        // Чтение блоками: экстрактор MKV читает индекс по несколько байт, и seek файла + вызовы libtorrent
        // на каждое такое чтение растягивают открытие на 15 с
        private val chunk = ByteArray(READ_CHUNK_BYTES)
        private var chunkStart = 0L
        private var chunkLength = 0

        fun read(buffer: ByteArray, offset: Int, length: Int, position: Long): Int {
            if (position < chunkStart || position >= chunkStart + chunkLength) {
                val piece = TorrentLogic.pieceAt(fileOffset, position, pieceLength)
                if (piece != windowFrom) moveWindow(piece)
                val inPiece = ((fileOffset + position) % pieceLength).toInt()
                val whole = awaitData(piece, inPiece / BLOCK_SIZE)
                // Из недокачанного куска - до конца блока
                val limit = if (whole) TorrentLogic.bytesLeftInPiece(fileOffset, position, pieceLength) else (BLOCK_SIZE - inPiece % BLOCK_SIZE).toLong()
                val toRead = min(READ_CHUNK_BYTES.toLong(), limit).toInt()
                val f = file ?: RandomAccessFile(path, "r").also { file = it }
                f.seek(position)
                val n = f.read(chunk, 0, toRead)
                if (n <= 0) {
                    Log.w(TAG, "Short read: file $fileIndex at $position, on disk ${f.length()} of $size, exists=${path.exists()}")
                    return n
                }
                chunkStart = position
                chunkLength = n
            }
            val from = (position - chunkStart).toInt()
            val n = min(length, chunkLength - from)
            System.arraycopy(chunk, from, buffer, offset, n)
            return n
        }

        internal fun onPieceFinished(piece: Int) {
            if (piece == windowFrom) refreshWindow()
        }

        /** Окно заново (изменился размер предзагрузки). */
        internal fun refreshWindow() {
            val from = windowFrom
            if (from >= 0) moveWindow(from)
        }

        // Окно впереди места чтения со ступенями приоритета, как в TorrServer; ближайшие куски - с дедлайнами
        @Synchronized
        private fun moveWindow(piece: Int) {
            windowFrom = piece
            val preloadPieces = (preloadBytes / pieceLength).toInt() + 1
            val window = TorrentLogic.windowPieces(pieceLength, windowBytes)
            val windowEnd = min(piece + maxOf(window, preloadPieces), lastPiece)
            val next = piece..min(piece + readahead, lastPiece)
            setWanted(
                this,
                // Ступени: кусок под чтением - срочно, ближайшие - обычно, остальное окно - низко.
                // Пока кусок под чтением не скачан (старт, перемотка), качаем только его и концы файла:
                // окно отнимает пиров, и нужные плееру блоки куска 16 МБ приходят в разы дольше
                if (!handle.havePiece(piece)) edgeWants + listOf(piece..piece to Priority.TOP_PRIORITY)
                else edgeWants + listOf(
                    (piece..windowEnd) to Priority.LOW, next to Priority.DEFAULT, piece..piece to Priority.TOP_PRIORITY
                ),
                handle, numPieces
            )
            // Дедлайны позади (после перемотки) больше не нужны
            for (p in deadlines) if (p !in next && !handle.havePiece(p)) handle.resetPieceDeadline(p)
            for (p in next) if (!handle.havePiece(p)) handle.setPieceDeadline(p, (p - piece + 1) * deadlineStep)
            deadlines = next
        }

        /** Ждет кусок или хотя бы его блок [block]; true - кусок скачан целиком. */
        private fun awaitData(piece: Int, block: Int): Boolean {
            val start = System.currentTimeMillis()
            var logged = start
            synchronized(signal) {
                while (!handle.havePiece(piece)) {
                    if (torrent.blocks[piece]?.let { synchronized(it) { it.get(block) } } == true) return false
                    signal.wait(WAIT_STEP_MS)
                    val now = System.currentTimeMillis()
                    if (now - logged >= STALL_LOG_MS) {
                        logged = now
                        val st = handle.status()
                        Log.d(TAG, "Waiting piece $piece ${(now - start) / 1000} s: has ${handle.pieceAvailability().getOrNull(piece)} of ${st.numPeers()} peers, ${st.downloadPayloadRate()} B/s, ${st.state()}")
                    }
                }
            }
            return true
        }

        override fun close() {
            setWanted(this, null, handle, numPieces)
            try {
                file?.close()
            } finally {
                file = null
            }
        }
    }
}
