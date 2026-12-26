package top.rootu.dddplayer.player

import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import top.rootu.dddplayer.logic.TorrentLogic
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.min

/** The place of a torrent file that is needed is not downloaded yet. */
class TorrentPieceMissingException(val file: TorrentEngine.PeekFile, val position: Long) : IOException()

/** Keyframes of a torrent file. A frame that is not downloaded is asked for without getting in the way of playback. */
class TorrentPreviewSource(uri: Uri, private val isUrgent: () -> Boolean) : PreviewSource {
    private val source = FilePreviewSource({ TorrentPeekDataSource() }, uri)

    override fun read(positionMs: Long, isNeeded: () -> Boolean): Keyframe? {
        val deadline = SystemClock.elapsedRealtime() + MAX_WAIT_MS
        while (true) {
            try {
                return source.read(positionMs, isNeeded)
            } catch (e: TorrentPieceMissingException) {
                await(e, deadline, isNeeded)
            }
        }
    }

    private fun await(missing: TorrentPieceMissingException, deadline: Long, isNeeded: () -> Boolean) {
        if (!missing.file.want(missing.position, isUrgent())) throw PreviewNotNeededException()
        try {
            while (missing.file.readyBytes(missing.position) <= 0) {
                // Peers may have nothing here: the frame can be asked for again later
                if (!isNeeded() || SystemClock.elapsedRealtime() > deadline) throw PreviewNotNeededException()
                Thread.sleep(POLL_MS)
            }
        } finally {
            missing.file.forget(missing.position)
        }
    }

    override fun release() = source.release()

    private companion object {
        const val POLL_MS = 60L
        const val MAX_WAIT_MS = 30_000L
    }
}

/** Reads a torrent file only where it is already downloaded. */
class TorrentPeekDataSource : BaseDataSource(/* isNetwork= */ false) {
    private var file: TorrentEngine.PeekFile? = null
    private var disk: RandomAccessFile? = null
    private var uri: Uri? = null
    private var position = 0L
    private var left = 0L

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        val ref = TorrentLogic.parseUri(dataSpec.uri) ?: throw IOException("Not a torrent")
        val file = TorrentEngine.peek(ref.infoHash, ref.fileIndex) ?: throw PreviewNotNeededException()
        this.file = file
        position = dataSpec.position
        left = file.size - position
        if (left < 0) throw IOException("Beyond the end")
        if (dataSpec.length != C.LENGTH_UNSET.toLong()) left = min(left, dataSpec.length)
        return left
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left == 0L) return C.RESULT_END_OF_INPUT
        val file = file ?: throw IOException("Closed")
        val ready = file.readyBytes(position)
        if (ready <= 0) throw TorrentPieceMissingException(file, position)
        val disk = disk ?: RandomAccessFile(file.path, "r").also { disk = it }
        disk.seek(position)
        val count = disk.read(buffer, offset, min(min(ready, left), length.toLong()).toInt())
        if (count <= 0) throw PreviewNotNeededException()
        position += count
        left -= count
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        disk?.close()
        disk = null
        file = null
        uri = null
    }
}
