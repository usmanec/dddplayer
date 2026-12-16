package top.rootu.dddplayer.utils

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.OpenableColumns
import androidx.core.net.toUri
import org.json.JSONArray
import org.json.JSONObject
import top.rootu.dddplayer.logic.SkipSegmentsLogic
import top.rootu.dddplayer.model.EndingOverlay
import top.rootu.dddplayer.R
import top.rootu.dddplayer.model.HistorySource
import top.rootu.dddplayer.model.MediaItem
import top.rootu.dddplayer.model.SkipSegment
import top.rootu.dddplayer.model.SubtitleItem
import top.rootu.dddplayer.model.UrlQuality

object IntentUtils {

    const val QUALITY_HEADER = "X-DDD-Quality"
    const val QUALITY_SOURCES_HEADER = "X-DDD-Quality-Sources"
    const val ITEM_KEYS_HEADER = "X-DDD-Item-Keys"
    const val POSITIONS_HEADER = "X-DDD-Positions"
    const val AUDIO_OVERLAY_HEADER = "X-DDD-Audio-Overlay"
    const val SEGMENTS_HEADER = "X-DDD-Segments"
    const val VOICEOVER_PATH_HEADER = "X-DDD-Voiceover-Path"
    const val AUDIO_HEADER = "X-DDD-Audio"

    // Внутренние ключи стартового экрана (FileBrowserActivity -> PlayerActivity), внешним приложениям не нужны
    const val EXTRA_HISTORY_KIND = "top.rootu.dddplayer.history_kind"
    const val EXTRA_HISTORY_SOURCE = "top.rootu.dddplayer.history_source"
    const val EXTRA_HISTORY_NAME = "top.rootu.dddplayer.history_name"
    // Ссылка может быть плейлистом без расширения .m3u (например, get.php?...): проверить содержимое
    const val EXTRA_FORCE_M3U = "top.rootu.dddplayer.force_m3u"
    // Внутренний: серия раздачи (torrent://), с которой продолжить
    const val EXTRA_START_URI = "top.rootu.dddplayer.start_uri"
    // Сезон и серия, если файл по uri/имени не найден (int)
    const val EXTRA_START_SEASON = "top.rootu.dddplayer.start_season"
    const val EXTRA_START_EPISODE = "top.rootu.dddplayer.start_episode"

    /** Источник для истории "Продолжить просмотр" или null, если видео открыто не со стартового экрана. */
    fun parseHistorySource(intent: Intent): HistorySource? {
        val kind = intent.getStringExtra(EXTRA_HISTORY_KIND) ?: return null
        val source = intent.getStringExtra(EXTRA_HISTORY_SOURCE) ?: return null
        return HistorySource(kind, source, intent.getStringExtra(EXTRA_HISTORY_NAME).orEmpty())
    }

    fun isForceM3u(intent: Intent): Boolean = intent.getBooleanExtra(EXTRA_FORCE_M3U, false)

    fun startUri(intent: Intent): String? = intent.getStringExtra(EXTRA_START_URI)

    fun startSeason(intent: Intent): Int? = intent.getIntExtra(EXTRA_START_SEASON, -1).takeIf { it >= 0 }

    fun startEpisode(intent: Intent): Int? = intent.getIntExtra(EXTRA_START_EPISODE, -1).takeIf { it > 0 }

    /**
     * Парсит Intent и возвращает список медиа-элементов и стартовую позицию.
     * Требует Context для разрешения имен файлов из content:// URI.
     */
    fun parseIntent(context: Context, intent: Intent): Pair<List<MediaItem>, Int> {
        val dataUri = intent.data
        val extras = intent.extras ?: Bundle.EMPTY

        // 1. Проверяем, есть ли специфичный список воспроизведения (внутренний формат)
        val videoListUris = getParcelableArrayCompat(extras, "video_list")

        if (!videoListUris.isNullOrEmpty()) {
            // --- PLAYLIST MODE (Внутренний запуск) ---
            return parseInternalPlaylist(extras, videoListUris, dataUri)
        }

        // 2. Проверяем одиночный файл (Запуск из файлового менеджера или ACTION_VIEW)
        if (dataUri != null) {
            return parseSingleFile(context, intent)
        }

        // 3. Пусто
        return Pair(emptyList(), 0)
    }

