package top.rootu.dddplayer.logic

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import top.rootu.dddplayer.logic.SubtitleSearch.Query
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class SubtitleSearchTest {

    @Test
    fun parsesNames() {
        assertEquals(Query("The Matrix", 1999), SubtitleSearch.parseName("The.Matrix.1999.1080p.BluRay.mkv"))
        assertEquals(Query("Breaking Bad", null, 2, 3), SubtitleSearch.parseName("Breaking.Bad.S02E03.720p.mkv"))
        assertEquals(Query("Dark", null, 1, 5), SubtitleSearch.parseName("Dark 1x05"))
        assertEquals(Query("1917", 2019), SubtitleSearch.parseName("1917 (2019)"))
        assertEquals(Query("Матрица", 1999), SubtitleSearch.parseName("Матрица (1999)"))
        assertNull(SubtitleSearch.parseName("index.m3u8"))
        assertNull(SubtitleSearch.parseName("S2 / Серия 3"))
    }

    @Test
    fun episodeNameWins() {
        assertEquals(Query("Dark", null, 1, 2), SubtitleSearch.query("Secrets", "Dark.S01E02.mkv"))
        assertEquals(Query("Dark", null, 1, 2), SubtitleSearch.query("S1 / Серия 2", "Dark.S01E02.mkv"))
        assertNull(SubtitleSearch.query("S2 / Серия 3 - Имя", "a1b2c3d4.mp4"))
    }

    @Test
    fun picksNoWrongTitle() {
        val json = JSONObject(
            """{"metas":[{"imdb_id":"tt1","name":"Dark Desire","releaseInfo":"2020"},{"imdb_id":"tt2","name":"Dark","releaseInfo":"2017"}]}"""
        )
        assertEquals("tt2" to "Dark", SubtitleSearch.pickTitle(json, Query("Dark", 2020, 1, 1)))
        assertEquals("tt1" to "Dark Desire", SubtitleSearch.pickTitle(json, Query("Тьма", 2020)))
        assertNull(SubtitleSearch.pickTitle(json, Query("Волк", 2017)))
        assertNull(SubtitleSearch.pickTitle(json, Query("Тьма")))
        assertEquals("tt1" to "Dark Desire", SubtitleSearch.pickTitle(json, Query("Тьма", typed = true)))
        assertNull(SubtitleSearch.parseName("720.mp4"))
    }

    @Test
    fun asksOpenSubtitlesWithSortedParameters() {
        assertEquals(
            "episode_number=3&languages=en%2Cru&parent_tmdb_id=1396&season_number=2",
            SubtitleSearch.openSubtitlesUrl(Query("", season = 2, episode = 3, tmdb = 1396), null, listOf("ru", "en")).encodedQuery
        )
        assertEquals(
            "imdb_id=133093&languages=en",
            SubtitleSearch.openSubtitlesUrl(Query("The Matrix", 1999), "tt0133093", listOf("en")).encodedQuery
        )
        assertEquals(
            "languages=en&query=the+matrix&year=1999",
            SubtitleSearch.openSubtitlesUrl(Query("The Matrix", 1999), null, listOf("en")).encodedQuery
        )
    }

    @Test
    fun readsOpenSubtitlesAnswer() {
        val json = JSONObject(
            """{"data":[{"attributes":{"language":"en","release":"a","files":[{"file_id":7}]}},
            {"attributes":{"language":"zh-CN","release":null,"files":[{"file_id":8}]}},
            {"attributes":{"language":"ru","files":[]}}]}"""
        )
        assertEquals(listOf(8L, 7L), SubtitleSearch.parseOpenSubtitles(json, listOf("zh-cn", "en")).map { it.id })
    }

    @Test
    fun typedTitleKeepsTheEpisode() {
        val playing = Query("x", season = 2, episode = 3, tmdb = 1396)
        assertEquals(Query("Dark", null, 2, 3, typed = true), SubtitleSearch.typedQuery("Dark", playing, null))
        assertEquals(Query("Dark", null, 1, 5, typed = true), SubtitleSearch.typedQuery("Dark S1E5", playing, null))
        assertEquals(Query("Dark", null, 2, 3, typed = true), SubtitleSearch.typedQuery("Dark", null, "S2 / Серия 3 - Имя"))
        assertEquals(Query("Dune", 2021, typed = true), SubtitleSearch.typedQuery("Dune (2021)", null, "Дюна"))
        assertEquals(Query("Blade Runner 2049", typed = true), SubtitleSearch.typedQuery("Blade Runner 2049", null, null))
        assertEquals(Query("OVA", typed = true), SubtitleSearch.typedQuery("OVA", Query("x", season = 0, episode = 1), null))
        assertNull(SubtitleSearch.typedQuery("Dark", null, "3 серия"))
        assertNull(SubtitleSearch.typedQuery("S01E05", null, null))
    }

    @Test
    fun fallsBackToTheNameOfTheSameKind() {
        val show = Query("x", season = 2, episode = 3, tmdb = 1396)
        assertEquals(Query("Dark", null, 2, 3), SubtitleSearch.byName(show, Query("Dark", null, 1, 1)))
        assertNull(SubtitleSearch.byName(show, Query("Secrets")))
        assertNull(SubtitleSearch.byName(show, null))
    }

    @Test
    fun dropsRowsThatDoNotNameTheTitle() {
        fun row(id: Int, name: String) = """{"attributes":{"language":"en","release":"$name","files":[{"file_id":$id}]}}"""
        val json = JSONObject("""{"data":[${row(3, "This Is Spinal Tap")},${row(5, "Toy Story 1995")},${row(6, "Toy.Story.3")},${row(7, "Ocean's Eleven")}]}""")
        fun find(title: String) = SubtitleSearch.parseOpenSubtitles(json, listOf("en"), title).map { it.id }
        assertEquals(listOf(6L), find("Toy Story 3"))
        assertEquals(listOf(7L), find("Oceans Eleven"))
        assertEquals(emptyList<Long>(), find("Volk"))
    }

    @Test
    fun knowsLanguages() {
        assertEquals(listOf("uk", "ru", "en"), SubtitleLanguages.sorted(listOf("uk"), Locale.ENGLISH).take(3).map { it.code })
        assertEquals(listOf("zh-cn", "zh-tw"), SubtitleLanguages.fromDevice("zh"))
        assertEquals("pt-br", SubtitleLanguages.fromSubtitleDb("pb"))
        assertEquals("Spanish Latin American", SubtitleLanguages.find("ea")?.displayName(Locale.ENGLISH))
        assertEquals("Русский", SubtitleLanguages.find("ru")?.displayName(Locale.forLanguageTag("ru")))
    }

    @Test
    fun ordersHitsByLanguageAndDropsUnreadable() {
        val json = JSONObject(
            """{"subtitles":{"items":[{"id":1,"language":"en","format":"srt","release_name":"a"},
            {"id":2,"language":"ru","format":"sub","release_name":"b"},
            {"id":3,"language":"ru","format":"srt","release_name":null}]}}"""
        )
        assertEquals(listOf(3L, 1L), SubtitleSearch.parseHits(json, listOf("ru", "en")).map { it.id })
    }
}
