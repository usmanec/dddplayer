package top.rootu.dddplayer.ui

import android.Manifest
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.rootu.dddplayer.R
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.DlnaEntry
import top.rootu.dddplayer.logic.DlnaLogic
import top.rootu.dddplayer.logic.DlnaServer
import top.rootu.dddplayer.logic.FileBrowserLogic
import top.rootu.dddplayer.logic.FileEntry
import top.rootu.dddplayer.logic.HomeLogic
import top.rootu.dddplayer.logic.SmbAddress
import top.rootu.dddplayer.logic.SmbLogic
import top.rootu.dddplayer.logic.TorBoxFile
import top.rootu.dddplayer.logic.TorBoxLogic
import top.rootu.dddplayer.logic.TorBoxTorrent
import top.rootu.dddplayer.model.HistoryEntry
import top.rootu.dddplayer.model.HistorySource
import top.rootu.dddplayer.model.SavedPlaylist
import top.rootu.dddplayer.model.SmbServer
import top.rootu.dddplayer.model.TorrentHistoryEntry
import top.rootu.dddplayer.player.DlnaClient
import top.rootu.dddplayer.player.SmbConnections
import top.rootu.dddplayer.player.TorBoxClient
import top.rootu.dddplayer.utils.IntentUtils
import top.rootu.dddplayer.utils.StorageRoot
import top.rootu.dddplayer.utils.StorageRoots
import java.io.File
import java.util.UUID

/**
 * Стартовый экран и встроенный браузер. На главном экране: "Продолжить просмотр" (история по
 * источникам), плейлисты по ссылке, хранилища (внутренняя память, SD-карты, USB-диски) и медиасерверы DLNA.
 * Локальные видео плеер получает обычным путем (file://), поэтому перемотка работает всегда,
 * а субтитры рядом с видео находятся автоматически. Видео из папки открываются плейлистом.
 */
class FileBrowserActivity : AppCompatActivity() {

    private enum class RowType {
        HEADER, HISTORY, HISTORY_TOGGLE, TORBOX, TORBOX_TORRENT, TORBOX_FILE, TORBOX_REFRESH, TORBOX_TOGGLE_OPEN,
        TORBOX_SETTINGS, TORRENT, TORRENTS_ALL, SAVED_PLAYLIST, ADD_PLAYLIST, ACCESS, STORAGE,
        OPEN_URL, DLNA_SERVER, DLNA_SEARCH, SMB_SERVER, ADD_SMB, PARENT, DIR, VIDEO, PLAYLIST, DLNA_FOLDER, DLNA_VIDEO,
        SMB_DIR, SMB_VIDEO
    }

    private data class Row(
        val type: RowType,
        val title: String,
        val details: String,
        val path: String,
        val data: Any? = null
    )

    /** Где мы: главный экран, локальная папка или папка медиасервера. */
    private companion object {
        const val TORRENTS_ALL_KEY = "torrents_all"
        const val TORBOX_KEY = "torbox"
    }

    private sealed class Location {
        object Home : Location()
        object Torrents : Location()
        object TorBox : Location()
        data class TorBoxFiles(val torrent: TorBoxTorrent) : Location()
        data class Local(val path: String) : Location()
        data class Dlna(val server: DlnaServer, val objectId: String, val title: String, val parent: Dlna?) : Location()
        data class Smb(val server: SmbServer, val address: SmbAddress) : Location()
    }

    private lateinit var repository: SettingsRepository
    private lateinit var dlnaClient: DlnaClient
    private lateinit var header: TextView
    private lateinit var settingsButton: ImageButton
    private lateinit var appIcon: ImageView
    private lateinit var pathView: TextView
    private lateinit var emptyView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var list: RecyclerView
    private lateinit var torboxSetupPanel: View
    private lateinit var editTorBoxSetupKey: EditText
    private lateinit var btnTorBoxSetupPaste: Button
    private lateinit var itemTorBoxSetupOpenTorrents: View
    private lateinit var switchTorBoxSetupOpenTorrents: SwitchCompat
    private lateinit var torboxSetupProgress: ProgressBar
    private lateinit var btnTorBoxSetupConnect: Button
    private val adapter = FileAdapter()

    private var roots: List<StorageRoot> = emptyList()
    private var location: Location = Location.Home
    private var rows: List<Row> = emptyList()
    private var loadJob: Job? = null
    private var torboxConnectJob: Job? = null
    // Ждем возврата из экрана "Доступ ко всем файлам", чтобы обновить список
    private var waitingForAllFilesAccess = false
    // История развернута целиком (иначе первые HISTORY_PREVIEW записей)
    private var historyExpanded = false
    private var started = false
    // Экран уходил в фон (плеер, настройки): при возврате обновляем главный экран
    private var wasStopped = false

    // Медиасерверы DLNA: ищутся один раз при открытии экрана (и по "Искать снова")
    private var dlnaServers: List<DlnaServer> = emptyList()
    private var dlnaSearching = false
    // Имена файлов открытой сетевой папки SMB: из них берутся субтитры рядом с видео
    private var smbFileNames: List<String> = emptyList()