    private fun parseSingleFile(context: Context, intent: Intent): Pair<List<MediaItem>, Int> {
        val uri = intent.data ?: return Pair(emptyList(), 0)
        val extras = intent.extras ?: Bundle.EMPTY

        // Пытаемся найти заголовок в Extras (некоторые приложения передают его)
        var title = extras.getString("title") ?: extras.getString("android.intent.extra.TITLE")

        // Если заголовка нет, пытаемся получить имя файла из URI
        val filename = resolveFileName(context, uri)

        if (title.isNullOrEmpty()) {
            title = filename ?: uri.lastPathSegment ?: context.getString(R.string.video_default_title)
        }

        val startPosition = getLongExtraCompat(extras, "position")
        // Single poster
        val singlePoster = extras.getString("thumbnail")
        // Single Video Subtitles
        val singleSubs = parseSubtitles(extras, "subs")

        val headers = parseHeaders(extras)
        val urlQualities = parseUrlQualities(extras).ifEmpty { parseUrlQualitiesFromHeaders(headers) }
        val audioOverlays = parseAudioOverlays(headers)
        val skipSegments = parseSkipSegments(headers)
        val audioHints = parseAudioHints(headers)

        val item = MediaItem(
            uri = uri,
            title = title,
            filename = filename,
            posterUri = singlePoster?.toUri(),
            headers = stripQualityHeaders(headers),
            // Если субтитры не переданы, ищем рядом с файлом (movie.mkv -> movie.srt)
            subtitles = singleSubs.ifEmpty { SubtitleFinder.findSidecarSubtitles(uri) },
            startPositionMs = startPosition,
            urlQualities = urlQualities,
            voiceoverSourceUrl = voiceoverSourceUrl(headers, uri),
            resumeKey = parseItemKeys(headers)[0],
            knownPositionMs = parseItemPositions(headers)[0] ?: 0L,
            endingOverlay = audioOverlays[0],
            skipSegments = skipSegments[0]?.segments.orEmpty(),
            skipSegmentsUrls = skipSegments[0]?.urls.orEmpty(),
            skipAniskipUrls = skipSegments[0]?.aniskip.orEmpty(),
            audioNames = audioHints[0]?.names.orEmpty(),
            audioPick = audioHints[0]?.pick
        )

        // A single URL may point at an M3U list; keep the caller's start index
        // so the expansion can begin at the requested episode.
        return Pair(listOf(item), extras.getInt("start_index", 0))
    }

