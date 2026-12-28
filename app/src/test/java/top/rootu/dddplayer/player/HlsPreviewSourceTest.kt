package top.rootu.dddplayer.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
class HlsPreviewSourceTest {

    private class Files(private val files: Map<String, ByteArray>) : DataSource {
        val opened = mutableListOf<String>()
        val lengths = mutableListOf<Long>()
        private var data = ByteArray(0)
        private var position = 0
        override fun addTransferListener(transferListener: TransferListener) {}
        override fun open(dataSpec: DataSpec): Long {
            val name = dataSpec.uri.lastPathSegment!!
            opened += name
            lengths += dataSpec.length
            data = files[name] ?: throw IOException(name)
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) data = data.copyOf(minOf(data.size.toLong(), dataSpec.position + dataSpec.length).toInt())
            position = dataSpec.position.toInt()
            if (position >= data.size) throw IOException("416")
            return (data.size - position).toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (position >= data.size) return C.RESULT_END_OF_INPUT
            val count = minOf(length, data.size - position)
            System.arraycopy(data, position, buffer, offset, count)
            position += count
            return count
        }
        override fun getUri(): Uri? = null
        override fun close() {}
    }

    private fun playlist(vararg lines: String) = HlsPlaylistParser().parse(
        Uri.parse("http://host/v/index.m3u8"),
        ("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:10\n" + lines.joinToString("\n") + "\n#EXT-X-ENDLIST\n").byteInputStream()
    ) as HlsMediaPlaylist

    /** [limit] bytes of the piece by small steps, as an extractor reads it. */
    private fun HlsPreviewSource.bytes(positionMs: Long, limit: Int = 10_000): ByteArray = open(positionMs).use { piece ->
        var all = ByteArray(0)
        val buffer = ByteArray(7)
        while (all.size < limit) {
            val count = piece.read(buffer, 0, buffer.size)
            if (count == C.RESULT_END_OF_INPUT) break
            all += buffer.copyOf(count)
        }
        all
    }

    @Test
    fun `the nearest segment is read`() {
        val files = Files(mapOf("a.ts" to "aaaaaaaa".toByteArray(), "b.ts" to "bbbbbbbb".toByteArray()))
        val source = HlsPreviewSource({ files }, playlist("#EXTINF:10,", "a.ts", "#EXTINF:10,", "b.ts"))
        assertEquals("aaaaaaaa", String(source.bytes(4_000)))
        assertEquals("bbbbbbbb", String(source.bytes(6_000)))
        assertEquals("bbbbbbbb", String(source.bytes(20_000)))
    }

    @Test
    fun `init segment goes first and is read once, byte ranges are kept`() {
        val files = Files(mapOf("init.mp4" to "INIT".toByteArray(), "all.m4s" to "aaaabbbb".toByteArray()))
        val list = playlist("#EXT-X-MAP:URI=\"init.mp4\"", "#EXTINF:10,", "#EXT-X-BYTERANGE:4@0", "all.m4s",
            "#EXTINF:10,", "#EXT-X-BYTERANGE:4@4", "all.m4s")
        val source = HlsPreviewSource({ files }, list)
        assertEquals("INITaaaa", String(source.bytes(0)))
        assertEquals("INITbbbb", String(source.bytes(10_000)))
        assertEquals(listOf("init.mp4", "all.m4s", "all.m4s"), files.opened)
    }

    @Test
    fun `aes segments are decrypted, the init one without its padding`() {
        val key = ByteArray(16) { it.toByte() }
        // Without IV in the playlist it is the number of the segment
        fun encrypt(data: ByteArray, iv: Int): ByteArray = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16).also { it[15] = iv.toByte() }))
            doFinal(data)
        }
        val plain = ByteArray(100) { (it * 3).toByte() }
        val simple = HlsPreviewSource(
            { Files(mapOf("k" to key, "a.ts" to encrypt(plain, 7))) },
            playlist("#EXT-X-MEDIA-SEQUENCE:7", "#EXT-X-KEY:METHOD=AES-128,URI=\"k\"", "#EXTINF:10,", "a.ts")
        )
        assertEquals(plain.toList(), simple.bytes(0).take(100))

        val files = Files(mapOf("k" to key, "init.mp4" to encrypt("INIT".toByteArray(), 1), "a.m4s" to encrypt(plain, 1)))
        val list = playlist("#EXT-X-KEY:METHOD=AES-128,URI=\"k\",IV=0x1", "#EXT-X-MAP:URI=\"init.mp4\"", "#EXTINF:10,", "a.m4s")
        assertEquals("INIT".toByteArray().toList() + plain.toList(), HlsPreviewSource({ files }, list).bytes(0).take(104))
    }

    @Test
    fun `a frame that is passed is not loaded to the end`() {
        val files = Files(mapOf("a.ts" to ByteArray(1000)))
        var asked = 0
        HlsPreviewSource({ files }, playlist("#EXTINF:10,", "a.ts")).open(0) { ++asked < 5 }.use { piece ->
            val buffer = ByteArray(10)
            assertThrows(PreviewNotNeededException::class.java) { while (true) piece.read(buffer, 0, 10) }
        }
        assertEquals(5, asked)
    }

    @Test
    fun `segments are asked for whole when it has to look like playback`() {
        val files = Files(mapOf("a.ts" to ByteArray(100)))
        val list = playlist("#EXTINF:10,", "a.ts")
        HlsPreviewSource({ files }, list, likePlayer = true).bytes(0)
        HlsPreviewSource({ files }, list).bytes(0)
        assertEquals(listOf(C.LENGTH_UNSET.toLong(), 4L * 1024 * 1024), files.lengths)
    }
}
