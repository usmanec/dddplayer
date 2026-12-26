package top.rootu.dddplayer.logic

import android.util.Log
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import top.rootu.dddplayer.BuildConfig
import top.rootu.dddplayer.utils.LegacyTls.withLegacyTrust
import java.io.File
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.TimeUnit

/**
 * "Find subtitles": the video's name → IMDb id (Cinemeta) → subtitles (SubtitleDB). Neither needs a key.
 * With the user's key, OpenSubtitles.com is asked too.
 * All calls block: use off the main thread.
 */
object SubtitleSearch {

    data class Query(
        val title: String,
        val year: Int? = null,
        val season: Int? = null,
        val episode: Int? = null,
        /** Known from the app that started the player: no search by name then. */
        val tmdb: Int? = null,
        /** Typed by the user: with no year the first match is trusted. */
        val typed: Boolean = false
    )
    data class Hit(
        val id: Long,
        val language: String,
        val release: String,
        val format: String,
        /** [id] is then an OpenSubtitles file_id. */
        val openSubtitles: Boolean = false,
        val forced: Boolean = false,
        val hearingImpaired: Boolean = false
    )

    /** [title] is what was matched, so the user sees if it is the wrong film. */
    data class Result(val title: String, val hits: List<Hit>, val keyRejected: Boolean = false)

    private const val TAG = "DDDSubSearch"
    private const val CLIENT_NAME = "dddplayer"
    private const val OPEN_SUBTITLES = "https://api.opensubtitles.com/api/v1"
    private const val MAX_BYTES = 5L * 1024 * 1024
    private const val PER_LANGUAGE = 10
    private val FORMATS = setOf("srt", "vtt", "ass", "ssa")

