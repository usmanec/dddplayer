package top.rootu.dddplayer.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import java.util.Locale
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.video.MediaCodecVideoDecoderException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.rootu.dddplayer.R
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.data.VideoSettings
import top.rootu.dddplayer.logic.AnaglyphLogic
import top.rootu.dddplayer.logic.SettingsMutator
import top.rootu.dddplayer.logic.SkipSegmentsLogic
import top.rootu.dddplayer.logic.StereoFormatLogic
import top.rootu.dddplayer.logic.StreamTypeLogic
import top.rootu.dddplayer.logic.TorBoxLogic
import top.rootu.dddplayer.logic.SeekPreviewLogic
import top.rootu.dddplayer.logic.TorrentLogic
import top.rootu.dddplayer.logic.TrackLogic
import top.rootu.dddplayer.logic.UrlQualityLoader
import top.rootu.dddplayer.model.AspectRatioMode
import top.rootu.dddplayer.model.HistoryEntry
import top.rootu.dddplayer.model.HistorySource
import top.rootu.dddplayer.model.MediaItem
import top.rootu.dddplayer.model.MenuItem
import top.rootu.dddplayer.model.PlaybackSpeed
import top.rootu.dddplayer.model.ResizeMode
import top.rootu.dddplayer.model.SkipSegment
import top.rootu.dddplayer.model.StereoInputType
import top.rootu.dddplayer.model.StereoOutputMode
import top.rootu.dddplayer.model.SubtitleItem
import java.io.File
import top.rootu.dddplayer.logic.SubtitleLanguages
import top.rootu.dddplayer.logic.SubtitleSearch
import top.rootu.dddplayer.logic.Chapter
import top.rootu.dddplayer.logic.ChapterLogic
import top.rootu.dddplayer.logic.HomeLogic
import top.rootu.dddplayer.player.ChapterLoader
import top.rootu.dddplayer.player.SeekPreview
import top.rootu.dddplayer.player.SeekPreviewLoader
import top.rootu.dddplayer.player.DashPreviewSource
import top.rootu.dddplayer.player.FilePreviewSource
import top.rootu.dddplayer.player.TorrentPreviewSource
import top.rootu.dddplayer.player.HlsPreviewSource
import top.rootu.dddplayer.model.UrlQuality
import top.rootu.dddplayer.model.Voiceover
import top.rootu.dddplayer.player.Mpeg4VideoRenderer
import top.rootu.dddplayer.player.PlayerManager
import top.rootu.dddplayer.player.TorBoxClient
import top.rootu.dddplayer.player.TorrentEngine
import top.rootu.dddplayer.renderer.StereoRenderer
import top.rootu.dddplayer.utils.MediaFormatHelper
import top.rootu.dddplayer.utils.StartFileMatcher
import top.rootu.dddplayer.logic.DelayLogic
import top.rootu.dddplayer.utils.StereoTypeDetector
import top.rootu.dddplayer.utils.afr.RuntimeFpsDetector
import top.rootu.dddplayer.utils.getString
import androidx.media3.common.MediaItem as Media3MediaItem

// --- Enums & Data Classes ---
enum class SettingType {
    VIDEO_TYPE, OUTPUT_FORMAT, GLASSES_TYPE, RENDER_API, FILTER_MODE,
    CUSTOM_HUE_L, CUSTOM_HUE_R, CUSTOM_LEAK_L, CUSTOM_LEAK_R, CUSTOM_SPACE,
    SWAP_EYES, DEPTH_3D, SCREEN_SEPARATION, VR_DISTORTION, VR_ZOOM, AUDIO_TRACK, AUDIO_DELAY, SUBTITLES, SUBTITLE_DELAY
}

enum class GlassesGroup { RED_CYAN, YELLOW_BLUE, GREEN_MAGENTA, RED_BLUE }

data class TrackOption(
    val format: Format?, // null для пункта "Off"
    val nameFromMeta: String?,
    val index: Int, // Порядковый номер (для генерации "Track 1")
    val group: Tracks.Group?,
    val trackIndex: Int,
    val isOff: Boolean = false,
    // Все форматы группы с той же дорожкой (HLS: основной и запасной сервер): выбор включает их все
    val trackIndices: List<Int> = listOf(trackIndex)
)

data class VideoQualityOption(
    val name: String,
    val width: Int,
    val height: Int,
    val bitrate: Int,
    val group: Tracks.Group?,
    val trackIndex: Int,
    val isAuto: Boolean = false,
    // Все форматы группы с тем же видео (HLS: основной и запасной сервер): выбор включает их все
    val trackIndices: List<Int> = listOf(trackIndex)
)

/** Вопрос "выключить на этот сеанс плеера": скорость при битстриме, масштаб при туннелировании. */
enum class SessionPrompt { SPEED_BITSTREAM, ZOOM_TUNNELING }

// Обертка для одноразовых событий LiveData
open class Event<out T>(private val content: T) {
    var hasBeenHandled = false
        private set

    fun getContentIfNotHandled(): T? {
        return if (hasBeenHandled) {
            null
        } else {
            hasBeenHandled = true
            content
        }
    }
}

// Состояние плейлиста для UI (фильтр по группе M3U)
data class PlaylistUiState(
    val items: List<MediaItem> = emptyList(),
    val groupName: String? = null, // null = все группы
    val availableGroups: List<String> = emptyList() // Пусто, если в плейлисте нет групп
)

@UnstableApi
// Пункт "Загрузить из файла" в меню субтитров
const val SUBTITLE_MENU_LOAD_FILE = "load_file"
const val SUBTITLE_MENU_FIND = "find_online"
// Пункт "Своя скорость" в меню скорости
const val SPEED_MENU_CUSTOM = "custom_speed"
const val DELAY_MENU_ITEM = "delay"

// Как часто обновлять скорость и прогресс раздачи на экране
private const val TORRENT_STATS_INTERVAL_MS = 1000L
private const val POSITION_SAVE_MS = 30_000L
// Доля нового замера скорости в среднем (раз в секунду)
private const val TORRENT_SPEED_SMOOTHING = 0.3
// Сторож зависшей загрузки: сколько ждать роста буфера и сколько раз переподключаться подряд
private const val STALL_TIMEOUT_MS = 20_000L
private const val MAX_STALL_RECONNECTS = 3
// Данных впереди больше - буферизация не из-за сети (медленный декодер), переподключение не поможет
private const val STALL_MAX_BUFFERED_AHEAD_MS = 5_000L

class PlayerViewModel(application: Application) : AndroidViewModel(application) {

    private var ioRetryCount = 0
    // Элементы (mediaId), которые уже пробовали открыть как HLS после ошибки контейнера
    private val hlsFallbackTried = mutableSetOf<String>()
    private val MAX_IO_RETRIES = 3

    // TorBox CDN nodes are interchangeable for the same /dld/<id>?token=... path.
    // When the node assigned to the current stream dies mid-playback, retry the
    // same file on another node instead of failing the whole playback.
    private val failedCdnHosts get() = TorBoxClient.failedCdnHosts
    private var cdnFailoverCount = 0
    private val MAX_CDN_FAILOVERS = 6
    private val PREVIEW_PREFETCH_BUFFER_MS = 6_000L

    // true, пока плейлист перезагружается для восстановления после ошибки.
    // В этот момент onMediaItemTransition приходит с тем же видео, и сбрасывать
    // счетчик повторов и настройки видео нельзя.
    private var isRecoveringFromError = false

    private val repository = SettingsRepository.getInstance(application)

    // Делегат для 3D/VR настроек
    val anaglyphDelegate = AnaglyphDelegate(repository)

    // --- LiveData ---
    private val _isPlaying = MutableLiveData<Boolean>()
    val isPlaying: LiveData<Boolean> = _isPlaying
    // Значок кнопки "плей/пауза" - намерение пользователя (playWhenReady), а не isPlaying: тот гаснет на каждой
    // буферизации, и при колеблющемся буфере значок мигал. Во время буферизации можно поставить на паузу
    private val _playIntent = MutableLiveData(false)
    val playIntent: LiveData<Boolean> = _playIntent
    private val _afrTriggerEvent = MutableLiveData<Format>()
    val afrTriggerEvent: LiveData<Format> = _afrTriggerEvent

    private var afrAppliedForCurrentItem = false

    // Детектор FPS
    private val fpsDetector = RuntimeFpsDetector()

    private val _currentPosition = MutableLiveData<Long>()
    val currentPosition: LiveData<Long> = _currentPosition
    private val _duration = MutableLiveData<Long>()
    val duration: LiveData<Long> = _duration
    private val _videoTitle = MutableLiveData<String?>()
    val videoTitle: LiveData<String?> = _videoTitle
    private val _isBuffering = MutableLiveData<Boolean>()
    val isBuffering: LiveData<Boolean> = _isBuffering
    private val _toastMessage = MutableLiveData<String?>()
    val toastMessage: LiveData<String?> = _toastMessage
    private val _cues = MutableLiveData<List<Cue>>()
    val cues: LiveData<List<Cue>> = _cues

    // Playlist State
    private val _currentPlaylist = MutableLiveData<List<MediaItem>>()
    val currentPlaylist: LiveData<List<MediaItem>> = _currentPlaylist

    private val chapterLoader = ChapterLoader()
    private val urlQualityLoader = UrlQualityLoader()
    private val qualitySourceRequests = mutableSetOf<String>()
    private var qualitySourceJob: kotlinx.coroutines.Job? = null
    private val voiceoverRequests = mutableSetOf<String>()
    // id озвучки, выбранной пользователем: переносится на следующие серии плейлиста
    private var preferredVoiceoverId: String? = null
    // Наружу отдаются главы контейнера вместе с опенингом/эндингом (SkipSegmentsLogic.mergeChapters)
    private val _chapters = MutableLiveData<List<Chapter>>(emptyList())
    val chapters: LiveData<List<Chapter>> = _chapters
    private var containerChapters: List<Chapter> = emptyList()
    private var chaptersJob: kotlinx.coroutines.Job? = null
    private var pendingChaptersUri: String? = null

    // Опенинг/эндинг текущей серии (X-DDD-Segments) и сегмент, в котором сейчас позиция
    private val _skipSegments = MutableLiveData<List<SkipSegment>>(emptyList())
    val skipSegments: LiveData<List<SkipSegment>> = _skipSegments
    private val _activeSkipSegment = MutableLiveData<SkipSegment?>(null)
    val activeSkipSegment: LiveData<SkipSegment?> = _activeSkipSegment
    private var skipSegmentsJob: kotlinx.coroutines.Job? = null
    private var skipSegmentsItemId: String? = null
    // Сегменты из интента и скачанные; к ним добавляются сегменты по главам файла (publishSkipSegments)
    private var externalSkipSegments: List<SkipSegment> = emptyList()
    // Автопропуск срабатывает на сегмент один раз: перемотка назад в опенинг не выкидывает из него снова
    private val autoSkipped = mutableSetOf<SkipSegment>()
    private val _playlistUiState = MutableLiveData(PlaylistUiState())
    val playlistUiState: LiveData<PlaylistUiState> = _playlistUiState

    // Плейлист загружен из M3U файла/ссылки
    private val _isM3uPlaylist = MutableLiveData(false)
    val isM3uPlaylist: LiveData<Boolean> = _isM3uPlaylist
    private var loadMediaJob: kotlinx.coroutines.Job? = null

    // В текущем плейлисте уже играл live-поток (условие эфирного режима)
    private val _isSessionLive = MutableLiveData(false)
    val isSessionLive: LiveData<Boolean> = _isSessionLive

    // Переключение каналов с задержкой: канал, который будет включен
    private var zapJob: kotlinx.coroutines.Job? = null
    private val _zapPreviewItem = MutableLiveData<MediaItem?>(null)
    val zapPreviewItem: LiveData<MediaItem?> = _zapPreviewItem

    private val _showInfoPanelEvent = MutableLiveData<Event<Unit>>()
    val showInfoPanelEvent: LiveData<Event<Unit>> = _showInfoPanelEvent
    private val _currentWindowIndex = MutableLiveData(0)
    val currentWindowIndex: LiveData<Int> = _currentWindowIndex
    private val _playlistSize = MutableLiveData(0)
    val playlistSize: LiveData<Int> = _playlistSize
    private val _hasPrevious = MutableLiveData(false)
    val hasPrevious: LiveData<Boolean> = _hasPrevious
    private val _hasNext = MutableLiveData(false)
    val hasNext: LiveData<Boolean> = _hasNext

    // Quality & Info
    private val _videoResolution = MutableLiveData<String>()
    val videoResolution: LiveData<String> = _videoResolution
    private val _tunnelingActive = MutableLiveData(false)
    val tunnelingActive: LiveData<Boolean> = _tunnelingActive
    // Вопрос о выключении проброса или туннелирования на сеанс; null - диалога нет
    private val _sessionPrompt = MutableLiveData<SessionPrompt?>()
    val sessionPrompt: LiveData<SessionPrompt?> = _sessionPrompt
    // Режим масштаба до ручного увеличения: к нему возвращаемся, если туннелирование оставили
    private var zoomRevertMode = ResizeMode.FIT
    // Соотношение сторон для отображения: принудительное (если выбрано) или из видео
    private val _videoAspectRatio = MutableLiveData(1.777f)
    val videoAspectRatio: LiveData<Float> = _videoAspectRatio
    private var naturalAspectRatio = 1.777f
    private val _aspectRatioMode = MutableLiveData(AspectRatioMode.AUTO)
    val aspectRatioMode: LiveData<AspectRatioMode> = _aspectRatioMode
    private val _videoQualityOptions = MutableLiveData<List<VideoQualityOption>>()
    val videoQualityOptions: LiveData<List<VideoQualityOption>> = _videoQualityOptions

    // URL-качества текущего видео (Lampa quality map / ddd_quality из intent)
    private val _urlQualityOptions = MutableLiveData<List<UrlQuality>>(emptyList())
    val urlQualityOptions: LiveData<List<UrlQuality>> = _urlQualityOptions

    // Озвучки текущего видео (X-DDD-Voiceover-Path): отдельные потоки, а не дорожки
    private val _voiceoverOptions = MutableLiveData<List<Voiceover>>(emptyList())
    val voiceoverOptions: LiveData<List<Voiceover>> = _voiceoverOptions

    /** Число дорожек видео/аудио/субтитров (без "Авто" и "Выкл") - для скрытия лишних кнопок панели */
    data class TrackCounts(val video: Int, val audio: Int, val subtitles: Int)
    private val _trackCounts = MutableLiveData<TrackCounts>()
    val trackCounts: LiveData<TrackCounts> = _trackCounts
    private val _currentQualityName = MutableLiveData(getString(R.string.quality_auto))
    val currentQualityName: LiveData<String> = _currentQualityName

    // Renderer Settings
    private var deviceSupportsEs3 = false
    private val _renderApiMode = MutableLiveData(repository.getRenderApiMode())
    val renderApiMode: LiveData<Int> = _renderApiMode
    private val _inputType = MutableLiveData(StereoInputType.NONE)
    val inputType: LiveData<StereoInputType> = _inputType
    private val _outputMode = MutableLiveData(StereoOutputMode.ANAGLYPH)
    val outputMode: LiveData<StereoOutputMode> = _outputMode
    private val _anaglyphType = MutableLiveData(StereoRenderer.AnaglyphType.RC_DUBOIS)
    val anaglyphType: LiveData<StereoRenderer.AnaglyphType> = _anaglyphType
    private val _swapEyes = MutableLiveData(false)
    val swapEyes: LiveData<Boolean> = _swapEyes

    // Параллакс (для конкретного видео)
    private val _depth = MutableLiveData(0)
    val depth: LiveData<Int> = _depth

    // Разделение экрана (Глобальная настройка IPD)
    private val _screenSeparation = MutableLiveData(repository.getGlobalFloat("global_screen_separation_pct", 0f))
    val screenSeparation: LiveData<Float> = _screenSeparation

    // UI State
    private val _singleFrameSize = MutableLiveData<Pair<Float, Float>>()
    val singleFrameSize: LiveData<Pair<Float, Float>> = _singleFrameSize

    // Список доступных настроек для OSD (вычисляется здесь, передается в SettingsViewModel)
    private val _availableSettings = MutableLiveData<List<SettingType>>()
    val availableSettings: LiveData<List<SettingType>> = _availableSettings

    // Tracks & Nav
    private val _audioOutputInfo = MutableLiveData<String>()
    val audioOutputInfo: LiveData<String> = _audioOutputInfo
    private val _currentAudioTrack = MutableLiveData<TrackOption?>()
    val currentAudioTrack: LiveData<TrackOption?> = _currentAudioTrack

    private val _currentSubtitleTrack = MutableLiveData<TrackOption?>()
    val currentSubtitleTrack: LiveData<TrackOption?> = _currentSubtitleTrack
    private val _videoDisabledError = MutableLiveData<PlaybackException?>()
    val videoDisabledError: LiveData<PlaybackException?> = _videoDisabledError
    private val _fatalError = MutableLiveData<PlaybackException?>()
    val fatalError: LiveData<PlaybackException?> = _fatalError
    private val _bufferedPercentage = MutableLiveData(0)
    val bufferedPercentage: LiveData<Int> = _bufferedPercentage
    private val _bufferedPosition = MutableLiveData(0L)
    val bufferedPosition: LiveData<Long> = _bufferedPosition
    // Скорость воспроизведения (может быть своей, не из списка PlaybackSpeed)
    private val _playbackSpeed = MutableLiveData(repository.getDefaultPlaybackSpeed())
    val playbackSpeed: LiveData<Float> = _playbackSpeed
    // Скорость взята из настройки по умолчанию, а не выбрана в меню: в прямом эфире ее сбрасываем на 1.00x
    private var speedFromDefault = true

    private val _resizeMode = MutableLiveData(ResizeMode.FIT)
    val resizeMode: LiveData<ResizeMode> = _resizeMode

    private val _zoomScale = MutableLiveData(repository.getZoomScalePercent())
    val zoomScale: LiveData<Int> = _zoomScale

    private val _isLive = MutableLiveData<Boolean>()
    val isLive: LiveData<Boolean> = _isLive

    // Храним ID, которые нужно применить, когда треки загрузятся (восстановление треков)
    private var pendingAudioId: String? = null
    private var pendingSubtitleId: String? = null

    // Название внешних субтитров, которые нужно включить после их добавления
    private var pendingSubtitleLabel: String? = null

    // Аудиодорожку выбрал пользователь (запоминаем ее для других видео)
    private var audioChosenByUser = false
    // Выбор пользователя еще не учтен в статистике дорожек (учитываем один раз на видео)
    private var audioChoicePendingStat = false
    // Дорожка, выбранная пользователем в текущем плейлисте (для следующих элементов)
    private var sessionAudioSignature: String? = null
    // Субтитры (или "выключены"), выбранные пользователем в текущем плейлисте: для следующих элементов
    private var sessionSubtitleSignature: String? = null
    // Дорожка для текущего видео уже определена (сохраненная, выбранная или найденная среди последних)
    private var audioTrackResolved = false
    // Субтитры для текущего видео уже выбраны (сохраненные, пользователем или автовключением)
    private var subtitleResolved = false
    // Настройки видео из базы прочитаны (автовключение ждет их, чтобы не перебить сохраненные субтитры)
    private var videoSettingsChecked = false

    // Internal
    private var audioOptions = listOf<TrackOption>()
    private var subtitleOptions = listOf<TrackOption>()
    private var currentAudioIndex = 0
    private var currentSubtitleIndex = 0
    // Extra subtitles shown together with the main one (long press in the menu); "Off" resets them
    private var extraSubtitles = listOf<TrackOption>()
    private var backupSettings: VideoSettings? = null
    private var isSettingsPanelOpen = false
    private var isSettingsLoadedFromDb = false
    private var currentUri: String? = null
    private var lastVideoSize: VideoSize? = null