    private fun parseInternalPlaylist(
        extras: Bundle,
        videoListUris: Array<Parcelable>,
        dataUri: Uri?
    ): Pair<List<MediaItem>, Int> {
        val names = getSmartStringArray(extras, "video_list.name")
        val filenames = getSmartStringArray(extras, "video_list.filename")
        val posters = getSmartStringArray(extras, "video_list.thumbnail")
        val playlistSubsBundles = getParcelableArrayListCompat<Bundle>(extras, "video_list.subtitles")

        val headers = parseHeaders(extras)
        val urlQualities = parseUrlQualities(extras).ifEmpty { parseUrlQualitiesFromHeaders(headers) }
        val qualitySources = parseQualitySources(headers)
        val inlineQualities = parseInlineQualitySources(headers)
        val itemKeys = parseItemKeys(headers)
        val itemPositions = parseItemPositions(headers)
        val audioOverlays = parseAudioOverlays(headers)
        val skipSegments = parseSkipSegments(headers)
        val audioHints = parseAudioHints(headers)
        val cleanHeaders = stripQualityHeaders(headers)

        val playlist = mutableListOf<MediaItem>()
        // Видео плейлиста обычно лежат в одной папке: читаем ее для поиска субтитров один раз
        val listDir = SubtitleFinder.cachedLister()
        // Стартовый элемент: явный start_index, либо элемент, совпадающий с intent.data (ниже)
        var startIndex = extras.getInt("start_index", 0)

        for (i in videoListUris.indices) {
            val uri = (videoListUris[i] as? Uri) ?: (videoListUris[i] as? String)?.toUri() ?: continue

            var title = names?.getOrNull(i)
            if (title.isNullOrEmpty()) title = filenames?.getOrNull(i)
            if (title.isNullOrEmpty()) title = uri.lastPathSegment

            val itemSubs = if (playlistSubsBundles != null && i < playlistSubsBundles.size) {
                parseSubtitles(playlistSubsBundles[i], "uris", "names")
            } else {
                emptyList()
            }

            // Если dataUri совпадает с текущим элементом списка, берем позицию из extras
            val pos = if (dataUri != null && uri == dataUri) getLongExtraCompat(extras, "position") else 0L
            if (dataUri != null && uri == dataUri) startIndex = i

            playlist.add(
                MediaItem(
                    uri = uri,
                    title = title,
                    filename = filenames?.getOrNull(i),
                    posterUri = posters?.getOrNull(i)?.takeIf { it.isNotEmpty() }?.toUri(),
                    headers = cleanHeaders,
                    subtitles = itemSubs.ifEmpty { SubtitleFinder.findSidecarSubtitles(uri, listDir) },
                    startPositionMs = pos,
                    urlQualities = inlineQualities[i] ?: emptyList(),
                    qualitySourceUrl = qualitySources[i],
                    voiceoverSourceUrl = voiceoverSourceUrl(headers, uri),
                    resumeKey = itemKeys[i],
                    knownPositionMs = itemPositions[i] ?: 0L,
                    endingOverlay = audioOverlays[i],
                    skipSegments = skipSegments[i]?.segments.orEmpty(),
                    skipSegmentsUrls = skipSegments[i]?.urls.orEmpty(),
                    skipAniskipUrls = skipSegments[i]?.aniskip.orEmpty(),
                    audioNames = audioHints[i]?.names.orEmpty(),
                    audioPick = audioHints[i]?.pick
                )
            )
        }
        startIndex = startIndex.coerceIn(0, (playlist.size - 1).coerceAtLeast(0))

        // Качества относятся к текущей серии, а не ко всему плейлисту.
        if (urlQualities.isNotEmpty() && playlist.isNotEmpty()) {
            playlist[startIndex] = playlist[startIndex].copy(urlQualities = urlQualities)
        }

        return Pair(playlist, startIndex)
    }

    /**
     * URL-качества одного видео.
     *
     * Поддерживаются:
     *  - ddd_quality: JSON-строка [{"name":"1080p","url":"..."}] или {"1080p":"..."};
     *  - quality: JSON-строка или Bundle (на случай, если Lampa передаст карту как Bundle).
     */
    private fun parseUrlQualities(extras: Bundle): List<UrlQuality> {
        extras.getString("ddd_quality")?.let { return parseUrlQualitiesJson(it) }
        extras.getString("quality")?.let { return parseUrlQualitiesJson(it) }

        val qualityBundle = extras.getBundle("quality") ?: return emptyList()
        val result = mutableListOf<UrlQuality>()

        for (key in qualityBundle.keySet()) {
            when (val value = qualityBundle.get(key)) {
                is String -> if (value.isNotBlank()) result.add(UrlQuality(key, value))
                is Bundle -> {
                    val url = value.getString("url") ?: value.getString("link") ?: continue
                    if (url.isNotBlank()) {
                        val label = value.getString("label")?.takeIf { it.isNotBlank() } ?: key
                        result.add(UrlQuality(label, url))
                    }
                }
            }
        }

        return result
    }

    /**
     * Запасной транспорт для приложений, которые не пробрасывают произвольные
     * extras, но пробрасывают HTTP-заголовки (Lampa Android -> DDD):
     * X-DDD-Quality: [{"name":"1080p","url":"..."}]
     */
    private fun parseUrlQualitiesFromHeaders(headers: Map<String, String>): List<UrlQuality> {
        val raw = headers.entries
            .firstOrNull { it.key.equals(QUALITY_HEADER, ignoreCase = true) }
            ?.value
            ?: return emptyList()

        return parseUrlQualitiesJson(raw)
    }

    /** Служебные заголовки не должны уходить на сервер видео. */
    private fun stripQualityHeaders(headers: Map<String, String>): Map<String, String> {
        return headers.filterKeys {
            !it.equals(QUALITY_HEADER, ignoreCase = true) &&
                !it.equals(QUALITY_SOURCES_HEADER, ignoreCase = true) &&
                !it.equals(ITEM_KEYS_HEADER, ignoreCase = true) &&
                !it.equals(POSITIONS_HEADER, ignoreCase = true) &&
                !it.equals(AUDIO_OVERLAY_HEADER, ignoreCase = true) &&
                !it.equals(SEGMENTS_HEADER, ignoreCase = true) &&
                !it.equals(VOICEOVER_PATH_HEADER, ignoreCase = true) &&
                !it.equals(AUDIO_HEADER, ignoreCase = true)
        }
    }

