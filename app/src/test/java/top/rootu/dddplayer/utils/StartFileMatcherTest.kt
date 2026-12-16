package top.rootu.dddplayer.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class StartFileMatcherTest {
    private val names = listOf("Show.S01E01.mkv", "Show.S01E02.mkv", "Show.S01E03-E04.mkv", "Show.S00E01.mkv", "Show.S02E02.mkv")
    private val uris = names.mapIndexed { i, n -> "torrent://abc/$i/$n" }

    @Test fun exactUri() = assertEquals(2, StartFileMatcher.resolve(uris, names, uris[2]))

    @Test fun sameIndexDifferentName() =
        assertEquals(1, StartFileMatcher.resolve(uris, names, "torrent://ABC/1/Release Title 1080p"))

    @Test fun byName() = assertEquals(1, StartFileMatcher.resolve(uris, names, "torbox://9/7/Show.S01E02.mkv"))

    @Test fun byExtras() = assertEquals(4, StartFileMatcher.resolve(uris, names, "torrent://abc/", 2, 2))

    @Test fun byExtrasNoUri() = assertEquals(1, StartFileMatcher.resolve(uris, names, null, 1, 2))

    @Test fun multiEpisodeAndSpecial() {
        assertEquals(2, StartFileMatcher.resolve(uris, names, "torrent://abc/x/y", 1, 4))
        assertEquals(3, StartFileMatcher.resolve(uris, names, "torrent://abc/x/y", 0, 1))
    }

    @Test fun fromStartName() = assertEquals(1, StartFileMatcher.resolve(uris, names, "torrent://zzz/99/Show S01E02 WEB"))

    @Test fun noMatchOrBadUri() {
        assertEquals(0, StartFileMatcher.resolve(uris, names, "torrent://abc", 1, 99))
        assertEquals(0, StartFileMatcher.resolve(uris, names, "garbage"))
        assertEquals(0, StartFileMatcher.resolve(uris, names, "torrent://abc/zz"))
    }

    @Test fun otherFormats() {
        val n = listOf("a 1x01.mkv", "a [01x02].mkv", "a s1e3.mkv")
        assertEquals(1, StartFileMatcher.matchEpisode(n, 1, 2))
        assertEquals(2, StartFileMatcher.matchEpisode(n, 1, 3))
        assertEquals(1, StartFileMatcher.matchEpisode(listOf("E01.mkv", "E02.mkv"), 1, 2))
        assertEquals(-1, StartFileMatcher.matchEpisode(listOf("a 1920x1080.mkv"), 1, 80))
        val ru = listOf("1 серия.mkv", "Серия 2.mkv", "3 серия.mkv")
        assertEquals(1, StartFileMatcher.matchEpisode(ru, 1, 2))
        assertEquals(2, StartFileMatcher.matchEpisode(ru, null, 3))
    }
}