    private val EXTENSION = Regex("(?i)\\.(mkv|mp4|avi|ts|m2ts|mov|webm|m3u8|mpd|m4v)$")
    private val EPISODE = Regex("(?i)\\bS(\\d{1,2}) ?E(\\d{1,3})\\b|\\b(\\d{1,2})x(\\d{2})\\b")
    private val YEAR = Regex("\\b(19|20)\\d{2}\\b")
    private val TAGS = Regex("(?i)\\b(2160p|1080[pi]|720p|480p|4K|UHD|HDR|BDRip|BDRemux|BluRay|WEB[- ]?DL|WEBRip|HDRip|HDTV|DVDRip)\\b")
    // Lampa's online episodes carry no show name: "S2 / Серия 3 - Name"
    private val NAMELESS = Regex("(?i)^\\s*((S|Сезон|Season) ?\\d+ ?/|(\\d+ )?(серия|серія|серыя|эпизод|епізод|episode)\\b)")
    // Its season and episode: "S2 / Серия 3", "Сезон 2 / 5 серия"
    private val NAMELESS_EPISODE = Regex("(?:^|[^a-zA-Zа-яА-Я0-9])(?:[Ss]|[Сс]езон|[Ss]eason) ?(\\d{1,3}) ?/ ?\\D*(\\d{1,4})")
    private val TYPED_EPISODE = Regex("(?i)[ ._-]*\\bS(\\d{1,2})[ ._-]*E(\\d{1,3})\\s*$")
    // In parentheses only: "Blade Runner 2049" is a name
    private val TYPED_YEAR = Regex("\\s*\\(((?:19|20)\\d{2})\\)\\s*$")
    private val FILLER = setOf("the", "and", "part", "season", "episode", "movie", "film", "ova", "special")
    private val QUALITIES = setOf("144", "240", "360", "480", "720", "1080", "1440", "2160")
    private val JUNK = setOf("index", "master", "video", "playlist", "manifest", "stream", "movie", "play")

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .withLegacyTrust()
            .build()
    }

    // OkHttp would carry Api-Key over to another host on a redirect
    private val keyedClient by lazy { client.newBuilder().followRedirects(false).build() }

    /** The first name that tells an episode wins, otherwise the first one with a usable title. */
    fun query(vararg names: String?): Query? {
        val parsed = names.mapNotNull { it?.let(::parseName) }
        // Beside "S2 / Серия 3" a link's "a1b2c3d4.mp4" is no film's name
        val nameless = names.any { it != null && NAMELESS.containsMatchIn(it) }
        return parsed.firstOrNull { it.episode != null } ?: parsed.firstOrNull().takeIf { !nameless }
    }

    fun parseName(name: String): Query? {
        if (NAMELESS.containsMatchIn(name)) return null
        val text = name.replace(EXTENSION, "").replace('.', ' ').replace('_', ' ')
        val episode = EPISODE.find(text)
        // A number at the very start is the title itself: "1917", "2012 (2009)"
        val year = YEAR.findAll(text).lastOrNull { it.range.first > 0 }
        val end = listOfNotNull(
            episode?.range?.first, year?.range?.first, TAGS.find(text)?.range?.first
        ).minOrNull() ?: text.length
        val title = text.substring(0, end)
            .replace(Regex("\\[[^\\]]*]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim(' ', '-', '(', '[', '/', '|', ':')
        if (title.none { it.isLetterOrDigit() } || title.lowercase() in JUNK) return null
        if (title.length > 4 && title.all { it.isDigit() }) return null
        // "720.mp4" of a CDN link is a quality, not a title
        if (episode == null && year == null && title.removeSuffix("p") in QUALITIES) return null
        val season = episode?.let { (it.groups[1] ?: it.groups[3])?.value?.toInt() }
        val number = episode?.let { (it.groups[2] ?: it.groups[4])?.value?.toInt() }
        return Query(title, year?.value?.toInt(), season, number)
    }

    /**
     * What the user typed instead of the video's name: "Title", "Title (1999)" or "Title S02E03".
     * The episode being played stays, a special (season 0) is looked for as a film of its own.
     * null: no title, or an episode with an unknown number (a film's subtitles must not be loaded for it).
     */
    fun typedQuery(typed: String, playing: Query?, videoTitle: String?): Query? {
        val marker = TYPED_EPISODE.find(typed)
        val named = if (marker != null) typed.substring(0, marker.range.first) else typed
        val year = TYPED_YEAR.find(named)
        val title = (if (year != null) named.substring(0, year.range.first) else named).trim()
        if (title.isEmpty()) return null
        val nameless = videoTitle?.takeIf { playing == null && NAMELESS.containsMatchIn(it) }
        val numbers = marker ?: nameless?.let { NAMELESS_EPISODE.find(it) ?: return null }
        val season = if (numbers != null) numbers.groupValues[1].toInt() else playing?.season
        val episode = if (numbers != null) numbers.groupValues[2].toInt() else playing?.episode
        val special = marker == null && season == 0
        return Query(
            title, year?.groupValues?.get(1)?.toInt(),
            season.takeIf { !special }, episode.takeIf { !special }, typed = true
        )
    }

    /**
     * The same video by its [named] query, for when TMDB's number finds nothing.
     * A show's item named with no episode carries the episode's own title, not the show's: null then.
     */
    fun byName(query: Query, named: Query?): Query? = named
        ?.takeIf { (it.episode != null) == (query.episode != null) }
        ?.copy(season = query.season, episode = query.episode)

    /** null: the request failed. An empty list: nothing was found. */
    fun search(query: Query, languages: List<String>, key: String = ""): Result? {
        var imdb: String? = null
        var matched: String? = null
        val free = try {
            if (query.tmdb != null) searchByTmdb(query, languages)
            else searchByName(query, languages) { id, name -> imdb = id; matched = label(name, query) }
        } catch (e: NotFound) {
            Result(matched ?: query.title, emptyList())
        } catch (e: Exception) {
            Log.w(TAG, "search failed: ${e.message}")
            null
        }
        if (key.isEmpty()) return free
        // What was matched, even if SubtitleDB then failed: OpenSubtitles is asked for that id
        val title = matched ?: free?.title ?: label(query.title, query)
        val own = try {
            val request = openSubtitles(openSubtitlesUrl(query, imdb, languages), key)
            val byTitleOnly = query.tmdb == null && imdb == null && query.episode == null
            parseOpenSubtitles(JSONObject(execute(request)), languages, query.title.takeIf { byTitleOnly })
        } catch (e: KeyRejected) {
            return Result(title, free?.hits.orEmpty(), keyRejected = true)
        } catch (e: Exception) {
            // The class only: a message may quote the key
            Log.w(TAG, "OpenSubtitles search failed: ${e.javaClass.simpleName}")
            return free
        }
        if (own.isEmpty()) return free
        return Result(title, ordered(own + free?.hits.orEmpty(), languages))
    }

    fun openSubtitlesUrl(query: Query, imdb: String?, languages: List<String>): HttpUrl {
        // Sorted lowercase parameters, else the API answers with a redirect
        val params = sortedMapOf<String, String>()
        val episode = query.episode != null
        val id = imdb?.removePrefix("tt")?.trimStart('0')
        when {
            query.tmdb != null -> params[if (episode) "parent_tmdb_id" else "tmdb_id"] = "${query.tmdb}"
            id != null -> params[if (episode) "parent_imdb_id" else "imdb_id"] = id
            else -> {
                params["query"] = query.title.lowercase()
                query.year?.takeIf { !episode }?.let { params["year"] = "$it" }
            }
        }
        if (episode) {
            params["season_number"] = "${query.season}"
            params["episode_number"] = "${query.episode}"
        }
        params["languages"] = languages.sorted().joinToString(",")
        val url = "$OPEN_SUBTITLES/subtitles".toHttpUrl().newBuilder()
        // A space as «+»: «%20» is redirected too, and redirects are not followed with the key
        params.toSortedMap().forEach { (name, value) -> url.addEncodedQueryParameter(name, URLEncoder.encode(value, "UTF-8")) }
        return url.build()
    }

    /** [title]: searched by it alone, OpenSubtitles answers with anything then: only the rows that name it are kept. */
    fun parseOpenSubtitles(json: JSONObject, languages: List<String>, title: String? = null): List<Hit> {
        val data = json.optJSONArray("data") ?: return emptyList()
        val all = (0 until data.length()).mapNotNull { data.getJSONObject(it).optJSONObject("attributes") }
        val rows = if (title == null) all else naming(all, title)
        val hits = rows.mapNotNull { attributes ->
            val file = attributes.optJSONArray("files")?.optJSONObject(0) ?: return@mapNotNull null
            val id = file.optLong("file_id").takeIf { it > 0 } ?: return@mapNotNull null
            val release = if (attributes.isNull("release")) "" else attributes.optString("release")
            Hit(
                id, attributes.optString("language").lowercase(), release, "srt", openSubtitles = true,
                forced = attributes.optBoolean("foreign_parts_only"),
                hearingImpaired = attributes.optBoolean("hearing_impaired")
            )
        }
        return ordered(hits, languages)
    }

    // Accents and apostrophes are spelled both ways in release names: "Pokémon", "Ocean's"
    private fun words(text: String): List<String> = Normalizer.normalize(text, Normalizer.Form.NFKD)
        .replace(Regex("[\\p{M}'’]"), "").lowercase()
        .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }

    private fun naming(rows: List<JSONObject>, title: String): List<JSONObject> {
        val named = rows.map { row ->
            val feature = row.optJSONObject("feature_details")
            val file = row.optJSONArray("files")?.optJSONObject(0)
            row to words(
                listOf(
                    row.optString("release"), file?.optString("file_name"), feature?.optString("title"),
                    feature?.optString("movie_name"), feature?.optString("parent_title")
                ).joinToString(" ")
            ).toSet()
        }
        fun with(wanted: List<String>) = named.filter { it.second.containsAll(wanted) }.map { it.first }
        val all = words(title)
        // Short words and numbers tell a sequel apart ("Toy Story 3"), but not every release has them
        val telling = all.filter { it.length > 2 && it !in FILLER }
        return with(all).ifEmpty { if (telling.isEmpty()) emptyList() else with(telling) }
    }

    private fun ordered(hits: List<Hit>, languages: List<String>) = hits
        .groupBy { it.language }
        .entries.sortedBy { languages.indexOf(it.key).takeIf { i -> i >= 0 } ?: languages.size }
        .flatMap { group -> group.value.groupBy { it.openSubtitles }.values.flatMap { it.take(PER_LANGUAGE) } }

    private fun openSubtitles(url: HttpUrl, key: String) = Request.Builder().url(url)
        // A pasted invisible or non-Latin character: OkHttp's exception would quote the key
        .header("Api-Key", key.takeIf { k -> k.all { it in '!'..'~' } } ?: throw KeyRejected())
        .header("User-Agent", "$CLIENT_NAME v${BuildConfig.VERSION_NAME}")
        .header("Accept", "application/json")
        .build()

    /** 401/403: a wrong key; 406: the daily download limit is used up. */
    private fun execute(request: Request): String = keyedClient.newCall(request).execute().use {
        if (it.code == 401 || it.code == 403 || it.code == 406) throw KeyRejected()
        check(it.isSuccessful) { "HTTP ${it.code}" }
        it.body.string()
    }

    private fun searchByTmdb(query: Query, languages: List<String>): Result {
        val path = if (query.episode == null) "v1/by-tmdb/movie/${query.tmdb}"
        else "v1/by-tmdb/tv/${query.tmdb}/season/${query.season}/episode/${query.episode}"
        // The app's title may be just the episode's ("S2 / Серия 3"): for a show the numbers say more
        val header = if (query.episode == null) query.title else label("", query)
        return Result(header, hits(path, languages))
    }

    fun label(title: String, query: Query) =
        if (query.episode == null) title else "%s S%02dE%02d".format(title, query.season, query.episode).trim()

    private fun searchByName(query: Query, languages: List<String>, onMatch: (String, String) -> Unit): Result {
        val type = if (query.episode != null) "series" else "movie"
        val catalog = "https://v3-cinemeta.strem.io/catalog/$type/top".toHttpUrl()
            .newBuilder().addPathSegment("search=${query.title}.json").build()
        val match = pickTitle(JSONObject(get(catalog)), query)
        return if (match == null) {
            Result(query.title, emptyList())
        } else {
            val (imdb, title) = match
            onMatch(imdb, title)
            val movie = "v1/by-imdb/${imdb.removePrefix("tt")}"
            if (query.episode == null) {
                Result(title, hits(movie, languages))
            } else {
                // Episodes are addressed by the TMDB id only
                val tmdb = JSONObject(get(subtitleDb(movie, emptyList(), 1)))
                    .getJSONObject("title").getInt("tmdb_id")
                val path = "v1/by-tmdb/tv/$tmdb/season/${query.season}/episode/${query.episode}"
                Result(label(title, query), hits(path, languages))
            }
        }
    }

    // One request per language: in a shared one English fills the whole limit and the others get nothing
    // One failed language does not lose the others' subtitles
    private fun hits(path: String, languages: List<String>): List<Hit> {
        val answers = languages.map {
            runCatching { parseHits(JSONObject(get(subtitleDb(path, listOf(it)))), languages) }
        }
        if (answers.all { it.isFailure }) answers.first().getOrThrow()
        return answers.flatMap { it.getOrDefault(emptyList()) }
    }

    /** null: the download failed. [KeyRejected] is thrown. Both servers answer in UTF-8 whatever the original encoding was. */
    fun download(hit: Hit, dir: File, key: String = ""): File? = try {
        val source = if (hit.openSubtitles) {
            // OpenSubtitles gives a temporary link first, and counts this request against the daily limit
            val body = JSONObject().put("file_id", hit.id).put("sub_format", "srt").toString()
                .toRequestBody("application/json".toMediaType())
            val ask = openSubtitles("$OPEN_SUBTITLES/download".toHttpUrl(), key).newBuilder().post(body).build()
            request(JSONObject(execute(ask)).getString("link").toHttpUrl())
        } else {
            request(subtitleDb("get/${hit.id}", emptyList(), 0))
        }
        client.newCall(source).execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body.source().request(MAX_BYTES + 1)) return null
            val extension = response.header("Content-Disposition").orEmpty()
                .substringAfterLast('.').trim('"', ' ').lowercase()
                .takeIf { it in FORMATS } ?: hit.format
            val release = hit.release.replace(Regex("[^\\p{L}\\p{N} ._()-]"), " ").trim().take(60)
            dir.mkdirs()
            File(dir, "${hit.language.uppercase()} $release ${hit.id}.$extension")
                .apply { writeBytes(body.bytes()) }
        }
    } catch (e: KeyRejected) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "download failed: ${e.javaClass.simpleName}")
        null
    }

    /**
     * IMDb id and name of the best match, null rather than a wrong one: the list is fuzzy.
     * A show's year in a file name is often the episode's, so it does not rule a show out.
     */
    fun pickTitle(json: JSONObject, query: Query): Pair<String, String>? {
        val metas = json.optJSONArray("metas") ?: return null
        val list = (0 until metas.length()).map { metas.getJSONObject(it) }
            .filter { it.optString("imdb_id").startsWith("tt") }
        val series = query.episode != null
        fun sameYear(m: JSONObject) = query.year != null && m.optString("releaseInfo").startsWith("${query.year}")
        fun bare(name: String) = name.lowercase().filter { it.isLetterOrDigit() }
        val named = list.filter { bare(it.optString("name")) == bare(query.title) }
        val best = named.firstOrNull(::sameYear)
            ?: named.firstOrNull()?.takeIf { series || query.year == null }
            ?: list.firstOrNull()?.takeIf { series || sameYear(it) || query.typed && query.year == null }
            ?: return null
        return best.getString("imdb_id") to best.optString("name")
    }

    /** Readable formats only, in the order of [languages]. */
    fun parseHits(json: JSONObject, languages: List<String>): List<Hit> {
        val items = json.optJSONObject("subtitles")?.optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).map { items.getJSONObject(it) }
            .map {
                Hit(
                    it.getLong("id"), SubtitleLanguages.fromSubtitleDb(it.optString("language")),
                    if (it.isNull("release_name")) "" else it.optString("release_name"),
                    it.optString("format").lowercase(),
                    forced = it.optBoolean("forced"),
                    hearingImpaired = it.optBoolean("hearing_impaired")
                )
            }
            .filter { it.format in FORMATS }
            .groupBy { it.language }
            .entries.sortedBy { languages.indexOf(it.key).takeIf { i -> i >= 0 } ?: languages.size }
            .flatMap { it.value.take(PER_LANGUAGE) }
    }

    private fun subtitleDb(path: String, languages: List<String>, limit: Int = 100): HttpUrl {
        val url = "https://api.thesubtitledb.org".toHttpUrl().newBuilder().addPathSegments(path)
        if (languages.isNotEmpty()) url.addQueryParameter("lang", languages.joinToString(","))
        if (limit > 0) url.addQueryParameter("limit", "$limit")
        return url.addQueryParameter("client", CLIENT_NAME).build()
    }

    private class NotFound : Exception()
    class KeyRejected : Exception()

    private fun request(url: HttpUrl) = Request.Builder().url(url).build()

    private fun get(url: HttpUrl): String = client.newCall(request(url)).execute().use {
        if (it.code == 404) throw NotFound()
        check(it.isSuccessful) { "HTTP ${it.code}" }
        it.body.string()
    }
}
