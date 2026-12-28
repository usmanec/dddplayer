package top.rootu.dddplayer.logic

import android.net.Uri
import top.rootu.dddplayer.utils.StartFileMatcher
import java.util.Locale

/**
 * Чистая логика торрентов: ссылки magnet/.torrent, адреса файлов раздачи torrent://, куски файла.
 */
object TorrentLogic {

    const val SCHEME = "torrent"

    // Куски с дедлайнами - сразу за местом чтения (как readahead TorrServer)
    private const val READAHEAD_BYTES = 16L * 1024 * 1024
    private const val MIN_READAHEAD_PIECES = 2
    private const val MAX_READAHEAD_PIECES = 64
    // Окно загрузки впереди места чтения (буфер TorrServer 64 МБ), остальное не качается
    const val DEFAULT_WINDOW_BYTES = 64L * 1024 * 1024
    private const val MAX_WINDOW_PIECES = 512
    // Начало и конец файла качаются всегда: заголовок и индекс MKV/MP4 (как preload TorrServer)
    private const val EDGE_BYTES = 8L * 1024 * 1024

    /** Трекеры, которые добавляются к каждой раздаче (встроенный список TorrServer). */
    val DEFAULT_TRACKERS = listOf(
        "http://retracker.local/announce",
        "http://bt4.t-ru.org/ann?magnet",
        "http://retracker.mgts.by:80/announce",
        "http://tracker.city9x.com:2710/announce",
        "http://tracker.electro-torrent.pl:80/announce",
        "http://tracker.internetwarriors.net:1337/announce",
        "http://tracker2.itzmx.com:6961/announce",
        "udp://opentor.org:2710",
        "udp://public.popcorn-tracker.org:6969/announce",
        "udp://tracker.opentrackr.org:1337/announce",
        "http://bt.svao-ix.ru/announce",
        "udp://explodie.org:6969/announce",
        "wss://tracker.btorrent.xyz",
        "wss://tracker.openwebtorrent.com"
    )

    /** Список трекеров из ngosang/trackerslist: по строке, пустые строки между ними. */
    const val TRACKERS_LIST_URL = "https://cdn.jsdelivr.net/gh/ngosang/trackerslist@master/trackers_best_ip.txt"

    fun parseTrackerList(text: String): List<String> =
        text.lineSequence().map { it.trim() }
            .filter { it.startsWith("udp://") || it.startsWith("http://") || it.startsWith("https://") }
            .toList()

    /** Файл раздачи: хеш раздачи (hex) и индекс файла в ней. */
    data class FileRef(val infoHash: String, val fileIndex: Int)

    /** Ссылка magnet: или файл .torrent (по пути, имени или MIME). */
    fun isTorrentLink(uri: Uri, name: String? = null, mimeType: String? = null): Boolean =
        uri.scheme.equals("magnet", ignoreCase = true) ||
            mimeType.equals("application/x-bittorrent", ignoreCase = true) ||
            isTorrentName(uri.path) || isTorrentName(name)

    private fun isTorrentName(name: String?): Boolean =
        name?.lowercase(Locale.ROOT)?.endsWith(".torrent") == true

    /**
     * torrent://<хеш>/<индекс файла>/<имя>. Имя в конце, чтобы плеер узнал формат по расширению,
     * а позиция и настройки видео хранились по постоянному адресу.
     */
    fun buildUri(infoHash: String, fileIndex: Int, name: String): Uri =
        Uri.Builder().scheme(SCHEME).authority(infoHash.lowercase(Locale.ROOT))
            .appendPath(fileIndex.toString()).appendPath(name).build()

    fun parseUri(uri: Uri): FileRef? {
        if (!uri.scheme.equals(SCHEME, ignoreCase = true)) return null
        val hash = uri.authority?.takeIf { it.isNotEmpty() } ?: return null
        val index = uri.pathSegments.firstOrNull()?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return FileRef(hash.lowercase(Locale.ROOT), index)
    }

    fun isMagnet(uri: String): Boolean = uri.startsWith("magnet:", ignoreCase = true)

    private fun magnetParam(magnet: String, key: String): String? =
        magnet.substringAfter('?', "").split('&')
            .firstOrNull { it.substringBefore('=').equals(key, ignoreCase = true) }
            ?.substringAfter('=', "")

    /** Индекс файла из `so=` магнета (одно число; список или диапазон - null). */
    fun magnetFileIndex(magnet: String): Int? =
        magnetParam(magnet, "so")?.toIntOrNull()?.takeIf { it >= 0 }

