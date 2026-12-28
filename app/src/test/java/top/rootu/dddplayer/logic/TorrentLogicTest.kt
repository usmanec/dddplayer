package top.rootu.dddplayer.logic

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TorrentLogicTest {

    @Test
    fun `magnet and torrent files are recognized`() {
        assertTrue(TorrentLogic.isTorrentLink(Uri.parse("magnet:?xt=urn:btih:abc")))
        assertTrue(TorrentLogic.isTorrentLink(Uri.parse("https://site/get/Show.S01.TORRENT")))
        assertTrue(TorrentLogic.isTorrentLink(Uri.parse("content://docs/document/42"), name = "show.torrent"))
        assertTrue(TorrentLogic.isTorrentLink(Uri.parse("content://docs/document/42"), mimeType = "application/x-bittorrent"))
        assertFalse(TorrentLogic.isTorrentLink(Uri.parse("https://site/video.mkv")))
        assertFalse(TorrentLogic.isTorrentLink(Uri.parse("content://docs/document/42"), name = "video.mp4"))
    }

    @Test
    fun `file address round trip keeps the extension`() {
        val uri = TorrentLogic.buildUri("ABCDEF0123", 3, "Серия 1 [1080p].mkv")
        assertEquals("torrent", uri.scheme)
        assertTrue(uri.path!!.endsWith(".mkv"))
        assertEquals(TorrentLogic.FileRef("abcdef0123", 3), TorrentLogic.parseUri(Uri.parse(uri.toString())))
    }

    @Test
    fun `bad file addresses`() {
        assertNull(TorrentLogic.parseUri(Uri.parse("https://abc/1/a.mkv")))
        assertNull(TorrentLogic.parseUri(Uri.parse("torrent://abc/x/a.mkv")))
        assertNull(TorrentLogic.parseUri(Uri.parse("torrent://abc")))
    }

    @Test
    fun `only video files in natural order`() {
        val paths = listOf("Show/E10.mkv", "Show/sample.txt", "Show/E2.mkv", "Show/Subs/E2.srt", "Show/E1.MP4")
        assertEquals(listOf(4, 2, 0), TorrentLogic.videoFileIndices(paths))
    }

    @Test
    fun `piece math across file boundaries`() {
        // Файл начинается с середины куска 2 (кусок 1000 байт)
        assertEquals(2, TorrentLogic.pieceAt(2500, 0, 1000))
        assertEquals(500, TorrentLogic.bytesLeftInPiece(2500, 0, 1000))
        assertEquals(3, TorrentLogic.pieceAt(2500, 500, 1000))
        assertEquals(1000, TorrentLogic.bytesLeftInPiece(2500, 500, 1000))
        assertEquals(1, TorrentLogic.bytesLeftInPiece(2500, 1499, 1000))
    }

    @Test
    fun `readahead is limited`() {
        assertEquals(16, TorrentLogic.readaheadPieces(1024 * 1024))
        assertEquals(2, TorrentLogic.readaheadPieces(16 * 1024 * 1024))
        assertEquals(64, TorrentLogic.readaheadPieces(16 * 1024))
    }

    @Test
    fun `stats line`() {
        val units = listOf("B", "KB", "MB", "GB", "TB")
        assertEquals(
            "↓ 1.5 MB/s · 84.0 KB of 22.7 GB · peers: 3",
            TorrentLogic.formatStats("↓ %1\$s/s · %2\$s of %3\$s · peers: %4\$d", units, 1572864, 86016, 24382322105, 3)
        )
    }

    @Test
    fun `download window and file edges`() {
        assertEquals(16, TorrentLogic.windowPieces(4 * 1024 * 1024))
        assertEquals(2, TorrentLogic.windowPieces(64 * 1024 * 1024))
        // Объем буфера из настроек
        assertEquals(64, TorrentLogic.windowPieces(4 * 1024 * 1024, 256L * 1024 * 1024))
        // Файл 100 МБ со смещения 4 МБ, кусок 4 МБ: начало и конец по 8 МБ - по 2 куска
        val mb = 1024L * 1024
        assertEquals(
            listOf(1..2, 24..25),
            TorrentLogic.edgeRanges(4 * mb, 100 * mb, (4 * mb).toInt())
        )
        // Кусок больше 8 МБ: концы - по одному куску
        assertEquals(listOf(0..0, 3..3), TorrentLogic.edgeRanges(0, 64 * mb, (16 * mb).toInt()))
        assertEquals(emptyList<IntRange>(), TorrentLogic.edgeRanges(0, 0, 1024))
    }

    @Test
    fun `tracker list keeps only announce urls`() {
        assertEquals(
            listOf("udp://a:1/announce", "https://b/announce"),
            TorrentLogic.parseTrackerList("udp://a:1/announce\n\n# x\nhttps://b/announce\nwss://c\n")
        )
    }

    @Test
    fun `preload before start by bitrate and speed`() {
        val mb = 1024L * 1024
        // 100 МБ на 10 минут: битрейт ~170 КБ/с; интернет 3 МБ/с - только 10 с видео (~1.7 МБ)
        // Интернет быстрее видео - ждать нечего, хватает буфера плеера
        assertEquals(0L, TorrentLogic.preloadBytes(100 * mb, 600_000, 100 * mb, 3 * mb))
        // Тот же интернет при просмотре в 2x: видео 2*B, загрузка не успевает - ждем
        val doubled = 2 * 100.0 * mb * 1000 / 600_000
        assertEquals(
            (100 * mb * (1 - 0.8 * (doubled / 2).toLong() / doubled) + doubled * 10).toLong(),
            TorrentLogic.preloadBytes(100 * mb, 600_000, 100 * mb, (doubled / 2).toLong(), 2f)
        )
        // Интернет вдвое медленнее видео (с запасом 80%): заранее R*(1 - 0.8*S/B) + 10 с
        val bitrate = 100.0 * mb * 1000 / 600_000
        val slow = TorrentLogic.preloadBytes(100 * mb, 600_000, 100 * mb, (bitrate / 2).toLong())
        assertEquals((100 * mb * (1 - 0.8 * (bitrate / 2).toLong() / bitrate) + bitrate * 10).toLong(), slow)
        // Скорость 0 - качать все, но не больше остатка
        assertEquals(40 * mb, TorrentLogic.preloadBytes(100 * mb, 600_000, 40 * mb, 0))
        // Длительность неизвестна
        assertEquals(0L, TorrentLogic.preloadBytes(100 * mb, 0, 100 * mb, mb))
    }

    @Test
    fun `ready bytes include downloaded blocks of an unfinished piece`() {
        // Кусок 1000 из блоков по 100, файл с 2500: кусок 2 целый (500 байт файла), в куске 3 есть блоки 0-2
        val blocks = setOf(3 to 0, 3 to 1, 3 to 2, 3 to 5)
        val ready = TorrentLogic.readyFrom(2500, 0, 10_000, 1000, { it == 2 }, 100) { p, b -> (p to b) in blocks }
        // 500 + 300, блок 5 после дыры не считается
        assertEquals(800L, ready)
        // С середины блока - до конца подряд скачанных
        assertEquals(250L, TorrentLogic.readyFrom(0, 3050, 10_000, 1000, { false }, 100) { p, b -> (p to b) in blocks })
        // Не дальше конца файла
        assertEquals(300L, TorrentLogic.readyFrom(0, 9_700, 10_000, 1000, { true }))
    }

    @Test
    fun `ready bytes counted from playhead, not from file end`() {
        // Кусок 1000, файл с 0 размером 10 000: скачаны куски 0, 1 и последний (хвост с индексом MKV)
        val have = setOf(0, 1, 9)
        // От начала - два куска
        assertEquals(2000L, TorrentLogic.readyFrom(0, 0, 10_000, 1000, have::contains))
        // Место просмотра в середине - там ничего нет, хоть хвост и скачан
        assertEquals(0L, TorrentLogic.readyFrom(0, 5000, 10_000, 1000, have::contains))
        // В последнем куске - до конца файла
        assertEquals(500L, TorrentLogic.readyFrom(0, 9500, 10_000, 1000, have::contains))
        assertEquals(0L, TorrentLogic.readyFrom(0, 10_000, 10_000, 1000, have::contains))
    }

    @Test
    fun `playhead byte from position and duration`() {
        assertEquals(5000L, TorrentLogic.byteAt(30_000, 60_000, 10_000))
        assertEquals(0L, TorrentLogic.byteAt(30_000, 0, 10_000))
        assertEquals(9999L, TorrentLogic.byteAt(70_000, 60_000, 10_000))
    }

    @Test
    fun waitSecondsRoundsUpAndIgnoresUnknownSpeed() {
        // 870 МБ при 200 КБ/с - больше часа
        assertEquals(4455L, TorrentLogic.waitSeconds(870L * 1024 * 1024, 200L * 1024))
        assertEquals(2L, TorrentLogic.waitSeconds(1001, 1000))
        assertEquals(0L, TorrentLogic.waitSeconds(1000, 0))
        assertEquals(0L, TorrentLogic.waitSeconds(0, 1000))
    }

    private val m1 = "magnet:?xt=urn:btih:AAA&dn=S01E01.mkv&tr=udp%3A%2F%2Fx&so=0"
    private val m2 = "magnet:?xt=urn:btih:BBB&dn=S01E02.mkv&so=3"

    @Test
    fun `lazy playlist needs several magnets`() {
        assertTrue(TorrentLogic.isLazyPlaylist(listOf(m1, m2)))
        assertFalse(TorrentLogic.isLazyPlaylist(listOf(m1)))
        assertFalse(TorrentLogic.isLazyPlaylist(listOf(m1, "https://a/b.mkv")))
        assertEquals(3, TorrentLogic.magnetFileIndex(m2))
        assertNull(TorrentLogic.magnetFileIndex("magnet:?xt=urn:btih:BBB&so=1,2"))
        assertNull(TorrentLogic.magnetFileIndex("magnet:?xt=urn:btih:BBB"))
    }

    @Test
    fun `lazy start index`() {
        val uris = listOf(m1, m2)
        val names = listOf("Show.S01E01.mkv", "Show.S01E02.mkv")
        assertEquals(1, TorrentLogic.lazyStartIndex(uris, names, m2, null, null))
        assertEquals(1, TorrentLogic.lazyStartIndex(uris, names, "magnet:?so=3&xt=urn:btih:bbb&dn=x", null, null))
        assertEquals(1, TorrentLogic.lazyStartIndex(uris, names, null, 1, 2))
        assertEquals(0, TorrentLogic.lazyStartIndex(uris, names, null, null, null))
        assertEquals(0, TorrentLogic.lazyStartIndex(uris, names, "magnet:?xt=urn:btih:zzz", null, null))
    }

    @Test
    fun `pick file by so then name then first`() {
        val idx = listOf<Int?>(2, 5, 7)
        val names = listOf<String?>("a.mkv", "b.mkv", "c.mkv")
        assertEquals(1, TorrentLogic.pickFile(idx, names, 5, "c.mkv"))
        assertEquals(2, TorrentLogic.pickFile(idx, names, 9, "dir/C.MKV"))
        assertEquals(2, TorrentLogic.pickFile(idx, names, null, "c.mkv"))
        assertEquals(0, TorrentLogic.pickFile(idx, names, null, "zzz"))
        assertEquals(-1, TorrentLogic.pickFile(emptyList(), emptyList(), 1, "a"))
    }

    @Test
    fun `single torrent title prefers the caller title`() {
        assertEquals("Spider-Man: Brand New Day", TorrentLogic.videoTitle("Spider-Man: Brand New Day", "Spider.mp4", "Video", true))
        assertEquals("Show · S3 E3", TorrentLogic.videoTitle("Show · S3 E3", "Show.S03E03.mkv", "Video", true))
        // generic/default titles, file names and a pack's files fall back to the file name
        assertEquals("Movie", TorrentLogic.videoTitle("Video", "Movie.mkv", "Video", true))
        assertEquals("Movie", TorrentLogic.videoTitle("Movie.torrent", "Movie.mkv", "Video", true))
        assertEquals("Movie", TorrentLogic.videoTitle("magnet:?xt=urn:btih:AA", "Movie.mkv", "Video", true))
        assertEquals("Movie", TorrentLogic.videoTitle("", "Movie.mkv", "Video", true))
        assertEquals("Episode 2", TorrentLogic.videoTitle("Show", "Episode 2.mkv", "Video", false))
    }

    @Test
    fun `season pack gets clean episode titles from the caller heading`() {
        val names = listOf(
            "Dexter.Resurrection.2025.S01E01.1080p.mkv",
            "Dexter.Resurrection.2025.S01E02.1080p.mkv",
            "Extras - Behind the scenes.mp4"
        )
        assertEquals(
            listOf("Dexter: Resurrection · S1 E1", "Dexter: Resurrection · S1 E2", "Extras - Behind the scenes"),
            TorrentLogic.videoTitles("Dexter: Resurrection · S1 E1", names, "Video")
        )
        // a caller title without the episode heading (file name, film name) leaves the pack's file names
        assertEquals(
            listOf("Dexter.Resurrection.2025.S01E01.1080p", "Dexter.Resurrection.2025.S01E02.1080p", "Extras - Behind the scenes"),
            TorrentLogic.videoTitles("Dexter.Resurrection.2025.S01E01.1080p.mkv", names, "Video")
        )
        assertEquals(
            listOf("Movie"),
            TorrentLogic.videoTitles("Movie", listOf("Movie.mkv"), "Video")
        )
    }

    @Test
    fun `poster image in the torrent`() {
        val paths = listOf("Sintel/Sintel.mp4", "Sintel/Screens/cover.jpg", "Sintel/poster.jpg", "Sintel/discover.jpg")
        val sizes = listOf(100_000_000L, 1000L, 1000L, 1000L)
        assertEquals(2, TorrentLogic.posterFileIndex(paths, sizes))
        assertEquals(null, TorrentLogic.posterFileIndex(listOf("a.mkv", "discover.jpg", "poster.txt"), listOf(1L, 1L, 1L)))
        assertEquals(null, TorrentLogic.posterFileIndex(listOf("poster.jpg"), listOf(TorrentLogic.MAX_POSTER_BYTES + 1)))
        // Other names: Kodi's folder/thumb, Russian, an image named like the video; screenshots are skipped
        assertEquals(1, TorrentLogic.posterFileIndex(listOf("Film/Film.mkv", "Film/Обложка.png"), listOf(1L, 1L)))
        assertEquals(1, TorrentLogic.posterFileIndex(listOf("Film.2019.mkv", "Film.2019.jpg", "Screenshots/01.jpg"), listOf(1L, 1L, 1L)))
        assertEquals(2, TorrentLogic.posterFileIndex(listOf("a.mkv", "a-thumb.tbn", "Covers/front.jpg"), listOf(1L, 1L, 1L)))
        assertEquals(null, TorrentLogic.posterFileIndex(listOf("a.mkv", "Screens/poster.jpg", "shot01.jpg"), listOf(1L, 1L, 1L)))
    }

    @Test
    fun `a preview piece goes before the player only while the player has a reserve`() {
        val asked = mutableListOf<Boolean>()
        fun turn(isUrgent: Boolean, wasFirst: Boolean, reserve: Boolean, urgent: Boolean = true) =
            TorrentLogic.previewTurn(isUrgent, wasFirst) { onlyUrgent -> asked += onlyUrgent; if (onlyUrgent) urgent else reserve }
        assertEquals(TorrentLogic.PreviewTurn.FIRST, turn(isUrgent = true, wasFirst = false, reserve = true))
        assertEquals(TorrentLogic.PreviewTurn.AFTER_PLAYER, turn(isUrgent = true, wasFirst = false, reserve = false))
        // Already first: stays while the player has the piece it reads
        assertEquals(TorrentLogic.PreviewTurn.FIRST, turn(isUrgent = true, wasFirst = true, reserve = false))
        assertEquals(TorrentLogic.PreviewTurn.AFTER_PLAYER, turn(isUrgent = true, wasFirst = true, reserve = false, urgent = false))
        assertEquals(TorrentLogic.PreviewTurn.LAST, turn(isUrgent = false, wasFirst = true, reserve = true))
        assertEquals(listOf(false, false, true, true), asked)
    }

    @Test
    fun `an urgent preview piece is alone`() {
        assertEquals(false, TorrentLogic.mustWait(5, null, emptySet()))
        assertEquals(false, TorrentLogic.mustWait(5, null, setOf(5)))
        assertEquals(true, TorrentLogic.mustWait(5, null, setOf(7)))
        assertEquals(false, TorrentLogic.mustWait(5, 7, setOf(7)))
        assertEquals(true, TorrentLogic.mustWait(5, 7, setOf(7, 9)))
    }
}