    /** Размер кадра текущего видео (для подписи стереоформата: Half или Full) */
    val videoSize: VideoSize? get() = lastVideoSize
    var isUserInteracting = false

    // Состояние воспроизведения при уходе с экрана (onPause), чтобы в onResume
    // не запускать видео, которое пользователь сам поставил на паузу
    var resumePlayWhenReady = true
    private val _playbackEnded = MutableLiveData<Boolean>()
    val playbackEnded: LiveData<Boolean> = _playbackEnded

    private val handler = Handler(Looper.getMainLooper())

    // Player Manager
    private val playerManager: PlayerManager

    // Безопасный доступ к плееру (может быть null, если не инициализирован)
    val player: ExoPlayer? get() = playerManager.exoPlayer
    val isDirectAudioOutput: Boolean get() = playerManager.isDirectAudioOutput
    val sawDirectAudio: Boolean get() = playerManager.sawDirectAudio
    val isPassthroughLostToDecoder: Boolean get() = playerManager.isPassthroughLostToDecoder()

    /** Display mode switch (AFR) completed: reopen the bitstream audio output. */
    fun refreshDirectAudioOutput(reason: String) = playerManager.refreshDirectAudioOutput(reason)
    /** Плеер остановлен в onStop, чтобы освободить HDMI-выход; в onStart его нужно подготовить заново. */
    var stoppedInBackground = false

    // Событие: Плеер был пересоздан (нужно привязать Surface)
    // Плеер нужно закрыть: "Стоп" через MediaSession
    private val _closeRequested = MutableLiveData<Event<Unit>>()
    val closeRequested: LiveData<Event<Unit>> = _closeRequested

    private val _playerRecreatedEvent = MutableLiveData<ExoPlayer>()
    val playerRecreatedEvent: LiveData<ExoPlayer> = _playerRecreatedEvent
    // Экран отдает плееру новый Surface вместо занятого dav1d (см. PlayerManager.surfaceHeldBySoftwareDecoder)
    private val _resetVideoSurface = MutableLiveData<Event<Unit>>()
    val resetVideoSurface: LiveData<Event<Unit>> = _resetVideoSurface
    // Качество до переключения, пока новое не показало первый кадр: к нему возвращаемся, если новое не запустилось
    private var urlQualityBeforeSwitch: UrlQuality? = null

    // Флаг для однократного срабатывания Resume при открытии плеера
    private var isFirstItemLoaded = false

    // Элемент, для которого уже проверяли продолжение просмотра (mediaId): диалог
    // предлагается при каждом переходе на другую серию, но не при перезагрузке той же
    private var resumeCheckedItemId: String? = null

    // Ключ настроек текущего элемента: нужен, чтобы отметить серию досмотренной при автопереходе
    private var activeSettingsKey: String? = null

    // Позиция из внешнего приложения, о которой нужно спросить (id элемента -> позиция)
    private var pendingExternalPosition: Pair<String, Long>? = null
    private val _showResumeDialogEvent = MutableLiveData<Pair<Long, Long>?>()
    val showResumeDialogEvent: LiveData<Pair<Long, Long>?> = _showResumeDialogEvent

    // Храним хэш настроек при старте
    private var lastSettingsHash = repository.getHardSettingsSignature()

    // Скорость и прогресс раздачи для экрана; null - видео не из торрента
    private val _torrentStats = MutableLiveData<TorrentEngine.Stats?>()
    val torrentStats: LiveData<TorrentEngine.Stats?> = _torrentStats
    private val _torBoxStatus = MutableLiveData<String?>()
    val torBoxStatus: LiveData<String?> = _torBoxStatus
    private var torrentStatsJob: Job? = null
    // Видео, для которого предзагрузка уже пройдена, и держим ли сейчас паузу ради нее
    private var torrentPreloadDoneUri: String? = null
    private var torrentPreloadHolding = false
    // Сколько секунд осталось ждать предзагрузку торрента; null - не ждем
    private val _torrentWaitSec = MutableLiveData<Long?>()
    val torrentWaitSec: LiveData<Long?> = _torrentWaitSec
    // Раздача, которую открыл этот плеер: ее и закрываем при выходе
    // Раздача этого плеера: при открытии другой прошлая закрывается (с файлами)
    private var torrentHash: String? = null
        set(value) {
            val old = field
            field = value
            if (old != null && old != value) thread(name = "TorrentClose") { TorrentEngine.close(old) }
        }
    // Сглаженная скорость для расчета старта: на разгоне она скачет в разы
    private var torrentSpeedUri: String? = null
    private var torrentSpeedAvg = 0.0
    private var lastTorrentStatsMs = 0L
    // Сторож зависшей загрузки: буфер не растет при буферизации - переоткрываем соединение
    private var stallBufferedPos = -1L
    private var stallSinceMs = 0L
    private var stallReconnects = 0

    // Диагностика буферизации для лога: когда началась и сколько данных было впереди
    private var bufferingSinceMs = 0L
    private var bufferingStartBufferedPos = 0L

    /**
     * После долгой паузы сервер (TorrServer) или роутер молча закрывает соединение, и плеер ждет данных
     * из мертвого сокета до тайм-аута чтения (120 с), а то и дольше. Помогала только перемотка за буфер.
     * Если при буферизации буфер не растет [STALL_TIMEOUT_MS], перезагружаем видео с текущей позиции,
     * как при сетевой ошибке. Перемотка на текущую позицию не помогает: она остается внутри буфера,
     * и загрузчик продолжает ждать на старом соединении.
     * Только при пустом буфере впереди: если данные есть, а плеер ждет декодер (программный AV1
     * после перемотки декодирует от ключевого кадра), перемотка сбросила бы буфер и начала все заново.
     */
    private fun checkLoadingStall(p: Player) {
        val stalled = p.playbackState == Player.STATE_BUFFERING && p.playWhenReady && !p.isCurrentMediaItemLive &&
            p.currentMediaItem?.localConfiguration?.uri?.scheme?.startsWith("http") == true &&
            p.bufferedPosition - p.currentPosition < STALL_MAX_BUFFERED_AHEAD_MS
        val now = SystemClock.elapsedRealtime()
        if (!stalled) {
            stallBufferedPos = -1L
            if (p.playbackState == Player.STATE_READY) stallReconnects = 0
            return
        }
        if (p.bufferedPosition != stallBufferedPos) {
            stallBufferedPos = p.bufferedPosition
            stallSinceMs = now
            return
        }
        if (now - stallSinceMs < STALL_TIMEOUT_MS || stallReconnects >= MAX_STALL_RECONNECTS) return
        stallReconnects++
        stallSinceMs = now
        Log.w("PlayerViewModel", "Loading stalled for ${STALL_TIMEOUT_MS / 1000}s, reconnecting ($stallReconnects/$MAX_STALL_RECONNECTS)")
        val items = (0 until p.mediaItemCount).map { p.getMediaItemAt(it) }
        // То же видео перезагружается: настройки и счетчики не сбрасываем
        isRecoveringFromError = true
        keepTracksAcrossReload()
        playerManager.reloadMediaItems(items, p.currentMediaItemIndex, p.currentPosition)
    }

    /**
     * Строка в лог приложения о каждой буферизации: сколько длилась, сколько данных было впереди и сколько
     * догрузилось. По ней видно, ждал ли плеер сеть (буфер не рос - мертвое соединение, рос медленно -
     * медленный источник, например TorrServer после паузы) или декодер (данные были).
     */
    private fun logBuffering(playbackState: Int) {
        val p = player ?: return
        val now = SystemClock.elapsedRealtime()
        if (playbackState == Player.STATE_BUFFERING && bufferingSinceMs == 0L) {
            bufferingSinceMs = now
            bufferingStartBufferedPos = p.bufferedPosition
            Log.i("PlayerViewModel", "Buffering at ${p.currentPosition / 1000} s, ahead ${(p.bufferedPosition - p.currentPosition) / 1000} s, loading=${p.isLoading}")
        } else if (playbackState != Player.STATE_BUFFERING && bufferingSinceMs != 0L) {
            Log.i("PlayerViewModel", "Buffering ended after ${(now - bufferingSinceMs) / 1000} s, loaded +${(p.bufferedPosition - bufferingStartBufferedPos) / 1000} s")
            bufferingSinceMs = 0L
        }
    }

    private val progressUpdater = object : Runnable {
        override fun run() {
            val p = playerManager.exoPlayer ?: return
            checkLoadingStall(p)
            if (p.isPlaying || p.isLoading || torrentPreloadHolding) {
                if (!isUserInteracting) {
                    _currentPosition.value = p.currentPosition
                }
                updateActiveSkipSegment(p.currentPosition)
                updateBufferInfo(p)
                updateTorrentStats(p)
                prefetchSeekPreview(p)
                savePositionSometimes(p)

                // Если AFR еще не сработал, проверяем формат
                if (!afrAppliedForCurrentItem) {
                    val format = p.videoFormat
                    if (format != null) {
                        updateVideoInfoBadge(format) // Обновляем инфо, а он сам решит, запускать ли детектор
                    }
                }
            }
            handler.postDelayed(this, 200)
        }
    }

    private var positionSavedAtMs = 0L
    private var positionSavedUri: String? = null

    /**
     * Падение или выключенное питание не должны стоить всего просмотренного. Отсчет - от начала воспроизведения этого
     * видео: сразу после перехода его прежняя позиция еще не прочитана из базы, и ноль затер бы ее.
     */
    private fun savePositionSometimes(p: ExoPlayer) {
        val now = android.os.SystemClock.elapsedRealtime()
        val uri = currentUri
        // В открытой панели настроек значения еще не подтверждены
        if (!p.isPlaying || p.isCurrentMediaItemLive || isSettingsPanelOpen || uri != positionSavedUri) {
            positionSavedUri = uri
            positionSavedAtMs = now
        } else if (now - positionSavedAtMs >= POSITION_SAVE_MS) {
            positionSavedAtMs = now
            savePosition()
        }
    }

    // Раз в секунду, на IO: статус раздачи - вызовы libtorrent
    private fun updateTorrentStats(p: Player) {
        val uri = p.currentMediaItem?.localConfiguration?.uri
        val ref = uri?.let { TorrentLogic.parseUri(it) }
        if (ref == null) {
            if (_torrentStats.value != null) _torrentStats.value = null
            releaseTorrentPreload(p)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastTorrentStatsMs < TORRENT_STATS_INTERVAL_MS || torrentStatsJob?.isActive == true) return
        lastTorrentStatsMs = now
        torrentHash = ref.infoHash
        val positionMs = p.currentPosition
        val durationMs = p.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        torrentStatsJob = viewModelScope.launch {
            val stats = withContext(Dispatchers.IO) { TorrentEngine.stats(ref.infoHash, ref.fileIndex, positionMs, durationMs) }
            _torrentStats.value = stats
            val current = playerManager.exoPlayer ?: return@launch
            if (stats != null && current.currentMediaItem?.localConfiguration?.uri == uri) {
                applyTorrentPreload(current, uri.toString(), stats)
            }
        }
    }

    /**
     * Старт торрент-видео: держим паузу, пока не скачано столько, чтобы загрузка не отстала
     * до конца файла (TorrentLogic.preloadBytes по битрейту и скорости). Один раз на видео.
     */
    private fun applyTorrentPreload(p: Player, uri: String, stats: TorrentEngine.Stats) {
        if (torrentPreloadDoneUri == uri) return
        val duration = p.duration
        // Длительность появится, когда плеер прочитает заголовок: до этого он и так ждет
        if (torrentSpeedUri != uri) {
            torrentSpeedUri = uri
            torrentSpeedAvg = 0.0
        }
        if (stats.downloadRate > 0) {
            torrentSpeedAvg = if (torrentSpeedAvg == 0.0) stats.downloadRate.toDouble()
            else torrentSpeedAvg + TORRENT_SPEED_SMOOTHING * (stats.downloadRate - torrentSpeedAvg)
        }
        val speed = torrentSpeedAvg.toLong()
        if (duration == C.TIME_UNSET || duration <= 0 || stats.fileSize <= 0) return
        val bytesPerMs = stats.fileSize.toDouble() / duration
        val remaining = stats.fileSize - (p.currentPosition * bytesPerMs).toLong()
        val bufferedBytes = ((p.bufferedPosition - p.currentPosition).coerceAtLeast(0) * bytesPerMs).toLong()
        // Скачанное от места просмотра включает и то, что плеер уже взял в буфер
        val ready = maxOf(bufferedBytes, stats.readyAhead)
        val playbackSpeed = p.playbackParameters.speed
        val target = TorrentLogic.preloadBytes(stats.fileSize, duration, remaining, speed, playbackSpeed)
        // Скорость еще 0 - считать не по чему: ждем минимальный запас
        val effectiveTarget = if (speed > 0) target
        else (TorrentLogic.MIN_START_SECONDS * 1000 * bytesPerMs * playbackSpeed).toLong().coerceAtMost(remaining)
        if (ready >= effectiveTarget) {
            torrentPreloadDoneUri = uri
            TorrentEngine.setPreload(0)
            releaseTorrentPreload(p)
            return
        }
        if (speed > 0) TorrentEngine.setPreload(target - bufferedBytes)
        if (!torrentPreloadHolding) {
            // Пользователь сам на паузе - не вмешиваемся
            if (!p.playWhenReady) return
            torrentPreloadHolding = true
            p.playWhenReady = false
        }
        _isBuffering.value = true
        _bufferedPercentage.value = (ready * 100 / effectiveTarget).toInt().coerceIn(0, 99)
        _torrentWaitSec.value = TorrentLogic.waitSeconds(effectiveTarget - ready, speed).takeIf { it > 0 }
    }

    /** Начать торрент сейчас, не дожидаясь предзагрузки (дальше плеер догружает как обычно). */
    fun startTorrentNow(): Boolean {
        if (!torrentPreloadHolding) return false
        player?.playWhenReady = true
        return true
    }

    private fun releaseTorrentPreload(p: Player) {
        _torrentWaitSec.value = null
        if (!torrentPreloadHolding) return
        torrentPreloadHolding = false
        p.playWhenReady = true
        _isBuffering.value = p.playbackState == Player.STATE_BUFFERING
    }

    private fun updateBufferInfo(p: Player) {
        _bufferedPosition.value = p.bufferedPosition

        // Логика расчета процента буферизации вперед
        // (ExoPlayer.bufferedPercentage не подходит,
        // т.к. он показывает % буфера на прогрессе, а не заполненность буфера)
        // Если для сетевого видео задан размер буфера в МБ - считаем по объему
        val percent = playerManager.getNetworkBufferFillPercent() ?: run {
            val bufferedDuration = p.bufferedPosition - p.currentPosition
            val targetBuffer = if (bufferedDuration > 6_000L) 50_000L else 5_000L
            val maxPercent = if (targetBuffer == 5_000L) 99 else 100
            ((bufferedDuration * 101) / targetBuffer).toInt().coerceIn(0, maxPercent)
        }
        // Во время предзагрузки торрента процент показывает ее, а не буфер плеера
        if (!torrentPreloadHolding) _bufferedPercentage.value = percent
    }

    /** Пользователь хочет, чтобы видео шло: play нажат, и видео не закончилось и не остановлено ошибкой. */
    private fun isPlayIntent(p: Player): Boolean =
        p.playWhenReady && p.playbackState != Player.STATE_ENDED && p.playbackState != Player.STATE_IDLE

    private fun updatePlayIntent() {
        val intent = player?.let { isPlayIntent(it) } ?: false
        if (_playIntent.value != intent) _playIntent.value = intent
    }

    private val playerListener = object : Player.Listener {
        // Пользователь сам запустил видео во время предзагрузки - больше не держим и потом не включаем сами
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            updatePlayIntent()
            if (!torrentPreloadHolding || !playWhenReady) return
            torrentPreloadHolding = false
            _torrentWaitSec.value = null
            torrentPreloadDoneUri = player?.currentMediaItem?.localConfiguration?.uri?.toString()
            TorrentEngine.setPreload(0)
            _isBuffering.value = player?.playbackState == Player.STATE_BUFFERING
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = isPlaying
            // The timer below may stop at once
            if (player?.playWhenReady == false && seekPreviewLoaderLazy.isInitialized()) seekPreviewLoaderLazy.value.isPlayerBusy = false
            if (isPlaying) positionSavedUri = null // отсчет заново, см. savePositionSometimes
            updateProgressUpdaterState()
        }

        // На паузе буфер продолжает загружаться: обновляем его, пока идет загрузка
        override fun onIsLoadingChanged(isLoading: Boolean) {
            updateProgressUpdaterState()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            _isBuffering.value = (playbackState == Player.STATE_BUFFERING) || torrentPreloadHolding
            updatePlayIntent()
            logBuffering(playbackState)
            if (playbackState == Player.STATE_READY) {
                ioRetryCount = 0 // Сброс счетчика, если видео успешно заиграло
                cdnFailoverCount = 0
                _duration.value = player?.duration
                // Нужна длительность: конец эндинга у конца видео не получает главу, последняя глава-превью — конец
                if (_skipSegments.value.orEmpty().isNotEmpty() || containerChapters.isNotEmpty()) publishSkipSegments()
                // После буферизации или старта обновляем инфо
                player?.videoFormat?.let { updateVideoInfoBadge(it) }
            }
            if (playbackState == Player.STATE_ENDED) _playbackEnded.value = true
            updateProgressUpdaterState()
            val isCurrentItemLive = player?.isCurrentMediaItemLive ?: false
            _isLive.value = isCurrentItemLive
            // Ускоренный эфир упирается в край трансляции: скорость по умолчанию к нему не применяем
            if (speedFromDefault) {
                val target = if (isCurrentItemLive) 1.0f else repository.getDefaultPlaybackSpeed()
                if (_playbackSpeed.value != target) applyPlaybackSpeed(target)
            }
            if (isCurrentItemLive) _isSessionLive.value = true
        }

        override fun onPlayerError(error: PlaybackException) {
            if (tryRecoverFromError(error) || revertUrlQuality()) {
                return
            }
            _fatalError.postValue(error)
            _isPlaying.postValue(false)
            _playIntent.postValue(false)
        }

