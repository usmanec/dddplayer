package top.rootu.dddplayer.logic

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import java.lang.reflect.Proxy

/** Что показывает экран обложки, пока играет файл без видео. */
data class MusicTrack(
    val id: String,
    val title: String?,
    val artist: String?,
    val artworkData: ByteArray? = null,
    val artworkUri: Uri? = null
) {
    fun hasSameArtwork(other: MusicTrack?): Boolean =
        other != null && artworkData.contentEquals(other.artworkData) && artworkUri == other.artworkUri

    override fun equals(other: Any?): Boolean = other is MusicTrack && id == other.id && title == other.title &&
        artist == other.artist && hasSameArtwork(other)

    override fun hashCode(): Int = id.hashCode()

    companion object {
        /** ExoPlayer ставит поверх тега название из плейлиста (имя файла). Для музыки тег лучше. */
        @UnstableApi
        fun withTagTitle(metadata: MediaMetadata, tracks: Tracks): MediaMetadata {
            val title = from("", tracks, metadata, null)?.title
            return if (title == null || title == metadata.title?.toString()) metadata else metadata.buildUpon().setTitle(title).build()
        }

        /**
         * Сообщает слушателю название из тега. Сам ExoPlayer передает имя файла, а если других тегов нет, то не сообщает
         * ничего. Прокси, потому что Kotlin не делегирует методы по умолчанию интерфейса Java.
         */
        @UnstableApi
        fun titledListener(listener: Player.Listener, metadata: () -> MediaMetadata): Player.Listener =
            Proxy.newProxyInstance(Player.Listener::class.java.classLoader, arrayOf(Player.Listener::class.java)) { proxy, method, args ->
                when (method.name) {
                    "equals" -> proxy === args[0]
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "titled $listener"
                    "onMediaMetadataChanged" -> listener.onMediaMetadataChanged(metadata())
                    "onTracksChanged" -> {
                        listener.onTracksChanged(args[0] as Tracks)
                        listener.onMediaMetadataChanged(metadata())
                    }
                    else -> method.invoke(listener, *(args ?: emptyArray()))
                }
            } as Player.Listener

        /**
         * Null, если есть видео или нет звука. Теги файла (ID3, FLAC, MP4) важнее названия из плейлиста,
         * которое обычно просто имя файла.
         */
        @UnstableApi
        fun from(id: String, tracks: Tracks, item: MediaMetadata?, fallbackTitle: String?): MusicTrack? {
            if (tracks.containsType(C.TRACK_TYPE_VIDEO) || !tracks.containsType(C.TRACK_TYPE_AUDIO)) return null
            val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.let { all -> all.firstOrNull { it.isSelected } ?: all.first() }
            val tags = MediaMetadata.Builder()
                .apply { audio.getTrackFormat(0).metadata?.let { populateFromMetadata(it) } }
                .build()
            return MusicTrack(
                id = id,
                title = tags.title?.toString()?.takeIf { it.isNotBlank() } ?: item?.title?.toString() ?: fallbackTitle,
                artist = (tags.artist ?: tags.albumArtist)?.toString(),
                artworkData = tags.artworkData,
                artworkUri = item?.artworkUri
            )
        }
    }
}