    private fun headerJson(headers: Map<String, String>, name: String): JSONObject? {
        val raw = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value ?: return null
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    /**
     * X-DDD-Voiceover-Path: /voiceovers — озвучки серии отдает адрес самой серии с этим путем
     * (query остается прежним). Заголовок один на весь плейлист и не зависит от индексов:
     * Lampa Android может передать и весь список, и одну серию из него.
     */
    private fun voiceoverSourceUrl(headers: Map<String, String>, uri: Uri): String? {
        val path = headers.entries.firstOrNull { it.key.equals(VOICEOVER_PATH_HEADER, ignoreCase = true) }?.value
        if (path.isNullOrBlank() || !path.startsWith("/")) return null
        if (uri.scheme != "http" && uri.scheme != "https") return null
        // Путь приходит таким, каким стоит в адресе, то есть уже закодированным
        return uri.buildUpon().encodedPath(path).build().toString()
    }

    /** X-DDD-Item-Keys: {"0":"rezka:10877:56:1:1", ...} — индекс в video_list -> стабильный ключ. */
    private fun parseItemKeys(headers: Map<String, String>): Map<Int, String> {
        val obj = headerJson(headers, ITEM_KEYS_HEADER) ?: return emptyMap()
        val result = mutableMapOf<Int, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val index = key.toIntOrNull() ?: continue
            val value = obj.optString(key, "")
            if (value.isNotBlank()) result[index] = value
        }
        return result
    }

