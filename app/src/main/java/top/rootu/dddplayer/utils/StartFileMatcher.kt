package top.rootu.dddplayer.utils

import java.net.URLDecoder

/**
 * Выбор файла раздачи, с которого стартовать (extra start_uri + опционально start_season/start_episode).
 * Чистая логика без Android API.
 */
object StartFileMatcher {

    private class Ep(val season: Int?, val first: Int, val last: Int)

    private val SXXEYY = Regex("""(?<![a-z\d])s(\d{1,2})[ ._-]*e(\d{1,3})((?:-e?|e)(\d{1,3}))?(?!\d)""")
    private val NXMM = Regex("""(?<!\d)(\d{1,2})x(\d{2,3})(?!\d)""")
    private val SEASON_RU = Regex("""(?:сезон\s*(\d{1,2})|(\d{1,2})\s*сезон)""")
    private val EP_RU = Regex("""(?:(\d{1,3})\s*сер(?:ия|ии|\.)?|сер(?:ия|ии)?\s*(\d{1,3}))(?!\d)""")
    private val EP_BARE = Regex("""(?<![a-z\d])e(?:p(?:isode)?)?[ ._-]?(\d{1,3})(?!\d)""")

    private fun parse(name: String?): Ep? {
        val n = name?.lowercase() ?: return null
        SXXEYY.find(n)?.let {
            val a = it.groupValues[2].toInt()
            val b = it.groupValues[4].toIntOrNull() ?: a
            return Ep(it.groupValues[1].toInt(), minOf(a, b), maxOf(a, b))
        }
        NXMM.find(n)?.let {
            val e = it.groupValues[2].toInt()
            return Ep(it.groupValues[1].toInt(), e, e)
        }
        val season = SEASON_RU.find(n)?.let { m -> (m.groupValues[1].ifEmpty { m.groupValues[2] }).toIntOrNull() }
        val e = EP_RU.find(n)?.let { m -> (m.groupValues[1].ifEmpty { m.groupValues[2] }).toIntOrNull() }
            ?: EP_BARE.find(n)?.groupValues?.get(1)?.toIntOrNull()
        return e?.let { Ep(season, it, it) }
    }

    /** Индекс первого файла с серией [season]x[episode] (сезон null = любой) или -1. */
    fun matchEpisode(names: List<String?>, season: Int?, episode: Int): Int {
        val eps = names.map { parse(it) }
        // Без явного сезона в имени серия принимается, только если ни один файл не назван другим сезоном
        val bareOk = season == null || eps.none { it?.season != null && it.season != season }
        fun pick(exact: Boolean): Int = eps.indexOfFirst {
            it != null &&
                (it.season == null && bareOk || it.season == season || season == null && it.season != null) &&
                if (exact) it.first == episode && it.last == episode else episode in it.first..it.last
        }
        return pick(true).takeIf { it >= 0 } ?: pick(false)
    }

    private fun decode(s: String): String =
        try { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { s }

    /** torrent://hash/index/name -> (hash, index?, name?). */
    private fun split(uri: String): Triple<String, Int?, String?> {
        val rest = uri.substringAfter("://", "")
        val parts = rest.split('/')
        return Triple(
            parts[0].lowercase(),
            parts.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 },
            parts.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let(::decode)
        )
    }

    /**
     * Порядок: точный uri; тот же hash и индекс файла (имя может отличаться); имя файла; серия; 0.
     * [itemUris]/[itemNames] - uri и имена файлов элементов плейлиста.
     */
    fun resolve(
        itemUris: List<String>,
        itemNames: List<String?>,
        startUri: String?,
        season: Int? = null,
        episode: Int? = null,
    ): Int {
        if (startUri.isNullOrBlank() && episode == null) return 0
        if (!startUri.isNullOrBlank()) {
            itemUris.indexOf(startUri).takeIf { it >= 0 }?.let { return it }
        }
        val (hash, index, name) = if (startUri.isNullOrBlank()) Triple("", null, null) else split(startUri)
        if (hash.isNotEmpty() && index != null) {
            itemUris.indexOfFirst { split(it).let { (h, i, _) -> h == hash && i == index } }
                .takeIf { it >= 0 }?.let { return it }
        }
        if (!name.isNullOrBlank()) {
            itemNames.indexOf(name).takeIf { it >= 0 }?.let { return it }
        }
        val fromName = parse(name)
        val ep = episode?.takeIf { it > 0 } ?: fromName?.takeIf { it.first == it.last }?.first
        val s = season?.takeIf { it >= 0 } ?: fromName?.season
        if (ep != null) matchEpisode(itemNames, s, ep).takeIf { it >= 0 }?.let { return it }
        return 0
    }
}