        override fun onMediaItemTransition(mediaItem: Media3MediaItem?, reason: Int) {
            if (isRecoveringFromError) {
                isRecoveringFromError = false
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED &&
                    mediaItem?.localConfiguration?.uri?.toString() == currentUri
                ) {
                    // То же видео после перезагрузки плейлиста - ничего не сбрасываем
                    return
                }
            }
            ioRetryCount = 0 // Сброс счетчика при смене видео
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) markFinished(activeSettingsKey)
            handleMediaItemTransition(mediaItem)
            // A gapless transition stays in STATE_READY, so the new duration has to be taken here
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) _duration.value = player?.duration
        }

        // The duration can become known or more exact while the video is playing
        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            val p = player ?: return
            val duration = p.duration
            if (duration > 0 && !p.isCurrentMediaItemLive && duration != _duration.value) _duration.value = duration
        }

        override fun onRenderedFirstFrame() {
            urlQualityBeforeSwitch = null
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            handleVideoSizeChanged(videoSize)
        }

        override fun onTracksChanged(tracks: Tracks) {
            updateTracksInfo(tracks)
        }

        override fun onCues(cueGroup: CueGroup) {
            _cues.value = cueGroup.cues
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                // При перемотке просто останавливаем текущий процесс детекции, если он был запущен.
                fpsDetector.stop()
            }
        }
    }

    init {
        // Загружаем кастомные настройки через делегат
        anaglyphDelegate.loadCustomSettings(_anaglyphType.value!!)

        playerManager = PlayerManager(application, playerListener)
        playerManager.isKeyframeWanted = { _isLive.value != true && !isPreviewDropped }
        playerManager.onKeyframeLoaded = { uri, keyframe -> if (_isLive.value != true) seekPreviewLoaderLazy.value.offer(uri, keyframe) }

        // Подписываемся на создание нового плеера
        playerManager.onPlayerCreated = { newPlayer ->
            // Новый плеер (и пересозданный после смены настроек) идет с выбранной скоростью
            // Sink'и узнают ее с первого выбора дорожки (скорость по умолчанию идет не через applyPlaybackSpeed)
            playerManager.requestedSpeed = _playbackSpeed.value ?: 1.0f
            newPlayer.setPlaybackSpeed(_playbackSpeed.value ?: 1.0f)
            _playerRecreatedEvent.postValue(newPlayer)
            // Принудительно обновляем UI состояние
            _isPlaying.postValue(newPlayer.isPlaying)
            _playIntent.postValue(isPlayIntent(newPlayer))
            _duration.postValue(newPlayer.duration)
        }

        playerManager.onVideoFormatChanged = { format ->
            updateVideoInfoBadge(format)
        }

        playerManager.onMetadataAvailable = {
            // Метаданные из файла (MP4) готовы. Обновляем треки.
            handler.post {
                player?.currentTracks?.let { updateTracksInfo(it) }
            }
        }

        playerManager.onAudioOutputFormatChanged = { info ->
            _audioOutputInfo.postValue(info)
            // Скорость по умолчанию не 1x, а дорожка пошла битстримом
            handler.post { checkSessionConflicts() }
        }
        playerManager.onTunnelingChanged = {
            _tunnelingActive.postValue(it)
            handler.post { checkSessionConflicts() }
        }
        playerManager.onStopRequested = { _closeRequested.value = Event(Unit) }

        // Инициализируем плеер сразу
        playerManager.initializePlayer()

        if (repository.isRememberZoomEnabled()) {
            val savedModeOrd = repository.getGlobalResizeMode()
            val savedMode = ResizeMode.entries.getOrNull(savedModeOrd) ?: ResizeMode.FIT
            _resizeMode.value = savedMode
            // ZoomScale уже загружается в поле _zoomScale при инициализации
        }
    }

    private fun updateProgressUpdaterState() {
        val p = playerManager.exoPlayer ?: return
        val shouldRun = p.isPlaying || p.isLoading || p.playbackState == Player.STATE_BUFFERING || torrentPreloadHolding

        handler.removeCallbacks(progressUpdater)
        if (shouldRun) {
            handler.post(progressUpdater)
        } else {
            // Последнее значение после остановки загрузки (на паузе буфер мог дозаполниться)
            updateBufferInfo(p)
        }
    }

    private fun isIoNetworkError(error: PlaybackException): Boolean =
        error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT

    /**
     * TorBox CDN nodes can die while the stream is already playing. The path and
     * token are node-independent, so rewrite the host and reopen the same item
     * at the current position.
     */
    private fun trySwitchCdnHost(error: PlaybackException, p: ExoPlayer): Boolean {
        if (!isIoNetworkError(error)) return false
        if (cdnFailoverCount >= MAX_CDN_FAILOVERS) return false

        val current = p.currentMediaItem ?: return false
        val uri = current.localConfiguration?.uri ?: return false
        // torbox:// items resolve to a CDN URL on open: mark the node failed and TorBoxClient swaps it on reload
        val torBoxRef = TorBoxLogic.parseUri(uri)
        val oldHost = (if (torBoxRef != null) {
            TorBoxClient.getCachedDownloadUrl(torBoxRef.torrentId, torBoxRef.fileId)?.toUri()?.host
        } else {
            uri.host
        })?.lowercase(Locale.ROOT) ?: return false
        if (!TorBoxLogic.isCdnHost(oldHost)) return false

        failedCdnHosts.add(oldHost)
        val newHost = TorBoxLogic.CDN_HOSTS.firstOrNull { it !in failedCdnHosts } ?: return false
        val newUri = if (torBoxRef != null) uri else uri.buildUpon().authority(newHost).build()
        torBoxRef?.let { TorBoxClient.invalidateDownloadUrl(it.torrentId, it.fileId) }

        val newItems = (0 until p.mediaItemCount).map { index ->
            val item = p.getMediaItemAt(index)
            val itemUri = item.localConfiguration?.uri
            if (torBoxRef == null && itemUri?.host.equals(oldHost, ignoreCase = true)) {
                item.buildUpon()
                    .setUri(itemUri!!.buildUpon().authority(newHost).build())
                    .build()
            } else {
                item
            }
        }

        val currentIndex = p.currentMediaItemIndex
        val currentPos = p.currentPosition
        cdnFailoverCount++
        ioRetryCount = 0
        isRecoveringFromError = true
        currentUri = newUri.toString()
        Log.w(
            "tryRecoverFromError",
            "CDN host $oldHost failed, switching to $newHost (${cdnFailoverCount}/$MAX_CDN_FAILOVERS)"
        )
        playerManager.reloadMediaItems(newItems, currentIndex, currentPos)
        return true
    }

    private fun tryRecoverFromError(error: PlaybackException): Boolean {
        val p = player ?: return false
        val cause = error.cause
        val TAG = "tryRecoverFromError"

        if (trySwitchCdnHost(error, p)) return true

        // Player fell behind the live window (e.g. after a long pause): jump to the live edge
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            Log.w(TAG, "Behind live window. Jumping to the live edge...")
            p.seekToDefaultPosition()
            p.prepare()
            return true
        }

        // Перехват застрявшего HLS плейлиста
        if (cause is HlsPlaylistTracker.PlaylistStuckException) {
            Log.w(TAG, "HLS Playlist stuck. Forcing reload...")
            val currentIndex = p.currentMediaItemIndex
            val currentPos = p.currentPosition

            // Для Live прыгаем на край, для VOD восстанавливаем позицию
            if (p.isCurrentMediaItemLive) {
                p.seekTo(currentIndex, C.TIME_UNSET)
            } else {
                p.seekTo(currentIndex, currentPos)
            }
            p.prepare()
            p.play()
            return true
        }

        // Универсальный перехват IO и сетевых ошибок (MKV/MP4/HLS)
        if (isIoNetworkError(error)) {

            if (ioRetryCount < MAX_IO_RETRIES) {
                ioRetryCount++
                Log.w(TAG, "IO Error detected ($ioRetryCount/$MAX_IO_RETRIES). Retrying at current position...")

                // Invalidate cached TorBox CDN link so retry requests a fresh one
                p.currentMediaItem?.localConfiguration?.uri?.let { uri ->
                    TorBoxLogic.parseUri(uri)?.let { ref ->
                        TorBoxClient.invalidateDownloadUrl(ref.torrentId, ref.fileId)
                    }
                }

                val currentIndex = p.currentMediaItemIndex
                // Сохраняем текущую точку; эфир перезагружаем с края, старая позиция могла выйти из окна трансляции
                val currentPos = if (p.isCurrentMediaItemLive) C.TIME_UNSET else p.currentPosition

                // Собираем новый список MediaItem
                val newItems = mutableListOf<Media3MediaItem>()
                for (i in 0 until p.mediaItemCount) {
                    newItems.add(p.getMediaItemAt(i))
                }

                // Переподготавливаем плеер и возвращаем его на то же место
                isRecoveringFromError = true
                keepTracksAcrossReload()
                playerManager.reloadMediaItems(newItems, currentIndex, currentPos)
                return true
            }
        }

        // Попытка восстановления: Неверно определенный контейнер (скрытый HLS/DASH)
        if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
            val currentItem = p.currentMediaItem
            val originalUri = currentItem?.localConfiguration?.uri

            if (originalUri != null) {
                // Тип от сервера (Content-Type, расширение после редиректов). Если сервер его не сообщил,
                // а файл не похож на обычное видео, один раз пробуем HLS (ссылки балансеров без .m3u8)
                val resolvedMimeType = playerManager.getResolvedMimeType(originalUri)
                    ?: MimeTypes.APPLICATION_M3U8.takeIf {
                        StreamTypeLogic.shouldTryHls(originalUri.path) && hlsFallbackTried.add(currentItem.mediaId)
                    }

                if (resolvedMimeType != null && currentItem.localConfiguration?.mimeType != resolvedMimeType) {

                    // ВАЖНО: Чтобы ExoPlayer гарантированно пересоздал MediaSource (например, сменил
                    // ProgressiveMediaSource на HlsMediaSource), нам нужно пересобрать весь плейлист.
                    // Метод replaceMediaItem может не сработать, если URI остался прежним.

                    val currentIndex = p.currentMediaItemIndex
                    val currentPos = p.currentPosition

                    // Собираем новый список MediaItem
                    val newItems = mutableListOf<Media3MediaItem>()
                    for (i in 0 until p.mediaItemCount) {
                        val item = p.getMediaItemAt(i)
                        if (i == currentIndex) {
                            // Подменяем MimeType только у проблемного элемента
                            newItems.add(
                                item.buildUpon()
                                    .setMimeType(resolvedMimeType)
                                    .build()
                            )
                        } else {
                            newItems.add(item)
                        }
                    }

                    // Полностью перезагружаем плейлист в плеер
                    isRecoveringFromError = true
                    keepTracksAcrossReload()
                    playerManager.reloadMediaItems(newItems, currentIndex, currentPos)

                    return true // Успешно перехватили и исправили
                }
            }
        }

        if (error !is ExoPlaybackException || error.type != ExoPlaybackException.TYPE_RENDERER) {
            return false
        }

        val rendererIndex = error.rendererIndex
        if (rendererIndex == C.INDEX_UNSET) return false

        player?.let { p ->
            val trackType = p.getRendererType(rendererIndex)

            when (trackType) {
                C.TRACK_TYPE_VIDEO -> {
                    val failedDecoder = when (val cause = error.cause) {
                        is MediaCodecVideoDecoderException -> cause.codecInfo?.name
                        // Media3 itself falls back only between MediaCodec decoders, not to the built-in one
                        is MediaCodecRenderer.DecoderInitializationException ->
                            cause.codecInfo?.name?.takeIf { Mpeg4VideoRenderer.supports(error.rendererFormat?.sampleMimeType) }
                        else -> null
                    }
                    // The built-in decoder's own error is not about a held surface: a retry would only repeat it
                    val builtInFailed = failedDecoder == null && Mpeg4VideoRenderer.supports(error.rendererFormat?.sampleMimeType)
                    if (playerManager.surfaceHeldBySoftwareDecoder && !builtInFailed) {
                        // Один раз с новым Surface: экран меняет его синхронно, до prepare ниже
                        playerManager.surfaceHeldBySoftwareDecoder = false
                        Log.w(TAG, "Video decoder failed after a software one. Retrying with a new surface...")
                        _resetVideoSurface.value = Event(Unit)
                    } else if (playerManager.excludeFailedVideoDecoder(failedDecoder, error.rendererFormat)) {
                        // Декодер прошел configure, но упал на первых кадрах (например, аппаратный 8-битный HEVC на Main 10)
                        Log.w(TAG, "Video decoder $failedDecoder failed during playback. Retrying with fallback decoder...")
                        _resetVideoSurface.value = Event(Unit)
                    } else if (revertUrlQuality()) {
                        return true
                    } else {
                        _videoDisabledError.postValue(error)
                        _toastMessage.postValue(getString(R.string.error_video_decoder))

                        // Отключаем проблемный трек
                        val parameters = p.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(trackType, true)
                            .build()
                        p.trackSelectionParameters = parameters
                    }
                }
                C.TRACK_TYPE_AUDIO -> {
                    val hint = if (audioOptions.size > 2) getString(R.string.error_audio_disabled_hint, "${error.errorCodeName}: ${error.message}")
                    else getString(R.string.error_audio_disabled, "${error.errorCodeName}: ${error.message}")
                    _toastMessage.postValue(hint)
                    selectTrackByIndex(C.TRACK_TYPE_AUDIO, 0) // Выкл
                }
                else -> {
                    return false
                }
            }

            // Перезапускаем воспроизведение
            p.seekTo(p.currentMediaItemIndex, p.currentPosition)
            p.prepare()
            p.play()
        }
        return true
    }

    private fun handleMediaItemTransition(mediaItem: Media3MediaItem?) {
        // A real item change starts with a fresh CDN failover budget; the
        // playlist reload used for a host switch keeps its failed-host set.
        val newUri = mediaItem?.localConfiguration?.uri?.toString()
        if (newUri != currentUri) {
            // Перезапуск ради звука после AFR - один на видео, перезапуск плеера его не сбрасывает
            afrAudioRestartDone = false
            urlQualityBeforeSwitch = null
            failedCdnHosts.clear()
            cdnFailoverCount = 0
            applyExtraSubtitles(emptyList())
            playerManager.clearFailedVideoDecoders()
            playerManager.resetDirectAudioSeen()
        }
        afrAppliedForCurrentItem = false
        handler.removeCallbacks(afrAudioCheck)
        fpsDetector.stop()
        fpsDetector.reset() // Сброс для нового видео

        // Сбрасываем отложенные ID дорожек при переходе на новое видео
        pendingAudioId = null
        pendingSubtitleId = null
        audioChosenByUser = false
        audioChoicePendingStat = false
        audioTrackResolved = false
        subtitleResolved = false
        videoSettingsChecked = false

        player?.let { p ->
            val title = mediaItem?.mediaMetadata?.title?.toString()
            currentUri = mediaItem?.localConfiguration?.uri?.toString()
            _videoTitle.value = title ?: mediaItem?.localConfiguration?.uri?.lastPathSegment

            _hasPrevious.value = p.hasPreviousMediaItem()
            _hasNext.value = p.hasNextMediaItem()
            _playlistSize.value = p.mediaItemCount
            _currentWindowIndex.value = p.currentMediaItemIndex

            val currentItem = _currentPlaylist.value?.find { it.uuid == mediaItem?.mediaId }
            // Главы режутся из того же файла: без его заголовков подписанная ссылка отдаст 401/403
            loadChapters(currentUri, currentItem?.headers.orEmpty())
            loadSkipSegments(currentItem)
            val urlQualities = currentItem?.urlQualities ?: emptyList()
            _urlQualityOptions.value = urlQualities
            _currentQualityName.value = urlQualities.firstOrNull { it.url == currentUri }?.name ?: "Auto"

            if (urlQualities.isEmpty()) {
                currentItem?.qualitySourceUrl?.let { resolveUrlQualities(currentItem, it) }
            }

            val voiceovers = currentItem?.voiceovers ?: emptyList()
            _voiceoverOptions.value = voiceovers
            if (voiceovers.isEmpty()) {
                currentItem?.voiceoverSourceUrl?.let { resolveVoiceovers(currentItem, it) }
            }

            isSettingsLoadedFromDb = false
            _inputType.value = StereoInputType.NONE

            // Сбрасываем ошибку видео при ЛЮБОМ переходе
            _videoDisabledError.value = null

            // ВАЖНО: Принудительно включаем видео обратно, если оно было отключено из-за ошибки
            // Это нужно делать здесь, так как автоматический переход на следующий трек
            // не вызывает playPlaylistItem, но вызывает этот колбэк.
            val params = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                .build()
            p.trackSelectionParameters = params

            if (_isM3uPlaylist.value == true && currentUri != null) {
                repository.setLastPlayedChannelUri(currentUri)
            }
            // Lazy playlist: an item opened earlier records (and closes/reopens) its own torrent
            if (lazyPlaylist) currentItem?.uuid?.let { lazyItemSources[it] }?.let { (source, hash) ->
                historySource = source
                torrentHash = hash
            }
            // Новая серия сразу заменяет запись истории источника
            updateWatchHistory()

            if (lazyPlaylist && currentItem != null && TorrentLogic.isMagnet(currentItem.uri.toString())) resolveLazyItem(currentItem)
            else lazyResolveJob?.cancel()

            // Инфопанель при смене элемента: по настройке или в эфирном режиме
            if (p.mediaItemCount > 1 && (repository.isShowInfoOnTrackChange() || isOverallLiveMode())) {
                _showInfoPanelEvent.value = Event(Unit)
            }

            val loadingUri = currentUri
            if (loadingUri != null) {
                val settingsKey = settingsKeyFor(currentItem, loadingUri)!!
                activeSettingsKey = settingsKey
                viewModelScope.launch {
                    val saved = repository.getVideoSettings(settingsKey)
                    // Another item started while reading DB: its own transition will load its settings
                    if (loadingUri != currentUri) return@launch
                    if (saved != null) {
                        applySettings(saved)
                        // Сохраняем ID из базы как отложенные.
                        // Дорожки, выбранные в этом плейлисте, важнее сохраненных для видео: смена серии их не сбрасывает.
                        // Исключение - озвучка в режиме "не запоминать": тогда работает сохраненная для серии
                        val keepSavedAudio = sessionAudioSignature == null ||
                            repository.getAudioTrackMemoryMode() == SettingsRepository.AUDIO_MEMORY_OFF
                        pendingAudioId = if (keepSavedAudio) saved.audioTrackId else null
                        pendingSubtitleId = if (sessionSubtitleSignature == null) saved.subtitleTrackId else null

                        isSettingsLoadedFromDb = true
                    } else {
                        loadGlobalDefaults()
                    }
                    videoSettingsChecked = true
                    // Дорожки могли прийти раньше настроек: применяем сохраненные дорожки
                    // и автовключение субтитров сейчас
                    val autoSubtitles = !subtitleResolved &&
                        repository.getSubtitleAutoMode() != SettingsRepository.SUB_AUTO_DEFAULT
                    val hasPendingTracks = pendingAudioId != null || pendingSubtitleId != null
                    player?.currentTracks?.let { tracks ->
                        if (autoSubtitles || (hasPendingTracks && !tracks.isEmpty)) updateTracksInfo(tracks)
                    }
                    val itemId = mediaItem?.mediaId
                    // A lazy item still waiting for its torrent has nothing to resume: it is checked after the swap
                    val unopened = lazyPlaylist && TorrentLogic.isMagnet(loadingUri)
                    if (!unopened && (!isFirstItemLoaded || itemId != resumeCheckedItemId)) {
                        resumeCheckedItemId = itemId
                        handleResumeLogic(saved, currentItem)
                    }
                    // Помечаем, что первое видео обработавано.
                    isFirstItemLoaded = true
                }
            } else {
                videoSettingsChecked = true
            }
        }
    }

    /** Ключ для настроек и позиции: стабильный ключ серии от приложения, иначе URL. */
    private fun settingsKeyFor(item: MediaItem?, uri: String?): String? {
        return item?.resumeKey?.takeIf { it.isNotBlank() }?.let { "key:$it" } ?: uri
    }

    private fun currentPlaylistItem(): MediaItem? {
        val id = player?.currentMediaItem?.mediaId ?: return null
        return _currentPlaylist.value?.find { it.uuid == id }
    }

    /** Серия доиграла до конца: следующий раз начинать с начала, а не со старой позиции. */
    private fun markFinished(key: String?) {
        if (key == null) return
        viewModelScope.launch {
            repository.getVideoSettings(key)?.let {
                repository.saveVideoSettings(it.copy(lastUpdated = System.currentTimeMillis(), lastPosition = 0L))
            }
        }
    }

    /**
     * Продолжение просмотра для первого элемента и для каждой следующей серии.
     * Позиция из внешнего приложения (интент) приоритетнее сохраненной в плеере: при режиме
     * "Применять сразу" плеер уже стартовал с нее, при режиме "Спрашивать" - показываем диалог.
     * Сохраненная позиция используется, только если приложение позицию не передало.
     */
    private fun handleResumeLogic(settings: VideoSettings?, item: MediaItem? = null) {
        if (player?.isCurrentMediaItemLive == true) {
            pendingExternalPosition = null
            return
        }

        val playingId = player?.currentMediaItem?.mediaId
        val external = pendingExternalPosition?.takeIf { it.first == playingId }?.second
        pendingExternalPosition = null

        val knownDuration = player?.duration?.takeIf { it > 0 && it != C.TIME_UNSET }
        if (external != null) {
            val duration = settings?.duration?.takeIf { it > 0 } ?: knownDuration ?: 0L
            if (isResumePositionMeaningful(external, duration)) {
                player?.pause()
                _showResumeDialogEvent.postValue(Pair(external, duration))
            }
            return
        }

        val currentIndex = player?.currentMediaItemIndex ?: -1
        val intentPos = if (currentIndex != -1) {
            _currentPlaylist.value?.getOrNull(currentIndex)?.startPositionMs ?: 0L
        } else 0L
        val resumeMode = repository.getResumeMode()
        // Если в интенте была позиция (не 0), игнорируем БД
        if (intentPos > 0 || resumeMode == SettingsRepository.RESUME_NEVER) return

        var savedPos = settings?.lastPosition ?: 0L
        var totalDur = settings?.duration ?: 0L
        // Своей записи нет: берем позицию, которую знает приложение (X-DDD-Positions)
        if (settings == null && item != null && item.knownPositionMs > 0) {
            savedPos = item.knownPositionMs
            totalDur = knownDuration ?: 0L
        }
        if (!isResumePositionMeaningful(savedPos, totalDur)) return

        // Применяем режим
        when (resumeMode) {
            SettingsRepository.RESUME_ALWAYS -> {
                seekTo(savedPos)
            }
            SettingsRepository.RESUME_ASK -> {
                player?.pause()
                _showResumeDialogEvent.postValue(Pair(savedPos, totalDur))
            }
        }
    }

    // Правило 95% или менее 5 секунд прогресса - начинаем с 0
    private fun isResumePositionMeaningful(position: Long, duration: Long): Boolean {
        if (position < 5000L) return false
        if (duration > 0 && position.toFloat() / duration.toFloat() > 0.95f) return false
        return true
    }

    fun resumePlayback(position: Long) {
        seekTo(position)
        player?.play()
        _showResumeDialogEvent.value = null
    }

    fun cancelResume() {
        player?.play()
        _showResumeDialogEvent.value = null
    }

    private fun updateVideoInfoBadge(format: Format) {
        // Используем сохраненный FPS, если он есть
        var fps = fpsDetector.detectedFrameRate ?: format.frameRate

        if (fps <= 0f) {
            fps = tryGetFpsFromDeepSources()
        }

        val originalUri = player?.currentMediaItem?.localConfiguration?.uri

        val manifest = player?.currentManifest

        val container = MediaFormatHelper.getShortContainerName(
            format.containerMimeType,
            originalUri,
            manifest
        )

        val codec = MediaFormatHelper.getShortVideoCodecName(format)
        val hdr = MediaFormatHelper.getHdrInfo(format)
        val fpsStr = MediaFormatHelper.formatFrameRate(fps)

        val builder = StringBuilder()

        if (container.isNotEmpty()) {
            builder.append(container)
            if (codec.isNotEmpty()) builder.append("($codec) ")
            else builder.append(" ")
        } else if (codec.isNotEmpty()) {
            builder.append("$codec ")
        }

        builder.append(MediaFormatHelper.formatResolution(format.width, format.height))

        if (fpsStr.isNotEmpty()) {
            builder.append("@$fpsStr")
            if (fpsDetector.detectedFrameRate != null && fpsDetector.detectedFrameRate!! > 0f) {
                builder.append("'")
            }
        }

        if (hdr.isNotEmpty()) {
            builder.append(" $hdr")
        }

        _videoResolution.postValue(builder.toString().trim())

        // ЛОГИКА ТРИГГЕРА AFR
        if (!afrAppliedForCurrentItem) {
            if (fps > 0f) {
                afrAppliedForCurrentItem = true
                val finalFormat = format.buildUpon().setFrameRate(fps).build()
                _afrTriggerEvent.postValue(finalFormat)
            } else {
                player?.let { p ->
                    fpsDetector.start(
                        player = p,
                        handler = handler,
                        onSuccess = { detectedFps, currentFormat ->
                            val updatedFormat = currentFormat.buildUpon().setFrameRate(detectedFps).build()
                            updateVideoInfoBadge(updatedFormat)
                        },
                        onVfrDetected = {
                            afrAppliedForCurrentItem = true
                        }
                    )
                }
            }
        }
    }

    private fun tryGetFpsFromDeepSources(): Float {
        val p = player ?: return -1f
        val manifest = p.currentManifest
        if (manifest is HlsManifest) {
            manifest.multivariantPlaylist.variants.forEach { variant ->
                if (variant.format.id == p.videoFormat?.id ||
                    (variant.format.width == p.videoFormat?.width && variant.format.height == p.videoFormat?.height)) {
                    if (variant.format.frameRate > 0) return variant.format.frameRate
                }
            }
        }
        if (manifest is DashManifest && manifest.periodCount > 0) {
            val period = manifest.getPeriod(0)
            period.adaptationSets.forEach { set ->
                if (set.type == C.TRACK_TYPE_VIDEO) {
                    set.representations.forEach { rep ->
                        if (rep.format.frameRate > 0) return rep.format.frameRate
                    }
                }
            }
        }
        val tracks = p.currentTracks
        tracks.groups.forEach { group ->
            if (group.type == C.TRACK_TYPE_VIDEO) {
                for (i in 0 until group.length) {
                    val f = group.getTrackFormat(i)
                    if (f.frameRate > 0) return f.frameRate
                }
            }
        }
        return -1f
    }

    private fun handleVideoSizeChanged(videoSize: VideoSize) {
        lastVideoSize = videoSize
        if (videoSize.height > 0) {
            val ratio = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height
            naturalAspectRatio = ratio
            _videoAspectRatio.postValue(_aspectRatioMode.value?.ratio ?: ratio)
        }

        if (videoSize.width == 0 || videoSize.height == 0) return

        if (isSettingsLoadedFromDb) {
            calculateFrameSize(_inputType.value!!, videoSize)
            return
        }

        // Логика автоопределения (выключена в режиме "Не обрабатывать")
        if (_inputType.value == StereoInputType.NONE && repository.isStereoAutoDetectEnabled()) {
            val detectedType = StereoTypeDetector.detect(
                player?.videoFormat,
                player?.currentMediaItem?.localConfiguration?.uri
            )
            if (detectedType != StereoInputType.NONE) {
                setInputType(detectedType)
                showAutoDetectToast(detectedType)
            } else {
                // Эвристика по соотношению сторон
                val ar = videoSize.width.toFloat() / videoSize.height.toFloat()
                val heuristic = when {
                    ar > 3.0 -> StereoInputType.SIDE_BY_SIDE
                    ar > 0.8 && ar < 1.2 && videoSize.height > videoSize.width * 1.1 -> StereoInputType.TOP_BOTTOM
                    else -> StereoInputType.NONE
                }
                if (heuristic != StereoInputType.NONE) {
                    setInputType(heuristic)
                    showAutoDetectToast(heuristic)
                } else {
                    calculateFrameSize(StereoInputType.NONE, videoSize)
                }
            }
        } else {
            calculateFrameSize(_inputType.value!!, videoSize)
        }
    }

    private fun updateTracksInfo(tracks: Tracks) {
        val metadata = playerManager.getTrackMetadata()

        // 1. Аудио
        val hintItem = _currentPlaylist.value?.find { it.uuid == player?.currentMediaItem?.mediaId }
        val (audio, audioIdx) = TrackLogic.extractAudioTracks(tracks, metadata, hintItem?.audioNames.orEmpty())
        audioOptions = audio
        // Пытаемся применить отложенную аудиодорожку
        var finalAudioIdx = audioIdx
        pendingAudioId?.let { id ->
            val foundIdx = audioOptions.indexOfFirst { it.format?.id == id }
            if (foundIdx != -1) {
                finalAudioIdx = foundIdx
                selectTrackByIndex(C.TRACK_TYPE_AUDIO, foundIdx)
                audioTrackResolved = true
            }
        }
        // Дорожка от приложения (X-DDD-Audio, 0 — первая настоящая дорожка, пункт "Выкл." не считается).
        // Выбор руками в этом плейлисте (sessionAudioSignature) сильнее: он переносится на следующие серии
        if (!audioTrackResolved && !audioChosenByUser && sessionAudioSignature == null) {
            val idx = hintItem?.audioPick?.let { TrackLogic.hintPickIndex(audioOptions, it) }
            if (idx != null) {
                audioTrackResolved = true
                if (idx != finalAudioIdx) {
                    finalAudioIdx = idx
                    selectTrackByIndex(C.TRACK_TYPE_AUDIO, idx)
                }
            }
        }
        // Иначе ищем дорожку, выбранную в этом плейлисте, а затем (экспериментально) среди наиболее используемых.
        // Пока не нашли, пробуем при каждом обновлении: названия из метаданных файла приходят позже
        if (!audioTrackResolved && !audioChosenByUser) {
            findRememberedAudioTrackIndex()?.let { idx ->
                audioTrackResolved = true
                if (idx != finalAudioIdx) {
                    finalAudioIdx = idx
                    selectTrackByIndex(C.TRACK_TYPE_AUDIO, idx)
                }
            }
        }
        currentAudioIndex = finalAudioIdx
        _currentAudioTrack.postValue(audioOptions.getOrNull(currentAudioIndex))

        // 2. Субтитры
        val (subs, subIdx) = TrackLogic.extractSubtitleTracks(tracks, metadata)
        subtitleOptions = subs
        // Extra subtitles follow their tracks across a reload of the same video: same group, or same id, language and label
        if (extraSubtitles.isNotEmpty() && !tracks.isEmpty) {
            val resolved = extraSubtitles.mapNotNull { old ->
                subs.firstOrNull {
                    !it.isOff && (
                        (it.group?.mediaTrackGroup == old.group?.mediaTrackGroup && it.trackIndex == old.trackIndex) ||
                            (old.format?.id != null && it.format?.id == old.format?.id &&
                                it.format?.language == old.format?.language && it.format?.label == old.format?.label)
                        )
                }
            }
            if (resolved != extraSubtitles) applyExtraSubtitles(resolved)
        }
        // Пытаемся применить отложенные субтитры
        var finalSubIdx = subIdx
        pendingSubtitleLabel?.let { label ->
            // Только что добавленные субтитры: последняя внешняя дорожка с этим названием
            val foundIdx = subtitleOptions.indexOfLast { it.format?.language == "ext" && it.format?.label == label }
            if (foundIdx != -1) {
                pendingSubtitleLabel = null
                pendingSubtitleId = null
                subtitleResolved = true
                finalSubIdx = foundIdx
                selectTrackByIndex(C.TRACK_TYPE_TEXT, foundIdx)
            }
        }
        pendingSubtitleId?.let { id ->
            // Специальная обработка для "Выкл"
            if (id == "disabled") {
                finalSubIdx = 0
                subtitleResolved = true
                selectTrackByIndex(C.TRACK_TYPE_TEXT, 0)
            } else {
                val foundIdx = subtitleOptions.indexOfFirst { it.format?.id == id }
                if (foundIdx != -1) {
                    finalSubIdx = foundIdx
                    subtitleResolved = true
                    selectTrackByIndex(C.TRACK_TYPE_TEXT, foundIdx)
                }
            }
        }
        // Субтитры, выбранные пользователем в этом плейлисте (форсированные, язык или "выкл"): важнее
        // сохраненных для видео и автовключения. Ждем дорожки субтитров, если ищем включенные
        val sessionSubs = sessionSubtitleSignature
        if (!subtitleResolved && pendingSubtitleLabel == null &&
            sessionSubs != null && (sessionSubs == TrackLogic.SUBTITLE_OFF || subtitleOptions.any { !it.isOff })
        ) {
            TrackLogic.findSubtitleIndex(subtitleOptions, sessionSubs)?.let { idx ->
                subtitleResolved = true
                if (idx != finalSubIdx) {
                    finalSubIdx = idx
                    selectTrackByIndex(C.TRACK_TYPE_TEXT, idx)
                }
            }
        }
        // Автовключение субтитров по настройке: один раз на видео, если субтитры не сохранены для него.
        // Ждем появления дорожек субтитров: в HLS они могут прийти позже видео и звука
        if (!subtitleResolved && videoSettingsChecked && pendingSubtitleId == null && pendingSubtitleLabel == null &&
            subtitleOptions.any { !it.isOff }
        ) {
            subtitleResolved = true
            val mode = repository.getSubtitleAutoMode()
            if (mode != SettingsRepository.SUB_AUTO_DEFAULT) {
                val audioLang = audioOptions.getOrNull(finalAudioIdx)?.format?.language
                TrackLogic.autoSubtitleIndex(subtitleOptions, mode, preferredSubtitleLanguages(), audioLang)
                    ?.let { idx ->
                        if (idx != finalSubIdx) {
                            finalSubIdx = idx
                            selectTrackByIndex(C.TRACK_TYPE_TEXT, idx)
                        }
                    }
            }
        }
        currentSubtitleIndex = finalSubIdx
        _currentSubtitleTrack.postValue(subtitleOptions.getOrNull(currentSubtitleIndex))

        // Очищаем отложенные ID, так как мы их уже применили (или не нашли).
        // Пустой список дорожек приходит при перезагрузке источника - ждем настоящий
        if (!tracks.isEmpty) {
            pendingAudioId = null
            pendingSubtitleId = null
        }

        // 3. Видео (Quality)
        val videoOptions = TrackLogic.extractVideoTracks(tracks)
        _videoQualityOptions.postValue(videoOptions)
        // Пустой список приходит при перезагрузке источника - кнопки не прячем, чтобы не мигали
        if (!tracks.isEmpty) {
            _trackCounts.postValue(
                TrackCounts(
                    video = videoOptions.count { !it.isAuto },
                    audio = audioOptions.count { !it.isOff },
                    subtitles = subtitleOptions.count { !it.isOff }
                )
            )
        }

        updateAvailableSettings()
    }

    // --- Player Controls ---
    fun seekForward() { if (canSeek()) playerManager.seekForward() }
    fun seekBack() { if (canSeek()) playerManager.seekBack() }

    /** Файл без перемотки (AVI без индекса дорожки) ExoPlayer на любую перемотку начинает сначала. */
    private fun canSeek(): Boolean {
        val p = player ?: return true
        val timeline = p.currentTimeline
        if (timeline.isEmpty) return true
        val window = timeline.getWindow(p.currentMediaItemIndex, androidx.media3.common.Timeline.Window())
        // Пока файл не прочитан, о нем еще ничего не известно: сюда приходит и сохраненная позиция
        if (window.isPlaceholder || window.isSeekable || window.isLive) return true
        _toastMessage.value = getApplication<Application>().getString(R.string.seek_unavailable)
        return false
    }

    fun seekTo(pos: Long) {
        if (!canSeek()) {
            refreshPosition()
            return
        }
        player?.seekTo(pos)
        _currentPosition.value = pos
        updateActiveSkipSegment(pos)
    }

    // Frames around the seek target, null while there is nothing to show
    private val _seekPreview = MutableLiveData<SeekPreview?>()
    val seekPreview: LiveData<SeekPreview?> = _seekPreview
    private val seekPreviewLoaderLazy = lazy { SeekPreviewLoader { _seekPreview.value = it } }

    // What was prepared last: the player position is checked 5 times a second
    private var prefetchedPreview: Pair<Uri, Int>? = null

    /** Shows the film strip around [positionMs]. */
    fun previewSeek(positionMs: Long) {
        seekPreviewRequest(positionMs)?.let { seekPreviewLoaderLazy.value.request(it) }
    }

    /** Finishes a seek with the strip: the picture in the middle of it is what the video goes on from. */
    fun seekToPreviewed(positionMs: Long) {
        val fromMs = player?.currentPosition ?: 0L
        val shownMs = if (seekPreviewLoaderLazy.isInitialized()) seekPreviewLoaderLazy.value.shownPositionMs(positionMs, fromMs) else null
        seekTo(shownMs ?: positionMs)
    }

    /** Collects the frames of the whole video in advance. Waits until playback has a reserve. */
    private val previewPlayerLoad = SeekPreviewLogic.PlayerLoad()

    private fun prefetchSeekPreview(p: Player) {
        if (isUserInteracting || isPreviewDropped) return
        val request = seekPreviewRequest(p.currentPosition) ?: return
        val counters = playerManager.exoPlayer?.videoDecoderCounters
        val size = p.videoSize
        if (!p.playWhenReady) seekPreviewLoaderLazy.value.isPlayerBusy = false
        else if (p.isPlaying && counters != null) seekPreviewLoaderLazy.value.isPlayerBusy = previewPlayerLoad.isBusy(
            android.os.SystemClock.elapsedRealtime(),
            counters.renderedOutputBufferCount + counters.skippedOutputBufferCount + counters.droppedBufferCount,
            counters.droppedBufferCount, size.width * size.height
        )
        // What the player has loaded for itself is taken at once
        val mayLoad = p.isPlaying && p.totalBufferedDuration >= PREVIEW_PREFETCH_BUFFER_MS
        if (!mayLoad && request.loading == SeekPreviewLogic.Loading.FULL) return
        val key = request.uri to request.center
        if (key == prefetchedPreview) return
        prefetchedPreview = key
        seekPreviewLoaderLazy.value.prefetch(request)
    }

    private fun previewLoading(uri: Uri) =
        SeekPreviewLogic.loading(uri.scheme, uri.path, repository.isOnlinePreviewEnabled(), repository.isAllohaPreviewEnabled())

    /** The frames of the chosen place are loaded only after the user has stopped there: a seek on its own would come before them. */
    val isSeekWaitingForPreview: Boolean
        get() = repository.isSeekPreviewEnabled() && _isLive.value != true &&
            player?.currentMediaItem?.localConfiguration?.uri?.let(::previewLoading) == SeekPreviewLogic.Loading.GENTLE

    private fun seekPreviewRequest(positionMs: Long): SeekPreviewLoader.Request? {
        // Not the one on the screen: that is of the video before until the new playlist has come
        val duration = player?.duration ?: 0L
        if (duration <= 0 || !repository.isSeekPreviewEnabled() || _isLive.value == true) return null
        val media = player?.currentMediaItem ?: return null
        val uri = media.localConfiguration?.uri ?: return null
        val intervalMs = SeekPreviewLogic.intervalMs(repository.getSeekStepMs())
        val manifest = player?.currentManifest
        val isWeb = uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)
        val loading = previewLoading(uri)
        return SeekPreviewLoader.Request(
            uri = uri,
            mediaId = media.mediaId,
            stereoType = _inputType.value ?: StereoInputType.NONE,
            intervalMs = intervalMs,
            positionMs = positionMs,
            center = SeekPreviewLogic.frameAt(positionMs, duration, intervalMs),
            last = SeekPreviewLogic.lastFrame(duration, intervalMs),
            loading = loading,
            loadedOffsetUs = if (manifest is DashManifest) loadedOffsetUs(manifest) else 0L,
            // Frames of a file may be megabytes each: from the network only those nearby are taken in advance
            wholeVideo = manifest is HlsManifest || manifest is DashManifest || !isWeb,
            sideFrames = if (repository.getPreviewStyle() == SettingsRepository.PREVIEW_STRIP) SeekPreviewLogic.STRIP_SIDE_FRAMES else SeekPreviewLogic.SIDE_FRAMES,
            maxFrames = repository.getPreviewFrames()
        ) {
            val createSource = { playerManager.createPreviewDataSource(media.mediaId) }
            when {
                loading == SeekPreviewLogic.Loading.NONE -> null
                manifest is HlsManifest ->
                    HlsPreviewSource(createSource, manifest.mediaPlaylist, likePlayer = loading == SeekPreviewLogic.Loading.GENTLE)
                manifest is DashManifest -> DashPreviewSource(createSource, manifest)
                manifest != null -> null
                uri.scheme.equals(TorrentLogic.SCHEME, ignoreCase = true) ->
                    TorrentPreviewSource(uri) { seekPreviewLoaderLazy.value.isUrgent }
                // Not resolved yet, its source waits for that forever
                uri.scheme.equals("magnet", ignoreCase = true) -> null
                else -> FilePreviewSource(createSource, uri)
            }
        }
    }

    /** The samples of DASH count from the beginning of their period, plus an offset of the manifest. */
    private fun loadedOffsetUs(manifest: DashManifest): Long? {
        if (manifest.periodCount != 1) return null
        val video = manifest.getPeriod(0).adaptationSets.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }
        return -(video?.representations?.firstOrNull()?.presentationTimeOffsetUs ?: 0L)
    }

    fun hideSeekPreview() {
        if (!seekPreviewLoaderLazy.isInitialized()) return
        seekPreviewLoaderLazy.value.cancel()
        prefetchedPreview = null
        _seekPreview.value = null
    }

    fun restSeekPreview() {
        hideSeekPreview()
        if (!seekPreviewLoaderLazy.isInitialized()) return
        if (repository.isPreviewKeptInBackground()) seekPreviewLoaderLazy.value.rest() else dropSeekPreview()
    }

    /** The player is on the screen again. */
    fun wakeSeekPreview() {
        isPreviewDropped = false
        if (!repository.isSeekPreviewEnabled() && seekPreviewLoaderLazy.isInitialized()) dropSeekPreview()
    }

    // The player goes on loading in the background: nothing is to be made of it until it is back
    private fun dropSeekPreview() {
        isPreviewDropped = true
        seekPreviewLoaderLazy.value.close()
    }

    @Volatile
    private var isPreviewDropped = false

    /** Returns the bar and the time to the player position after a cancelled seek, also on pause. */
    fun refreshPosition() {
        _currentPosition.value = player?.currentPosition ?: return
    }

    fun togglePlayPause() = playerManager.togglePlayPause()
    // Позицию текущей серии сохраняем до перехода: иначе она запишется только при паузе/выходе
    fun nextTrack() { if (player?.hasNextMediaItem() == true) { saveCurrentSettings(); player!!.seekToNextMediaItem() } }
    fun prevTrack() { if (player?.hasPreviousMediaItem() == true) { saveCurrentSettings(); player!!.seekToPreviousMediaItem() } }

    fun setPlaybackSpeed(speed: Float) {
        speedFromDefault = false
        applyPlaybackSpeed(speed)
    }

    private fun applyPlaybackSpeed(speed: Float) {
        _playbackSpeed.value = speed
        playerManager.requestedSpeed = speed
        player?.setPlaybackSpeed(speed)
        checkSessionConflicts()
    }

    /**
     * Битстрим не ускоряется (выход отдает его как есть), а при туннелировании кадр выводит аппаратный
     * композитор мимо трансформаций View, и ручное увеличение не работает. Предлагаем выключить проброс
     * или туннелирование до конца сеанса плеера, а с "больше не показывать" - выключаем сразу.
     */
    private fun checkSessionConflicts() {
        if (_sessionPrompt.value != null) return
        // Битстрим на скорости не 1x: звук декодируется сам (SpeedDecodeSink); вопрос нужен, только если
        // встроенного декодера нет (режим "только декодеры устройства")
        val speedConflict = (_playbackSpeed.value ?: 1f) != 1f && playerManager.isDirectAudioOutput &&
            !playerManager.bitstreamDisabledForSession && !playerManager.speedDecodeActive
        val zoomConflict = _resizeMode.value == ResizeMode.SCALE && _tunnelingActive.value == true &&
            !playerManager.tunnelingDisabledForSession
        when {
            speedConflict -> _sessionPrompt.value = SessionPrompt.SPEED_BITSTREAM
            zoomConflict && repository.isZoomTunnelingAutoEnabled() -> resolveSessionPrompt(SessionPrompt.ZOOM_TUNNELING, true, false)
            zoomConflict -> _sessionPrompt.value = SessionPrompt.ZOOM_TUNNELING
        }
    }

    /**
     * Ответ на вопрос о сеансе. [accept] - выключить проброс (туннелирование) до конца сеанса и пересоздать
     * плеер, иначе вернуть скорость 1x (прежний масштаб). [dontAskAgain] - дальше выключать без вопроса.
     */
    fun resolveSessionPrompt(prompt: SessionPrompt, accept: Boolean, dontAskAgain: Boolean) {
        _sessionPrompt.value = null
        when (prompt) {
            SessionPrompt.SPEED_BITSTREAM -> if (accept) {
                playerManager.bitstreamDisabledForSession = true
                restartPlayer()
            } else {
                setPlaybackSpeed(1.0f)
            }
            SessionPrompt.ZOOM_TUNNELING -> if (accept) {
                if (dontAskAgain) repository.setZoomTunnelingAutoEnabled(true)
                playerManager.tunnelingDisabledForSession = true
                _tunnelingActive.value = false
                restartPlayer()
            } else {
                setResizeMode(zoomRevertMode)
            }
        }
    }

    /** Своя скорость с ползунка: запоминаем и сразу применяем. */
    fun setCustomPlaybackSpeed(speed: Float) {
        val normalized = PlaybackSpeed.normalize(speed)
        repository.setCustomPlaybackSpeed(normalized)
        setPlaybackSpeed(normalized)
    }

    fun getCustomPlaybackSpeed(): Float = repository.getCustomPlaybackSpeed()

    /** Быстрое переключение с пульта: на 1.00x - своя скорость, на любой другой - 1.00x. */
    fun toggleCustomSpeed() {
        setPlaybackSpeed(if ((_playbackSpeed.value ?: 1.0f) == 1.0f) repository.getCustomPlaybackSpeed() else 1.0f)
    }

    /** Скорость по умолчанию (долгое нажатие в меню скорости). */
    fun setDefaultPlaybackSpeed(speed: Float) = repository.setDefaultPlaybackSpeed(speed)

    fun setResizeMode(mode: ResizeMode) {
        if (mode == ResizeMode.SCALE && _resizeMode.value != ResizeMode.SCALE) zoomRevertMode = _resizeMode.value ?: ResizeMode.FIT
        _resizeMode.value = mode
        checkSessionConflicts()
        // Если включено запоминание - сохраняем
        if (repository.isRememberZoomEnabled()) {
            repository.setGlobalResizeMode(mode.ordinal)
        }
    }

    fun setZoomScale(percent: Int) {
        val newScale = percent.coerceIn(100, 200) // Ограничиваем от 100% до 200%
        repository.setZoomScalePercent(newScale)
        _zoomScale.value = newScale
        if (_resizeMode.value != ResizeMode.SCALE) zoomRevertMode = _resizeMode.value ?: ResizeMode.FIT
        _resizeMode.value = ResizeMode.SCALE
        checkSessionConflicts()
        // Если включено запоминание - сохраняем режим SCALE
        if (repository.isRememberZoomEnabled()) {
            repository.setGlobalResizeMode(ResizeMode.SCALE.ordinal)
        }
    }

    /**
     * Загружает медиа из интента/настроек. Одна ссылка на .m3u/.m3u8 проверяется на плейлист M3U
     * (без повторного запроса для HLS), остальное загружается как раньше, сразу.
     */
    fun loadMedia(items: List<MediaItem>, startIndex: Int, forceM3uProbe: Boolean = false, startUri: String? = null,
        startSeason: Int? = null, startEpisode: Int? = null) {
        loadMediaJob?.cancel()
        lazyResolveJob?.cancel()
        if (TorrentLogic.isLazyPlaylist(items.map { it.uri.toString() })) {
            // Several magnets, one torrent per item: nothing is opened up front. The item that becomes current
            // is opened by resolveLazyItem (called from handleMediaItemTransition).
            val start = TorrentLogic.lazyStartIndex(
                items.map { it.uri.toString() }, items.map { it.filename ?: it.title }, startUri, startSeason, startEpisode
            )
            loadPlaylist(items, start, lazy = true)
            return
        }
        if (playerManager.isTorrentCandidate(items)) {
            loadMediaJob = viewModelScope.launch {
                val viaTorBox = repository.shouldUseTorBoxForTorrents()
                if (viaTorBox) _isBuffering.value = true
                val expansion = try {
                    playerManager.expandTorrent(items.single()) { status ->
                        _torBoxStatus.postValue(status)
                    }
                } finally {
                    _torBoxStatus.postValue(null)
                }
                when (expansion) {
                    is PlayerManager.TorrentExpansion.TorBox -> {
                        historySource = HistorySource(HistoryEntry.KIND_TORBOX, expansion.torrentId.toString(), expansion.name)
                        val start = resolveStartIndex(expansion.items, startUri, startSeason, startEpisode)
                        loadPlaylist(expansion.items, start)
                    }
                    is PlayerManager.TorrentExpansion.Local -> {
                        torrentHash = expansion.hash
                        // Keep opened torrents in Continue Watching regardless of entry point
                        repository.getTorrentHistory().firstOrNull { it.hash == expansion.hash }?.let {
                            historySource = HistorySource(HistoryEntry.KIND_TORRENT, it.uri, it.name)
                        }
                        val start = resolveStartIndex(expansion.items, startUri, startSeason, startEpisode)
                        loadPlaylist(expansion.items, start)
                    }
                    is PlayerManager.TorrentExpansion.Error -> {
                        _isBuffering.value = false
                        _fatalError.postValue(
                            PlaybackException(expansion.message, null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
                        )
                    }
                    null -> {
                        if (playerManager.torrentEngineFailed) {
                            // Do not hand magnet/torrent URI to ExoPlayer: it would show a cryptic "Malformed URL"
                            _fatalError.postValue(
                                PlaybackException(getString(R.string.torrent_engine_failed), null, PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
                            )
                        } else {
                            loadPlaylist(items, startIndex)
                        }
                    }
                }
            }
            return
        }
        if (items.size != 1 || (!forceM3uProbe && !playerManager.isM3uCandidate(items))) {
            loadPlaylist(items, startIndex)
            return
        }
        loadMediaJob = viewModelScope.launch {
            val expanded = playerManager.expandM3u(items, forceM3uProbe)
            if (expanded != null) {
                // Последний канал восстанавливаем только по точному URI
                val lastUri = repository.getLastPlayedChannelUri()
                val lastIndex = if (lastUri != null) expanded.indexOfFirst { it.uri.toString() == lastUri } else -1
                // Honour the caller's start_index when there is no last-played
                // channel to restore: an M3U passed as a single URL used to
                // always start at the first entry.
                val resumeIndex = if (lastIndex >= 0) lastIndex else startIndex
                loadPlaylist(expanded, resumeIndex.coerceAtLeast(0), isM3u = true)
            } else {
                loadPlaylist(items, startIndex)
            }
        }
    }

    private var lazyResolveJob: kotlinx.coroutines.Job? = null

    // Set only by a playlist of several magnets: a single magnet keeps the old expand-up-front path
    private var lazyPlaylist = false

    // History source and torrent hash of every opened lazy item, so going back to it records its own torrent
    private val lazyItemSources = HashMap<String, Pair<HistorySource?, String?>>()

    /**
     * The current item of a lazy torrent playlist is still a magnet (the player waits on it, see SmbRoutingDataSource):
     * open its torrent, pick its file and swap the real uri in at the same index.
     */
    private fun resolveLazyItem(item: MediaItem) {
        lazyResolveJob?.cancel()
        lazyResolveJob = viewModelScope.launch {
            _isBuffering.value = true
            val result = try {
                playerManager.resolveLazyTorrentItem(
                    item, isWanted = { lazyPlaylist && getPlayingItem()?.uuid == item.uuid }
                ) { status -> _torBoxStatus.postValue(status) }
            } finally {
                _torBoxStatus.postValue(null)
            }
            // The user moved to another item while this one was opening
            if (getPlayingItem()?.uuid != item.uuid) return@launch
            when (result) {
                is PlayerManager.LazyResolution.Failed -> {
                    _isBuffering.value = false
                    _fatalError.postValue(
                        PlaybackException(
                            result.message ?: getString(R.string.torbox_no_videos), null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED
                        )
                    )
                }
                is PlayerManager.LazyResolution.Ready -> {
                    var source: HistorySource? = null
                    var hash: String? = null
                    when (val t = result.torrent) {
                        is PlayerManager.TorrentExpansion.TorBox ->
                            source = HistorySource(HistoryEntry.KIND_TORBOX, t.torrentId.toString(), t.name)
                        is PlayerManager.TorrentExpansion.Local -> {
                            hash = t.hash
                            source = repository.getTorrentHistory().firstOrNull { it.hash == t.hash }
                                ?.let { HistorySource(HistoryEntry.KIND_TORRENT, it.uri, it.name) }
                        }
                        else -> {}
                    }
                    lazyItemSources[item.uuid] = source to hash
                    historySource = source
                    torrentHash = hash
                    val p = player ?: return@launch
                    val list = _currentPlaylist.value ?: return@launch
                    val resolved = result.item
                    val newList = list.map { if (it.uuid == item.uuid) resolved else it }
                    _currentPlaylist.value = newList
                    _playlistUiState.value = _playlistUiState.value?.let { st ->
                        st.copy(items = st.items.map { if (it.uuid == item.uuid) resolved else it })
                    }
                    resumeCheckedItemId = null // the resume point is looked up again under the real uri
                    val startPos = if (repository.getExternalPositionMode() == SettingsRepository.EXTERNAL_POSITION_ASK) 0L
                    else resolved.startPositionMs
                    playerManager.reloadPlaylistItems(newList, p.currentMediaItemIndex, startPos)
                }
            }
        }
    }

    private fun resolveStartIndex(items: List<MediaItem>, startUri: String?, season: Int?, episode: Int?): Int =
        StartFileMatcher.resolve(items.map { it.uri.toString() }, items.map { it.filename }, startUri, season, episode)

    fun loadPlaylist(items: List<MediaItem>, startIndex: Int, isM3u: Boolean = false, lazy: Boolean = false) {
        lazyPlaylist = lazy
        lazyItemSources.clear()
        val indexedItems = items.mapIndexed { index, item -> item.copy(absoluteIndex = index) }
        hlsFallbackTried.clear()
        failedCdnHosts.clear()
        cdnFailoverCount = 0
        playerManager.clearFailedVideoDecoders()
        _currentPlaylist.value = indexedItems
        _isM3uPlaylist.value = isM3u
        _isSessionLive.value = false

        val initialItem = indexedItems.getOrNull(startIndex)
        _urlQualityOptions.value = initialItem?.urlQualities ?: emptyList()
        _currentQualityName.value = "Auto"
        _voiceoverOptions.value = initialItem?.voiceovers ?: emptyList()
        preferredVoiceoverId = null

        stopZap()

        val groups = indexedItems.mapNotNull { it.group }.distinct()
        val startGroup = if (groups.isEmpty()) null else indexedItems.getOrNull(startIndex)?.group
        _playlistUiState.value = PlaylistUiState(
            items = filterByGroup(indexedItems, startGroup),
            groupName = startGroup,
            availableGroups = groups
        )

        resumePlayWhenReady = true // Новый плейлист всегда стартует
        val startItem = indexedItems.getOrNull(startIndex)
        loadChapters(startItem?.uri?.toString(), startItem?.headers.orEmpty())
        var startPos = startItem?.startPositionMs ?: 0L
        pendingExternalPosition = null
        sessionAudioSignature = null // Новый плейлист - выбор дорожек начинается заново
        sessionSubtitleSignature = null
        isFirstItemLoaded = false // Продолжение просмотра - для первого элемента нового плейлиста
        resumeCheckedItemId = null
        if (startItem != null && startPos > 0 &&
            repository.getExternalPositionMode() == SettingsRepository.EXTERNAL_POSITION_ASK
        ) {
            // Позицию из приложения не применяем сразу, а предлагаем в диалоге продолжения
            pendingExternalPosition = startItem.uuid to startPos
            startPos = 0L
        }
        playerManager.loadPlaylist(indexedItems, startIndex, startPos)
        viewModelScope.launch { repository.cleanupOldSettings() }
    }

    private fun filterByGroup(items: List<MediaItem>, group: String?): List<MediaItem> =
        if (group == null) items else items.filter { it.group == group }

    /** Показывает в плейлисте элементы группы (null = все). */
    fun selectGroup(groupName: String?) {
        val state = _playlistUiState.value ?: return
        val all = _currentPlaylist.value ?: return
        _playlistUiState.value = state.copy(items = filterByGroup(all, groupName), groupName = groupName)
    }

    /** Переключает группу в плейлисте (вместе с пунктом "Все"). */
    fun cycleGroup(direction: Int) {
        val state = _playlistUiState.value ?: return
        if (state.availableGroups.isEmpty()) return
        val options = listOf<String?>(null) + state.availableGroups
        val currentIndex = options.indexOf(state.groupName).coerceAtLeast(0)
        selectGroup(options[(currentIndex + direction + options.size) % options.size])
    }

    /** Возвращает в плейлисте группу текущего элемента (если группу сменили, но ничего не выбрали). */
    fun revertToPlayingGroup() {
        val state = _playlistUiState.value ?: return
        if (state.availableGroups.isEmpty()) return
        val playingItem = getPlayingItem()
        selectGroup(playingItem?.group)
    }

    /**
     * Эфирный режим: включен в настройках, в плейлисте больше одного элемента
     * и в нем уже играл live-поток (M3U с эфиром или любой плейлист с эфиром).
     */
    fun isOverallLiveMode(): Boolean {
        if (!repository.isLiveModeEnabled()) return false
        if ((_currentPlaylist.value?.size ?: 0) <= 1) return false
        return _isSessionLive.value == true
    }

    /** Элемент относительно текущего в пределах выбранной группы (по кругу). */
    fun getRelativePlaylistItem(offset: Int): MediaItem? {
        val items = _playlistUiState.value?.items ?: return null
        if (items.isEmpty()) return null
        val playingId = player?.currentMediaItem?.mediaId
        val currentIdx = items.indexOfFirst { it.uuid == playingId }
        if (currentIdx == -1) return null
        return items[(currentIdx + offset + items.size) % items.size]
    }

    /**
     * Переключение каналов Влево/Вправо: показываем выбранный канал и включаем его
     * после паузы в нажатиях (можно пролистать несколько каналов).
     */
    fun zapChannel(direction: Int) {
        val items = _playlistUiState.value?.items ?: return
        if (items.isEmpty()) return

        val fromId = _zapPreviewItem.value?.uuid ?: player?.currentMediaItem?.mediaId
        val currentIdx = items.indexOfFirst { it.uuid == fromId }.coerceAtLeast(0)
        val target = items[(currentIdx + direction + items.size) % items.size]
        _zapPreviewItem.value = target

        zapJob?.cancel()
        zapJob = viewModelScope.launch {
            kotlinx.coroutines.delay(1500)
            _zapPreviewItem.value = null
            playPlaylistItem(target.absoluteIndex)
        }
    }

    /** Переключает на выбранный канал сразу. @return false, если канал не выбирали. */
    fun confirmZap(): Boolean {
        val target = _zapPreviewItem.value ?: return false
        zapJob?.cancel()
        zapJob = null
        _zapPreviewItem.value = null
        playPlaylistItem(target.absoluteIndex)
        return true
    }

    fun stopZap() {
        zapJob?.cancel()
        zapJob = null
        if (_zapPreviewItem.value != null) _zapPreviewItem.value = null
    }

    fun getPlayingItem(): MediaItem? {
        val playingId = player?.currentMediaItem?.mediaId ?: return null
        return _currentPlaylist.value?.find { it.uuid == playingId }
    }

    // --- Settings Logic ---

    private fun loadGlobalDefaults() {
        _outputMode.value = repository.getDefaultOutputMode()

        val anaTypeOrd = repository.getGlobalInt("def_anaglyph_type", StereoRenderer.AnaglyphType.RC_DUBOIS.ordinal)
        val anaglyphType = StereoRenderer.AnaglyphType.entries.getOrNull(anaTypeOrd) ?: StereoRenderer.AnaglyphType.RC_DUBOIS
        _anaglyphType.value = anaglyphType

        _screenSeparation.value = repository.getGlobalFloat("global_screen_separation_pct", 0f)
        anaglyphDelegate.loadGlobalVrParams()

        if (AnaglyphLogic.isCustomType(anaglyphType)) anaglyphDelegate.loadCustomSettings(anaglyphType)
        updateAvailableSettings()
        anaglyphDelegate.updateAnaglyphMatrix(anaglyphType)
    }

    // Источник видео со стартового экрана: по нему обновляется история "Продолжить просмотр"
    private var historySource: HistorySource? = null

    fun setHistorySource(source: HistorySource?) {
        historySource = source
    }

    /**
     * Запись истории для источника: текущее видео и позиция. Серия в той же папке заменяет запись источника,
     * а не добавляет новую.
     */
    private fun updateWatchHistory() {
        val source = historySource ?: return
        val p = player ?: return
        val item = getPlayingItem() ?: return
        if (TorrentLogic.isMagnet(item.uri.toString())) return // a lazy item not opened yet
        val isLive = p.isCurrentMediaItemLive
        val duration = p.duration.takeIf { it > 0 && it != C.TIME_UNSET && !isLive } ?: 0L
        val poster = item.posterUri?.toString()?.takeIf { it.isNotBlank() }
            ?: TorrentLogic.parseUri(item.uri)?.infoHash?.let { repository.getTorrentPoster(it) }
            ?: repository.getWatchHistory().firstOrNull { it.kind == source.kind && it.source == source.source }?.poster
            ?: ""
        repository.recordWatchHistory(
            HistoryEntry(
                kind = source.kind,
                source = source.source,
                sourceName = source.name,
                title = item.title ?: item.uri.lastPathSegment.orEmpty(),
                uri = item.uri.toString(),
                positionMs = if (isLive) 0L else p.currentPosition.coerceAtLeast(0L),
                durationMs = duration,
                updatedAt = System.currentTimeMillis(),
                poster = poster
            )
        )
    }

    /** История и строка этого видео в базе. @return сохраненное или null, если сохранять нечего */
    private fun savePosition(): VideoSettings? {
        if (currentUri?.let { TorrentLogic.isMagnet(it) } == true) return null // a lazy item not opened yet: nothing of its own to save
        val uri = settingsKeyFor(currentPlaylistItem(), currentUri) ?: return null
        val p = player ?: return null
        updateWatchHistory()

        val positionToSave = if (p.isCurrentMediaItemLive) 0L else p.currentPosition
        // Получаем ID текущих дорожек
        val audioId = _currentAudioTrack.value?.format?.id
        val subId = if (_currentSubtitleTrack.value?.isOff == true) "disabled"
        else _currentSubtitleTrack.value?.format?.id

        val settings = VideoSettings(
            uri, System.currentTimeMillis(),
            _inputType.value!!, _outputMode.value!!, _anaglyphType.value!!,
            _swapEyes.value!!, _depth.value!!,
            lastPosition = positionToSave,
            duration = p.duration.coerceAtLeast(0L),
            audioTrackId = audioId,
            subtitleTrackId = subId
        )
        viewModelScope.launch { repository.saveVideoSettings(settings) }
        return settings
    }

    fun saveCurrentSettings() {
        isSettingsPanelOpen = false
        val settings = savePosition() ?: return

        // Выбранную вручную дорожку учитываем в статистике для других видео: один раз на видео
        // и итоговый выбор, а не каждую дорожку при переборе в OSD
        if (audioChoicePendingStat && repository.getAudioTrackMemoryMode() == SettingsRepository.AUDIO_MEMORY_ALL) {
            _currentAudioTrack.value?.let { option ->
                TrackLogic.audioTrackSignature(option)?.let { signature ->
                    repository.recordAudioTrackChoice(signature, TrackLogic.buildTrackLabel(option, getApplication<Application>()))
                }
            }
            audioChoicePendingStat = false
        }

        repository.saveGlobalDefaults(settings.outputMode, settings.anaglyphType)
        repository.putGlobalFloat("global_screen_separation_pct", _screenSeparation.value!!)
        anaglyphDelegate.saveGlobalVrParams()

        isSettingsLoadedFromDb = true
    }

    fun prepareSettingsPanel() {
        isSettingsPanelOpen = true
        // Создаем копию текущих настроек для отката
        backupSettings = VideoSettings(
            "", 0, _inputType.value!!, _outputMode.value!!,
            _anaglyphType.value!!, _swapEyes.value!!, _depth.value!!
        )
        backupAudioDelayMs = _audioDelayMs.value!!
        backupSubtitleDelayMs = _subtitleDelayMs.value!!
        updateAvailableSettings()
    }

    fun restoreSettings() {
        isSettingsPanelOpen = false
        setAudioDelay(backupAudioDelayMs)
        setSubtitleDelay(backupSubtitleDelayMs)
        backupSettings?.let { applySettings(it) }
        anaglyphDelegate.loadGlobalVrParams()
    }

    // Вызывается в главном потоке: значения выставляем синхронно,
    // чтобы updateAvailableSettings() ниже видел уже новые настройки.
    private fun applySettings(s: VideoSettings) {
        _inputType.value = s.inputType
        _outputMode.value = s.outputMode
        _anaglyphType.value = s.anaglyphType
        _swapEyes.value = s.swapEyes
        _depth.value = s.depth

        anaglyphDelegate.loadGlobalVrParams()

        lastVideoSize?.let { calculateFrameSize(s.inputType, it) }
        if (AnaglyphLogic.isCustomType(s.anaglyphType)) anaglyphDelegate.loadCustomSettings(s.anaglyphType)
        updateAvailableSettings()
        anaglyphDelegate.updateAnaglyphMatrix(s.anaglyphType)
    }

    // --- Menu Generation ---

    fun getPlaybackSpeedMenuItems(context: Context): List<MenuItem> {
        val currentSpeed = _playbackSpeed.value ?: 1.0f
        val defaultSpeed = repository.getDefaultPlaybackSpeed()
        val customSpeed = repository.getCustomPlaybackSpeed()
        val currentIsCustom = PlaybackSpeed.preset(currentSpeed) == null
        val defaultMark = context.getString(R.string.playback_speed_default_mark)
        val presets = PlaybackSpeed.entries.map { speed ->
            MenuItem(
                id = speed.value.toString(),
                title = speed.label,
                description = defaultMark.takeIf { PlaybackSpeed.preset(defaultSpeed) == speed },
                isSelected = PlaybackSpeed.preset(currentSpeed) == speed
            )
        }
        // Своя скорость: показываем текущую, если она не из списка, иначе сохраненную
        val customValue = if (currentIsCustom) currentSpeed else customSpeed
        val customDescription = listOfNotNull(
            PlaybackSpeed.label(customValue),
            defaultMark.takeIf { PlaybackSpeed.preset(defaultSpeed) == null }
        ).joinToString(" · ")
        return presets + MenuItem(
            id = SPEED_MENU_CUSTOM,
            title = context.getString(R.string.playback_speed_custom),
            description = customDescription,
            data = customValue,
            isSelected = currentIsCustom
        )
    }

    private fun getResizeModeIconResId(mode: ResizeMode?): Int? {
        return when (mode) {
            ResizeMode.FIT -> R.drawable.ic_fit_screen
            ResizeMode.ZOOM -> R.drawable.ic_fit_zoom
            ResizeMode.SCALE -> R.drawable.ic_fit_scale
            ResizeMode.FILL -> R.drawable.ic_fullscreen
            else -> null
        }
    }

    fun getResizeModeMenuItems(context: Context): List<MenuItem> {
        val currentMode = _resizeMode.value ?: ResizeMode.FIT
        val currentZoom = _zoomScale.value ?: 115

        return ResizeMode.entries.map { mode ->
            val titleResId = when (mode) {
                ResizeMode.FIT -> R.string.resize_mode_fit
                ResizeMode.ZOOM -> R.string.resize_mode_zoom
                ResizeMode.SCALE -> R.string.resize_mode_scale
                ResizeMode.FILL -> R.string.resize_mode_fill
            }
            val iconResId = getResizeModeIconResId(mode)

            val description = when (mode) {
                ResizeMode.FIT -> context.getString(R.string.resize_mode_fit_desc)
                ResizeMode.ZOOM -> context.getString(R.string.resize_mode_zoom_desc)
                ResizeMode.SCALE -> context.getString(R.string.playback_zoom_percent, currentZoom)
                ResizeMode.FILL -> context.getString(R.string.resize_mode_fill_desc)
            }

            MenuItem(
                id = mode.name,
                title = context.getString(titleResId),
                description = description,
                iconRes = iconResId,
                isSelected = mode == currentMode
            )
        }
    }

    fun setAspectRatioMode(mode: AspectRatioMode) {
        _aspectRatioMode.value = mode
        _videoAspectRatio.value = mode.ratio ?: naturalAspectRatio
    }

    private fun getAspectRatioLabel(context: Context, mode: AspectRatioMode): String =
        mode.label ?: context.getString(R.string.aspect_ratio_auto)

    fun getAspectRatioMenuItems(context: Context): List<MenuItem> {
        val current = _aspectRatioMode.value ?: AspectRatioMode.AUTO
        return AspectRatioMode.entries.map { mode ->
            MenuItem(
                id = mode.name,
                title = getAspectRatioLabel(context, mode),
                isSelected = mode == current
            )
        }
    }

    /**
     * Сегменты пропуска серии: готовые из интента показываются сразу, скачанные по адресу (когда известна
     * длительность) добавляются к ним по правилу SkipSegmentsLogic.combine.
     */
    private fun loadSkipSegments(item: MediaItem?) {
        if (item?.uuid == skipSegmentsItemId) return
        skipSegmentsItemId = item?.uuid
        skipSegmentsJob?.cancel()
        autoSkipped.clear()
        _activeSkipSegment.value = null
        externalSkipSegments = item?.skipSegments.orEmpty()
        publishSkipSegments()
        val urls = item?.skipSegmentsUrls.orEmpty()
        val aniskip = item?.skipAniskipUrls.orEmpty()
        if (item == null || urls.isEmpty() && aniskip.isEmpty()) return
        val inline = item.skipSegments

        skipSegmentsJob = viewModelScope.launch {
            // AniSkip подбирает тайминги по длине серии, поэтому ждем длительность (как главы ждут READY)
            val deadline = SystemClock.elapsedRealtime() + 20_000L
            var durationMs = 0L
            while (SystemClock.elapsedRealtime() < deadline) {
                if (skipSegmentsItemId != item.uuid) return@launch
                val p = player
                if (p?.currentMediaItem?.mediaId == item.uuid && p.duration > 0) {
                    durationMs = p.duration
                    break
                }
                delay(250L)
            }
            val (matched, list) = withContext(Dispatchers.IO) {
                // AniSkip: серия и соседние, только результаты с длиной этого видео; без длительности подбирать не по чему
                val matched = if (durationMs <= 0) emptyList() else SkipSegmentsLogic.mergeByType(aniskip.map { url ->
                    urlQualityLoader.fetch(url)?.let { SkipSegmentsLogic.parseAniSkipMatching(it, durationMs) }.orEmpty()
                })
                // Addresses in order up to the first with an opening; a later one only adds missing types
                val list = SkipSegmentsLogic.fromUrls(urls) { url ->
                    urlQualityLoader.fetch(SkipSegmentsLogic.urlWithDuration(url, durationMs))
                        ?.let { SkipSegmentsLogic.parse(it, durationMs) }.orEmpty()
                }
                Pair(matched, list)
            }
            // Встроенные (тайминги того же релиза, Kodik) главнее AniSkip при перекрытии.
            // autoSkipped не сбрасываем: встроенные сегменты в объединенном списке те же, повторно не пропускаются
            val combined = SkipSegmentsLogic.combine(SkipSegmentsLogic.combine(inline, matched), list)
            if (skipSegmentsItemId == item.uuid && combined != externalSkipSegments) {
                externalSkipSegments = combined
                publishSkipSegments()
            }
        }
    }

    private fun updateActiveSkipSegment(positionMs: Long) {
        val segments = _skipSegments.value.orEmpty()
        if (!isUserInteracting) {
            val delayMs = repository.getAutoSkipDelaySeconds() * 1000L
            SkipSegmentsLogic.autoSkip(segments, positionMs, autoSkipped, repository.getAutoSkipTypes(), delayMs)?.let {
                autoSkipped.add(it)
                seekTo(SkipSegmentsLogic.skipTarget(it.endMs, playbackDurationMs()))
                return
            }
        }
        // Кнопка может погаснуть раньше конца сегмента (настройка), а OK по-прежнему пропускает весь сегмент
        val button = SkipSegmentsLogic.buttonSegment(segments, positionMs, repository.getSkipSegmentsButtonSeconds())
        if (_activeSkipSegment.value != button) _activeSkipSegment.value = button
    }

    /** Кнопка «Пропустить»: перемотка в конец сегмента, в котором позиция сейчас. false — пропускать нечего. */
    fun skipActiveSegment(): Boolean {
        // Позицию берем у плеера: на паузе и сразу после перемотки кнопка может отставать
        val position = player?.currentPosition ?: return false
        val active = SkipSegmentsLogic.active(_skipSegments.value.orEmpty(), position) ?: return false
        seekTo(SkipSegmentsLogic.skipTarget(active.endMs, playbackDurationMs()))
        return true
    }

    /** Reads chapters from the container header; media3 exposes none. */
    private fun loadChapters(uri: String?, headers: Map<String, String> = emptyMap()) {
        if (uri.isNullOrBlank()) {
            chaptersJob?.cancel()
            pendingChaptersUri = null
            setContainerChapters(emptyList())
            return
        }
        // Playlist load and the first item transition ask for the same URL.
        if (pendingChaptersUri == uri && chaptersJob?.isActive == true) return

        chaptersJob?.cancel()
        pendingChaptersUri = uri
        // Главы прошлой серии не должны склеиваться с сегментами новой (пересборка в loadSkipSegments)
        containerChapters = emptyList()
        // ExoPlayer may only be touched from the main thread; the blocking HTTP
        // fetch is moved to IO after the player reports READY.
        chaptersJob = viewModelScope.launch {
            val deadline = SystemClock.elapsedRealtime() + 20_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                if (pendingChaptersUri != uri) return@launch
                val p = player
                if (p?.playbackState == Player.STATE_READY &&
                    p.currentMediaItem?.localConfiguration?.uri?.toString() == uri
                ) {
                    break
                }
                delay(250L)
            }
            if (pendingChaptersUri != uri) return@launch

            // Let the first frames settle before opening one more connection.
            delay(500L)
            if (pendingChaptersUri != uri) return@launch

            val list = withContext(Dispatchers.IO) {
                val started = SystemClock.elapsedRealtime()
                val flatHeaders = headers.flatMap { listOf(it.key, it.value) }
                val chapterUri = resolveChapterUri(uri)
                val loaded = runCatching { chapterLoader.load(chapterUri, flatHeaders) }
                    .onFailure { Log.e("ChapterLoader", "chapter load failed", it) }
                    .getOrDefault(emptyList())
                Log.d(
                    "ChapterLoader",
                    "loaded ${loaded.size} chapters in ${SystemClock.elapsedRealtime() - started} ms"
                )
                loaded
            }
            if (pendingChaptersUri == uri) setContainerChapters(list)
        }
    }

    private fun resolveChapterUri(uri: String): String {
        val ref = TorBoxLogic.parseUri(Uri.parse(uri)) ?: return uri
        return TorBoxClient.getCachedDownloadUrl(ref.torrentId, ref.fileId) ?: uri
    }

    private fun setContainerChapters(list: List<Chapter>) {
        containerChapters = list
        publishSkipSegments()
    }

    /** Сегменты по главам файла (Opening/Ending/Preview) главнее внешних при перекрытии, как встроенные. */
    private fun publishSkipSegments() {
        val merged = SkipSegmentsLogic.combine(
            SkipSegmentsLogic.fromChapters(containerChapters, playbackDurationMs()),
            externalSkipSegments
        )
        if (merged != _skipSegments.value) _skipSegments.value = merged
        rebuildChapters()
    }

    /** Пересобирает главы при смене глав контейнера, сегментов или длительности. */
    private fun rebuildChapters() {
        val app = getApplication<Application>()
        val merged = SkipSegmentsLogic.mergeChapters(
            containerChapters,
            _skipSegments.value.orEmpty(),
            playbackDurationMs(),
            app.getString(R.string.chapter_opening),
            app.getString(R.string.chapter_ending),
            app.getString(R.string.chapter_recap),
            app.getString(R.string.chapter_preview),
            app.getString(R.string.chapter_episode)
        )
        // Только главный поток; без изменений не будим наблюдателей: пересборка идет и на каждом READY
        if (merged != _chapters.value) _chapters.value = merged
    }

    fun getChapterMenuItems(context: Context): List<MenuItem> =
        _chapters.value.orEmpty().mapIndexed { index, chapter ->
            val label = if (chapter.title.isBlank()) {
                HomeLogic.formatTime(chapter.startMs)
            } else {
                "${HomeLogic.formatTime(chapter.startMs)} · ${chapter.title}"
            }
            MenuItem(id = index.toString(), title = label)
        }

    fun chapterStartMs(index: Int): Long? = _chapters.value.orEmpty().getOrNull(index)?.startMs

    /**
     * Jumps to the next chapter. On the last chapter the same action means
     * "next episode", matching the remote's next-chapter hotkey.
     */
    fun nextChapter() {
        val position = player?.currentPosition ?: _currentPosition.value ?: 0L
        val chapters = _chapters.value.orEmpty()
        if (chapters.isEmpty()) {
            val chunk = ChapterLogic.nextChunk(position, playbackDurationMs())
            Log.d("ChapterLoader", "no chapters: $position -> chunk $chunk")
            seekTo(chunk)
            return
        }

        val start = ChapterLogic.nextChapterStart(chapters, position)
        if (start != null) {
            Log.d("ChapterLoader", "next chapter: $position -> $start")
            seekTo(start)
            return
        }
        if (player?.hasNextMediaItem() == true) {
            Log.d("ChapterLoader", "last chapter: $position -> next episode")
            nextTrack()
        } else {
            Log.d("ChapterLoader", "last chapter: $position -> no next episode")
        }
    }

    /** Restarts the current chapter or jumps to the previous one at its start. */
    fun previousChapter() {
        val position = player?.currentPosition ?: _currentPosition.value ?: 0L
        val chapters = _chapters.value.orEmpty()
        if (chapters.isEmpty()) {
            val chunk = ChapterLogic.previousChunk(position)
            Log.d("ChapterLoader", "no chapters: $position -> chunk $chunk")
            seekTo(chunk)
            return
        }

        val start = ChapterLogic.previousChapterStart(chapters, position)
        Log.d("ChapterLoader", "previous chapter: $position -> $start")
        start?.let { seekTo(it) }
    }

    private fun playbackDurationMs(): Long {
        val fromPlayer = player?.duration ?: 0L
        if (fromPlayer > 0L && fromPlayer != C.TIME_UNSET) return fromPlayer
        return _duration.value?.takeIf { it > 0L } ?: 0L
    }

    /** Title of the chapter playing at [positionMs], empty when there is none. */
    private fun currentChapterLabel(positionMs: Long): String {
        val list = _chapters.value.orEmpty()
        if (list.isEmpty()) return ""
        val chapter = list.lastOrNull { it.startMs <= positionMs } ?: return ""
        return chapter.title
    }

    fun getMainMenuItems(context: Context): List<MenuItem> {
        val currentAudioName = currentAudioTrack.value?.let { TrackLogic.buildTrackLabel(it, context) } ?: ""
        val currentSubtitleName = currentSubtitleTrack.value?.let { TrackLogic.buildTrackLabel(it, context) } ?: ""
        val currentSpeed = PlaybackSpeed.label(_playbackSpeed.value ?: 1.0f)

        return listOf(
            MenuItem(
                "audio",
                context.getString(R.string.menu_audio_title, (audioOptions.size - 1).coerceAtLeast(0)),
                currentAudioName,
                R.drawable.ic_audio_track
            ),
            MenuItem(
                "subtitles",
                context.getString(R.string.menu_subtitle_title, (subtitleOptions.size - 1).coerceAtLeast(0)),
                currentSubtitleName,
                R.drawable.ic_subtitles
            ),
            MenuItem(
                "speed",
                context.getString(R.string.playback_speed),
                currentSpeed,
                R.drawable.ic_speed
            ),
            MenuItem(
                "resize",
                context.getString(R.string.playback_zoom),
                getResizeModeLabel(context),
                getResizeModeIconResId(_resizeMode.value)
            ),
            MenuItem(
                "aspect",
                context.getString(R.string.aspect_ratio),
                getAspectRatioLabel(context, _aspectRatioMode.value ?: AspectRatioMode.AUTO),
                R.drawable.ic_aspect_ratio
            ),
            MenuItem(
                "quick_settings",
                context.getString(R.string.menu_quick_settings_title),
                context.getString(R.string.menu_quick_settings_desc),
                R.drawable.ic_3d_settings_bar
            ),
            MenuItem(
                "global_settings",
                context.getString(R.string.menu_global_settings_title),
                context.getString(R.string.menu_global_settings_desc),
                R.drawable.ic_global_settings
            )
        ).toMutableList().apply {
            val chapterList = _chapters.value.orEmpty()
            Log.d("ChapterLoader", "main menu: chapters=${chapterList.size}")
            if (chapterList.isNotEmpty()) {
                add(
                    2, // right after audio and subtitles
                    MenuItem(
                        "chapters",
                        context.getString(R.string.menu_chapters_title, chapterList.size),
                        currentChapterLabel(_currentPosition.value ?: 0L),
                        R.drawable.ic_playlist_play
                    )
                )
            }
        }
    }

    /**
     * Метод для выбора элемента плейлиста из UI.
     * Гарантирует сброс ошибок и включение видео.
     */
    fun playPlaylistItem(index: Int) {
        player?.let { p ->
            val isVideoError = _videoDisabledError.value != null
            // Сбрасываем ошибку в UI немедленно
            _videoDisabledError.value = null

            // Включаем видео обратно (на случай, если оно было отключено из-за ошибки)
            val params = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                .build()
            p.trackSelectionParameters = params

            if (p.currentMediaItemIndex == index) {
                // Если мы уже на этом треке и была ошибка перезапускаем его
                if (isVideoError) p.seekTo(index, C.TIME_UNSET) // C.TIME_UNSET для Live означает "край"
            } else {
                // Переключение на другой трек
                saveCurrentSettings()
                p.seekToDefaultPosition(index)
            }
            p.prepare() // На всякий случай
            p.play()
        }
    }

    /** Соседнее видео плейлиста (как у кнопок Пред/След плеера) для карточки в шторке свайпа. */
    fun getAdjacentPlaylistItem(next: Boolean): MediaItem? {
        val p = player ?: return null
        val index = when {
            next && p.hasNextMediaItem() -> p.nextMediaItemIndex
            !next && p.hasPreviousMediaItem() -> p.previousMediaItemIndex
            else -> return null
        }
        val mediaId = p.getMediaItemAt(index).mediaId
        return _currentPlaylist.value?.find { it.uuid == mediaId }
    }

    fun getNextTrackTitle(): String? {
        val p = player ?: return null
        if (p.hasNextMediaItem()) {
            val nextIndex = p.nextMediaItemIndex
            val item = p.getMediaItemAt(nextIndex)
            return item.mediaMetadata.title?.toString() ?: getString(R.string.video_number, nextIndex + 1)
        }
        return null
    }

    fun getPrevTrackTitle(): String? {
        val p = player ?: return null
        if (p.hasPreviousMediaItem()) {
            val prevIndex = p.previousMediaItemIndex
            val item = p.getMediaItemAt(prevIndex)
            return item.mediaMetadata.title?.toString() ?: getString(R.string.video_number, prevIndex + 1)
        }
        return null
    }

    fun getAudioTrackMenuItems(context: Context): List<MenuItem> {
        return audioOptions.mapIndexed { index, option ->
            val name = TrackLogic.buildTrackLabel(option, context)
            MenuItem(index.toString(), name, isSelected = index == currentAudioIndex)
        }
    }

    fun getSubtitleMenuItems(context: Context): List<MenuItem> {
        val tracks = subtitleOptions.mapIndexed { index, option ->
            val name = TrackLogic.buildTrackLabel(option, context)
            MenuItem(index.toString(), name, isSelected = index == currentSubtitleIndex || option in extraSubtitles)
        }
        // Пункт загрузки субтитров из файла - в конце списка
        return tracks +
            MenuItem(SUBTITLE_MENU_FIND, context.getString(R.string.subtitle_find)) +
            MenuItem(SUBTITLE_MENU_LOAD_FILE, context.getString(R.string.subtitle_load_file))
    }

    val playingMediaId: String? get() = player?.currentMediaItem?.mediaId

    private fun playingItem(): MediaItem? = _currentPlaylist.value?.firstOrNull { it.uuid == playingMediaId }

    /** What to search for, null if the video's names say nothing. [typed]: the user's own title instead of them. */
    fun subtitleQuery(typed: String? = null): SubtitleSearch.Query? {
        val item = playingItem() ?: return null
        val playing = item.tmdb?.let {
            SubtitleSearch.Query(item.title.orEmpty(), season = it.season, episode = it.episode, tmdb = it.id)
        } ?: queryByName(item)
        return if (typed == null) playing else SubtitleSearch.typedQuery(typed, playing, item.title)
    }

    private fun queryByName(item: MediaItem): SubtitleSearch.Query? =
        // A link's last segment is rarely the name ("720.mp4"), a local file's usually is
        if (item.uri.scheme?.startsWith("http") == true) SubtitleSearch.query(item.title, item.filename)
        else SubtitleSearch.query(item.filename, item.title)

    /** The title shown before the search, for the user to correct. */
    fun subtitleSearchTitle(): String {
        val item = playingItem() ?: return ""
        val named = queryByName(item) ?: return item.title.orEmpty().trim()
        return if (named.episode == null && named.year != null) "${named.title} (${named.year})" else named.title
    }

    var subtitleSearchLanguages: List<String>
        get() = repository.getSubtitleSearchLanguages()
            ?: preferredSubtitleLanguages().ifEmpty { listOf(Locale.getDefault().language) }
                .plus("en")
                .flatMap(SubtitleLanguages::fromDevice)
                .distinct()
        set(value) = repository.setSubtitleSearchLanguages(value)

    /** By TMDB's number if the app gave it; by the name if there is none or nothing was found for it. */
    suspend fun searchSubtitles(query: SubtitleSearch.Query): SubtitleSearch.Result? {
        val languages = subtitleSearchLanguages
        val key = repository.getOpenSubtitlesApiKey()
        val byName = if (query.tmdb == null) null else SubtitleSearch.byName(query, playingItem()?.let(::queryByName))
        return withContext(Dispatchers.IO) {
            val found = SubtitleSearch.search(query, languages, key)
            if (byName == null || !found?.hits.isNullOrEmpty()) found
            else SubtitleSearch.search(byName, languages, key)?.takeIf { it.hits.isNotEmpty() } ?: found
        }
    }

    suspend fun downloadSubtitle(hit: SubtitleSearch.Hit): File? = withContext(Dispatchers.IO) {
        val dir = File(getApplication<Application>().cacheDir, "subtitles")
        SubtitleSearch.download(hit, dir, repository.getOpenSubtitlesApiKey())
    }

    /**
     * Добавляет внешние субтитры к текущему видео и включает их.
     * Плейлист перезагружается с той же позиции (дорожки субтитров задаются при подготовке источника).
     */
    fun addExternalSubtitle(uri: Uri, fileName: String?) {
        val p = player ?: return
        val playlist = _currentPlaylist.value ?: return
        val playingId = p.currentMediaItem?.mediaId ?: return
        val index = playlist.indexOfFirst { it.uuid == playingId }
        if (index == -1) return

        val name = fileName ?: uri.lastPathSegment ?: getString(R.string.setting_subtitles)
        val mimeType = MediaFormatHelper.getSubtitleMimeTypeByName(name)
        if (mimeType == null || mimeType == MimeTypes.TEXT_UNKNOWN) {
            _toastMessage.value = getString(R.string.subtitle_unsupported)
            return
        }

        val item = playlist[index]
        val updated = item.copy(subtitles = item.subtitles + SubtitleItem(uri, name, name, mimeType))
        val newPlaylist = playlist.toMutableList().apply { set(index, updated) }
        _currentPlaylist.value = newPlaylist
        _playlistUiState.value?.let { state ->
            _playlistUiState.value = state.copy(items = state.items.map { if (it.uuid == updated.uuid) updated else it })
        }

        // После перезагрузки оставляем текущую аудиодорожку и включаем новые субтитры
        pendingAudioId = _currentAudioTrack.value?.format?.id
        pendingSubtitleLabel = name
        // То же видео перезагружается: настройки и счетчики не сбрасываем
        isRecoveringFromError = true
        playerManager.reloadPlaylistItems(newPlaylist, p.currentMediaItemIndex, p.currentPosition)
    }

    private fun getResizeModeLabel(context: Context): String {
        val mode = _resizeMode.value ?: ResizeMode.FIT
        return when (mode) {
            ResizeMode.FIT -> context.getString(R.string.resize_mode_fit)
            ResizeMode.ZOOM -> context.getString(R.string.resize_mode_zoom)
            ResizeMode.SCALE -> context.getString(R.string.playback_zoom_scale, _zoomScale.value ?: 115)
            ResizeMode.FILL -> context.getString(R.string.resize_mode_fill)
        }
    }

    /**
     * Перед перезагрузкой того же видео (сторож зависания, восстановление после ошибки): выбор дорожки держится
     * на TrackGroup старого источника, у нового они другие, и без повторного выбора плеер включил бы дорожку
     * по умолчанию (озвучка "слетала" после перемотки). Дорожки применятся заново по id в updateTracksInfo.
     */
    private fun keepTracksAcrossReload() {
        _currentAudioTrack.value?.takeIf { !it.isOff }?.format?.id?.let { pendingAudioId = it }
        _currentSubtitleTrack.value?.let { sub ->
            (if (sub.isOff) "disabled" else sub.format?.id)?.let { pendingSubtitleId = it }
        }
    }

    private fun findRememberedAudioTrackIndex(): Int? {
        val mode = repository.getAudioTrackMemoryMode()
        if (mode == SettingsRepository.AUDIO_MEMORY_OFF) return null
        val candidates = buildList {
            sessionAudioSignature?.let { add(it) }
            if (mode == SettingsRepository.AUDIO_MEMORY_ALL) {
                addAll(repository.getAudioTrackStats().map { it.signature })
            }
        }
        for (signature in candidates) {
            val idx = audioOptions.indexOfFirst { TrackLogic.audioTrackSignature(it) == signature }
            if (idx != -1) return idx
        }
        return null
    }

    private fun preferredSubtitleLanguages(): List<String> =
        when (val pref = repository.getPreferredSubLang()) {
            SettingsRepository.TRACK_DEFAULT -> emptyList()
            SettingsRepository.TRACK_DEVICE -> {
                val locales = LocaleListCompat.getAdjustedDefault()
                (0 until locales.size()).mapNotNull { locales.get(it)?.language }
            }
            else -> listOf(pref)
        }

    /** @param fromUser выбор из меню/OSD (запоминается для других видео) */
    fun selectTrackByIndex(trackType: Int, index: Int, fromUser: Boolean = false) {
        val options = if (trackType == C.TRACK_TYPE_AUDIO) audioOptions else subtitleOptions

        if (index in options.indices) {
            val option = options[index]

            if (trackType == C.TRACK_TYPE_AUDIO) {
                if (fromUser) {
                    audioChosenByUser = true
                    audioChoicePendingStat = true
                    audioTrackResolved = true
                    sessionAudioSignature = TrackLogic.audioTrackSignature(option)
                }
                currentAudioIndex = index
                _currentAudioTrack.value = option
            } else {
                if (fromUser) {
                    subtitleResolved = true
                    sessionSubtitleSignature = TrackLogic.subtitleTrackSignature(option)
                }
                currentSubtitleIndex = index
                _currentSubtitleTrack.value = option
                if (option.isOff) applyExtraSubtitles(emptyList())
                else if (option in extraSubtitles) applyExtraSubtitles(extraSubtitles - option)
            }

            // Общая логика применения
            player?.let { p ->
                val builder = p.trackSelectionParameters.buildUpon()
                if (option.isOff) {
                    builder.setTrackTypeDisabled(trackType, true)
                } else {
                    builder.setTrackTypeDisabled(trackType, false)
                    option.group?.let {
                        builder.setOverrideForType(
                            TrackSelectionOverride(
                                it.mediaTrackGroup,
                                option.trackIndices
                            )
                        )
                    }
                }
                p.trackSelectionParameters = builder.build()
            }
        }
    }

    private fun applyExtraSubtitles(list: List<TrackOption>) {
        extraSubtitles = list
        playerManager.extraTextTracks = list.mapNotNull { o -> o.group?.let { it.mediaTrackGroup to o.trackIndex } }
    }

    /** Long press in the subtitle menu: shows the track together with the current ones, or hides it. */
    fun toggleExtraSubtitle(index: Int) {
        val option = subtitleOptions.getOrNull(index) ?: return
        val mainShown = subtitleOptions.getOrNull(currentSubtitleIndex)?.isOff == false
        when {
            option.isOff || !mainShown -> selectTrackByIndex(C.TRACK_TYPE_TEXT, index, fromUser = true)
            option in extraSubtitles -> applyExtraSubtitles(extraSubtitles - option)
            index == currentSubtitleIndex -> {
                // Hiding the main one: the first extra takes its place (or subtitles turn off)
                val next = extraSubtitles.firstOrNull()?.let { subtitleOptions.indexOf(it) }?.takeIf { it >= 0 } ?: 0
                selectTrackByIndex(C.TRACK_TYPE_TEXT, next, fromUser = true)
            }
            else -> applyExtraSubtitles(extraSubtitles + option)
        }
    }

    // Логика изменения настроек (вызывается из Fragment по команде SettingsViewModel)
    fun changeSettingValue(settingType: SettingType, direction: Int) {
        when (settingType) {
            SettingType.VIDEO_TYPE -> setInputType(SettingsMutator.cycleEnum(_inputType.value!!, direction))
            SettingType.OUTPUT_FORMAT -> {
                _outputMode.value = SettingsMutator.cycleEnum(_outputMode.value!!, direction)
                updateAvailableSettings()
            }
            SettingType.GLASSES_TYPE -> {
                val currentGroup = AnaglyphLogic.getGlassesGroup(_anaglyphType.value!!)
                val nextGroup = SettingsMutator.cycleEnum(currentGroup, direction)
                val nextFilter = getPreferredFilter(nextGroup)
                _anaglyphType.value = nextFilter
                if (AnaglyphLogic.isCustomType(nextFilter)) anaglyphDelegate.loadCustomSettings(nextFilter)
                updateAvailableSettings()
                anaglyphDelegate.updateAnaglyphMatrix(nextFilter)
            }
            SettingType.FILTER_MODE -> {
                val currentGroup = AnaglyphLogic.getGlassesGroup(_anaglyphType.value!!)
                val filters = filtersForGroup(currentGroup)
                val nextFilter = SettingsMutator.cycleList(_anaglyphType.value!!, filters, direction)
                _anaglyphType.value = nextFilter
                savePreferredFilter(nextFilter)
                if (AnaglyphLogic.isCustomType(nextFilter)) anaglyphDelegate.loadCustomSettings(nextFilter)
                updateAvailableSettings()
                anaglyphDelegate.updateAnaglyphMatrix(nextFilter)
            }
            SettingType.CUSTOM_HUE_L -> {
                anaglyphDelegate.setCustomHueL(SettingsMutator.modifyInt(anaglyphDelegate.customHueOffsetL.value!!, direction, 1, -100, 100))
                anaglyphDelegate.saveCustomSettings(_anaglyphType.value!!)
            }
            SettingType.CUSTOM_HUE_R -> {
                anaglyphDelegate.setCustomHueR(SettingsMutator.modifyInt(anaglyphDelegate.customHueOffsetR.value!!, direction, 1, -100, 100))
                anaglyphDelegate.saveCustomSettings(_anaglyphType.value!!)
            }
            SettingType.CUSTOM_LEAK_L -> {
                anaglyphDelegate.setCustomLeakL(SettingsMutator.modifyFloat(anaglyphDelegate.customLeakL.value!!, direction, 0.01f, 0f, 0.5f))
                anaglyphDelegate.saveCustomSettings(_anaglyphType.value!!)
            }
            SettingType.CUSTOM_LEAK_R -> {
                anaglyphDelegate.setCustomLeakR(SettingsMutator.modifyFloat(anaglyphDelegate.customLeakR.value!!, direction, 0.01f, 0f, 0.5f))
                anaglyphDelegate.saveCustomSettings(_anaglyphType.value!!)
            }
            SettingType.CUSTOM_SPACE -> {
                anaglyphDelegate.setCustomSpaceLms(!anaglyphDelegate.customSpaceLms.value!!)
                anaglyphDelegate.saveCustomSettings(_anaglyphType.value!!)
            }
            SettingType.RENDER_API -> {
                val current = _renderApiMode.value ?: SettingsRepository.RENDER_API_AUTO
                val next = if (current == SettingsRepository.RENDER_API_AUTO) SettingsRepository.RENDER_API_GLES2
                else SettingsRepository.RENDER_API_AUTO
                repository.setRenderApiMode(next)
                _renderApiMode.value = next
            }
            SettingType.SWAP_EYES -> _swapEyes.value = !_swapEyes.value!!
            SettingType.DEPTH_3D -> _depth.value = SettingsMutator.modifyInt(_depth.value!!, direction, 1, -50, 50)
            SettingType.SCREEN_SEPARATION -> _screenSeparation.value = SettingsMutator.modifyFloat(_screenSeparation.value!!, direction, 0.005f, -0.15f, 0.15f)
            SettingType.VR_DISTORTION -> anaglyphDelegate.setVrK1(SettingsMutator.modifyFloat(anaglyphDelegate.vrK1.value!!, direction, 0.02f, 0.0f, 2.0f))
            SettingType.VR_ZOOM -> anaglyphDelegate.setVrScale(SettingsMutator.modifyFloat(anaglyphDelegate.vrScale.value!!, direction, 0.05f, 0.5f, 3.0f))
            SettingType.AUDIO_TRACK -> {
                val options = audioOptions
                if (options.isNotEmpty()) {
                    val nextIndex = (currentAudioIndex + direction + options.size) % options.size
                    selectTrackByIndex(C.TRACK_TYPE_AUDIO, nextIndex, fromUser = true)
                }
            }
            SettingType.SUBTITLES -> {
                val options = subtitleOptions
                if (options.isNotEmpty()) {
                    val nextIndex = (currentSubtitleIndex + direction + options.size) % options.size
                    selectTrackByIndex(C.TRACK_TYPE_TEXT, nextIndex, fromUser = true)
                }
            }
            SettingType.AUDIO_DELAY -> setAudioDelay(DelayLogic.step(_audioDelayMs.value!!, direction))
            SettingType.SUBTITLE_DELAY -> setSubtitleDelay(DelayLogic.step(_subtitleDelayMs.value!!, direction))
        }
    }

    /**
     * Возвращает список ID ресурсов (Int) или нелокализованные строки.
     * Локализация должна происходить во Fragment.
     */
    fun getOptionsForSetting(type: SettingType, context: Context): Pair<List<String>, Int>? {
        return when (type) {
            SettingType.VIDEO_TYPE -> {
                val values = StereoInputType.entries.toTypedArray()
                val list = values.map {
                    val resId = when (it) {
                        StereoInputType.NONE -> R.string.stereo_mode_mono
                        StereoInputType.SIDE_BY_SIDE -> R.string.stereo_mode_sbs
                        StereoInputType.TOP_BOTTOM -> R.string.stereo_mode_ou
                        StereoInputType.INTERLACED -> R.string.stereo_mode_interlaced
                        StereoInputType.TILED_1080P -> R.string.stereo_mode_tiled
                    }
                    context.getString(resId) // Используем контекст, переданный из Fragment
                }
                Pair(list, _inputType.value!!.ordinal)
            }
            SettingType.OUTPUT_FORMAT -> {
                val values = StereoOutputMode.entries.toTypedArray()
                val list = values.map {
                    val resId = when (it) {
                        StereoOutputMode.ANAGLYPH -> R.string.output_mode_anaglyph
                        StereoOutputMode.LEFT_ONLY -> R.string.output_mode_left
                        StereoOutputMode.RIGHT_ONLY -> R.string.output_mode_right
                        StereoOutputMode.CARDBOARD_VR -> R.string.output_mode_vr
                    }
                    context.getString(resId) // Используем контекст, переданный из Fragment
                }
                Pair(list, _outputMode.value!!.ordinal)
            }
            SettingType.GLASSES_TYPE -> {
                val currentGroup = AnaglyphLogic.getGlassesGroup(_anaglyphType.value!!)
                val groups = GlassesGroup.entries.toTypedArray()
                val list = groups.map {
                    val resId = when(it) {
                        GlassesGroup.RED_CYAN -> R.string.glasses_rc
                        GlassesGroup.YELLOW_BLUE -> R.string.glasses_yb
                        GlassesGroup.GREEN_MAGENTA -> R.string.glasses_gm
                        GlassesGroup.RED_BLUE -> R.string.glasses_rb
                    }
                    context.getString(resId) // Используем контекст, переданный из Fragment
                }
                Pair(list, currentGroup.ordinal)
            }
            SettingType.FILTER_MODE -> {
                val currentGroup = AnaglyphLogic.getGlassesGroup(_anaglyphType.value!!)
                val filters = filtersForGroup(currentGroup)
                val list = filters.map { AnaglyphLogic.filterLabel(context, it) }
                val index = filters.indexOf(_anaglyphType.value!!)
                Pair(list, index)
            }
            SettingType.RENDER_API -> {
                val list = listOf(
                    context.getString(R.string.api_gles3), // 0
                    context.getString(R.string.api_gles2)  // 1
                )
                Pair(list, _renderApiMode.value ?: SettingsRepository.RENDER_API_AUTO)
            }
            SettingType.AUDIO_TRACK -> {
                if (audioOptions.isNotEmpty()) {
                    // Генерируем строки "здесь и сейчас" используя актуальный контекст
                    val list = audioOptions.map { TrackLogic.buildTrackLabel(it, context) }
                    Pair(list, currentAudioIndex)
                } else null
            }
            SettingType.SUBTITLES -> {
                if (subtitleOptions.isNotEmpty()) {
                    // Генерируем строки "здесь и сейчас"
                    val list = subtitleOptions.map { TrackLogic.buildTrackLabel(it, context) }
                    Pair(list, currentSubtitleIndex)
                } else null
            }
            else -> null
        }
    }

    // Задержки звука и субтитров (мс): на сеанс плеера, в Room не сохраняются
    private val _audioDelayMs = MutableLiveData(0)
    val audioDelayMs: LiveData<Int> = _audioDelayMs
    private val _subtitleDelayMs = MutableLiveData(0)
    val subtitleDelayMs: LiveData<Int> = _subtitleDelayMs
    private var backupAudioDelayMs = 0
    private var backupSubtitleDelayMs = 0

    fun setAudioDelay(ms: Int) {
        _audioDelayMs.value = ms
        playerManager.audioDelayMs = ms
    }

    fun setSubtitleDelay(ms: Int) {
        _subtitleDelayMs.value = ms
        playerManager.subtitleDelayMs = ms
    }

    fun setInputType(inputType: StereoInputType) {
        if (_inputType.value == inputType) return
        _inputType.value = inputType
        lastVideoSize?.let { calculateFrameSize(inputType, it) }
        updateAvailableSettings()
    }

    fun setVideoQuality(option: VideoQualityOption) {
        player?.let { p ->
            val builder = p.trackSelectionParameters.buildUpon()
            if (option.isAuto) {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            } else {
                builder.setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false)
                option.group?.let {
                    builder.setOverrideForType(TrackSelectionOverride(it.mediaTrackGroup, option.trackIndices))
                }
            }
            p.trackSelectionParameters = builder.build()
            _currentQualityName.value = if (option.isAuto) getString(R.string.quality_auto) else option.name
        }
    }

    /**
     * Переключение между отдельными URL одного видео (Lampa quality map).
     * Позиция сохраняется, дорожки/субтитры не сбрасываются.
     */
    fun setUrlQuality(option: UrlQuality) {
        val item = _currentPlaylist.value?.firstOrNull { it.uuid == player?.currentMediaItem?.mediaId }
        urlQualityBeforeSwitch = item?.urlQualities?.firstOrNull { it.url == item.uri.toString() }
        switchUrlQuality(option)
    }

    /** Новое качество не запустилось: прежнее с той же позиции вместо экрана ошибки. */
    private fun revertUrlQuality(): Boolean {
        val previous = urlQualityBeforeSwitch ?: return false
        urlQualityBeforeSwitch = null
        _toastMessage.postValue(getString(R.string.quality_switch_failed, _currentQualityName.value ?: "", previous.name))
        switchUrlQuality(previous)
        return true
    }

    private fun switchUrlQuality(option: UrlQuality) {
        val p = player ?: return
        val playlist = _currentPlaylist.value ?: return
        val playingId = p.currentMediaItem?.mediaId ?: return
        val index = playlist.indexOfFirst { it.uuid == playingId }
        if (index == -1) return

        val item = playlist[index]
        val newUri = option.url.toUri()

        if (item.uri == newUri) {
            _currentQualityName.value = option.name
            return
        }

        val position = p.currentPosition
        val updated = item.copy(uri = newUri, startPositionMs = position)
        val newPlaylist = playlist.toMutableList().apply { set(index, updated) }

        _currentPlaylist.value = newPlaylist
        _playlistUiState.value?.let { state ->
            _playlistUiState.value = state.copy(
                items = state.items.map { if (it.uuid == updated.uuid) updated else it }
            )
        }

        _urlQualityOptions.value = updated.urlQualities
        _currentQualityName.value = option.name

        // Считаем это тем же видео: onMediaItemTransition не должен сбрасывать настройки.
        currentUri = option.url
        isRecoveringFromError = true
        playerManager.reloadPlaylistItems(newPlaylist, p.currentMediaItemIndex, position)
    }

    /**
     * Переключение озвучки: у каждой свой поток и свои качества. Позиция сохраняется,
     * качество остается прежним, если оно есть у новой озвучки.
     */
    fun setVoiceover(chosen: Voiceover) {
        val p = player ?: return
        val playlist = _currentPlaylist.value ?: return
        val playingId = p.currentMediaItem?.mediaId ?: return
        val index = playlist.indexOfFirst { it.uuid == playingId }
        if (index == -1) return

        val item = playlist[index]
        preferredVoiceoverId = chosen.id
        // Озвучка берется из списка текущей серии: меню могло остаться открытым с предыдущей,
        // а ее ссылки ведут на другую серию
        val option = item.voiceovers.firstOrNull { it.name == chosen.name }
            ?: item.voiceovers.firstOrNull { it.id == chosen.id }
            ?: return
        if (option.selected) return

        val qualityName = item.urlQualities.firstOrNull { it.url == item.uri.toString() }?.name
        val quality = option.qualities.firstOrNull { it.name == qualityName }
        val position = p.currentPosition
        val updated = item.copy(
            uri = (quality?.url ?: option.url).toUri(),
            startPositionMs = position,
            // Прежнего качества у этой озвучки нет: играет ее ссылка по умолчанию, в меню она "Auto"
            urlQualities = if (quality != null) option.qualities
            else listOf(UrlQuality("Auto", option.url)) + option.qualities,
            voiceovers = item.voiceovers.map { it.copy(selected = it.url == option.url) }
        )
        val newPlaylist = playlist.toMutableList().apply { set(index, updated) }

        _currentPlaylist.value = newPlaylist
        _playlistUiState.value?.let { state ->
            _playlistUiState.value = state.copy(
                items = state.items.map { if (it.uuid == updated.uuid) updated else it }
            )
        }

        _urlQualityOptions.value = updated.urlQualities
        _currentQualityName.value = quality?.name ?: "Auto"
        _voiceoverOptions.value = updated.voiceovers

        // Считаем это тем же видео: onMediaItemTransition не должен сбрасывать настройки.
        currentUri = updated.uri.toString()
        isRecoveringFromError = true
        playerManager.reloadPlaylistItems(newPlaylist, p.currentMediaItemIndex, position)
    }

    /**
     * Озвучки серии из плейлиста.
     *
     * Приложение передает только адрес (X-DDD-Voiceover-Path): список запрашивается,
     * когда серия начинает играть, и дальше хранится в самом элементе.
     */
    private fun resolveVoiceovers(item: MediaItem, descriptorUrl: String) {
        if (!voiceoverRequests.add(item.uuid)) return

        viewModelScope.launch {
            val voiceovers = withContext(Dispatchers.IO) { urlQualityLoader.loadVoiceovers(descriptorUrl) }
            voiceoverRequests.remove(item.uuid)

            if (voiceovers.isEmpty()) return@launch

            val playlist = _currentPlaylist.value ?: return@launch
            val index = playlist.indexOfFirst { it.uuid == item.uuid }
            if (index == -1) return@launch

            val updated = playlist[index].copy(voiceovers = voiceovers)

            _currentPlaylist.value = playlist.toMutableList().apply { set(index, updated) }
            _playlistUiState.value?.let { state ->
                _playlistUiState.value = state.copy(
                    items = state.items.map { if (it.uuid == updated.uuid) updated else it }
                )
            }

            if (player?.currentMediaItem?.mediaId != item.uuid) return@launch
            _voiceoverOptions.value = voiceovers

            // Озвучка, выбранная в прошлой серии, включается и здесь, если она есть и еще не играет
            val preferredId = preferredVoiceoverId ?: return@launch
            if (voiceovers.none { it.selected && it.id == preferredId }) {
                voiceovers.firstOrNull { it.id == preferredId }?.let { setVoiceover(it) }
            }
        }
    }

    /**
     * Качества для серии из плейлиста.
     *
     * Lampa Android передаёт во внешний плеер только URL из video_list, поэтому
     * карты качеств остальных серий приходят отдельным заголовком с адресом
     * API. Список тянем один раз на серию и кэшируем в самом элементе.
     */
    private fun resolveUrlQualities(item: MediaItem, descriptorUrl: String) {
        if (!qualitySourceRequests.add(item.uuid)) return

        qualitySourceJob = viewModelScope.launch {
            val qualities = withContext(Dispatchers.IO) { urlQualityLoader.load(descriptorUrl) }
            qualitySourceRequests.remove(item.uuid)

            if (qualities.isEmpty()) return@launch

            val playlist = _currentPlaylist.value ?: return@launch
            val index = playlist.indexOfFirst { it.uuid == item.uuid }
            if (index == -1) return@launch

            val current = playlist[index]
            val options = listOf(UrlQuality("Auto", current.uri.toString())) + qualities
            val updated = current.copy(urlQualities = options)

            _currentPlaylist.value = playlist.toMutableList().apply { set(index, updated) }
            _playlistUiState.value?.let { state ->
                _playlistUiState.value = state.copy(
                    items = state.items.map { if (it.uuid == updated.uuid) updated else it }
                )
            }

            if (player?.currentMediaItem?.mediaId == item.uuid) {
                _urlQualityOptions.postValue(options)
                _currentQualityName.postValue("Auto")
            }
        }
    }

    private fun showAutoDetectToast(type: StereoInputType) {        val typeName = type.name.replace("_", " ")
        // Используем Application Context для тоста, так как он не зависит от локали Activity
        // и не вызывает проблем с утечками, но здесь мы должны использовать getString из Application
        // для корректной локализации, если язык был изменен.
        // В данном случае, мы оставляем Application Context, но для тостов это допустимо.
        _toastMessage.value = getApplication<Application>().getString(R.string.msg_auto_detect, typeName)
    }

    private fun updateAvailableSettings() {
        val list = mutableListOf<SettingType>()
        list.add(SettingType.VIDEO_TYPE)
        if (_inputType.value != StereoInputType.NONE) {
            list.add(SettingType.OUTPUT_FORMAT)
            if (_outputMode.value == StereoOutputMode.ANAGLYPH) {
                list.add(SettingType.GLASSES_TYPE)
                list.add(SettingType.FILTER_MODE)
                if (AnaglyphLogic.isCustomType(_anaglyphType.value!!)) {
                    list.add(SettingType.CUSTOM_HUE_L); list.add(SettingType.CUSTOM_LEAK_L)
                    list.add(SettingType.CUSTOM_HUE_R); list.add(SettingType.CUSTOM_LEAK_R)
                    list.add(SettingType.CUSTOM_SPACE)
                }
            }
            // Влияет на все 3D режимы: в ES 3.0 текстурные координаты считаются в highp
            // (mediump на части GPU дает ступенчатость на 4K), в анаглифе - еще и смешивание цветов
            if (deviceSupportsEs3) {
                list.add(SettingType.RENDER_API)
            }
            list.add(SettingType.SWAP_EYES)
            list.add(SettingType.DEPTH_3D)
            if (_outputMode.value == StereoOutputMode.CARDBOARD_VR) {
                list.add(SettingType.SCREEN_SEPARATION); list.add(SettingType.VR_DISTORTION); list.add(SettingType.VR_ZOOM)
            }
        }
        if (audioOptions.size > 1) list.add(SettingType.AUDIO_TRACK)
        list.add(SettingType.AUDIO_DELAY)
        if (subtitleOptions.size > 1) {
            list.add(SettingType.SUBTITLES)
            list.add(SettingType.SUBTITLE_DELAY)
        }

        _availableSettings.value = list
    }

    private fun calculateFrameSize(inputType: StereoInputType, videoSize: VideoSize) {
        val width = videoSize.width.toFloat()
        val height = videoSize.height.toFloat()
        var finalFrameWidth: Float
        var finalFrameHeight: Float

        when (inputType) {
            StereoInputType.SIDE_BY_SIDE -> {
                // Half SBS растягивает каждый глаз на весь кадр, у Full SBS глаз - половина кадра
                finalFrameWidth = if (StereoFormatLogic.isHalfFrame(inputType, width, height)) width else width / 2
                finalFrameHeight = height
            }
            StereoInputType.TOP_BOTTOM -> {
                finalFrameWidth = width
                finalFrameHeight = if (StereoFormatLogic.isHalfFrame(inputType, width, height)) height else height / 2
            }
            else -> { finalFrameWidth = width; finalFrameHeight = height }
        }
        _singleFrameSize.value = Pair(finalFrameWidth, finalFrameHeight)
    }

    private fun savePreferredFilter(type: StereoRenderer.AnaglyphType) {
        val group = AnaglyphLogic.getGlassesGroup(type)
        repository.putGlobalInt("pref_filter_${group.name}", type.ordinal)
    }

    private fun getPreferredFilter(group: GlassesGroup): StereoRenderer.AnaglyphType {
        val savedOrdinal = repository.getGlobalInt("pref_filter_${group.name}", -1)
        if (savedOrdinal != -1) {
            val values = StereoRenderer.AnaglyphType.entries.toTypedArray()
            if (savedOrdinal in values.indices) {
                val savedType = values[savedOrdinal]
                if (AnaglyphLogic.getGlassesGroup(savedType) == group) return savedType
            }
        }
        return filtersForGroup(group).first()
    }

    // Фильтры группы очков; "Калибровка" - только если очки откалиброваны в визарде
    private fun filtersForGroup(group: GlassesGroup) =
        AnaglyphLogic.getFiltersForGroup(group, includeCalibrated = repository.getAnaglyphCalibration(group) != null)

    // Версия калибровки (визарды VR и анаглифа), с которой загружены параметры
    private var calibrationVersion = repository.getCalibrationVersion()

    /** Перечитывает параметры VR и матрицы анаглифа, если калибровку сохранили или сбросили. */
    fun reloadCalibrationIfChanged() {
        val version = repository.getCalibrationVersion()
        if (version == calibrationVersion) return
        calibrationVersion = version
        _screenSeparation.value = repository.getGlobalFloat("global_screen_separation_pct", 0f)
        anaglyphDelegate.loadGlobalVrParams()
        _anaglyphType.value?.let { anaglyphDelegate.updateAnaglyphMatrix(it) }
    }

    fun setDeviceSupportsEs3(supported: Boolean) {
        deviceSupportsEs3 = supported
        updateAvailableSettings()
    }

    // --- Hot Restart Logic ---

    fun checkSettingsAndRestart() {
        val currentHash = repository.getHardSettingsSignature()

        if (currentHash != lastSettingsHash) {
            restartPlayer()
            lastSettingsHash = currentHash
        } else {
            playerManager.applyLiveSettings()
        }
    }

    // Проверка звука после AFR: один перезапуск на видео, чтобы не зациклиться
    private var afrAudioRestartDone = false
    private val afrAudioCheck = Runnable {
        if (!afrAudioRestartDone && playerManager.isPassthroughLostToDecoder()) {
            afrAudioRestartDone = true
            Log.i("PlayerViewModel", "AFR: проброс звука ушел в декодер, перезапуск плеера")
            restartPlayer()
        }
    }

    /** Returning from background or Global Settings: allow the AFR fallback check again. */
    fun resetAfrAudioRestart() {
        afrAudioRestartDone = false
    }

    /** Pauses direct audio recovery and cancels pending AFR fallback checks in the background. */
    fun pauseDirectAudioRecovery() {
        handler.removeCallbacks(afrAudioCheck)
        playerManager.pauseDirectAudioRecovery()
    }

    /** Resumes and re-checks degraded direct audio providers when returning to foreground. */
    fun retryDirectAudioRecovery() {
        playerManager.retryDirectAudioRecovery()
    }

    /**
     * Safety net in case passthrough drops to the decoder after AFR and [DirectAudioRecoveryProvider]
     * did not recover it (e.g. no write error occurred).
     * [pauseMs] is the AFR pause duration: audio is not written during the pause so the drop has not happened yet.
     */
    fun checkAudioAfterAfr(pauseMs: Int) {
        handler.removeCallbacks(afrAudioCheck)
        handler.postDelayed(afrAudioCheck, 6000L + pauseMs.coerceAtLeast(0))
    }

    fun restartPlayer() {
        handler.removeCallbacks(afrAudioCheck)
        // Detach FPS detector listener from the old player instance.
        fpsDetector.stop()
        // Save current playback state before recreating ExoPlayer.
        playerManager.releasePlayer(isFinalRelease = false, saveState = true)
        playerManager.initializePlayer()
    }

    fun clearToast() {
        _toastMessage.value = null
    }

    override fun onCleared() {
        super.onCleared()
        handler.removeCallbacks(progressUpdater)
        handler.removeCallbacks(afrAudioCheck)
        fpsDetector.stop()
        if (seekPreviewLoaderLazy.isInitialized()) seekPreviewLoaderLazy.value.release()
        playerManager.releasePlayer(isFinalRelease = true, saveState = false)
        // Скачанные куски раздачи не храним: закрыли плеер - удаляем
        // viewModelScope здесь уже отменен, поэтому отдельный поток
        torrentHash?.let { hash -> thread(name = "TorrentClose") { TorrentEngine.close(hash) } }
    }
}
