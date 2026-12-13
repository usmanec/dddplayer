package top.rootu.dddplayer.logic

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TorBoxLogicTest {

    @Test
    fun `buildUri and parseUri round-trip with special characters`() {
        val uri = TorBoxLogic.buildUri(12345, 7, "Show S01E02 (1080p).mkv")
        assertTrue(TorBoxLogic.isTorBoxUri(uri))
        assertEquals("Show S01E02 (1080p).mkv", uri.lastPathSegment)
        assertEquals(TorBoxFileRef(12345, 7), TorBoxLogic.parseUri(uri))
    }

    @Test
    fun `parseUri rejects non-torbox or malformed uris`() {
        assertNull(TorBoxLogic.parseUri(Uri.parse("https://example.com/1/2/video.mkv")))
        assertNull(TorBoxLogic.parseUri(Uri.parse("torbox://abc/1/video.mkv")))
        assertNull(TorBoxLogic.parseUri(Uri.parse("torbox://123/notanumber/video.mkv")))
        assertNull(TorBoxLogic.parseUri(Uri.parse("torbox://123")))
    }

    @Test
    fun `parseMyList parses array response, sorts newest first and handles null files`() {
        val json = """
            {
              "success": true,
              "detail": "Torrents retrieved",
              "data": [
                {
                  "id": 10,
                  "hash": "AABBCC",
                  "name": "Older Show",
                  "size": 1000,
                  "progress": 1,
                  "download_state": "cached",
                  "download_finished": true,
                  "download_present": true,
                  "active": false,
                  "cached": true,
                  "updated_at": "2025-01-01T10:00:00Z",
                  "files": [
                    {"id": 1, "name": "Older/Ep10.mkv", "short_name": "Ep10.mkv", "size": 500},
                    {"id": 2, "name": "Older/Ep2.mkv", "short_name": "Ep2.mkv", "size": 500},
                    {"id": 3, "name": "Older/readme.txt", "short_name": "readme.txt", "size": 10}
                  ]
                },
                {
                  "id": 20,
                  "hash": "DDEEFF",
                  "name": "Newer Movie",
                  "size": 2000,
                  "progress": 0.45,
                  "download_state": "downloading",
                  "download_finished": false,
                  "download_present": false,
                  "active": true,
                  "cached": false,
                  "updated_at": "2025-01-02T10:00:00Z",
                  "files": null
                }
              ]
            }
        """.trimIndent()

        val list = TorBoxLogic.parseMyList(json)
        assertEquals(2, list.size)
        assertEquals(20, list[0].id)
        assertFalse(list[0].isReady)
        assertEquals(45, list[0].progressPercent)
        assertTrue(list[0].files.isEmpty())

        assertEquals(10, list[1].id)
        assertEquals("aabbcc", list[1].hash)
        assertTrue(list[1].isReady)
        assertEquals(100, list[1].progressPercent)
        assertEquals(listOf("Ep2.mkv", "Ep10.mkv"), list[1].videoFiles().map { it.displayName })
    }

    @Test
    fun `parseMyList handles single object data returned for id query`() {
        val json = """
            {
              "success": true,
              "data": {
                "id": 99,
                "hash": "1234",
                "name": "Single Movie",
                "size": 5000,
                "progress": 1.0,
                "download_present": true,
                "files": [
                  {"id": 0, "name": "Movie.mp4", "size": 5000}
                ]
              }
            }
        """.trimIndent()

        val list = TorBoxLogic.parseMyList(json)
        assertEquals(1, list.size)
        assertEquals(99, list[0].id)
        assertEquals("Movie.mp4", list[0].files[0].displayName)
    }

    @Test
    fun `parseMyList throws TorBoxApiException on failure envelope`() {
        val json = """{"success": false, "error": "AUTH_ERROR", "detail": "Invalid API key"}"""
        val ex = assertThrows(TorBoxApiException::class.java) { TorBoxLogic.parseMyList(json) }
        assertEquals("Invalid API key", ex.detail)
        assertEquals("AUTH_ERROR", ex.errorCode)
    }

    @Test
    fun `parseCreateTorrent extracts torrent id and hash`() {
        val json = """
            {
              "success": true,
              "detail": "Found Cached Torrent. Using Cached Torrent.",
              "data": {"torrent_id": 555, "hash": "ABCDEF0123"}
            }
        """.trimIndent()

        val res = TorBoxLogic.parseCreateTorrent(json)
        assertEquals(555, res.torrentId)
        assertEquals("abcdef0123", res.hash)
        assertEquals("Found Cached Torrent. Using Cached Torrent.", res.detail)
    }

    @Test
    fun `parseRequestDl returns direct url and rejects empty`() {
        val ok = """{"success": true, "data": "https://cdn.torbox.app/dl/file.mkv"}"""
        assertEquals("https://cdn.torbox.app/dl/file.mkv", TorBoxLogic.parseRequestDl(ok))

        val empty = """{"success": true, "detail": "No link", "data": null}"""
        assertThrows(TorBoxApiException::class.java) { TorBoxLogic.parseRequestDl(empty) }
    }

    @Test
    fun `parseUserMe parses account details`() {
        val json = """{"success": true, "data": {"email": "user@example.com", "plan": 2, "is_active": true}}"""
        val user = TorBoxLogic.parseUserMe(json)
        assertEquals("user@example.com", user.email)
        assertEquals(2, user.plan)
        assertTrue(user.isActive)
    }

    @Test
    fun `subtitlesFor matches sidecar subtitles only in the same directory`() {
        val files = listOf(
            TorBoxFile(1, "Season 1/Ep01.mkv", "Ep01.mkv", 1000),
            TorBoxFile(2, "Season 1/Ep01.ru.srt", "Ep01.ru.srt", 10),
            TorBoxFile(3, "Season 1/Ep01.en.ass", "Ep01.en.ass", 10),
            TorBoxFile(4, "Season 1/Ep02.srt", "Ep02.srt", 10),
            TorBoxFile(5, "Season 2/Ep01.srt", "Ep01.srt", 10)
        )
        val subs = TorBoxLogic.subtitlesFor(files[0], files)
        assertEquals(listOf(3, 2), subs.map { it.id })
    }

    @Test
    fun `extractMagnetInfoHash supports hex and base32`() {
        val hexHash = "0123456789abcdef0123456789abcdef01234567"
        assertEquals(
            hexHash,
            TorBoxLogic.extractMagnetInfoHash("magnet:?xt=urn:btih:${hexHash.uppercase()}&dn=Test")
        )

        // Base32 of 20 zero bytes is 32 'A' characters
        assertEquals(
            "0".repeat(40),
            TorBoxLogic.extractMagnetInfoHash("magnet:?dn=Test&xt=urn:btih:${"A".repeat(32)}")
        )

        assertNull(TorBoxLogic.extractMagnetInfoHash("https://example.com/file.torrent"))
    }

    @Test
    fun `isDuplicateTorrentError detects duplicate responses`() {
        assertTrue(TorBoxLogic.isDuplicateTorrentError(TorBoxApiException("Download already queued", "DIFF_ISSUE")))
        assertTrue(TorBoxLogic.isDuplicateTorrentError(TorBoxApiException("Err", "DUPLICATE_TORRENT")))
        assertFalse(TorBoxLogic.isDuplicateTorrentError(TorBoxApiException("Invalid token", "AUTH_ERROR")))
    }

    @Test
    fun `maskApiKey hides middle characters`() {
        assertEquals("", TorBoxLogic.maskApiKey(""))
        assertEquals("••••", TorBoxLogic.maskApiKey("short"))
        assertEquals("abcd…6789", TorBoxLogic.maskApiKey("abcd-efgh-1234-6789"))
    }
}
