package top.rootu.dddplayer.logic

import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.extractor.metadata.id3.ApicFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MusicTrackTest {
    private val cover = "http://host/cover.jpg".toUri()
    private val item = MediaMetadata.Builder().setTitle("01 - file.mp3").setArtworkUri(cover).build()

    private fun group(mime: String, metadata: Metadata? = null) = Tracks.Group(
        TrackGroup(Format.Builder().setSampleMimeType(mime).setMetadata(metadata).build()),
        false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true)
    )

    private fun track(vararg groups: Tracks.Group) = MusicTrack.from("1", Tracks(groups.toList()), item, "fallback")

    @Test
    fun `no cover screen for video or without sound`() {
        assertNull(track(group("video/avc"), group("audio/mpeg")))
        assertNull(track(group("application/x-subrip")))
    }

    @Test
    fun `tags of the file win over the file name`() {
        val picture = byteArrayOf(1, 2, 3)
        val music = track(
            group("audio/mpeg", Metadata(
                TextInformationFrame("TIT2", null, listOf("Time")),
                TextInformationFrame("TPE1", null, listOf("Pink Floyd")),
                ApicFrame("image/jpeg", null, 3, picture)
            ))
        )!!
        assertEquals("Time", music.title)
        assertEquals("Pink Floyd", music.artist)
        assertArrayEquals(picture, music.artworkData)
    }

    @Test
    fun `without tags the playlist's title and poster are used`() {
        assertEquals(MusicTrack("1", "01 - file.mp3", null, null, cover), track(group("audio/mpeg")))
    }

    @Test
    fun `session gets the title tag only for music`() {
        val tag = Metadata(TextInformationFrame("TIT2", null, listOf("Time")))
        assertEquals("Time", MusicTrack.withTagTitle(item, Tracks(listOf(group("audio/mpeg", tag)))).title)
        assertEquals(item, MusicTrack.withTagTitle(item, Tracks(listOf(group("audio/mpeg")))))
        assertEquals(item, MusicTrack.withTagTitle(item, Tracks(listOf(group("video/avc"), group("audio/mpeg", tag)))))
    }

    @Test
    fun `listener gets the tag's title, also when only the tracks change`() {
        val calls = mutableListOf<String>()
        val tagged = MediaMetadata.Builder().setTitle("Time").build()
        val listener = MusicTrack.titledListener(object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) { calls += mediaMetadata.title.toString() }
            override fun onTracksChanged(tracks: Tracks) { calls += "tracks" }
            override fun onIsPlayingChanged(isPlaying: Boolean) { calls += "playing $isPlaying" }
        }) { tagged }
        listener.onMediaMetadataChanged(item)
        listener.onTracksChanged(Tracks.EMPTY)
        listener.onIsPlayingChanged(true)
        listener.onRenderedFirstFrame()
        assertEquals(listOf("Time", "tracks", "Time", "playing true"), calls)
        assertEquals(1, hashSetOf(listener, listener).size)
    }
}
