package top.rootu.dddplayer.logic

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

/** Error returned by the TorBox API envelope (`success: false`). */
class TorBoxApiException(
    val detail: String,
    val errorCode: String? = null
) : IOException(detail)

/** A single file inside a TorBox torrent. */
data class TorBoxFile(
    val id: Int,
    val name: String,
    val shortName: String,
    val size: Long
) {
    /** File name without folder prefix, used for UI display and extension checks. */
    val displayName: String
        get() = shortName.ifBlank { name.replace('\\', '/').substringAfterLast('/') }

    /** Normalized relative path inside the torrent for natural ordering. */
    val sortPath: String
        get() = name.replace('\\', '/').ifBlank { displayName }

    /** Parent folder path inside the torrent (empty for top-level files). */
    val directoryPath: String
        get() {
            val normalized = name.replace('\\', '/')
            return if ('/' in normalized) normalized.substringBeforeLast('/') else ""
        }
}

/** A torrent stored in the user's TorBox account. */
data class TorBoxTorrent(
    val id: Int,
    val hash: String,
    val name: String,
    val size: Long,
    val progress: Double,
    val downloadState: String,
    val downloadFinished: Boolean,
    val downloadPresent: Boolean,
    val active: Boolean,
    val cached: Boolean,
    val updatedAt: String,
    val files: List<TorBoxFile>
) {
    /** True when TorBox has the files ready to stream/download. */
    val isReady: Boolean
        get() = downloadPresent || downloadFinished

    /** Completion percentage in 0..100 (API returns 0.0..1.0). */
    val progressPercent: Int
        get() = (if (progress > 1.0) progress else progress * 100.0).toInt().coerceIn(0, 100)

    fun videoFiles(): List<TorBoxFile> = TorBoxLogic.videoFiles(files)
}

/** Parsed reference from a `torbox://<torrentId>/<fileId>/<name>` URI. */
data class TorBoxFileRef(val torrentId: Int, val fileId: Int)

/** Result of `POST /v1/api/torrents/createtorrent`. */
data class TorBoxCreateResult(
    val torrentId: Int?,
    val hash: String?,
    val detail: String?
)

/** Result of `GET /v1/api/user/me`. */
data class TorBoxUserInfo(
    val email: String,
    val plan: Int,
    val isActive: Boolean
)

/**
 * Pure logic for TorBox integration: URI construction/parsing, API response parsing,
 * video/subtitle filtering, magnet hash extraction, and key masking.
 */
object TorBoxLogic {

    const val SCHEME = "torbox"
    const val API_BASE = "https://api.torbox.app/v1/api"

    private val MAGNET_BTIH_HEX = Regex("(?i)(?:^|[?&])xt=urn:btih:([0-9a-f]{40})(?:&|$)")
    private val MAGNET_BTIH_B32 = Regex("(?i)(?:^|[?&])xt=urn:btih:([a-z2-7]{32})(?:&|$)")

    /**
     * Builds a stable internal URI `torbox://<torrentId>/<fileId>/<fileName>`.
     * Keeping the file name at the end lets ExoPlayer infer container MIME type
     * while avoiding API keys or expiring CDN URLs in history and video settings.
     */
    fun buildUri(torrentId: Int, fileId: Int, fileName: String): Uri =
        Uri.Builder()
            .scheme(SCHEME)
            .authority(torrentId.toString())
            .appendPath(fileId.toString())
            .appendPath(fileName.ifBlank { "video" })
            .build()

    fun parseUri(uri: Uri): TorBoxFileRef? {
        if (!isTorBoxUri(uri)) return null
        val torrentId = uri.authority?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val fileId = uri.pathSegments.firstOrNull()?.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return TorBoxFileRef(torrentId, fileId)
    }

    fun isTorBoxUri(uri: Uri): Boolean = uri.scheme.equals(SCHEME, ignoreCase = true)

    /** Video files from a torrent sorted naturally by path (Episode 2 before Episode 10). */
    fun videoFiles(files: List<TorBoxFile>): List<TorBoxFile> =
        files.filter { FileBrowserLogic.isVideo(it.displayName) }
            .sortedWith { a, b -> FileBrowserLogic.naturalCompare(a.sortPath, b.sortPath) }

    /** Sidecar subtitle files in the same folder of the torrent as [video]. */
    fun subtitlesFor(video: TorBoxFile, allFiles: List<TorBoxFile>): List<TorBoxFile> {
        val dir = video.directoryPath
        val siblings = allFiles.filter { it.id != video.id && it.directoryPath == dir }
        val byName = siblings.associateBy { it.displayName }
        return SmbLogic.subtitlesFor(video.displayName, siblings.map { it.displayName })
            .mapNotNull { byName[it] }
    }

    /** Parses `GET /v1/api/torrents/mylist` (handles list, single object for `?id=`, and null data). */
    fun parseMyList(json: String): List<TorBoxTorrent> {
        val root = parseEnvelope(json)
        val data = root.opt("data")
        val items = when (data) {
            is JSONArray -> (0 until data.length()).mapNotNull { i ->
                data.optJSONObject(i)?.let(::parseTorrent)
            }
            is JSONObject -> listOfNotNull(parseTorrent(data))
            else -> emptyList()
        }
        return items.sortedWith(compareByDescending<TorBoxTorrent> { it.updatedAt }.thenByDescending { it.id })
    }