    /** X-DDD-Positions: {"1":734000, ...} — индекс в video_list -> позиция в мс. */
    private fun parseItemPositions(headers: Map<String, String>): Map<Int, Long> {
        val obj = headerJson(headers, POSITIONS_HEADER) ?: return emptyMap()
        val result = mutableMapOf<Int, Long>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val index = key.toIntOrNull() ?: continue
            val value = obj.optLong(key, 0L)
            if (value > 0) result[index] = value
        }
        return result
    }

    /**
     * X-DDD-Audio-Overlay: {"0":{"music":"https://.../ending.m4a","segments":"https://.../skip-times?malId=1&episode=2"}}
     * — музыка на участок видео для каждого элемента плейлиста.
     */
    private fun parseAudioOverlays(headers: Map<String, String>): Map<Int, EndingOverlay> {
        val obj = headerJson(headers, AUDIO_OVERLAY_HEADER) ?: return emptyMap()
        val result = mutableMapOf<Int, EndingOverlay>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val index = key.toIntOrNull() ?: continue
            val value = obj.optJSONObject(key) ?: continue
            val music = value.optString("music", "")
            val segments = value.optString("segments", "")
            if (music.isNotBlank() && segments.isNotBlank()) {
                result[index] = EndingOverlay(music, segments)
            }
        }
        return result
    }

    /**
     * X-DDD-Audio: {"0":{"names":["Рус. Дублированный","Eng.Original"],"pick":1}} — для элемента плейлиста
     * названия звуковых дорожек в порядке потока (HLS-рендишены без имен в метаданных) и номер дорожки (с 0),
     * которую включить при старте. Оба ключа необязательны; пустая или битая запись — ничего.
     */
    private class AudioHint(val names: List<String>, val pick: Int?)

    private fun parseAudioHints(headers: Map<String, String>): Map<Int, AudioHint> {
        val obj = headerJson(headers, AUDIO_HEADER) ?: return emptyMap()
        val result = mutableMapOf<Int, AudioHint>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val index = key.toIntOrNull() ?: continue
            val value = obj.optJSONObject(key) ?: continue
            val arr = value.optJSONArray("names")
            val names = if (arr == null) emptyList() else (0 until arr.length()).map { arr.optString(it, "") }
            val pick = if (value.has("pick")) value.optInt("pick", -1).takeIf { it >= 0 } else null
            if (names.any { it.isNotBlank() } || pick != null) result[index] = AudioHint(names, pick)
        }
        return result
    }

    /**
     * X-DDD-Segments: {"0":[{"type":"op","startTime":0,"endTime":89},...],"1":"https://...",
     * "2":{"segments":[...],"url":"https://..." или ["https://...","https://..."]}} — для элемента плейлиста
     * готовые сегменты пропуска, адреса, откуда плеер скачает их сам (по порядку, до первого с сегментами),
     * или то и другое (объект, ключи необязательны).
     */
    private class SkipSource(val segments: List<SkipSegment>, val urls: List<String>, val aniskip: List<String>)

    private fun parseSkipSegments(headers: Map<String, String>): Map<Int, SkipSource> {
        val obj = headerJson(headers, SEGMENTS_HEADER) ?: return emptyMap()
        val result = mutableMapOf<Int, SkipSource>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val index = key.toIntOrNull() ?: continue
            val source = when (val value = obj.opt(key)) {
                is JSONArray -> SkipSource(SkipSegmentsLogic.parseInline(value), emptyList(), emptyList())
                is String -> SkipSource(emptyList(), httpUrls(value), emptyList())
                is JSONObject -> SkipSource(
                    value.optJSONArray("segments")?.let { SkipSegmentsLogic.parseInline(it) }.orEmpty(),
                    httpUrls(value.opt("url")),
                    httpUrls(value.opt("aniskip"))
                )
                else -> continue
            }
            if (source.segments.isNotEmpty() || source.urls.isNotEmpty() || source.aniskip.isNotEmpty()) result[index] = source
        }
        return result
    }

    /** Адрес-строка или массив адресов; не http(s) отбрасываются. */
    private fun httpUrls(value: Any?): List<String> {
        val raw = when (value) {
            is String -> listOf(value)
            is JSONArray -> (0 until value.length()).mapNotNull { value.optString(it, null) }
            else -> emptyList()
        }
        return raw.map { it.trim() }.filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    /**
     * Карта "индекс серии в video_list" -> адрес, отдающий список качеств.
     * Lampa Android передаёт в video_list только URL, поэтому качества для
     * остальных серий приходят отдельным заголовком.
     */
    private fun parseQualitySources(headers: Map<String, String>): Map<Int, String> {
        val raw = headers.entries
            .firstOrNull { it.key.equals(QUALITY_SOURCES_HEADER, ignoreCase = true) }
            ?.value
            ?: return emptyMap()

        val result = mutableMapOf<Int, String>()

        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val index = key.toIntOrNull() ?: continue
                // Inline lists are handled by parseInlineQualitySources
                val value = obj.opt(key) as? String ?: continue
                if (value.isNotBlank()) result[index] = value
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return result
    }

    /**
     * Готовые качества серий из того же заголовка: значение — массив
     * [{"name":"1080p","url":"..."}] вместо адреса. Так плагин передаёт уже
     * разрешённые плейлисты (например, HDrezka), где запрашивать нечего.
     */
    private fun parseInlineQualitySources(headers: Map<String, String>): Map<Int, List<UrlQuality>> {
        val raw = headers.entries
            .firstOrNull { it.key.equals(QUALITY_SOURCES_HEADER, ignoreCase = true) }
            ?.value
            ?: return emptyMap()

        val result = mutableMapOf<Int, List<UrlQuality>>()

        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val index = key.toIntOrNull() ?: continue
                val value = obj.opt(key) as? JSONArray ?: continue
                val list = parseUrlQualitiesJson(value.toString())
                if (list.isNotEmpty()) result[index] = list
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return result
    }

    private fun parseUrlQualitiesJson(raw: String): List<UrlQuality> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()

        val result = mutableListOf<UrlQuality>()

        try {
            if (text.startsWith("[")) {
                val array = JSONArray(text)
                for (i in 0 until array.length()) {
                    when (val value = array.opt(i)) {
                        is JSONObject -> {
                            val url = value.optString("url").ifBlank { value.optString("link") }
                            if (url.isBlank()) continue
                            val name = value.optString("name").ifBlank {
                                value.optString("label").ifBlank { "Quality ${result.size + 1}" }
                            }
                            result.add(UrlQuality(name, url))
                        }
                        is String -> if (value.isNotBlank()) {
                            result.add(UrlQuality("Quality ${result.size + 1}", value))
                        }
                    }
                }
            } else if (text.startsWith("{")) {
                val obj = JSONObject(text)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.opt(key)
                    val url = when (value) {
                        is String -> value
                        is JSONObject -> value.optString("url").ifBlank { value.optString("link") }
                        else -> ""
                    }
                    if (url.isBlank()) continue
                    val label = if (value is JSONObject) {
                        value.optString("label").ifBlank { key }
                    } else key
                    result.add(UrlQuality(label, url))
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        val seen = mutableSetOf<String>()
        return result.filter { seen.add(it.url) }
    }

    // Заголовки передаются массивом ["Имя", "Значение", "Имя", "Значение", ...]
    private fun parseHeaders(extras: Bundle): Map<String, String> {
        val headersArray = getSmartStringArray(extras, "headers") ?: return emptyMap()
        val result = mutableMapOf<String, String>()
        for (i in 0 until headersArray.size - 1 step 2) {
            val key = headersArray[i]
            if (key.isNotBlank()) result[key] = headersArray[i + 1]
        }
        return result
    }

    // Позиция может прийти как Int, Long или String (разные приложения передают по-разному)
    @Suppress("DEPRECATION")
    private fun getLongExtraCompat(bundle: Bundle, key: String, defaultValue: Long = 0L): Long {
        return when (val value = bundle.get(key)) {
            is Long -> value
            is Int -> value.toLong()
            is String -> value.toLongOrNull() ?: defaultValue
            else -> defaultValue
        }
    }

    /**
     * Извлекает реальное имя файла из content:// URI.
     */
    fun resolveFileName(context: Context, uri: Uri): String? {
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            try {
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index != -1) {
                            return cursor.getString(index)
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        // Fallback для file:// или если query не сработал
        return uri.lastPathSegment
    }

    /**
     * Пытается извлечь массив строк любым доступным способом.
     * Поддерживает: String[], ArrayList<String>, CharSequence[]
     */
    private fun getSmartStringArray(bundle: Bundle, key: String): Array<String>? {
        val strArray = bundle.getStringArray(key)
        if (strArray != null) return strArray

        val strList = bundle.getStringArrayList(key)
        if (strList != null) return strList.toTypedArray()

        val charSeqArray = bundle.getCharSequenceArray(key)
        if (charSeqArray != null) {
            return charSeqArray.map { it.toString() }.toTypedArray()
        }

        val charSeqList = bundle.getCharSequenceArrayList(key)
        if (charSeqList != null) {
            return charSeqList.map { it.toString() }.toTypedArray()
        }

        return null
    }

    private fun parseSubtitles(bundle: Bundle, keyUri: String, keyName: String = "$keyUri.name"): List<SubtitleItem> {
        val uris = getParcelableArrayCompat(bundle, keyUri) ?: return emptyList()
        val names = getSmartStringArray(bundle, keyName)
        val filenames = getSmartStringArray(bundle, "$keyUri.filename")

        val list = mutableListOf<SubtitleItem>()
        for (i in uris.indices) {
            val uri = (uris[i] as? Uri) ?: (uris[i] as? String)?.toUri() ?: continue
            list.add(
                SubtitleItem(
                    uri,
                    names?.getOrNull(i),
                    filenames?.getOrNull(i),
                    MediaFormatHelper.getSubtitleMimeType(uri)
                )
            )
        }
        return list
    }

    // Универсальный метод для получения массива Parcelable (совместимость с API 33+)
    @Suppress("DEPRECATION")
    private fun getParcelableArrayCompat(bundle: Bundle, key: String): Array<Parcelable>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            bundle.getParcelableArray(key, Parcelable::class.java)
        } else {
            bundle.getParcelableArray(key)
        } ?: run {
            // Fallback: некоторые передают ArrayList вместо Array
            getParcelableArrayListCompat<Parcelable>(bundle, key)?.toTypedArray()
        } ?: run {
            // Fallback: строки
            bundle.getStringArrayList(key)?.map { it.toUri() }?.toTypedArray()
        } ?: run {
            // Fallback: String[] (в т.ч. adb am start --esa)
            bundle.getStringArray(key)?.map { it.toUri() }?.toTypedArray()
        }
    }

    // Универсальный метод для получения ArrayList (совместимость с API 33+)
    @Suppress("DEPRECATION")
    private inline fun <reified T : Parcelable> getParcelableArrayListCompat(bundle: Bundle, key: String): ArrayList<T>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            bundle.getParcelableArrayList(key, T::class.java)
        } else {
            bundle.getParcelableArrayList(key)
        }
    }
}