    private fun magnetHash(magnet: String): String? =
        magnetParam(magnet, "xt")?.substringAfter("urn:btih:", "")?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    /** Плейлист из нескольких магнетов: у каждой серии своя раздача, раскрывается она, когда серия становится текущей. */
    fun isLazyPlaylist(uris: List<String>): Boolean = uris.size >= 2 && uris.all { isMagnet(it) }

    /**
     * С какой серии ленивого плейлиста начать: тот же магнет (точно или по хешу и `so`), затем start_season/start_episode
     * по именам файлов, иначе 0.
     */
    fun lazyStartIndex(uris: List<String>, names: List<String?>, startUri: String?, season: Int?, episode: Int?): Int {
        if (!startUri.isNullOrBlank() && isMagnet(startUri)) {
            uris.indexOf(startUri).takeIf { it >= 0 }?.let { return it }
            val key = magnetHash(startUri)?.let { it to magnetFileIndex(startUri) }
            if (key != null) uris.indexOfFirst { magnetHash(it)?.let { h -> h to magnetFileIndex(it) } == key }
                .takeIf { it >= 0 }?.let { return it }
        }
        return StartFileMatcher.resolve(uris, names, null, season, episode)
    }

    /**
     * Какой видеофайл раскрытой раздачи играть для серии: по индексу `so` ([fileIndices] - номера файлов в раздаче),
     * иначе по имени файла серии, иначе первый (у одиночного видео он и есть). -1 - файлов нет.
     */
    fun pickFile(fileIndices: List<Int?>, names: List<String?>, so: Int?, filename: String?): Int {
        if (fileIndices.isEmpty()) return -1
        if (so != null) fileIndices.indexOf(so).takeIf { it >= 0 }?.let { return it }
        val want = filename?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        if (want != null) names.indexOfFirst { it.equals(want, ignoreCase = true) }.takeIf { it >= 0 }?.let { return it }
        return 0
    }

    /** Magnet только по хешу: метаданные найдутся через DHT (раздача из прошлого запуска). */
    fun magnetForHash(infoHash: String): String = "magnet:?xt=urn:btih:$infoHash"

    private val EPISODE_HEADING = Regex("^(.*?)\\s*·\\s*[SsСс](\\d+)\\s*[EeЕе](\\d+)\\s*$")
    private val EPISODE_IN_NAME = Regex("(?i)(?:^|[^a-z0-9])s(\\d{1,2})[ ._-]*e(\\d{1,3})(?!\\d)")

    /**
     * Titles of a torrent's videos: one video uses the caller's title when it is a real one, a pack keeps its
     * file names unless the caller passed a clean episode heading ("Show · S1 E2") — then every file with an
     * episode number gets the same clean heading with its own season/episode.
     */
    fun videoTitles(callerTitle: String?, fileNames: List<String>, defaultTitle: String): List<String> {
        if (fileNames.size == 1) return listOf(videoTitle(callerTitle, fileNames.first(), defaultTitle, true))
        val raw = callerTitle?.trim().orEmpty()
        val heading = EPISODE_HEADING.matchEntire(raw)
        if (heading == null || raw == defaultTitle || raw.startsWith("magnet:", ignoreCase = true) ||
            raw.contains("urn:btih", ignoreCase = true)
        ) return fileNames.map { it.substringBeforeLast('.') }
        val base = heading.groupValues[1].trim().ifEmpty { return fileNames.map { it.substringBeforeLast('.') } }
        return fileNames.map { name ->
            val ep = EPISODE_IN_NAME.find(name)
            if (ep != null) "$base · S${ep.groupValues[1].toInt()} E${ep.groupValues[2].toInt()}"
            else name.substringBeforeLast('.')
        }
    }

    /**
     * Title of a torrent file: for a single video the caller's title (Lampa's film/episode name) wins
     * over the file name; a magnet/URL or default title does not, and every file of a pack keeps its name.
     */
    fun videoTitle(callerTitle: String?, filename: String?, defaultTitle: String, single: Boolean): String {
        val fallback = filename.orEmpty().substringBeforeLast('.')
        if (!single) return fallback
        val raw = callerTitle?.trim().orEmpty()
        val title = if (raw.endsWith(".torrent", ignoreCase = true)) raw.dropLast(".torrent".length) else raw
        if (title.isEmpty() || title == defaultTitle || title == filename ||
            raw.startsWith("magnet:", ignoreCase = true) || raw.contains("urn:btih", ignoreCase = true)
        ) return fallback
        return title
    }

    /** Индексы видеофайлов раздачи по путям, в естественном порядке (серия 2 раньше серии 10). */
    fun videoFileIndices(paths: List<String>): List<Int> =
        paths.indices.filter { FileBrowserLogic.isVideo(paths[it]) }
            .sortedWith { a, b -> FileBrowserLogic.naturalCompare(paths[a], paths[b]) }