    private fun parseTorrent(obj: JSONObject): TorBoxTorrent? {
        val id = obj.optInt("id", -1)
        if (id < 0) return null
        val filesArr = obj.optJSONArray("files")
        val files = if (filesArr != null) {
            (0 until filesArr.length()).mapNotNull { i ->
                filesArr.optJSONObject(i)?.let(::parseFile)
            }
        } else {
            emptyList()
        }
        return TorBoxTorrent(
            id = id,
            hash = obj.optString("hash", "").lowercase(Locale.ROOT),
            name = obj.optString("name", "").ifBlank { "#$id" },
            size = obj.optLong("size", 0L).coerceAtLeast(0L),
            progress = obj.optDouble("progress", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            downloadState = obj.optString("download_state", ""),
            downloadFinished = obj.optBoolean("download_finished", false),
            downloadPresent = obj.optBoolean("download_present", false),
            active = obj.optBoolean("active", false),
            cached = obj.optBoolean("cached", false),
            updatedAt = obj.optString("updated_at", ""),
            files = files
        )
    }

    private fun parseFile(obj: JSONObject): TorBoxFile? {
        val id = obj.optInt("id", -1)
        if (id < 0) return null
        val name = obj.optString("name", "")
        val shortName = obj.optString("short_name", "")
        return TorBoxFile(
            id = id,
            name = name,
            shortName = shortName,
            size = obj.optLong("size", 0L).coerceAtLeast(0L)
        )
    }

    /** Parses `POST /v1/api/torrents/createtorrent`. */
    fun parseCreateTorrent(json: String): TorBoxCreateResult {
        val root = parseEnvelope(json)
        val data = root.optJSONObject("data")
        val torrentId = data?.takeIf { it.has("torrent_id") && !it.isNull("torrent_id") }
            ?.optInt("torrent_id", -1)?.takeIf { it >= 0 }
        val hash = data?.optString("hash", "")?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        val detail = root.optString("detail", "").takeIf { it.isNotBlank() }
        return TorBoxCreateResult(torrentId = torrentId, hash = hash, detail = detail)
    }

    /** Parses `GET /v1/api/torrents/requestdl` and returns the direct CDN URL. */
    fun parseRequestDl(json: String): String {
        val root = parseEnvelope(json)
        val url = root.optString("data", "").trim()
        if (url.isEmpty() || url == "null") {
            throw TorBoxApiException(root.optString("detail", "Empty download URL"), optNullableString(root, "error"))
        }
        return url
    }

    /** Parses `GET /v1/api/user/me`. */
    fun parseUserMe(json: String): TorBoxUserInfo {
        val root = parseEnvelope(json)
        val data = root.optJSONObject("data")
            ?: throw TorBoxApiException(root.optString("detail", "Invalid user response"), optNullableString(root, "error"))
        return TorBoxUserInfo(
            email = data.optString("email", ""),
            plan = data.optInt("plan", 0),
            isActive = data.optBoolean("is_active", false)
        )
    }

    /** Extracts a human-readable error message from a non-2xx TorBox JSON response if present. */
    fun parseErrorDetail(body: String?, fallback: String): TorBoxApiException {
        if (!body.isNullOrBlank()) {
            try {
                val obj = JSONObject(body)
                val detail = optNullableString(obj, "detail")
                val errorCode = optNullableString(obj, "error")
                if (!detail.isNullOrBlank()) {
                    return TorBoxApiException(detail, errorCode)
                }
                if (!errorCode.isNullOrBlank()) {
                    return TorBoxApiException(errorCode, errorCode)
                }
            } catch (_: Exception) {
                // Non-JSON error body (e.g. Cloudflare HTML page)
            }
        }
        return TorBoxApiException(fallback)
    }

    /** Checks whether a `createtorrent` error means the torrent is already present in the account. */
    fun isDuplicateTorrentError(error: TorBoxApiException): Boolean {
        val code = error.errorCode.orEmpty().lowercase(Locale.ROOT)
        val detail = error.detail.lowercase(Locale.ROOT)
        return "duplicate" in code || "already" in code ||
            "already" in detail || "duplicate" in detail
    }

    /** Extracts the 40-char lowercase hex info-hash from a magnet URI (supports hex and base32). */
    fun extractMagnetInfoHash(magnetUri: String): String? {
        val query = magnetUri.substringAfter('?', "")
        if (query.isEmpty()) return null
        MAGNET_BTIH_HEX.find(query)?.groupValues?.get(1)?.let { return it.lowercase(Locale.ROOT) }
        MAGNET_BTIH_B32.find(query)?.groupValues?.get(1)?.let { return decodeBase32ToHex(it) }
        return null
    }

    private fun decodeBase32ToHex(base32: String): String? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        var buffer = 0
        var bitsLeft = 0
        val out = StringBuilder(40)
        for (ch in base32.uppercase(Locale.ROOT)) {
            val value = alphabet.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                val byte = (buffer shr bitsLeft) and 0xFF
                out.append(String.format(Locale.ROOT, "%02x", byte))
            }
        }
        return out.toString().takeIf { it.length == 40 }
    }

    /** Masks an API key for display (e.g. `abcd…1234`), avoiding full exposure on TV screens. */
    fun maskApiKey(apiKey: String): String {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.length <= 8) return "••••"
        return "${trimmed.take(4)}…${trimmed.takeLast(4)}"
    }

    private fun parseEnvelope(json: String): JSONObject {
        val root = JSONObject(json)
        if (!root.optBoolean("success", false)) {
            val detail = optNullableString(root, "detail")
                ?: optNullableString(root, "error")
                ?: "TorBox API error"
            throw TorBoxApiException(detail, optNullableString(root, "error"))
        }
        return root
    }

    private fun optNullableString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").takeIf { it.isNotBlank() }
    }
}