    private val sizeUnits by lazy { resources.getStringArray(R.array.file_size_units).toList() }

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) Toast.makeText(this, R.string.files_permission_denied, Toast.LENGTH_LONG).show()
        openInitial()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Иконка приложения при видео в окне PiP: возвращаем видео на весь экран, стартовый экран не показываем.
        // Свернутый плеер поднимает PipReturnCallbacks при старте экрана: задачу можно переставить, только когда приложение видно
        if (savedInstanceState == null && intent?.action == Intent.ACTION_MAIN && PlayerActivity.restorePictureInPicture()) {
            finish()
            return
        }
        setContentView(R.layout.activity_file_browser)
        repository = SettingsRepository.getInstance(this)
        dlnaClient = DlnaClient(this)
        SmbConnections.init(this)

        header = findViewById(R.id.files_header)
        pathView = findViewById(R.id.files_path)
        emptyView = findViewById(R.id.files_empty)
        progress = findViewById(R.id.files_progress)
        list = findViewById(R.id.files_list)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter

        settingsButton = findViewById(R.id.btn_files_settings)
        settingsButton.setOnClickListener {
            startActivity(Intent(this, GlobalSettingsActivity::class.java))
        }
        findViewById<ImageButton>(R.id.btn_files_close).setOnClickListener { finish() }
        appIcon = findViewById(R.id.files_app_icon)
        bindTorBoxSetupPanel()

        // Назад - на уровень выше, с главного экрана - выход
        onBackPressedDispatcher.addCallback(this) {
            when (val current = location) {
                Location.Home -> finish()
                Location.Torrents -> open(Location.Home, focusPath = TORRENTS_ALL_KEY)
                Location.TorBox -> open(Location.Home, focusPath = TORBOX_KEY)
                is Location.TorBoxFiles -> open(Location.TorBox, focusPath = "torbox:${current.torrent.id}")
                is Location.Local -> open(parentOf(current.path), focusPath = current.path)
                is Location.Dlna -> open(current.parent ?: Location.Home, focusPath = dlnaKey(current))
                is Location.Smb -> open(smbParent(current), focusPath = smbKey(current))
            }
        }

        if (hasReadPermission()) openInitial() else permissionLauncher.launch(readPermission())
    }

    override fun onResume() {
        super.onResume()
        if (waitingForAllFilesAccess) {
            waitingForAllFilesAccess = false
            open(location)
        } else if (started && wasStopped && (location == Location.Home || location == Location.TorBox)) {
            // Refresh Home/TorBox when returning from player or Global Settings
            open(location, focusPath = focusedPath())
        }
        wasStopped = false
    }

    override fun onStop() {
        super.onStop()
        wasStopped = true
    }

    /**
     * Вверх с верхней строки списка (выше только заголовки разделов) - сразу на кнопку настроек.
     * Иначе RecyclerView ищет фокус выше, не находит его среди заголовков и дергает прокрутку.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            val focused = currentFocus
            val item = focused?.let { list.findContainingItemView(it) }
            val position = item?.let { list.getChildAdapterPosition(it) } ?: RecyclerView.NO_POSITION
            if (position != RecyclerView.NO_POSITION && rows.take(position).all { it.type == RowType.HEADER }) {
                list.scrollToPosition(0)
                settingsButton.requestFocus()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // ==================== РАЗРЕШЕНИЯ ====================

    private fun readPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_VIDEO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    private fun hasReadPermission(): Boolean =
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) ||
                ContextCompat.checkSelfPermission(this, readPermission()) == PackageManager.PERMISSION_GRANTED

    // Android 11+: без "доступа ко всем файлам" система показывает только медиафайлы, субтитры не видны
    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val intents = listOf(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        )
        for (intent in intents) {
            try {
                startActivity(intent)
                waitingForAllFilesAccess = true
                return
            } catch (_: ActivityNotFoundException) {
                // На части ТВ-прошивок такого экрана нет - пробуем следующий
            }
        }
        Toast.makeText(this, R.string.files_all_access_unavailable, Toast.LENGTH_LONG).show()
    }

    // ==================== НАВИГАЦИЯ ====================

    private fun openInitial() {
        roots = StorageRoots.list(this)
        started = true
        open(Location.Home)
        searchDlna()
    }

    // Путь строки под фокусом, чтобы вернуть на нее фокус после обновления списка
    private fun focusedPath(): String? {
        val view = list.focusedChild ?: return null
        return rows.getOrNull(list.getChildAdapterPosition(view))?.path
    }

    private fun isRoot(path: String) = roots.any { it.path == path }

    // Выше корня хранилища - главный экран
    private fun parentOf(path: String): Location {
        if (isRoot(path)) return Location.Home
        val parent = File(path).parent?.takeIf { parent -> roots.any { parent.startsWith(it.path) } }
        return if (parent != null) Location.Local(parent) else Location.Home
    }

    private fun dlnaKey(location: Location.Dlna) = "dlna:${location.server.controlUrl}#${location.objectId}"

    private fun smbKey(location: Location.Smb) = SmbConnections.uriOf(location.address).toString()

    // Выше папки, указанной в адресе сетевой папки, - главный экран
    private fun smbParent(location: Location.Smb): Location {
        val base = SmbLogic.parseAddress(location.server.address)?.path.orEmpty()
        if (location.address.path.length <= base.length) return Location.Home
        return location.copy(address = location.address.copy(path = SmbLogic.parentPath(location.address.path)))
    }

    private fun open(target: Location, focusPath: String? = null) {
        location = target
        if (target == Location.Home) roots = StorageRoots.list(this)
        header.text = when (target) {
            Location.Home -> getString(R.string.app_name)
            Location.Torrents -> getString(R.string.home_torrents)
            Location.TorBox -> getString(R.string.torbox_title)
            is Location.TorBoxFiles -> target.torrent.name
            is Location.Local -> roots.firstOrNull { it.path == target.path }?.title ?: File(target.path).name
            is Location.Dlna -> target.title
            is Location.Smb -> target.address.path.substringAfterLast('/').ifEmpty { target.server.name }
        }
        pathView.text = when (target) {
            Location.Home, Location.Torrents, Location.TorBox -> ""
            is Location.TorBoxFiles -> getString(R.string.torbox_title)
            is Location.Local -> target.path
            is Location.Dlna -> target.server.name
            is Location.Smb -> SmbLogic.format(target.address)
        }
        pathView.isVisible = target != Location.Home && target != Location.Torrents && target != Location.TorBox
        appIcon.isVisible = target == Location.Home

        // Show inline API key setup panel when TorBox is opened without a saved key
        if (target == Location.TorBox && !repository.hasTorBoxApiKey()) {
            loadJob?.cancel()
            progress.isVisible = false
            emptyView.isVisible = false
            list.isVisible = false
            torboxSetupPanel.isVisible = true
            switchTorBoxSetupOpenTorrents.isChecked = repository.isTorBoxOpenTorrentsEnabled()
            editTorBoxSetupKey.requestFocus()
            return
        }
        torboxConnectJob?.cancel()
        torboxSetupPanel.isVisible = false
        list.isVisible = true
        progress.isVisible = true
        emptyView.isVisible = false

        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val newRows = when (target) {
                Location.Home -> withContext(Dispatchers.IO) { rootRows() }
                Location.Torrents -> withContext(Dispatchers.IO) { torrentRows() }
                Location.TorBox -> withContext(Dispatchers.IO) { torBoxRows() }
                is Location.TorBoxFiles -> torBoxFileRows(target.torrent)
                is Location.Local -> withContext(Dispatchers.IO) { dirRows(target.path) }
                is Location.Dlna -> dlnaRows(target)
                is Location.Smb -> withContext(Dispatchers.IO) { smbRows(target) }
            }
            // Пользователь мог уйти в другую папку, пока читали эту
            if (location != target) return@launch
            progress.isVisible = false
            rows = newRows ?: emptyList()
            adapter.notifyDataSetChanged()
            val hasContent = rows.any { it.type != RowType.PARENT }
            emptyView.isVisible = !hasContent
            emptyView.setText(if (newRows == null) R.string.files_no_access else R.string.files_empty)
            focusRow(rows.indexOfFirst { it.path == focusPath && it.type != RowType.HEADER }.takeIf { it >= 0 }
                ?: rows.indexOfFirst { it.type != RowType.PARENT && it.type != RowType.HEADER }.takeIf { it >= 0 } ?: 0)
        }
    }

    private fun torrentRow(entry: TorrentHistoryEntry) =
        Row(RowType.TORRENT, entry.name.ifEmpty { entry.hash }, entry.uri, "torrent:${entry.hash}", entry)

    private fun torrentRows(): List<Row> =
        listOf(Row(RowType.PARENT, "..", getString(R.string.app_name), "")) + repository.getTorrentHistory().map(::torrentRow)

    /** Главный экран: продолжить просмотр, плейлисты по ссылке, устройства, сеть. */
    private fun rootRows(): List<Row> {
        val result = mutableListOf<Row>()

        val history = repository.getWatchHistory()
        if (history.isNotEmpty()) {
            result.add(Row(RowType.HEADER, getString(R.string.home_continue), "", ""))
            val visible = if (historyExpanded) history else history.take(HomeLogic.HISTORY_PREVIEW)
            visible.forEach { entry ->
                val progress = HomeLogic.progressLabel(entry.positionMs, entry.durationMs)
                val details = listOf(entry.sourceName, progress).filter { it.isNotEmpty() }.joinToString(" · ")
                result.add(Row(RowType.HISTORY, entry.title, details, entry.key, entry))
            }
            if (history.size > HomeLogic.HISTORY_PREVIEW) {
                val title = if (historyExpanded) getString(R.string.home_history_collapse)
                else getString(R.string.home_history_all, history.size)
                result.add(Row(RowType.HISTORY_TOGGLE, title, "", "history_toggle"))
            }
        }

        // Torrents section: TorBox cloud account + local torrent history (if any)
        result.add(Row(RowType.HEADER, getString(R.string.home_torrents), "", ""))
        result.add(Row(RowType.TORBOX, getString(R.string.torbox_title), torBoxHomeSubtitle(), TORBOX_KEY))
        val torrents = repository.getTorrentHistory()
        if (torrents.isNotEmpty()) {
            result.add(Row(RowType.TORRENTS_ALL, getString(R.string.home_torrents_all, torrents.size), "", TORRENTS_ALL_KEY))
        }

        result.add(Row(RowType.HEADER, getString(R.string.home_playlists), "", ""))
        repository.getSavedPlaylists().forEach { playlist ->
            result.add(Row(RowType.SAVED_PLAYLIST, playlist.name, playlist.url, "playlist:${playlist.id}", playlist))
        }
        result.add(Row(RowType.ADD_PLAYLIST, getString(R.string.home_playlist_add), getString(R.string.home_playlist_add_desc), "playlist_add"))

        result.add(Row(RowType.HEADER, getString(R.string.home_devices), "", ""))
        if (!hasAllFilesAccess()) {
            result.add(Row(RowType.ACCESS, getString(R.string.files_all_access_title), getString(R.string.files_all_access_desc), "access"))
        }
        roots.forEach { result.add(Row(RowType.STORAGE, it.title, it.path, it.path)) }

        result.add(Row(RowType.HEADER, getString(R.string.home_network), "", ""))
        result.add(Row(RowType.OPEN_URL, getString(R.string.home_url_open), getString(R.string.home_url_open_desc), "open_url"))
        repository.getSmbServers().forEach { server ->
            result.add(Row(RowType.SMB_SERVER, server.name, server.address, "smb_server:${server.id}", server))
        }
        result.add(Row(RowType.ADD_SMB, getString(R.string.home_smb_add), getString(R.string.home_smb_add_desc), "smb_add"))
        dlnaServers.forEach { server ->
            result.add(Row(RowType.DLNA_SERVER, server.name, getString(R.string.home_dlna_server), "dlna_server:${server.controlUrl}", server))
        }
        val searchTitle = when {
            dlnaSearching -> getString(R.string.home_dlna_searching)
            dlnaServers.isEmpty() -> getString(R.string.home_dlna_not_found)
            else -> getString(R.string.home_dlna_search_again)
        }
        result.add(Row(RowType.DLNA_SEARCH, searchTitle, getString(R.string.home_dlna_search_desc), "dlna_search"))
        return result
    }

    private fun searchDlna() {
        if (dlnaSearching) return
        dlnaSearching = true
        if (location == Location.Home) open(Location.Home, focusPath = focusedPath())
        lifecycleScope.launch {
            dlnaServers = dlnaClient.discover()
            dlnaSearching = false
            if (location == Location.Home) open(Location.Home, focusPath = focusedPath())
        }
    }

    /** Содержимое папки или null, если ее не прочитать. */
    private fun dirRows(path: String): List<Row>? {
        val files = File(path).listFiles() ?: return null
        val entries = FileBrowserLogic.visibleEntries(
            files.map { FileEntry(it.name, it.absolutePath, it.isDirectory, if (it.isDirectory) 0L else it.length()) }
        )
        val parent = parentOf(path)
        val parentTitle = (parent as? Location.Local)?.path ?: getString(R.string.app_name)
        val result = mutableListOf(Row(RowType.PARENT, "..", parentTitle, (parent as? Location.Local)?.path.orEmpty()))
        entries.forEach { entry ->
            result.add(
                when {
                    entry.isDirectory -> Row(RowType.DIR, entry.name, getString(R.string.files_folder), entry.path)
                    entry.isPlaylist -> Row(RowType.PLAYLIST, entry.name, FileBrowserLogic.formatSize(entry.size, sizeUnits), entry.path)
                    else -> Row(RowType.VIDEO, entry.name, FileBrowserLogic.formatSize(entry.size, sizeUnits), entry.path)
                }
            )
        }
        return result
    }

    /** Содержимое папки медиасервера: сначала папки, потом видео, по имени с учетом чисел. */
    private suspend fun dlnaRows(target: Location.Dlna): List<Row>? {
        val entries = dlnaClient.browse(target.server, target.objectId) ?: return null
        val parentTitle = target.parent?.title ?: getString(R.string.app_name)
        val result = mutableListOf(Row(RowType.PARENT, "..", parentTitle, ""))
        val sorted = entries.sortedWith(compareBy<DlnaEntry> { !it.isContainer }.then { a, b ->
            FileBrowserLogic.naturalCompare(a.title, b.title)
        })
        sorted.forEach { entry ->
            if (entry.isContainer) {
                val child = Location.Dlna(target.server, entry.id, entry.title, target)
                result.add(Row(RowType.DLNA_FOLDER, entry.title, getString(R.string.files_folder), dlnaKey(child), entry))
            } else {
                val size = if (entry.size > 0) FileBrowserLogic.formatSize(entry.size, sizeUnits) else ""
                result.add(Row(RowType.DLNA_VIDEO, entry.title, size, entry.url.orEmpty(), entry))
            }
        }
        return result
    }

    /** Содержимое сетевой папки SMB или null, если не удалось подключиться или прочитать ее. */
    private fun smbRows(target: Location.Smb): List<Row>? {
        val entries = try {
            SmbConnections.list(target.address, target.server)
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            runOnUiThread { Toast.makeText(this, getString(R.string.home_smb_error, message), Toast.LENGTH_LONG).show() }
            return null
        }
        smbFileNames = entries.filter { !it.isDirectory }.map { it.name }
        val parent = smbParent(target)
        val parentTitle = (parent as? Location.Smb)?.let { SmbLogic.format(it.address) } ?: getString(R.string.app_name)
        val result = mutableListOf(Row(RowType.PARENT, "..", parentTitle, ""))
        FileBrowserLogic.visibleEntries(entries.map { FileEntry(it.name, it.name, it.isDirectory, it.size) }).forEach { entry ->
            val address = target.address.copy(path = SmbLogic.childPath(target.address.path, entry.name))
            val key = SmbConnections.uriOf(address).toString()
            when {
                entry.isDirectory -> result.add(Row(RowType.SMB_DIR, entry.name, getString(R.string.files_folder), key, address))
                entry.isVideo -> result.add(Row(RowType.SMB_VIDEO, entry.name, FileBrowserLogic.formatSize(entry.size, sizeUnits), key, address))
            }
        }
        return result
    }

    // Фокус на строку после загрузки списка (для пульта): сначала прокрутка, затем фокус после разметки
    private fun focusRow(index: Int) {
        if (index !in rows.indices) return
        // Заголовок раздела над строкой ("Продолжить просмотр") не должен уезжать за верх списка
        list.scrollToPosition(if (index > 0 && rows[index - 1].type == RowType.HEADER) index - 1 else index)
        list.post {
            list.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus()
                ?: list.post { list.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() }
        }
    }

    private fun onRowClick(row: Row) {
        when (row.type) {
            RowType.HEADER -> Unit
            RowType.HISTORY -> resume(row.data as HistoryEntry)
            RowType.HISTORY_TOGGLE -> {
                historyExpanded = !historyExpanded
                open(Location.Home, focusPath = row.path)
            }
            RowType.SAVED_PLAYLIST -> (row.data as SavedPlaylist).let {
                playUrl(it.url, HistorySource(HistoryEntry.KIND_PLAYLIST, it.url, it.name))
            }
            RowType.TORBOX -> open(Location.TorBox)
            RowType.TORBOX_TORRENT -> openTorBoxTorrent(row.data as TorBoxTorrent)
            RowType.TORBOX_FILE -> playTorBoxFile(row)
            RowType.TORBOX_REFRESH -> open(Location.TorBox, focusPath = "torbox_refresh")
            RowType.TORBOX_TOGGLE_OPEN -> {
                repository.setTorBoxOpenTorrentsEnabled(!repository.isTorBoxOpenTorrentsEnabled())
                open(Location.TorBox, focusPath = "torbox_toggle_open")
            }
            RowType.TORBOX_SETTINGS -> showTorBoxDialog()
            RowType.TORRENT -> (row.data as TorrentHistoryEntry).let {
                play(listOf(Uri.parse(it.uri)), listOf(it.name), 0, HistorySource(HistoryEntry.KIND_TORRENT, it.uri, it.name))
            }
            RowType.TORRENTS_ALL -> open(Location.Torrents)
            RowType.ADD_PLAYLIST -> showPlaylistDialog(null)
            RowType.OPEN_URL -> showOpenUrlDialog()
            RowType.ACCESS -> requestAllFilesAccess()
            RowType.STORAGE, RowType.DIR -> open(Location.Local(row.path))
            RowType.DLNA_SERVER -> (row.data as DlnaServer).let {
                open(Location.Dlna(it, DlnaLogic.ROOT_ID, it.name, null))
            }
            RowType.DLNA_SEARCH -> searchDlna()
            RowType.SMB_SERVER -> (row.data as SmbServer).let { server ->
                SmbLogic.parseAddress(server.address)?.let { open(Location.Smb(server, it)) }
            }
            RowType.ADD_SMB -> showSmbDialog(null)
            RowType.SMB_DIR -> (location as? Location.Smb)?.let { open(it.copy(address = row.data as SmbAddress)) }
            RowType.SMB_VIDEO -> playSmbFolder(row)
            RowType.PARENT -> when (val current = location) {
                is Location.Local -> open(parentOf(current.path), focusPath = current.path)
                is Location.Dlna -> open(current.parent ?: Location.Home, focusPath = dlnaKey(current))
                is Location.Smb -> open(smbParent(current), focusPath = smbKey(current))
                Location.Torrents -> open(Location.Home, focusPath = TORRENTS_ALL_KEY)
                Location.TorBox -> open(Location.Home, focusPath = TORBOX_KEY)
                is Location.TorBoxFiles -> open(Location.TorBox, focusPath = "torbox:${current.torrent.id}")
                Location.Home -> Unit
            }
            RowType.DLNA_FOLDER -> (location as? Location.Dlna)?.let { current ->
                val entry = row.data as DlnaEntry
                open(Location.Dlna(current.server, entry.id, entry.title, current))
            }
            RowType.VIDEO -> playFolder(row)
            RowType.DLNA_VIDEO -> playDlnaFolder(row)
            RowType.PLAYLIST -> {
                val uri = Uri.fromFile(File(row.path))
                play(listOf(uri), listOf(row.title), 0, HistorySource(HistoryEntry.KIND_PLAYLIST, uri.toString(), row.title))
            }
        }
    }

    // Долгое нажатие: изменить плейлист или убрать запись из истории
    private fun onRowLongClick(row: Row): Boolean {
        when (row.type) {
            RowType.TORBOX -> showTorBoxDialog()
            RowType.SAVED_PLAYLIST -> showPlaylistDialog(row.data as SavedPlaylist)
            RowType.SMB_SERVER -> showSmbDialog(row.data as SmbServer)
            RowType.HISTORY -> {
                val entry = row.data as HistoryEntry
                ChoiceDialog.show(this, entry.title, listOf(getString(R.string.home_history_remove)), -1) {
                    repository.removeWatchHistory(entry.key)
                    open(Location.Home)
                }
            }
            RowType.TORRENT -> {
                val entry = row.data as TorrentHistoryEntry
                ChoiceDialog.show(this, row.title, listOf(getString(R.string.home_history_remove)), -1) {
                    repository.removeTorrentHistory(entry.hash)
                    open(location)
                }
            }
            else -> return false
        }
        return true
    }

    // ==================== ВОСПРОИЗВЕДЕНИЕ ====================

    // Видео папки открываются плейлистом с выбранного: следующая серия запускается сама
    private fun playFolder(selected: Row) {
        val dir = (location as? Location.Local)?.path ?: return
        val videos = rows.filter { it.type == RowType.VIDEO }
        play(
            videos.map { Uri.fromFile(File(it.path)) },
            videos.map { it.title },
            videos.indexOf(selected).coerceAtLeast(0),
            HistorySource(HistoryEntry.KIND_FOLDER, dir, File(dir).name)
        )
    }

    private fun playDlnaFolder(selected: Row) {
        val current = location as? Location.Dlna ?: return
        val videos = rows.filter { it.type == RowType.DLNA_VIDEO }.map { it.data as DlnaEntry }
        playDlna(videos, videos.indexOf(selected.data as DlnaEntry).coerceAtLeast(0), current.server, current.objectId, current.title)
    }

    private fun playDlna(videos: List<DlnaEntry>, startIndex: Int, server: DlnaServer, objectId: String, title: String) {
        val source = HistorySource(HistoryEntry.KIND_DLNA, HomeLogic.dlnaSource(server.location, objectId), title)
        val intent = playerIntent(videos.map { Uri.parse(it.url) }, videos.map { it.title }, startIndex, source, titlesAreNames = true)
        // Субтитры, которые отдает сервер (например, .srt рядом с видео у MiniDLNA)
        if (videos.any { it.subtitleUrls.isNotEmpty() }) {
            intent.putParcelableArrayListExtra("video_list.subtitles", ArrayList(videos.map { video ->
                Bundle().apply {
                    putParcelableArray("uris", video.subtitleUrls.map { Uri.parse(it) }.toTypedArray())
                    putStringArray("names", video.subtitleUrls.map { Uri.parse(it).lastPathSegment.orEmpty() }.toTypedArray())
                }
            }))
        }
        startActivity(intent)
    }

    private fun playSmbFolder(selected: Row) {
        val current = location as? Location.Smb ?: return
        val videos = rows.filter { it.type == RowType.SMB_VIDEO }
        playSmb(videos.map { it.data as SmbAddress }, videos.indexOf(selected).coerceAtLeast(0), current.address, smbFileNames)
    }

    private fun playSmb(videos: List<SmbAddress>, startIndex: Int, folder: SmbAddress, fileNames: List<String>) {
        val folderName = folder.path.substringAfterLast('/').ifEmpty { folder.share }
        val source = HistorySource(HistoryEntry.KIND_SMB, SmbConnections.uriOf(folder).toString(), folderName)
        val names = videos.map { it.path.substringAfterLast('/') }
        val intent = playerIntent(videos.map { SmbConnections.uriOf(it) }, names, startIndex, source)
        // Субтитры рядом с видео в той же сетевой папке
        val subtitles = names.map { SmbLogic.subtitlesFor(it, fileNames) }
        if (subtitles.any { it.isNotEmpty() }) {
            intent.putParcelableArrayListExtra("video_list.subtitles", ArrayList(subtitles.map { list ->
                Bundle().apply {
                    putParcelableArray("uris", list.map { SmbConnections.uriOf(folder.copy(path = SmbLogic.childPath(folder.path, it))) }.toTypedArray())
                    putStringArray("names", list.toTypedArray())
                }
            }))
        }
        startActivity(intent)
    }

    // SMB: заново читаем сетевую папку и открываем ее видео с последнего просмотренного
    private fun resumeSmb(entry: HistoryEntry) {
        val folder = SmbConnections.addressOf(Uri.parse(entry.source)) ?: return
        progress.isVisible = true
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                try {
                    SmbConnections.list(folder)
                } catch (e: Exception) {
                    null
                }
            }
            progress.isVisible = false
            val videos = entries?.let { list ->
                FileBrowserLogic.visibleEntries(list.map { FileEntry(it.name, it.name, it.isDirectory, it.size) }).filter { it.isVideo }
            }.orEmpty().map { folder.copy(path = SmbLogic.childPath(folder.path, it.name)) }
            val index = videos.indexOfFirst { SmbConnections.uriOf(it).toString() == entry.uri }
            if (entries == null || index < 0) {
                Toast.makeText(this@FileBrowserActivity, R.string.home_unavailable, Toast.LENGTH_LONG).show()
                return@launch
            }
            playSmb(videos, index, folder, entries.filter { !it.isDirectory }.map { it.name })
        }
    }

    /** Продолжить просмотр: папка снова открывается плейлистом с последнего видео, плейлист - по ссылке. */
    private fun resume(entry: HistoryEntry) {
        val source = HistorySource(entry.kind, entry.source, entry.sourceName)
        when (entry.kind) {
            HistoryEntry.KIND_FOLDER -> {
                val files = File(entry.source).listFiles()
                val videos = files?.let { list ->
                    FileBrowserLogic.visibleEntries(list.map { FileEntry(it.name, it.absolutePath, it.isDirectory) }).filter { it.isVideo }
                }.orEmpty()
                val uris = videos.map { Uri.fromFile(File(it.path)) }
                val index = uris.indexOfFirst { it.toString() == entry.uri }
                if (index < 0) {
                    Toast.makeText(this, R.string.home_unavailable, Toast.LENGTH_LONG).show()
                    return
                }
                play(uris, videos.map { it.name }, index, source)
            }
            HistoryEntry.KIND_DLNA -> resumeDlna(entry)
            HistoryEntry.KIND_SMB -> resumeSmb(entry)
            HistoryEntry.KIND_TORBOX -> resumeTorBox(entry)
            // Раздача открывается заново по ссылке, с той же серии
            HistoryEntry.KIND_TORRENT -> startActivity(
                playerIntent(listOf(Uri.parse(entry.source)), listOf(entry.sourceName), 0, source, titlesAreNames = true)
                    .putExtra(IntentUtils.EXTRA_START_URI, entry.uri)
            )
            HistoryEntry.KIND_URL -> playStreamUrl(entry.source)
            else -> playUrl(entry.source, source)
        }
    }

    // DLNA: заново читаем папку сервера (адрес сервера в сети мог смениться) и ищем видео по ссылке или имени
    private fun resumeDlna(entry: HistoryEntry) {
        val (serverLocation, objectId) = HomeLogic.parseDlnaSource(entry.source) ?: return
        progress.isVisible = true
        lifecycleScope.launch {
            val server = dlnaClient.describe(serverLocation)
            val videos = server?.let { dlnaClient.browse(it, objectId) }?.filter { !it.isContainer }
                ?.sortedWith { a, b -> FileBrowserLogic.naturalCompare(a.title, b.title) }
            progress.isVisible = false
            val index = videos?.indexOfFirst { it.url == entry.uri }?.takeIf { it >= 0 }
                ?: videos?.indexOfFirst { it.title == entry.title }?.takeIf { it >= 0 }
            if (server == null || videos == null || index == null) {
                Toast.makeText(this@FileBrowserActivity, R.string.home_unavailable, Toast.LENGTH_LONG).show()
                return@launch
            }
            playDlna(videos, index, server, objectId, entry.sourceName)
        }
    }

    // Плейлист по ссылке: содержимое проверяется как M3U даже без расширения (get.php?...)
    private fun playUrl(url: String, source: HistorySource) {
        val intent = playerIntent(listOf(Uri.parse(url)), listOf(source.name), 0, source, titlesAreNames = true)
            .putExtra(IntentUtils.EXTRA_FORCE_M3U, true)
        startActivity(intent)
    }

    // Одиночное сетевое видео или поток по ссылке (без принудительной загрузки как M3U)
    private fun playStreamUrl(url: String) {
        val uri = Uri.parse(url)
        val title = HomeLogic.defaultStreamTitle(url)
        val host = uri.host?.takeIf { it.isNotBlank() }.orEmpty()
        val source = HistorySource(HistoryEntry.KIND_URL, url, host)
        startActivity(playerIntent(listOf(uri), listOf(title), 0, source, titlesAreNames = true))
    }

    private fun play(uris: List<Uri>, fileNames: List<String>, startIndex: Int, source: HistorySource) {
        startActivity(playerIntent(uris, fileNames, startIndex, source))
    }

    /**
     * @param titlesAreNames названия уже без расширения (DLNA, плейлист), иначе это имена файлов
     */
    private fun playerIntent(
        uris: List<Uri>,
        names: List<String>,
        startIndex: Int,
        source: HistorySource,
        titlesAreNames: Boolean = false
    ): Intent =
        // Ссылки передаем в extras, а не в data: file:// в data система запрещает (FileUriExposedException)
        Intent(this, PlayerActivity::class.java).apply {
            putParcelableArrayListExtra("video_list", ArrayList(uris))
            putExtra("video_list.name", names.map { if (titlesAreNames) it else it.substringBeforeLast('.') }.toTypedArray())
            if (!titlesAreNames) putExtra("video_list.filename", names.toTypedArray())
            putExtra("start_index", startIndex)
            putExtra(IntentUtils.EXTRA_HISTORY_KIND, source.kind)
            putExtra(IntentUtils.EXTRA_HISTORY_SOURCE, source.source)
            putExtra(IntentUtils.EXTRA_HISTORY_NAME, source.name)
            // Если плеер уже открыт под этим экраном, возвращаемся в него, а не открываем второй
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

    // ==================== ПЛЕЙЛИСТЫ ПО ССЫЛКЕ ====================

    // Добавление (playlist = null) или изменение плейлиста по ссылке
    private fun showPlaylistDialog(playlist: SavedPlaylist?) {
        val dialog = Dialog(this, R.style.Theme_App_Dialog)
        dialog.setContentView(R.layout.dialog_saved_playlist)
        DialogFit.fit(dialog)
        // Поля прокручиваются над клавиатурой, а не уходят под нее
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val title = dialog.findViewById<TextView>(R.id.dialog_title)
        val editName = dialog.findViewById<EditText>(R.id.edit_name)
        val editUrl = dialog.findViewById<EditText>(R.id.edit_url)
        val btnDelete = dialog.findViewById<Button>(R.id.btn_delete)

        title.setText(if (playlist == null) R.string.home_playlist_add else R.string.home_playlist_edit)
        editName.setText(playlist?.name.orEmpty())
        editUrl.setText(playlist?.url.orEmpty())
        btnDelete.isVisible = playlist != null

        btnDelete.setOnClickListener {
            playlist?.let { repository.removeSavedPlaylist(it.id) }
            dialog.dismiss()
            open(Location.Home)
        }
        dialog.findViewById<Button>(R.id.btn_cancel).setOnClickListener { dialog.dismiss() }
        dialog.findViewById<Button>(R.id.btn_save).setOnClickListener {
            val url = editUrl.text.toString().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, R.string.home_playlist_url_empty, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val name = editName.text.toString().trim().ifEmpty { HomeLogic.defaultPlaylistName(url) }
            val id = playlist?.id ?: UUID.randomUUID().toString()
            repository.putSavedPlaylist(SavedPlaylist(id, name, url))
            dialog.dismiss()
            open(Location.Home, focusPath = "playlist:$id")
        }
        dialog.show()
        (if (playlist == null) editUrl else editName).requestFocus()
    }

    // Открытие разовой сетевой ссылки на видео, поток или magnet
    private fun showOpenUrlDialog() {
        val dialog = Dialog(this, R.style.Theme_App_Dialog)
        dialog.setContentView(R.layout.dialog_saved_playlist)
        DialogFit.fit(dialog)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val title = dialog.findViewById<TextView>(R.id.dialog_title)
        val editName = dialog.findViewById<EditText>(R.id.edit_name)
        val editUrl = dialog.findViewById<EditText>(R.id.edit_url)
        val btnPaste = dialog.findViewById<Button>(R.id.btn_delete)
        val btnSave = dialog.findViewById<Button>(R.id.btn_save)

        title.setText(R.string.home_url_open)
        editName.isVisible = false
        editUrl.setHint(R.string.home_url_hint)
        btnPaste.isVisible = true
        btnPaste.setText(R.string.home_url_paste)
        btnSave.setText(R.string.home_url_play)

        btnPaste.setOnClickListener {
            val clip = (getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                editUrl.setText(text)
                editUrl.setSelection(text.length)
            }
        }
        dialog.findViewById<Button>(R.id.btn_cancel).setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            val url = HomeLogic.normalizeStreamUrl(editUrl.text.toString())
            if (url.isEmpty()) {
                Toast.makeText(this, R.string.home_url_empty, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialog.dismiss()
            playStreamUrl(url)
        }
        editUrl.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                btnSave.performClick()
                true
            } else false
        }
        dialog.show()
        editUrl.requestFocus()
    }

    // ==================== TORBOX ====================

    private fun bindTorBoxSetupPanel() {
        torboxSetupPanel = findViewById(R.id.torbox_setup_panel)
        editTorBoxSetupKey = findViewById(R.id.edit_torbox_setup_key)
        btnTorBoxSetupPaste = findViewById(R.id.btn_torbox_setup_paste)
        itemTorBoxSetupOpenTorrents = findViewById(R.id.item_torbox_setup_open_torrents)
        switchTorBoxSetupOpenTorrents = findViewById(R.id.switch_torbox_setup_open_torrents)
        torboxSetupProgress = findViewById(R.id.torbox_setup_progress)
        btnTorBoxSetupConnect = findViewById(R.id.btn_torbox_setup_connect)

        itemTorBoxSetupOpenTorrents.setOnClickListener {
            switchTorBoxSetupOpenTorrents.isChecked = !switchTorBoxSetupOpenTorrents.isChecked
        }

        btnTorBoxSetupPaste.setOnClickListener {
            val clip = (getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager)?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) {
                editTorBoxSetupKey.setText(text)
                editTorBoxSetupKey.setSelection(text.length)
            }
        }

        btnTorBoxSetupConnect.setOnClickListener { connectTorBoxFromPanel() }

        editTorBoxSetupKey.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_DONE ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            ) {
                connectTorBoxFromPanel()
                true
            } else false
        }
    }

    private fun connectTorBoxFromPanel() {
        val apiKey = editTorBoxSetupKey.text.toString().trim()
        if (apiKey.isEmpty()) {
            Toast.makeText(this, R.string.torbox_api_key_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val openTorrents = switchTorBoxSetupOpenTorrents.isChecked
        setTorBoxSetupBusy(true)
        torboxConnectJob?.cancel()
        torboxConnectJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { TorBoxClient.validateApiKey(apiKey) }
            }
            setTorBoxSetupBusy(false)
            result.onSuccess { user ->
                repository.setTorBoxApiKey(apiKey)
                repository.setTorBoxOpenTorrentsEnabled(openTorrents)
                TorBoxClient.clearCache()
                editTorBoxSetupKey.setText("")
                val msg = if (user.email.isNotBlank()) {
                    getString(R.string.torbox_connected_as, user.email)
                } else {
                    getString(R.string.torbox_connected)
                }
                Toast.makeText(this@FileBrowserActivity, msg, Toast.LENGTH_SHORT).show()
                if (location == Location.TorBox) open(Location.TorBox)
            }.onFailure { err ->
                val message = err.message ?: err.javaClass.simpleName
                Toast.makeText(this@FileBrowserActivity, getString(R.string.torbox_error, message), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setTorBoxSetupBusy(busy: Boolean) {
        torboxSetupProgress.isVisible = busy
        editTorBoxSetupKey.isEnabled = !busy
        btnTorBoxSetupPaste.isEnabled = !busy
        itemTorBoxSetupOpenTorrents.isEnabled = !busy
        btnTorBoxSetupConnect.isEnabled = !busy
    }

    private fun torBoxHomeSubtitle(): String = when {
        !repository.hasTorBoxApiKey() -> getString(R.string.home_torbox_connect_desc)
        repository.isTorBoxOpenTorrentsEnabled() -> getString(R.string.home_torbox_connected_torrents)
        else -> getString(R.string.home_torbox_connected)
    }

    private fun torBoxRows(): List<Row> {
        val result = mutableListOf(Row(RowType.PARENT, "..", getString(R.string.app_name), ""))
        val torrents = try {
            TorBoxClient.listTorrents(repository.getTorBoxApiKey(), bypassCache = true)
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            runOnUiThread { Toast.makeText(this, getString(R.string.torbox_error, message), Toast.LENGTH_LONG).show() }
            null
        }
        if (torrents != null && torrents.isEmpty()) {
            result.add(Row(RowType.HEADER, getString(R.string.torbox_empty), "", ""))
        }
        torrents?.forEach { torrent ->
            result.add(Row(RowType.TORBOX_TORRENT, torrent.name, torBoxTorrentDetails(torrent), "torbox:${torrent.id}", torrent))
        }
        result.add(Row(RowType.TORBOX_REFRESH, getString(R.string.torbox_refresh), "", "torbox_refresh"))
        val routingState = getString(
            if (repository.isTorBoxOpenTorrentsEnabled()) R.string.torbox_state_on else R.string.torbox_state_off
        )
        result.add(Row(RowType.TORBOX_TOGGLE_OPEN, getString(R.string.pref_torbox_open_torrents), routingState, "torbox_toggle_open"))
        result.add(
            Row(
                RowType.TORBOX_SETTINGS,
                getString(R.string.pref_torbox_api_key),
                TorBoxLogic.maskApiKey(repository.getTorBoxApiKey()),
                "torbox_settings"
            )
        )
        return result
    }

    private fun torBoxTorrentDetails(torrent: TorBoxTorrent): String {
        val parts = mutableListOf<String>()
        if (!torrent.isReady) {
            parts.add("${torrent.progressPercent}%")
            if (torrent.downloadState.isNotBlank()) parts.add(torrent.downloadState)
        }
        if (torrent.size > 0) {
            parts.add(FileBrowserLogic.formatSize(torrent.size, sizeUnits))
        }
        val videoCount = torrent.videoFiles().size
        if (videoCount > 1) {
            parts.add(getString(R.string.torbox_video_count, videoCount))
        }
        return parts.joinToString(" · ")
    }

    private fun torBoxFileRows(torrent: TorBoxTorrent): List<Row> {
        val result = mutableListOf(Row(RowType.PARENT, "..", getString(R.string.torbox_title), ""))
        torrent.videoFiles().forEach { file ->
            val size = if (file.size > 0) FileBrowserLogic.formatSize(file.size, sizeUnits) else ""
            result.add(Row(RowType.TORBOX_FILE, file.displayName, size, "torbox:${torrent.id}:${file.id}", file))
        }
        return result
    }

    private fun openTorBoxTorrent(torrent: TorBoxTorrent) {
        if (!torrent.isReady) {
            Toast.makeText(
                this,
                getString(R.string.torbox_not_ready_toast, torrent.progressPercent),
                Toast.LENGTH_LONG
            ).show()
            open(Location.TorBox, focusPath = "torbox:${torrent.id}")
            return
        }
        val videos = torrent.videoFiles()
        if (videos.isEmpty()) {
            Toast.makeText(this, R.string.torbox_no_videos, Toast.LENGTH_SHORT).show()
            return
        }
        if (videos.size == 1) {
            playTorBox(torrent, videos, 0)
        } else {
            open(Location.TorBoxFiles(torrent))
        }
    }

    private fun playTorBoxFile(selected: Row) {
        val current = location as? Location.TorBoxFiles ?: return
        val videos = rows.filter { it.type == RowType.TORBOX_FILE }.map { it.data as TorBoxFile }
        val index = videos.indexOf(selected.data as TorBoxFile).coerceAtLeast(0)
        playTorBox(current.torrent, videos, index)
    }

    private fun playTorBox(torrent: TorBoxTorrent, videos: List<TorBoxFile>, startIndex: Int) {
        val source = HistorySource(HistoryEntry.KIND_TORBOX, torrent.id.toString(), torrent.name)
        val uris = videos.map { TorBoxLogic.buildUri(torrent.id, it.id, it.displayName) }
        val names = videos.map { it.displayName }
        val intent = playerIntent(uris, names, startIndex, source)
        val subtitles = videos.map { TorBoxLogic.subtitlesFor(it, torrent.files) }
        if (subtitles.any { it.isNotEmpty() }) {
            intent.putParcelableArrayListExtra("video_list.subtitles", ArrayList(subtitles.map { list ->
                Bundle().apply {
                    putParcelableArray("uris", list.map { TorBoxLogic.buildUri(torrent.id, it.id, it.displayName) }.toTypedArray())
                    putStringArray("names", list.map { it.displayName }.toTypedArray())
                }
            }))
        }
        startActivity(intent)
    }

    private fun resumeTorBox(entry: HistoryEntry) {
        val torrentId = entry.source.toIntOrNull()
        val apiKey = repository.getTorBoxApiKey()
        if (torrentId == null || apiKey.isBlank()) {
            Toast.makeText(this, R.string.home_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        progress.isVisible = true
        lifecycleScope.launch {
            val torrent = withContext(Dispatchers.IO) {
                runCatching { TorBoxClient.getTorrent(apiKey, torrentId, bypassCache = true) }.getOrNull()
            }
            progress.isVisible = false
            val videos = torrent?.takeIf { it.isReady }?.videoFiles().orEmpty()
            val targetRef = TorBoxLogic.parseUri(Uri.parse(entry.uri))
            val index = videos.indexOfFirst { TorBoxLogic.buildUri(torrentId, it.id, it.displayName).toString() == entry.uri }
                .takeIf { it >= 0 }
                ?: targetRef?.let { ref -> videos.indexOfFirst { it.id == ref.fileId }.takeIf { it >= 0 } }
            if (torrent == null || videos.isEmpty() || index == null) {
                Toast.makeText(this@FileBrowserActivity, R.string.home_unavailable, Toast.LENGTH_LONG).show()
                return@launch
            }
            playTorBox(torrent, videos, index)
        }
    }

    private fun showTorBoxDialog() {
        TorBoxSettingsDialog.show(
            context = this,
            scope = lifecycleScope,
            repository = repository,
            onSaved = { _, _, _ -> open(location, focusPath = focusedPath()) },
            onDisconnected = { open(location, focusPath = if (location == Location.Home) TORBOX_KEY else null) }
        )
    }

    // ==================== СЕТЕВЫЕ ПАПКИ SMB ====================

    // Добавление (server = null) или изменение сетевой папки
    private fun showSmbDialog(server: SmbServer?) {
        val dialog = Dialog(this, R.style.Theme_App_Dialog)
        dialog.setContentView(R.layout.dialog_smb_server)
        DialogFit.fit(dialog)
        // Поля прокручиваются над клавиатурой, а не уходят под нее
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val title = dialog.findViewById<TextView>(R.id.dialog_title)
        val editName = dialog.findViewById<EditText>(R.id.edit_name)
        val editAddress = dialog.findViewById<EditText>(R.id.edit_address)
        val editUser = dialog.findViewById<EditText>(R.id.edit_user)
        val editPassword = dialog.findViewById<EditText>(R.id.edit_password)
        val btnDelete = dialog.findViewById<Button>(R.id.btn_delete)

        title.setText(if (server == null) R.string.home_smb_add else R.string.home_smb_title)
        editName.setText(server?.name.orEmpty())
        editAddress.setText(server?.address.orEmpty())
        editUser.setText(server?.user.orEmpty())
        editPassword.setText(server?.password.orEmpty())
        btnDelete.isVisible = server != null

        btnDelete.setOnClickListener {
            server?.let { repository.removeSmbServer(it.id) }
            dialog.dismiss()
            open(Location.Home)
        }
        dialog.findViewById<Button>(R.id.btn_cancel).setOnClickListener { dialog.dismiss() }
        dialog.findViewById<Button>(R.id.btn_save).setOnClickListener {
            val address = SmbLogic.parseAddress(editAddress.text.toString())
            if (address == null) {
                Toast.makeText(this, R.string.home_smb_address_invalid, Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val formatted = SmbLogic.format(address)
            val name = editName.text.toString().trim().ifEmpty { formatted.removePrefix("smb://") }
            val id = server?.id ?: UUID.randomUUID().toString()
            // Имя пользователя вида DOMAIN\user - домен отдельно
            val userInput = editUser.text.toString().trim()
            val domain = if (userInput.contains('\\')) userInput.substringBefore('\\') else ""
            val user = userInput.substringAfter('\\')
            repository.putSmbServer(SmbServer(id, name, formatted, user, editPassword.text.toString(), domain))
            dialog.dismiss()
            open(Location.Home, focusPath = "smb_server:$id")
        }
        dialog.show()
        (if (server == null) editAddress else editName).requestFocus()
    }

    // ==================== СПИСОК ====================

    private inner class FileAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        // Стабильные ID: при обновлении списка (поиск DLNA, возврат из плеера) строка под фокусом
        // остается той же вьюхой, и фокус не перескакивает на кнопку настроек и обратно
        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long {
            val row = rows[position]
            // FNV-1a 64 по типу, пути и названию: у разных строк совпадения практически невозможны
            var hash = -0x340d631b7bdddcdbL
            for (ch in "${row.type.name}\u0000${row.path}\u0000${row.title}") {
                hash = (hash xor ch.code.toLong()) * 0x100000001b3L
            }
            return hash
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.file_icon)
            val title: TextView = view.findViewById(R.id.file_title)
            val details: TextView = view.findViewById(R.id.file_details)
        }

        inner class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.header_title)
        }

        override fun getItemViewType(position: Int): Int = if (rows[position].type == RowType.HEADER) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == 1) HeaderHolder(inflater.inflate(R.layout.item_file_header, parent, false))
            else Holder(inflater.inflate(R.layout.item_file_entry, parent, false))
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows[position]
            if (holder is HeaderHolder) {
                holder.title.text = row.title
                return
            }
            holder as Holder
            holder.title.text = row.title
            holder.details.text = row.details
            holder.details.isVisible = row.details.isNotEmpty()
            holder.icon.setImageResource(
                when (row.type) {
                    RowType.HEADER, RowType.HISTORY -> R.drawable.ic_play_arrow
                    RowType.TORBOX -> R.drawable.ic_cloud
                    RowType.TORBOX_TORRENT -> {
                        val torrent = row.data as? TorBoxTorrent
                        when {
                            torrent == null || !torrent.isReady -> R.drawable.ic_cloud
                            torrent.videoFiles().size > 1 -> R.drawable.ic_folder
                            else -> R.drawable.ic_video_file
                        }
                    }
                    RowType.TORBOX_FILE -> R.drawable.ic_video_file
                    RowType.TORBOX_REFRESH -> R.drawable.ic_update
                    RowType.TORBOX_TOGGLE_OPEN -> R.drawable.ic_playlist_play
                    RowType.TORBOX_SETTINGS -> R.drawable.ic_settings
                    RowType.HISTORY_TOGGLE, RowType.TORRENT, RowType.TORRENTS_ALL, RowType.SAVED_PLAYLIST, RowType.PLAYLIST -> R.drawable.ic_playlist_play
                    RowType.ADD_PLAYLIST -> R.drawable.ic_add
                    RowType.OPEN_URL -> R.drawable.ic_link
                    RowType.ACCESS -> R.drawable.ic_lock_open
                    RowType.STORAGE -> R.drawable.ic_storage
                    RowType.DLNA_SERVER -> R.drawable.ic_dlna
                    RowType.SMB_SERVER -> R.drawable.ic_folder_shared
                    RowType.ADD_SMB -> R.drawable.ic_add
                    RowType.DLNA_SEARCH -> R.drawable.ic_update
                    RowType.PARENT -> R.drawable.ic_arrow_left
                    RowType.DIR, RowType.DLNA_FOLDER, RowType.SMB_DIR -> R.drawable.ic_folder
                    RowType.VIDEO, RowType.DLNA_VIDEO, RowType.SMB_VIDEO -> R.drawable.ic_video_file
                }
            )
            holder.itemView.setOnClickListener { onRowClick(row) }
            holder.itemView.setOnLongClickListener { onRowLongClick(row) }
        }
    }
}
