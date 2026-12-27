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
        val alone = SystemClock.elapsedRealtime() + ALONE_MS
        // Held until the frame is read: a piece comes block by block, and between them another frame would take its turn
        var asked: TorrentPieceMissingException? = null
        try {
            while (true) {
                try {
                    return source.read(positionMs, isNeeded)
                } catch (missing: TorrentPieceMissingException) {
                    val old = asked
                    if (old == null || old.file.pieceAt(old.position) != missing.file.pieceAt(missing.position)) {
                        ask(missing, old, alone, deadline, isNeeded)
                        asked = missing
                        old?.let { it.file.forget(it.position) }
                    }
                    while (missing.file.readyBytes(missing.position) <= 0) {
                        missing.file.hurry(missing.position, isUrgent())
                        waitMore(deadline, isNeeded)
                    }
                }
            }
        } finally {
            asked?.let { it.file.forget(it.position) }
        }
    }

    /** The first frame matters most: another piece at the same time would take half of the speed. */
    private fun ask(missing: TorrentPieceMissingException, old: TorrentPieceMissingException?, alone: Long, deadline: Long, isNeeded: () -> Boolean) {
        while (true) {
            val isAsked = missing.file.want(missing.position, isUrgent(), SystemClock.elapsedRealtime() < alone, old?.position)
            if (isAsked == true) return
            if (isAsked == false) throw PreviewNotNeededException()
            waitMore(deadline, isNeeded)
        }
    }

    /** Peers may have nothing here: the frame can be asked for again later. */
    private fun waitMore(deadline: Long, isNeeded: () -> Boolean) {
        if (!isNeeded() || SystemClock.elapsedRealtime() > deadline) throw PreviewNotNeededException()
        Thread.sleep(POLL_MS)
    }

    override fun release() = source.release()

    private companion object {
        const val POLL_MS = 60L
        // Then the piece before it is probably one that nobody has
        const val ALONE_MS = 8_000L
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