    const val MAX_POSTER_BYTES = 5L * 1024 * 1024
    // Best first: Kodi/Plex/Jellyfin names (poster, folder, cover, movie, show, thumb...), box art, other languages
    private val POSTER_WORDS = listOf(
        "poster", "cover", "folder", "front", "movie", "show", "season", "keyart", "key art", "boxart", "box art",
        "dvdcover", "bdcover", "jaquette", "affiche", "cartel", "portada", "locandina", "copertina",
        "обложка", "постер", "плакат", "afisha", "default", "thumb", "thumbnail", "landscape", "banner"
    ).map { Regex("(^|[^\\p{L}])${Regex.escape(it)}s?([^\\p{L}]|$)", RegexOption.IGNORE_CASE) }
    // .tbn is Kodi's thumbnail (a JPEG)
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "tbn")
    // Screenshots and samples are frames, not posters
    private val NOT_POSTER_DIR = Regex("(^|/)(screens?|screenshots?|scr|shots|samples?|extras?|скрин[^/]*|кадры)/", RegexOption.IGNORE_CASE)

    /** How good a name is for a poster (0 best), null if it is not a poster's name. */
    fun posterRank(name: String): Int? {
        val base = name.substringAfterLast('/').substringBeforeLast('.')
        return POSTER_WORDS.indexOfFirst { it.containsMatchIn(base) }.takeIf { it >= 0 }
    }

    /**
     * A poster shipped in the torrent: an image with a poster's name, or named like a video (Movie.mkv and Movie.jpg),
     * not in a screenshots folder. The best name wins, then the one nearest the root.
     */
    fun posterFileIndex(paths: List<String>, sizes: List<Long>): Int? {
        val videos = paths.filter { FileBrowserLogic.isVideo(it) }.map { it.substringBeforeLast('.').lowercase() }.toSet()
        return paths.indices.mapNotNull { i ->
            val path = paths[i]
            if (path.substringAfterLast('.', "").lowercase() !in IMAGE_EXTENSIONS || sizes[i] !in 1..MAX_POSTER_BYTES) return@mapNotNull null
            if (NOT_POSTER_DIR.containsMatchIn(path)) return@mapNotNull null
            val rank = posterRank(path) ?: (POSTER_WORDS.size.takeIf { path.substringBeforeLast('.').lowercase() in videos })
            rank?.let { Triple(i, it, path.count { c -> c == '/' }) }
        }.minWithOrNull(compareBy({ it.second }, { it.third }))?.first
    }

    /** Кусок раздачи, в котором лежит байт [position] файла, начинающегося с [fileOffset]. */
    fun pieceAt(fileOffset: Long, position: Long, pieceLength: Int): Int =
        ((fileOffset + position) / pieceLength).toInt()

    /** Сколько байт от [position] файла до конца его куска. */
    fun bytesLeftInPiece(fileOffset: Long, position: Long, pieceLength: Int): Long =
        pieceLength - (fileOffset + position) % pieceLength

    /** Сколько кусков качать наперед. */
    fun readaheadPieces(pieceLength: Int): Int =
        (READAHEAD_BYTES / pieceLength).toInt().coerceIn(MIN_READAHEAD_PIECES, MAX_READAHEAD_PIECES)

    /** Строка состояния раздачи: шаблон из ресурсов (скорость, скачано, размер, пиры), единицы размера из ресурсов. */
    fun formatStats(template: String, units: List<String>, rate: Long, done: Long, size: Long, peers: Int): String =
        String.format(
            template,
            FileBrowserLogic.formatSize(rate, units), FileBrowserLogic.formatSize(done, units),
            FileBrowserLogic.formatSize(size, units), peers
        )

    /** Сколько кусков держать в окне загрузки впереди места чтения ([windowBytes] - объем буфера из настроек). */
    fun windowPieces(pieceLength: Int, windowBytes: Long = DEFAULT_WINDOW_BYTES): Int =
        (windowBytes / pieceLength).toInt().coerceIn(MIN_READAHEAD_PIECES, MAX_WINDOW_PIECES)

    /** Куски начала и конца файла (не меньше куска и [EDGE_BYTES]). */
    fun edgeRanges(fileOffset: Long, size: Long, pieceLength: Int): List<IntRange> {
        if (size <= 0) return emptyList()
        val edge = maxOf(pieceLength.toLong(), EDGE_BYTES).coerceAtMost(size)
        val head = pieceAt(fileOffset, 0, pieceLength)..pieceAt(fileOffset, edge - 1, pieceLength)
        val tail = pieceAt(fileOffset, size - edge, pieceLength)..pieceAt(fileOffset, size - 1, pieceLength)
        return listOf(head, tail)
    }

    // Запас видео перед стартом, когда интернет медленнее видео
    const val MIN_START_SECONDS = 10L
    // Скорость скачет: считаем по 80% текущей
    private const val SPEED_MARGIN = 0.8

    /**
     * Сколько байт скачать до старта, чтобы загрузка не отстала до конца файла:
     * при скорости S и битрейте B за время просмотра остатка R успеет скачаться R*S/B, остальное - заранее.
     * Плюс [MIN_START_SECONDS] видео. Интернет быстрее видео - 0: хватает буфера плеера.
     * [playbackSpeed] - скорость воспроизведения: в 2x видео расходуется вдвое быстрее.
     * @return байт (не больше [remainingBytes]); 0 - ждать не нужно или битрейт пока неизвестен
     */
    fun preloadBytes(
        fileSize: Long, durationMs: Long, remainingBytes: Long, speedBytesPerSec: Long, playbackSpeed: Float = 1f
    ): Long {
        if (fileSize <= 0 || durationMs <= 0 || remainingBytes <= 0) return 0
        val bitrate = fileSize * 1000.0 / durationMs * playbackSpeed.coerceAtLeast(0.1f)
        val speed = speedBytesPerSec * SPEED_MARGIN
        if (speed >= bitrate) return 0
        val deficit = remainingBytes * (1 - speed / bitrate)
        return (deficit + bitrate * MIN_START_SECONDS).toLong().coerceAtMost(remainingBytes)
    }

    /** Секунд до конца предзагрузки: [missingBytes] при скорости [speedBytesPerSec] (с округлением вверх); 0 - неизвестно. */
    fun waitSeconds(missingBytes: Long, speedBytesPerSec: Long): Long =
        if (missingBytes <= 0 || speedBytesPerSec <= 0) 0 else (missingBytes + speedBytesPerSec - 1) / speedBytesPerSec

    /** Байт файла размером [size], соответствующий [positionMs] из [durationMs] (битрейт считаем ровным). */
    fun byteAt(positionMs: Long, durationMs: Long, size: Long): Long {
        if (durationMs <= 0 || positionMs <= 0 || size <= 0) return 0
        return (size * (positionMs.toDouble() / durationMs)).toLong().coerceAtMost(size - 1)
    }

    /**
     * Сколько байт скачано подряд от [position] файла: целые куски по [have], а в недокачанном куске -
     * блоки [blockSize] по [haveBlock] (кусок 8-16 МБ иначе не считается, пока не скачан весь).
     */
    fun readyFrom(
        fileOffset: Long, position: Long, size: Long, pieceLength: Int, have: (Int) -> Boolean,
        blockSize: Int = pieceLength, haveBlock: (piece: Int, block: Int) -> Boolean = { _, _ -> false }
    ): Long {
        if (size <= 0 || position >= size) return 0
        val start = fileOffset + position
        val end = fileOffset + size
        var at = start
        while (at < end) {
            val piece = (at / pieceLength).toInt()
            val pieceStart = piece.toLong() * pieceLength
            at = if (have(piece)) pieceStart + pieceLength else {
                val block = ((at - pieceStart) / blockSize).toInt()
                if (!haveBlock(piece, block)) break
                pieceStart + (block + 1).toLong() * blockSize
            }
        }
        return minOf(at, end) - start
    }

    /** Очередь части раздачи, нужной превью, среди частей плеера. */
    enum class PreviewTurn { LAST, AFTER_PLAYER, FIRST }

    /**
     * Пользователь смотрит на превью ([isUrgent]) - часть идет вперед плеера, пока у него есть запас, и сразу назад, когда
     * он остался без части, которую читает ([wasFirst] - она уже впереди).
     * @param playerHas скачано ли у плеера нужное: true - только самое срочное, false - весь запас
     */
    fun previewTurn(isUrgent: Boolean, wasFirst: Boolean, playerHas: (onlyUrgent: Boolean) -> Boolean): PreviewTurn = when {
        !isUrgent -> PreviewTurn.LAST
        playerHas(wasFirst) -> PreviewTurn.FIRST
        else -> PreviewTurn.AFTER_PLAYER
    }

    /** Срочная часть для превью качается одна: ждет, пока есть другая срочная, кроме той, место которой занимает ([instead]). */
    fun mustWait(piece: Int, instead: Int?, urgent: Set<Int>): Boolean = urgent.any { it != piece && it != instead }
}
