package top.rootu.dddplayer.player

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.hardware.display.DisplayManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.CaptioningManager
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.TrackGroup
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.decoder.av1.Libdav1dVideoRenderer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.DefaultDashChunkSource
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.source.chunk.BundledChunkExtractor
import androidx.media3.exoplayer.source.lazySingleTrack
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.avi.AviExtractor
import androidx.media3.extractor.avi.LenientAviExtractor
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleExtractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.session.MediaSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.libtorrent4j.TorrentInfo
import top.rootu.dddplayer.App.Companion.USER_AGENT
import top.rootu.dddplayer.R
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.model.TorrentHistoryEntry
import top.rootu.dddplayer.logic.AudioBufferLogic
import top.rootu.dddplayer.logic.AudioMixerLogic
import top.rootu.dddplayer.logic.AudioPassthroughLogic
import top.rootu.dddplayer.logic.DolbyVisionLogic
import top.rootu.dddplayer.logic.TrackLogic
import top.rootu.dddplayer.logic.M3uParser
import top.rootu.dddplayer.logic.SeekPreviewLogic
import top.rootu.dddplayer.logic.StreamTypeLogic
import top.rootu.dddplayer.logic.TorBoxApiException
import top.rootu.dddplayer.logic.TorBoxLogic
import top.rootu.dddplayer.logic.TorBoxTorrent
import top.rootu.dddplayer.logic.MkvCover
import top.rootu.dddplayer.logic.TorrentLogic
import top.rootu.dddplayer.logic.UnifiedMetadataReader
import top.rootu.dddplayer.model.MediaItem
import top.rootu.dddplayer.model.SubtitleItem
import top.rootu.dddplayer.utils.MediaFormatHelper
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import androidx.media3.common.MediaItem as Media3MediaItem

private const val MAX_PROBE_BYTES = 32 * 1024 * 1024 // Ограничение размера проверяемого плейлиста
private const val DAV1D_MAX_FRAME_DELAY = 4 // Кадров в работе у dav1d (по умолчанию 2)
private const val DAV1D_INPUT_BUFFERS = 8
private const val DAV1D_OUTPUT_BUFFERS = 6
// shortcut: the number of subtitles shown at once is capped by the text renderers built with the player; raise if users need more
private const val TEXT_RENDERER_COUNT = 16
private const val TORRENT_POSTER_TIMEOUT_MS = 60_000L
// Пауза между выключением и включением звука при пересоздании аудиовыхода
private const val AUDIO_REFRESH_DELAY_MS = 300L

// Счетчик для уникальных ID MediaSession (общий для всех экземпляров PlayerManager в процессе)
private val sessionCounter = AtomicInteger()

class PlayerManager(
    context: Context,
    listener: Player.Listener
) {
    private var playerListener: Player.Listener? = listener
    private val appContext = context.applicationContext
    private val settingsRepo = SettingsRepository.getInstance(appContext)

    init {
        // Учетные данные сетевых папок SMB берутся из настроек
        SmbConnections.init(appContext)
        TorrentEngine.init(appContext)
    }

    var exoPlayer: ExoPlayer? = null
        private set

    private var mediaSession: MediaSession? = null

    // Для расчета заполненности буфера, заданного в МБ
    private var bufferAllocator: DefaultAllocator? = null
    private var networkBufferBytes: Int = C.LENGTH_UNSET
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var iecSink: IecCarrierSink? = null
    private var transcodingSink: TranscodingAudioSink? = null
    private val directAudioRecoveryProviders = mutableListOf<DirectAudioRecoveryProvider>()

    // Задержки звука и субтитров (мс) живут в менеджере, чтобы переживать пересоздание плеера
    private val audioSinks = mutableListOf<DelayedAudioSink>()
    private val textRenderers = mutableListOf<DelayedTextRenderer>()
    var audioDelayMs: Int = 0
        set(v) { field = v; audioSinks.forEach { it.delayUs = v * 1000L } }
    var subtitleDelayMs: Int = 0
        set(v) { field = v; textRenderers.forEach { it.delayUs = v * 1000L } }

    // Extra subtitles shown together with the main one: (group, track index), kept across player recreation
    private var textTrackSelector: MultiTextTrackSelector? = null
    var extraTextTracks: List<Pair<TrackGroup, Int>> = emptyList()
        set(v) { field = v; textTrackSelector?.invalidateExtras() }

    /**
     * Проброс и перекодирование выключены до конца сеанса плеера: битстрим нельзя ускорить,
     * и для смены скорости звук декодируется в PCM. Применяется при пересоздании плеера.
     */
    var bitstreamDisabledForSession = false

    // Скорость, выбранная пользователем (PlayerViewModel, MediaSession), без поправок LivePlaybackSpeedControl:
    // по ней звук уходит с несущей IEC на декодер и обратно (в эфире скорость часов сама ходит около 1x)
    @Volatile
    var requestedSpeed = 1f

    /**
     * Смену скорости при битстриме берет на себя SpeedDecodeSink: звук декодируется и ускоряется сам
     * (число каналов - настройка "Каналы при ускорении"), вопрос о выключении проброса не нужен.
     */
    @Volatile
    var speedDecodeActive = false
        private set

    // Bluetooth после звонка или голосового ассистента: пересоздаем аудиовыход, см. AudioRouteWatcher
    private val audioRouteWatcher = AudioRouteWatcher(appContext) { refreshAudioOutput("voice mode ended") }
    private val audioRefreshHandler = Handler(android.os.Looper.getMainLooper())

    /** Туннелирование выключено до конца сеанса плеера (с ним не работает масштаб). */
    var tunnelingDisabledForSession = false

    // Состояние для восстановления
    private var currentWindowIndex = 0
    private var currentPosition = 0L
    private var currentMediaItems: List<Media3MediaItem> = emptyList()
    // Renderers and playback debug log for the current player instance
    private var av1Renderer: Av1LightRenderer? = null
    @Volatile
    private var debugLog: PlaybackDebugLog? = null
    // Заголовки (Referer, Cookie, User-Agent и т.п.) каждого видео по mediaId: у элементов плейлиста они свои
    private var headersByMediaId: Map<String, Map<String, String>> = emptyMap()
    private var playWhenReady = true
    // Подмена звука на участке видео (эндинг) для элементов с X-DDD-Audio-Overlay
    private var audioOverlay: AudioOverlay? = null

    // Метаданные дорожек по URI файла (у каждого элемента плейлиста свои).
    // Пишется из IO-потока парсера, читается из потоков загрузки и главного потока
    private val trackInfoByUri = ConcurrentHashMap<String, Map<Int, UnifiedMetadataReader.TrackInfo>>()
    var onMetadataAvailable: (() -> Unit)? = null
    var onPlayerCreated: ((ExoPlayer) -> Unit)? = null
    var onVideoFormatChanged: ((Format) -> Unit)? = null
    /** Whether [onKeyframeLoaded] has a use for keyframes now. Called on the loading threads. */
    var isKeyframeWanted: () -> Boolean = { true }
    /** A keyframe the player has loaded for itself, with the address of its video. Called on the loading threads. */
    var onKeyframeLoaded: ((android.net.Uri, Keyframe) -> Unit)? = null
    var onAudioOutputFormatChanged: ((String) -> Unit)? = null
    // Туннельный режим реально включился (декодеры и аудиовыход его поддержали)
    var onTunnelingChanged: ((Boolean) -> Unit)? = null
    // "Стоп" извне (карточка "Сейчас играет" на Android TV, пульт, ассистент): закрываем плеер, а не замираем на кадре
    var onStopRequested: (() -> Unit)? = null

    /**
     * Звук идет на HDMI битстримом. Такой выход в системе один: плеер в фоне держит его,
     * и следующий экземпляр плеера получает ошибку инициализации AudioTrack.
     */
    @Volatile
    var isDirectAudioOutput = false
        private set

    // Active AudioTrack count: old track release arrives asynchronously (~20 ms delay) after the
    // replacement track initializes, so only clear isDirectAudioOutput when none remain active.
    private var activeAudioTrackCount = 0

    // Что настройки разрешают пробрасывать; null - проброс выключен
    private var passthroughPolicy: ((Format) -> Boolean)? = null
    // Звук идет через декодер (у рендерера проброса декодера нет)
    private var audioDecoderActive = false
    // Passthrough already worked for this video. More reliable than querying AudioCapabilities on
    // Android 6-9, where system flags can be inaccurate in both directions.
    @Volatile
    var sawDirectAudio = false
        private set

    /**
     * Audio is being decoded even though passthrough worked earlier and settings allow it.
     * Happens after an HDMI mode switch (AFR) when AudioTrack dies and Media3 drops capabilities
     * to stereo PCM until a follow-up HDMI event that Amlogic never sends.
     */
    fun isPassthroughLostToDecoder(): Boolean {
        val format = exoPlayer?.audioFormat ?: return false
        if (speedDecodeActive && requestedSpeed != 1f) return false
        if (!audioDecoderActive || isDirectAudioOutput || !sawDirectAudio) return false
        return passthroughPolicy?.invoke(format) == true
    }

    /** Pauses direct audio recovery timers while the player is in the background. */
    fun pauseDirectAudioRecovery() {
        directAudioRecoveryProviders.forEach { it.pauseRecovery() }
    }

    /** Resumes and re-checks degraded direct audio providers on foreground resume (e.g. from Global Settings). */
    fun retryDirectAudioRecovery() {
        directAudioRecoveryProviders.forEach { it.retryRecoveryIfNeeded() }
    }

    /** New video: direct output is treated as unseen until a bitstream track opens. */
    fun resetDirectAudioSeen() {
        sawDirectAudio = false
    }

    private val resolvedMediaTypes = ConcurrentHashMap<String, String>()

    private val trustAllCerts = arrayOf<TrustManager>(@SuppressLint("CustomX509TrustManager")
    object : X509TrustManager {
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        @SuppressLint("TrustAllX509TrustManager")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    })

    private val sslContext = SSLContext.getInstance("TLS")
    private fun socketFactory(): SSLSocketFactory {
        sslContext.init(null, trustAllCerts, SecureRandom())
        return sslContext.socketFactory
    }

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        // TCP keepalive: соединение на паузе не выкидывается роутером, мертвое замечается сразу
        .socketFactory(KeepAliveSocketFactory())
        // Разрешаем самоподписанные сертификаты (для пользовательских серверов с видео)
        .sslSocketFactory(socketFactory(), trustAllCerts[0] as X509TrustManager)
        .hostnameVerifier { _, _ -> true }
        // Запишим правильный MimeType от сервера, чтобы перезапустить видео при ошибке контейнера
        // Используем Application Interceptor, чтобы поймать оригинальный URL
        .addInterceptor { chain ->
            val request = chain.request()
            val originalUrl = request.url.toString()

            // Выполняем запрос (включая все редиректы)
            val response = chain.proceed(request)

            // Получаем заголовки и финальный URL (после редиректов)
            val contentType = response.header("Content-Type")
            val finalUrl = response.request.url.toString()

            val exoMimeType = StreamTypeLogic.fromResponse(contentType, finalUrl.toUri().path)

            // Сохраняем найденный тип
            if (exoMimeType != null) {
                resolvedMediaTypes[originalUrl] = exoMimeType
            }

            response
        }
        .build()

    // Фабрика для HTTP (сеть). User-Agent не задаем: OkHttpDataSource добавляет его вторым заголовком
    // поверх User-Agent источника, и часть серверов отвечает 403. Он приходит в заголовках видео (requestHeaders)
    private val baseHttpFactory = OkHttpDataSource.Factory(okHttpClient)

    // Универсальная фабрика, которая умеет работать с content://, file:// и http://
    // Сетевые запросы идут через baseHttpFactory; после долгого простоя (пауза) соединение переоткрывается
    private val defaultDataSourceFactory =
        DefaultDataSource.Factory(appContext, IdleReconnectDataSource.Factory(baseHttpFactory))

    // Ответы, уже скачанные при проверке ссылки на M3U: плеер получает их без повторного запроса
    private val prefetchStore = PrefetchStore()
    // smb:// (сетевые папки стартового экрана) читает SmbDataSource, остальное - универсальная фабрика
    private val prefetchingDataSourceFactory =
        PrefetchingDataSource.Factory(SmbRoutingDataSource.Factory(defaultDataSourceFactory), prefetchStore)

    // Типы, определенные при проверке ссылки (переживают очистку resolvedMediaTypes в loadPlaylist)
    private val probedMediaTypes = ConcurrentHashMap<String, String>()

    /** Заголовки запросов видео: свои заголовки источника и наш User-Agent, если источник его не задал. */
    private fun requestHeaders(headers: Map<String, String>): Map<String, String> =
        if (headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) headers
        else headers + ("User-Agent" to USER_AGENT)

    /**
     * Фабрика источников одного видео. Заголовки добавляются в каждый запрос этого видео
     * (плейлист HLS, сегменты, субтитры, чтение метаданных), а не переключаются глобально
     * при смене элемента: следующий элемент плеер начинает грузить раньше, чем приходит onMediaItemTransition.
     */
    private fun createParsingDataSourceFactory(headers: Map<String, String> = emptyMap()): ParsingDataSourceFactory {
        val itemHeaders = requestHeaders(headers)
        return ParsingDataSourceFactory(
            upstreamFactory = ResolvingDataSource.Factory(prefetchingDataSourceFactory) { dataSpec ->
                resolveTorBoxDataSpec(dataSpec).withAdditionalHeaders(itemHeaders)
            },
            onMetadataParsed = { uri, metadataMap ->
                trackInfoByUri[uri.toString()] = metadataMap
                onMetadataAvailable?.invoke()
            },
            isMetadataParsed = { uri -> trackInfoByUri.containsKey(uri.toString()) }
        )
    }

    /**
     * Source for seek previews: the same headers and routing (SMB, TorBox) as playback,
     * but without the one-time M3U probe response and without metadata parsing.
     */
    fun createPreviewDataSource(mediaId: String): DataSource {
        val itemHeaders = requestHeaders(headersByMediaId[mediaId].orEmpty())
        return ResolvingDataSource.Factory(SmbRoutingDataSource.Factory(previewDataSourceFactory)) { dataSpec ->
            resolveTorBoxDataSpec(dataSpec).withAdditionalHeaders(itemHeaders)
        }.createDataSource()
    }

    // A preview nobody waits for any more must not hold its thread for the long timeouts of playback
    private val previewDataSourceFactory by lazy {
        DefaultDataSource.Factory(
            appContext,
            OkHttpDataSource.Factory(
                okHttpClient.newBuilder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
            )
        )
    }

    private val tsExtractorFlags = DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or
            DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM

    private val defaultExtractorsFactory = DefaultExtractorsFactory()
        .setTsExtractorFlags(tsExtractorFlags)
        .setTsExtractorTimestampSearchBytes(5000 * TsExtractor.TS_PACKET_SIZE)
        .setMp4ExtractorFlags(
            Mp4Extractor.FLAG_READ_WITHIN_GOP_SAMPLE_DEPENDENCIES or
                    Mp4Extractor.FLAG_READ_WITHIN_GOP_SAMPLE_DEPENDENCIES_H265
        )
        // Включаем поиск метаданных в начале каждого чанка для MKV
        .setMatroskaExtractorFlags(0)
        .setConstantBitrateSeekingEnabled(true)

    // Dolby Vision Profile 7 -> 8.1: режим выбирается в initializePlayer(), MKV/MP4 оборачиваются при создании
    @Volatile
    private var dvConversionMode = DvConversionMode.DISABLED

    // Опция "HDR10+" выключена: вырезаем динамические метаданные HDR10+ из видео (играет как HDR10)
    @Volatile
    private var stripHdr10Plus = false

    private val extractorsFactory = object : ExtractorsFactory {
        override fun createExtractors(): Array<Extractor> =
            wrapAviAudio(wrapHdr10Plus(wrapDovi(defaultExtractorsFactory.createExtractors())), canJump = false)

        override fun createExtractors(uri: android.net.Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
            canJump(uri, responseHeaders).let { canJump ->
                val extractors = defaultExtractorsFactory.createExtractors(uri, responseHeaders)
                for (i in extractors.indices) extractors[i] = SeekableExtractor.wrap(extractors[i], canJump)
                wrapAviAudio(wrapHdr10Plus(wrapDovi(extractors)), canJump)
            }.let { extractors ->
                val listener = keyframeListener(uri) ?: return@let extractors
                Array(extractors.size) { TapExtractor(extractors[it], listener) }
            }

        // Настройки субтитров и GOP передаем в исходную фабрику, иначе DefaultMediaSourceFactory их потеряет
        override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ExtractorsFactory =
            apply { defaultExtractorsFactory.experimentalSetTextTrackTranscodingEnabled(enabled) }

        override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory =
            apply { defaultExtractorsFactory.setSubtitleParserFactory(subtitleParserFactory) }

        override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecFlags: Int): ExtractorsFactory =
            apply { defaultExtractorsFactory.experimentalSetCodecsToParseWithinGopSampleDependencies(codecFlags) }
    }

    /** Без частичной загрузки сервер отдает файл только с начала, и каждый прыжок читал бы его целиком. */
    private fun canJump(uri: android.net.Uri, headers: Map<String, List<String>>): Boolean =
        uri.scheme?.startsWith("http", ignoreCase = true) != true || headers.any { (name, values) ->
            name.equals("Accept-Ranges", ignoreCase = true) && values.any { it.contains("bytes", ignoreCase = true) } ||
                name.equals("Content-Range", ignoreCase = true)
        }

    // Files of the device give previews without any network
    private fun keyframeListener(uri: android.net.Uri?): KeyframeListener? {
        if (uri == null || !settingsRepo.isSeekPreviewEnabled() || !SeekPreviewLogic.isOnline(uri.scheme)) return null
        return KeyframeListener({ onKeyframeLoaded?.invoke(uri, it) }, { isKeyframeWanted() })
    }

    private fun wrapDovi(extractors: Array<Extractor>): Array<Extractor> {
        val mode = dvConversionMode
        if (mode == DvConversionMode.DISABLED) return extractors
        return Array(extractors.size) { i ->
            when (extractors[i].underlyingImplementation) {
                is MatroskaExtractor, is Mp4Extractor, is FragmentedMp4Extractor -> DoviExtractorWrapper(extractors[i], mode)
                else -> extractors[i]
            }
        }
    }

    private fun wrapAviAudio(extractors: Array<Extractor>, canJump: Boolean): Array<Extractor> =
        Array(extractors.size) { i ->
            if (extractors[i].underlyingImplementation is AviExtractor) {
                AviAudioReframingExtractorWrapper(LenientAviExtractor(canJump))
            } else {
                extractors[i]
            }
        }

    private fun wrapHdr10Plus(extractors: Array<Extractor>): Array<Extractor> {
        if (!stripHdr10Plus) return extractors
        return Array(extractors.size) { i ->
            when (extractors[i].underlyingImplementation) {
                is MatroskaExtractor, is Mp4Extractor, is FragmentedMp4Extractor, is TsExtractor ->
                    Hdr10PlusExtractorWrapper(extractors[i])
                else -> extractors[i]
            }
        }
    }

    private val loadErrorHandlingPolicy = object : DefaultLoadErrorHandlingPolicy() {
        override fun getMinimumLoadableRetryCount(dataType: Int): Int = 5
    }

    /**
     * dav1d и FFmpeg (MPEG-4) рисуют в Surface сами (ANativeWindow, подключение CPU) и не отключаются от него, пока жив этот Surface:
     * MediaCodec к нему уже не подключится (SurfaceUtils err -22). Сбрасывает тот, кто выдал Surface заново.
     */
    var surfaceHeldBySoftwareDecoder = false
    private var softwareVideoDecoder = false
    private val failedVideoDecoders = mutableSetOf<String>()
    private var currentMapDvToHevc = false

    fun clearFailedVideoDecoders() {
        failedVideoDecoders.clear()
    }

    /**
     * Исключает декодер, упавший в ходе декодирования, если для этого формата остается хотя бы один другой MediaCodec.
     */
    fun excludeFailedVideoDecoder(codecName: String?, format: Format?): Boolean {
        val rawMime = format?.sampleMimeType ?: return false
        val mime = if (currentMapDvToHevc && rawMime == MimeTypes.VIDEO_DOLBY_VISION &&
            DolbyVisionLogic.canPlayAsHevc(format.codecs)
        ) {
            MimeTypes.VIDEO_H265
        } else {
            rawMime
        }
        val available = try {
            MediaCodecUtil.getDecoderInfos(mime, false, false).map { it.name }
        } catch (_: MediaCodecUtil.DecoderQueryException) {
            emptyList()
        } + if (Mpeg4VideoRenderer.supports(mime)) listOf(Mpeg4VideoDecoder.NAME) else emptyList()
        if (!TrackLogic.canExcludeFailedDecoder(codecName, available, failedVideoDecoders)) return false
        failedVideoDecoders.add(codecName!!)
        return true
    }

    fun initializePlayer() {
        if (exoPlayer != null) {
            releasePlayer(isFinalRelease = false, saveState = true)
        }

        // === Кастомный MediaCodecSelector для Dolby Vision Fallback ===
        val dvMode = settingsRepo.getDvMode()
        val dvSupported by lazy { isDolbyVisionSupported() }
        // Конвертация нужна только при DV экране и декодере, иначе режим ведет себя как "Авто"
        val dvConvert = dvMode == SettingsRepository.DV_MODE_CONVERT && dvSupported && DoviBridge.isAvailable()
        dvConversionMode = if (dvConvert) DvConversionMode.DV81 else DvConversionMode.DISABLED
        Log.i("PlayerManager", "DV mode=$dvMode, P7->8.1 conversion=$dvConvert")
        stripHdr10Plus = !settingsRepo.isHdr10PlusEnabled()
        val mapDvToHevc = when (dvMode) {
            SettingsRepository.DV_MODE_ALWAYS -> true
            SettingsRepository.DV_MODE_AUTO, SettingsRepository.DV_MODE_CONVERT -> !dvSupported
            else -> false
        }
        currentMapDvToHevc = mapDvToHevc
        val mediaCodecSelector = if (mapDvToHevc) {
            MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                var finalMimeType = mimeType

                // Если плеер запрашивает декодер для Dolby Vision...
                if (MimeTypes.VIDEO_DOLBY_VISION == mimeType) {
                    // ...мы "обманываем" его и говорим системе искать декодер для HEVC.
                    Log.i("PlayerManager", "DV Fallback: Intercepted DV request, substituting with HEVC.")
                    finalMimeType = MimeTypes.VIDEO_H265
                }

                // Запрашиваем у системы декодеры для (возможно) подмененного MIME-типа.
                try {
                    MediaCodecUtil.getDecoderInfos(
                        finalMimeType,
                        requiresSecureDecoder,
                        requiresTunnelingDecoder
                    )
                } catch (e: MediaCodecUtil.DecoderQueryException) {
                    Log.e("PlayerManager", "Failed to query decoders for $finalMimeType", e)
                    emptyList()
                }
            }
        } else {
            MediaCodecSelector.DEFAULT
        }

        val trackSelector = DefaultTrackSelector(appContext)
        val parametersBuilder = trackSelector.buildUponParameters()
            .setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
            .setTunnelingEnabled(settingsRepo.isTunnelingEnabled() && !tunnelingDisabledForSession)
            // Разрешаем плееру игнорировать битые дорожки
            .setExceedRendererCapabilitiesIfNecessary(true)
            .setAllowMultipleAdaptiveSelections(true)

        // Audio Language
        val audioPref = settingsRepo.getPreferredAudioLang()
        when (audioPref) {
            SettingsRepository.TRACK_DEFAULT -> parametersBuilder.setPreferredAudioLanguages()
            SettingsRepository.TRACK_DEVICE -> parametersBuilder.setPreferredAudioLanguages(*getDeviceLanguages())
            else -> parametersBuilder.setPreferredAudioLanguage(audioPref)
        }

        // Subtitle Language & CaptioningManager
        val captioningManager = appContext.getSystemService(Context.CAPTIONING_SERVICE) as? CaptioningManager
        if (captioningManager == null || !captioningManager.isEnabled) {
            parametersBuilder.setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
        }

        val subPref = settingsRepo.getPreferredSubLang()
        if (subPref == SettingsRepository.TRACK_DEVICE && captioningManager?.locale != null) {
            parametersBuilder.setPreferredTextLanguage(captioningManager.locale?.toLanguageTag())
        } else {
            when (subPref) {
                SettingsRepository.TRACK_DEFAULT -> parametersBuilder.setPreferredTextLanguages()
                SettingsRepository.TRACK_DEVICE -> parametersBuilder.setPreferredTextLanguages(*getDeviceLanguages())
                else -> parametersBuilder.setPreferredTextLanguage(subPref)
            }
        }

        trackSelector.setParameters(parametersBuilder)

        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            init {
                setMediaCodecSelector(mediaCodecSelector)
            }

            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: ArrayList<Renderer>
            ) {
                val start = out.size
                // Приоритет встроенного AV1 (dav1d) - своя настройка видео, общий режим фабрики не используется
                super.buildVideoRenderers(
                    context, settingsRepo.getVideoDecoderPriority(), mediaCodecSelector, enableDecoderFallback,
                    eventHandler, eventListener, allowedVideoJoiningTimeMs, out
                )
                // dav1d: стандартный рендерер держит в работе только 2 кадра, а у 1-плиточного AV1
                // (обычные релизы) потоки параллелятся именно между кадрами. 4 кадра заметно быстрее
                // на слабых ТВ-боксах (подход Just+ Player). Буферы растут вместе с конвейером
                for (i in start until out.size) {
                    if (out[i] is Libdav1dVideoRenderer) {
                        // При отставании рендерер облегчает декодирование (настройка "AV1: облегчать")
                        val renderer = Av1LightRenderer(
                            allowedVideoJoiningTimeMs, eventHandler, eventListener,
                            DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
                            Libdav1dVideoRenderer.THREAD_COUNT_DECODER_DEFAULT,
                            DAV1D_MAX_FRAME_DELAY, DAV1D_INPUT_BUFFERS, DAV1D_OUTPUT_BUFFERS,
                            settingsRepo.isAv1ReliefEnabled()
                        )
                        av1Renderer = renderer
                        out[i] = renderer
                    }
                }
                // Стандартный рендерер заменяем своим с теми же параметрами (как в DefaultRenderersFactory):
                // подмена DV на HEVC только для профилей с совместимым слоем HEVC и пересоздание декодера
                // HiSilicon при смене поверхности (иначе зеленый экран после настроек), см. PlayerVideoRenderer
                out.add(
                    Mpeg4VideoRenderer(
                        allowedVideoJoiningTimeMs, eventHandler, eventListener,
                        DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY
                    )
                )
                val index = (start until out.size).firstOrNull { out[it] is MediaCodecVideoRenderer } ?: return
                out[index] = PlayerVideoRenderer(
                    MediaCodecVideoRenderer.Builder(context)
                        .setCodecAdapterFactory(getCodecAdapterFactory())
                        .setMediaCodecSelector(mediaCodecSelector)
                        .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                        .setEnableDecoderFallback(enableDecoderFallback)
                        .setEventHandler(eventHandler)
                        .setEventListener(eventListener)
                        .setMaxDroppedFramesToNotify(DefaultRenderersFactory.MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY),
                    mapDvToHevc,
                    settingsRepo.getSpeedFps(),
                    failedVideoDecoders,
                    settingsRepo
                )
            }

            override fun buildTextRenderers(
                context: Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>
            ) {
                // Several text renderers: the first one shows the main subtitles, the rest extra ones (MultiTextTrackSelector)
                val merger = CueMerger(output, TEXT_RENDERER_COUNT)
                repeat(TEXT_RENDERER_COUNT) { slot ->
                    val start = out.size
                    super.buildTextRenderers(context, merger.slot(slot), outputLooper, extensionRendererMode, out)
                    for (i in start until out.size) {
                        out[i] = DelayedTextRenderer(out[i]).also {
                            it.delayUs = subtitleDelayMs * 1000L
                            textRenderers.add(it)
                        }
                    }
                }
            }

            // Default sink with custom output provider: in-place passthrough recovery after AudioTrack
            // death (AFR) and the Android 6-7 32-bit AudioTrackThread busy-spin workaround.
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean
            ): AudioSink? =
                DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                    .setAudioOutputProvider(
                        DirectAudioRecoveryProvider.wrap(
                            context = appContext,
                            createDelegate = { AudioTrackWakeFix.defaultProvider(context) },
                            onLog = { msg -> debugLog?.logEvent("DirectAudioRecovery: $msg") }
                        ).also { directAudioRecoveryProviders.add(it) }
                    )
                    .build()

            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink, // <-- Стандартный Sink от ExoPlayer
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>
            ) {
                // Ручные настройки (экспертный режим) или профиль аудиосистемы (простой). Профилю нужно знать,
                // во что перекодировать: AC3, если выход его принимает, иначе E-AC3
                val canEncode = AudioOutputCapabilities.isEncoderAvailable
                val outputFormats = if (settingsRepo.isAudioExpertMode() || !canEncode) emptySet()
                    else AudioOutputCapabilities.passthroughFormats(appContext, iec = false)
                val config = settingsRepo.getAudioConfig(
                    canAc3 = canEncode && AudioPassthroughLogic.AC3 in outputFormats,
                    canEac3 = canEncode && AudioPassthroughLogic.EAC3 in outputFormats
                )
                val bitstreamAllowed = !bitstreamDisabledForSession
                val passthrough = bitstreamAllowed && config.passthrough
                val passthroughFormats = config.passthroughFormats
                val transcode = if (bitstreamAllowed) config.transcode else SettingsRepository.AUDIO_TRANSCODE_OFF
                val channelsSetting = config.outputChannels
                val mixParams = config.mixParams
                val upmix = config.upmix
                // LFE из других каналов - часть апмикса
                val generateLfe = config.generateLfe
                // Смена скорости при битстриме: на время ускорения звук декодируется (SpeedDecodeSink), на 1x снова
                // проброс. Только с встроенным декодером: без него DTS на части устройств декодировать нечем
                // (тогда работает вопрос о выключении проброса)
                val speedDecode = passthrough && config.decoderPriority != DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                speedDecodeActive = speedDecode
                // Многоканальный PCM проходит не по всякому выходу: на время ускорения звук сводится в стерео
                val speedMixer = if (speedDecode && settingsRepo.getSpeedChannelsMode() == SettingsRepository.SPEED_CHANNELS_STEREO)
                    SpeedStereoMixer(mixParams) { requestedSpeed } else null
                // Проброс выключен на сеанс (вопрос при смене скорости): звук сводится в стерео. Многоканальный PCM
                // по оптике и ARC не проходит, а ради ускоренного просмотра стерео достаточно
                val maxPcmChannels = if (bitstreamDisabledForSession) 2 else 8
                // "Как в источнике" не расширяется, апмикс работает только с выбранной раскладкой
                val pcmMixing = channelsSetting != AudioMixerLogic.CHANNELS_SOURCE ||
                    mixParams != AudioMixerLogic.STANDARD_PARAMS || maxPcmChannels < 8

                // Микшер PCM: свой Sink с процессором, иначе стандартный. Битстрим идет мимо процессоров
                val baseSink = if (pcmMixing) {
                    // Ограничиваем аудиобуффер, чтобы не упасть по памяти
                    val bufferSizeProvider = DefaultAudioSink.AudioTrackBufferSizeProvider {
                            minSize, encoding, outputMode, pcmFrameSize, sampleRate, bitrate, speed ->

                        // Получаем стандартный размер, рассчитанный ExoPlayer
                        val standardSize = DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT
                            .getBufferSizeInBytes(
                                minSize,
                                encoding,
                                outputMode,
                                pcmFrameSize,
                                sampleRate,
                                bitrate,
                                speed
                            )

                        // 256КБ должно хватить; потолок - целое число кадров, иначе AudioTrack отклонит буфер
                        AudioBufferLogic.capToWholeFrames(standardSize, pcmFrameSize)
                    }

                    val sinkBuilder = DefaultAudioSink.Builder(appContext)
                        .setEnableAudioOutputPlaybackParameters(true)
                        .setEnableFloatOutput(false) // Важно для стабильности Downmix на старых чипах
                        .setAudioOutputProvider(
                            DirectAudioRecoveryProvider.wrap(
                                context = appContext,
                                createDelegate = {
                                    AudioTrackWakeFix.wrap(
                                        AudioTrackAudioOutputProvider.Builder(appContext)
                                            .setAudioTrackBufferSizeProvider(bufferSizeProvider)
                                            .build()
                                    )
                                },
                                onLog = { msg -> debugLog?.logEvent("DirectAudioRecovery: $msg") }
                            ).also { directAudioRecoveryProviders.add(it) }
                        ) // Ограничиваем аудиобуффер, чтобы не упасть по памяти

                    val mixingProcessor = ChannelMixingAudioProcessor()
                    AudioMixerLogic.createMatrices(mixParams, channelsSetting, maxPcmChannels, upmix, generateLfe)
                        .forEach { matrix -> mixingProcessor.putChannelMixingMatrix(matrix) }

                    // Созданный LFE - через ФНЧ 120 Гц после микшера, в конце мягкий ограничитель
                    // (усиление голоса и уровень даунмикса могут перегрузить канал)
                    // Микшер считает во float (без обрезки), ограничитель возвращает 16 бит
                    // Сведение в стерео на ускорении - после микшера, перед ограничителем
                    val processors = buildList<AudioProcessor> {
                        add(SoftLimitAudioProcessor.ToFloat())
                        if (generateLfe) {
                            val probe = LfeLowPassAudioProcessor.Probe()
                            add(probe)
                            add(mixingProcessor)
                            add(LfeLowPassAudioProcessor(probe, channelsSetting, maxPcmChannels))
                        } else {
                            add(mixingProcessor)
                        }
                        speedMixer?.let { add(it) }
                        add(SoftLimitAudioProcessor())
                    }.toTypedArray()
                    sinkBuilder.setAudioProcessorChain(
                        DefaultAudioSink.DefaultAudioProcessorChain(*processors)
                    )

                    sinkBuilder.build()
                } else if (speedMixer != null) {
                    // Standard sink with stereo downmix during speed-up, in-place passthrough recovery,
                    // and the Android 6-7 32-bit AudioTrackThread busy-spin workaround.
                    DefaultAudioSink.Builder(appContext)
                        .setAudioProcessors(arrayOf<AudioProcessor>(speedMixer))
                        .setAudioOutputProvider(
                            DirectAudioRecoveryProvider.wrap(
                                context = appContext,
                                createDelegate = { AudioTrackWakeFix.defaultProvider(context) },
                                onLog = { msg -> debugLog?.logEvent("DirectAudioRecovery: $msg") }
                            ).also { directAudioRecoveryProviders.add(it) }
                        )
                        .build()
                } else {
                    audioSink
                }
                // DTS-HD MA и TrueHD через несущую IEC 61937 - часть проброса
                val iec = if (passthrough && config.hdAudioIec) IecCarrierOutput.wrap(appContext, baseSink) { requestedSpeed } else null
                iecSink = iec
                // Декодированный звук -> AC3/E-AC3 для проброса, тем же микшером. Снаружи микшера PCM:
                // берет звук до его процессоров
                val transcoder = if (transcode != SettingsRepository.AUDIO_TRANSCODE_OFF) {
                    TranscodingAudioSink(
                        iec ?: baseSink,
                        TranscodingAudioSink.Config(
                            eac3 = transcode == SettingsRepository.AUDIO_TRANSCODE_EAC3,
                            channelsSetting = channelsSetting,
                            mixParams = mixParams,
                            upmix = upmix,
                            generateLfe = generateLfe
                        ),
                        // На ускоренном звуке кодировщик уступает PCM: закодированный битстрим не ускорить
                        if (speedDecode) ({ requestedSpeed }) else null
                    )
                } else null
                transcodingSink = transcoder
                // Снаружи всего - выбор, какой сжатый звук пробрасывать; остальное декодируется
                val policy = { format: Format ->
                    AudioPassthroughLogic.isAllowed(format.sampleMimeType, passthrough, passthroughFormats)
                }
                passthroughPolicy = if (passthrough) policy else null
                val policySink = PassthroughPolicySink(transcoder ?: iec ?: baseSink, policy)
                // Decode bitstream to PCM while speed != 1x, return to passthrough at 1x
                val speedSink = if (speedDecode) SpeedDecodeSink(policySink, { requestedSpeed }, iec, transcoder) else policySink
                val finalSink = DelayedAudioSink(speedSink).also {
                    it.delayUs = audioDelayMs * 1000L
                    audioSinks.add(it)
                }

                // Проброс не зависит от приоритета декодеров: первым стоит рендерер без декодеров,
                // он берет только то, что выход примет как есть
                if (passthrough) {
                    out.add(
                        MediaCodecAudioRenderer(
                            context, MediaCodecSelector { _, _, _ -> emptyList() }, false,
                            eventHandler, eventListener, finalSink
                        )
                    )
                }

                // Приоритет встроенного FFmpeg - своя настройка аудио: кто декодирует то, что не пробрасывается
                super.buildAudioRenderers(
                    context,
                    config.decoderPriority,
                    mediaCodecSelector,
                    enableDecoderFallback,
                    finalSink,
                    eventHandler,
                    eventListener,
                    out
                )
            }
        }.apply {
            // Режим для остальных рендереров; видео и аудио берут свои настройки в build*Renderers
            setExtensionRendererMode(settingsRepo.getVideoDecoderPriority())
            setEnableDecoderFallback(true) // Разрешаем софтовый декодер
        }

        // Объем буфера из настроек применяется только к сетевому видео,
        // локальные файлы и режим "Авто" буферизуются с прежними параметрами
        val networkBufferMB = settingsRepo.getTargetBufferCorrectMB()
        networkBufferBytes = if (networkBufferMB > 0) {
            (networkBufferMB * 1024 * 1024).coerceAtMost(NetworkBufferLoadControl.maxBufferBytesForHeap())
        } else {
            C.LENGTH_UNSET
        }
        // Окно загрузки торрента - тот же объем (на диске, поэтому без ограничения кучей)
        TorrentEngine.windowBytes = if (networkBufferMB > 0) networkBufferMB * 1024L * 1024 else TorrentLogic.DEFAULT_WINDOW_BYTES
        val loadControl = NetworkBufferLoadControl.create(networkBufferMB)
        bufferAllocator = loadControl.bufferAllocator

        // Build Player
        val multiTextSelector = MultiTextTrackSelector(trackSelector) { extraTextTracks }
        textTrackSelector = multiTextSelector
        val player = ExoPlayer.Builder(appContext, renderersFactory)
            .setTrackSelector(multiTextSelector)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(appContext, extractorsFactory)
                    .setDataSourceFactory(createParsingDataSourceFactory())
                    .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            )
            .build()

        // Audio Attributes
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        player.setAudioAttributes(audioAttributes, true)

        // Skip Silence
        if (settingsRepo.isSkipSilenceEnabled()) {
            player.skipSilenceEnabled = true
        }

        // Handle Noisy
        player.setHandleAudioBecomingNoisy(true)
        audioRouteWatcher.start()

        // Seek Parameters
        player.setSeekBackIncrementMs(15000)
        player.setSeekForwardIncrementMs(15000)

        // --- LoudnessEnhancer ---
        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                initLoudnessEnhancer(audioSessionId)
            }

            override fun onMediaItemTransition(mediaItem: Media3MediaItem?, reason: Int) {
                // Новое видео снова может идти через несущую, даже если прошлое не подошло
                iecSink?.beginMediaItem()
            }
        })
        if (player.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
            initLoudnessEnhancer(player.audioSessionId)
        }

        playerListener?.let { player.addListener(it) }

        // --- MediaSession ---
        if (player.canAdvertiseSession()) {
            try {
                // ID уникален в процессе: при открытии файла из другого приложения новый экран плеера создает
                // сессию раньше, чем старый освободит свою, и одинаковый ID ("") дал бы IllegalStateException
                val sessionPlayer = object : ForwardingPlayer(player) {
                    // Скорость от внешнего контроллера - тоже выбор пользователя, Sink'и должны о нем знать
                    override fun setPlaybackSpeed(speed: Float) {
                        requestedSpeed = speed
                        super.setPlaybackSpeed(speed)
                    }

                    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
                        requestedSpeed = playbackParameters.speed
                        super.setPlaybackParameters(playbackParameters)
                    }

                    override fun stop() {
                        onStopRequested?.invoke() ?: super.stop()
                    }
                }
                mediaSession = MediaSession.Builder(appContext, sessionPlayer)
                    .setId("dddplayer-${sessionCounter.incrementAndGet()}")
                    .build()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }

        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                softwareVideoDecoder = decoderName.contains("dav1d") || decoderName == Mpeg4VideoDecoder.NAME
            }

            // Not at decoder init: a software decoder that never draws would get a new surface and a retry forever
            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                if (softwareVideoDecoder) surfaceHeldBySoftwareDecoder = true
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                audioDecoderActive = true
            }

            override fun onAudioDecoderReleased(eventTime: AnalyticsListener.EventTime, decoderName: String) {
                audioDecoderActive = false
            }

            override fun onVideoInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: androidx.media3.exoplayer.DecoderReuseEvaluation?
            ) {
                onVideoFormatChanged?.invoke(format)
            }

            override fun onAudioTrackInitialized(
                eventTime: AnalyticsListener.EventTime,
                config: AudioSink.AudioTrackConfig
            ) {
                // config.encoding говорит нам, в каком формате данные идут на железо.
                // Если это PCM (16-bit, Float), значит плеер декодировал звук.
                // Если это AC3, DTS и т.д., значит работает Passthrough.
                // Несущая IEC 61937 учитывается как PCM 16 бит, поэтому спрашиваем и ее
                activeAudioTrackCount++
                isDirectAudioOutput = !Util.isEncodingLinearPcm(config.encoding) || iecSink?.isCarrierActive == true
                if (isDirectAudioOutput) sawDirectAudio = true
                // На несущей AudioTrack видит PCM 16 бит 7.1, а на ресивер уходит TrueHD или DTS-HD как есть
                // Бейдж: дорожка > маршрут ("проброс", "AC3 5.1" при перекодировании, "PCM 2.0")
                val passthroughLabel = appContext.getString(R.string.audio_route_passthrough)
                val carrierCodec = iecSink?.carrierCodecLabel
                if (carrierCodec != null) {
                    onAudioOutputFormatChanged?.invoke("$passthroughLabel (IEC 61937)")
                } else if (!Util.isEncodingLinearPcm(config.encoding) && transcodingSink?.isTranscoding != true) {
                    onAudioOutputFormatChanged?.invoke(passthroughLabel)
                } else {
                    val encodingName = MediaFormatHelper.getAudioCodecName(config.encoding)
                    val channelStr = MediaFormatHelper.getChannelConfigString(config.channelConfig)
                    onAudioOutputFormatChanged?.invoke("$encodingName $channelStr")
                }
                // Туннелирование касается видео (кадры идут прямо в аппаратный вывод), показывается у видео
                onTunnelingChanged?.invoke(config.tunneling)
            }

            override fun onAudioTrackReleased(
                eventTime: AnalyticsListener.EventTime,
                config: AudioSink.AudioTrackConfig
            ) {
                activeAudioTrackCount = (activeAudioTrackCount - 1).coerceAtLeast(0)
                if (activeAudioTrackCount == 0) isDirectAudioOutput = false
            }

            // Для диагностики пропадающего звука: плеер приглушен потерей аудиофокуса (звонок, другое приложение)
            override fun onPlaybackSuppressionReasonChanged(
                eventTime: AnalyticsListener.EventTime,
                playbackSuppressionReason: Int
            ) {
                Log.i("PlayerManager", "Playback suppression reason: $playbackSuppressionReason")
            }
        })

        // Журнал воспроизведения в файл (настройка для разработчика)
        if (settingsRepo.isPlaybackLogEnabled()) {
            val priority = when (settingsRepo.getVideoDecoderPriority()) {
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF -> "только системные"
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON -> "HW+ (системные, потом dav1d)"
                else -> "SW+ (сначала dav1d)"
            }
            debugLog = PlaybackDebugLog(
                appContext, player,
                "Декодер видео (AV1): $priority; AV1: облегчать: ${settingsRepo.isAv1ReliefEnabled()}; туннелирование ${settingsRepo.isTunnelingEnabled()}"
            ) { av1Renderer }.also { it.start() }
        }

        this.exoPlayer = player
        this.audioOverlay = AudioOverlay(appContext, player, okHttpClient)
        if (currentMediaItems.isNotEmpty()) {
            val sources = buildMediaSources(currentMediaItems)
            player.setMediaSources(sources, currentWindowIndex, currentPosition)
            player.playWhenReady = playWhenReady
            player.prepare()
        }

        onPlayerCreated?.invoke(player)
    }

    /**
     * Dolby Vision можно выводить как есть: есть системный DV декодер и экран сообщает о поддержке DV.
     * Иначе (режим "Авто") видео играет базовым слоем HEVC.
     */
    @Suppress("DEPRECATION")
    private fun isDolbyVisionSupported(): Boolean {
        val hasDecoder = try {
            MediaCodecUtil.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false).isNotEmpty()
        } catch (e: MediaCodecUtil.DecoderQueryException) {
            false
        }
        if (!hasDecoder || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false

        val display = (appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return false
        val hdrTypes = display.hdrCapabilities?.supportedHdrTypes?.toMutableSet() ?: mutableSetOf()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            hdrTypes.addAll(display.mode.supportedHdrTypes.toList())
        }
        val supported = Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in hdrTypes
        Log.i("PlayerManager", "Dolby Vision: decoder=true, display=$supported")
        return supported
    }

    private fun buildMediaSources(exoItems: List<Media3MediaItem>): List<MediaSource> {
        // Передаем false вторым параметром. Это заставит плеер скачать первый .ts файл
        // и проанализировать его структуру, вместо того чтобы гадать по пустому m3u8.
        val hlsExtractorFactory = DefaultHlsExtractorFactory(tsExtractorFlags, false)

        // Фабрики по набору заголовков: обычно он один на весь плейлист
        val dataSourceFactories = HashMap<Map<String, String>, ParsingDataSourceFactory>()
        val defaultFactories = HashMap<Map<String, String>, DefaultMediaSourceFactory>()
        val subtitleParserFactory = DefaultSubtitleParserFactory()

        return exoItems.map { exoItem ->
            val headers = headersByMediaId[exoItem.mediaId].orEmpty()
            val uriStr = exoItem.localConfiguration?.uri?.toString() ?: ""
            val mimeType = resolvedTypeFor(uriStr)
                ?: exoItem.localConfiguration?.mimeType
                ?: MediaFormatHelper.getVideoMimeType(uriStr.toUri())
            val keyframeListener = keyframeListener(exoItem.localConfiguration?.uri)
            val dataSourceFactory = dataSourceFactories.getOrPut(headers) { createParsingDataSourceFactory(headers) }
            // Фабрика HLS своя у каждого элемента: кадры для превью помечаются его адресом
            val chunkedSource = when {
                mimeType == MimeTypes.APPLICATION_M3U8 -> HlsMediaSource.Factory(dataSourceFactory)
                    .setExtractorFactory(keyframeListener?.let { TapHlsExtractorFactory(hlsExtractorFactory, it) } ?: hlsExtractorFactory)
                    .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                    .createMediaSource(exoItem)
                mimeType == MimeTypes.APPLICATION_MPD && keyframeListener != null -> DashMediaSource.Factory(
                    DefaultDashChunkSource.Factory(TapChunkExtractorFactory(BundledChunkExtractor.Factory(), keyframeListener), dataSourceFactory, 1),
                    dataSourceFactory
                )
                    .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                    .createMediaSource(exoItem)
                else -> null
            }

            if (chunkedSource != null) {
                // HlsMediaSource.Factory, в отличие от DefaultMediaSourceFactory, не подключает внешние
                // субтитры из MediaItem: добавляем их сами, как это делает DefaultMediaSourceFactory
                val subSources = exoItem.localConfiguration?.subtitleConfigurations.orEmpty().mapNotNull { sub ->
                    val format = Format.Builder()
                        .setSampleMimeType(sub.mimeType)
                        .setLanguage(sub.language)
                        .setSelectionFlags(sub.selectionFlags)
                        .setRoleFlags(sub.roleFlags)
                        .setLabel(sub.label)
                        .setId(sub.id)
                        .build()
                    // Формат, который ExoPlayer не умеет разбирать, пропускаем
                    if (!subtitleParserFactory.supportsFormat(format)) return@mapNotNull null
                    ProgressiveMediaSource.Factory(dataSourceFactory, ExtractorsFactory {
                        arrayOf<Extractor>(SubtitleExtractor(subtitleParserFactory.create(format), format))
                    })
                        // Без этого видео ждало бы субтитры и падало вместе с ними
                        .lazySingleTrack(
                            format.buildUpon().setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setCodecs(format.sampleMimeType)
                                .setCueReplacementBehavior(subtitleParserFactory.getCueReplacementBehavior(format)).build()
                        )
                        .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                        .createMediaSource(Media3MediaItem.fromUri(sub.uri))
                }
                if (subSources.isEmpty()) chunkedSource
                else MergingMediaSource(chunkedSource, *subSources.toTypedArray())
            } else {
                defaultFactories.getOrPut(headers) {
                    DefaultMediaSourceFactory(appContext, extractorsFactory)
                        .setDataSourceFactory(dataSourceFactory)
                        .setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
                }.createMediaSource(exoItem)
            }
        }
    }

    private fun initLoudnessEnhancer(audioSessionId: Int) {
        try {
            loudnessEnhancer?.release()
            val boost = settingsRepo.getLoudnessBoost()
            if (boost > 0) {
                loudnessEnhancer = LoudnessEnhancer(audioSessionId)
                loudnessEnhancer?.setTargetGain(boost)
                loudnessEnhancer?.enabled = true
            } else {
                loudnessEnhancer = null
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Применяет настройки, которые не требуют пересоздания плеера.
     */
    fun applyLiveSettings() {
        val player = exoPlayer ?: return
        updateTrackSelectionParameters()
        player.skipSilenceEnabled = settingsRepo.isSkipSilenceEnabled()
        if (player.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
            initLoudnessEnhancer(player.audioSessionId)
        }
    }

    fun updateTrackSelectionParameters() {
        val player = exoPlayer ?: return
        val audioPref = settingsRepo.getPreferredAudioLang()
        val subPref = settingsRepo.getPreferredSubLang()

        val builder = player.trackSelectionParameters.buildUpon()

        when (audioPref) {
            SettingsRepository.TRACK_DEFAULT -> builder.setPreferredAudioLanguages()
            SettingsRepository.TRACK_DEVICE -> builder.setPreferredAudioLanguages(*getDeviceLanguages())
            else -> builder.setPreferredAudioLanguage(audioPref)
        }

        when (subPref) {
            SettingsRepository.TRACK_DEFAULT -> builder.setPreferredTextLanguages()
            SettingsRepository.TRACK_DEVICE -> builder.setPreferredTextLanguages(*getDeviceLanguages())
            else -> builder.setPreferredTextLanguage(subPref)
        }

        player.trackSelectionParameters = builder.build()
    }

    private fun getDeviceLanguages(): Array<String> {
        val locales = LocaleListCompat.getAdjustedDefault()
        val languages = mutableListOf<String>()
        for (i in 0 until locales.size()) {
            locales.get(i)?.language?.let { languages.add(it) }
        }
        return languages.toTypedArray()
    }

    fun getResolvedMimeType(uri: android.net.Uri): String? = resolvedTypeFor(uri.toString())

    // Тип запоминается по URL из OkHttp: он может быть перекодирован (кириллица, пробелы, "|")
    private fun resolvedTypeFor(url: String): String? =
        resolvedMediaTypes[url] ?: url.toHttpUrlOrNull()?.toString()?.let { resolvedMediaTypes[it] }

    /**
     * Если передана одна ссылка на .m3u/.m3u8, проверяет, не плейлист ли это (IPTV/список файлов).
     *
     * Ссылка скачивается один раз. Плейлист M3U разбирается в список элементов. HLS (любой тег #EXT-X-)
     * и прочее остаются как есть, а уже скачанный ответ отдается плееру без повторного запроса.
     *
     * @return список элементов M3U или null, если это не M3U плейлист.
     */
    suspend fun expandM3u(items: List<MediaItem>, force: Boolean = false): List<MediaItem>? = withContext(Dispatchers.IO) {
        prefetchStore.clear()
        val item = items.singleOrNull() ?: return@withContext null
        if (!force && !isM3uCandidate(item.uri)) return@withContext null

        try {
            val scheme = item.uri.scheme?.lowercase()
            val content = if (scheme == "http" || scheme == "https") {
                fetchForProbe(item)
            } else {
                appContext.contentResolver.openInputStream(item.uri)?.use { input ->
                    readLimited(input)?.toString(Charsets.UTF_8)
                }
            } ?: return@withContext null

            if (M3uParser.isPlaylist(content)) {
                M3uParser.parse(content, item.uri, item.headers).ifEmpty { null }
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w("PlayerManager", "M3U probe failed: ${e.message}")
            null
        }
    }

    /** Одна ссылка magnet: или файл .torrent - ее нужно раскрыть в видео раздачи. */
    fun isTorrentCandidate(items: List<MediaItem>): Boolean {
        val item = items.singleOrNull() ?: return false
        // content:// от файлового менеджера часто без имени .torrent в пути, тогда по MIME
        val mime = if (item.uri.scheme == "content") {
            runCatching { appContext.contentResolver.getType(item.uri) }.getOrNull()
        } else null
        return TorrentLogic.isTorrentLink(item.uri, item.filename ?: item.title, mime)
    }

    /**
     * Resolves `torbox://<torrentId>/<fileId>/<name>` to a temporary TorBox CDN URL on demand.
     */
    private fun resolveTorBoxDataSpec(dataSpec: DataSpec): DataSpec {
        val ref = TorBoxLogic.parseUri(dataSpec.uri) ?: return dataSpec
        val apiKey = settingsRepo.getTorBoxApiKey()
        if (apiKey.isBlank()) {
            throw IOException(appContext.getString(R.string.torbox_error_no_api_key))
        }
        val directUrl = TorBoxClient.requestDownloadUrl(apiKey, ref.torrentId, ref.fileId)
        return dataSpec.withUri(directUrl.toUri())
    }

    /** Result of expanding a magnet link or `.torrent` file into playable video items. */
    sealed class TorrentExpansion {
        data class Local(val items: List<MediaItem>, val hash: String) : TorrentExpansion()
        data class TorBox(val items: List<MediaItem>, val torrentId: Int, val name: String) : TorrentExpansion()
        data class Error(val message: String) : TorrentExpansion()
    }

    /**
     * Expands a magnet link or `.torrent` file into a video playlist.
     * Routes through TorBox when enabled and configured, otherwise uses the built-in libtorrent engine.
     */
    suspend fun expandTorrent(
        item: MediaItem,
        onStatus: ((String) -> Unit)? = null
    ): TorrentExpansion? = withContext(Dispatchers.IO) {
        if (settingsRepo.shouldUseTorBoxForTorrents()) {
            return@withContext expandTorrentViaTorBox(item, onStatus)
        }
        expandTorrentLocally(item)
    }

    private fun expandTorrentLocally(item: MediaItem): TorrentExpansion? {
        torrentOpenError = null
        return try {
            val (hash, info) = if (item.uri.scheme.equals("magnet", ignoreCase = true)) {
                TorrentEngine.openMagnet(item.uri.toString())
            } else {
                val info = readTorrentFile(item)?.let { TorrentInfo(it) } ?: return null
                TorrentEngine.openTorrent(info) to info
            }
            val storage = info.files()
            val paths = (0 until storage.numFiles()).map { storage.filePath(it) }
            // .torrent from content:// cannot be reopened after restart: store magnet by hash
            val scheme = item.uri.scheme?.lowercase()
            val historyUri = if (scheme == "magnet" || scheme == "http" || scheme == "https") item.uri.toString()
            else TorrentLogic.magnetForHash(hash)
            item.posterUri?.toString()?.let { settingsRepo.recordTorrentPoster(hash, it) }
                ?: fetchTorrentPoster(hash, paths, (0 until storage.numFiles()).map { storage.fileSize(it) })
            settingsRepo.recordTorrentHistory(TorrentHistoryEntry(hash, info.name(), historyUri))
            val indices = TorrentLogic.videoFileIndices(paths)
            val names = indices.map { storage.fileName(it) }
            val titles = TorrentLogic.videoTitles(item.title, names, appContext.getString(R.string.video_default_title))
            val items = indices.mapIndexed { i, index ->
                val name = names[i]
                MediaItem(
                    uri = TorrentLogic.buildUri(hash, index, name),
                    title = titles[i],
                    filename = name,
                    posterUri = item.posterUri
                )
            }
            if (items.isEmpty()) null else TorrentExpansion.Local(items, hash)
        } catch (e: Exception) {
            Log.w("PlayerManager", "Torrent open failed: ${e.message}")
            torrentOpenError = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            null
        } catch (e: LinkageError) {
            // Native libtorrent4j failed to load on older Android: report cleanly instead of crashing
            Log.e("PlayerManager", "Torrent engine failed to load", e)
            torrentEngineFailed = true
            null
        }
    }

    /** No poster from the app: a poster image shipped in the torrent becomes one, downloaded in the background. */
    private fun fetchTorrentPoster(hash: String, paths: List<String>, sizes: List<Long>) {
        if (settingsRepo.getTorrentPoster(hash).isNotBlank()) return
        val index = TorrentLogic.posterFileIndex(paths, sizes)
        // Else a cover attached to the first MKV (mkvmerge's cover.jpg)
        val mkv = if (index == null) TorrentLogic.videoFileIndices(paths).firstOrNull()?.takeIf { paths[it].endsWith(".mkv", true) } else null
        if (index == null && mkv == null) return
        thread(isDaemon = true, name = "torrent-poster") {
            try {
                val (bytes, ext) = if (index != null) {
                    (TorrentEngine.readSmallFile(hash, index, TORRENT_POSTER_TIMEOUT_MS) ?: return@thread) to
                        paths[index].substringAfterLast('.').lowercase().replace("tbn", "jpg")
                } else {
                    TorrentEngine.readFile(hash, mkv!!, TORRENT_POSTER_TIMEOUT_MS) { size, read ->
                        val cover = MkvCover.find(size, read)?.takeIf { it.length <= TorrentLogic.MAX_POSTER_BYTES }
                        cover?.let { read(it.offset, it.length.toInt()) to (it.mime.substringAfter('/').replace("jpeg", "jpg")) }
                    } ?: return@thread
                }
                // shortcut: cached, so clearing the cache loses it (the row shows the icon); reopening fetches it again
                val dir = File(appContext.cacheDir, "torrent_posters").apply { mkdirs() }
                val file = File(dir, "$hash.$ext")
                file.writeBytes(bytes)
                settingsRepo.recordTorrentPoster(hash, Uri.fromFile(file).toString())
            } catch (e: Exception) {
                Log.w("PlayerManager", "Torrent poster not fetched: ${e.message}")
            }
        }
    }

    private suspend fun expandTorrentViaTorBox(
        item: MediaItem,
        onStatus: ((String) -> Unit)?
    ): TorrentExpansion {
        val apiKey = settingsRepo.getTorBoxApiKey()
        if (apiKey.isBlank()) {
            return TorrentExpansion.Error(appContext.getString(R.string.torbox_error_no_api_key))
        }
        return try {
            onStatus?.invoke(appContext.getString(R.string.torbox_status_connecting))
            val isMagnet = item.uri.scheme.equals("magnet", ignoreCase = true)
            var torrent: TorBoxTorrent? = null
            var torrentId: Int? = null
            var hash: String? = null

            if (isMagnet) {
                val magnetUri = item.uri.toString()
                hash = TorBoxLogic.extractMagnetInfoHash(magnetUri)
                if (hash != null) {
                    torrent = TorBoxClient.listTorrents(apiKey, bypassCache = true)
                        .firstOrNull { it.hash.equals(hash, ignoreCase = true) }
                    torrentId = torrent?.id
                }
                if (torrent == null) {
                    onStatus?.invoke(appContext.getString(R.string.torbox_status_adding))
                    try {
                        val created = TorBoxClient.createTorrentFromMagnet(apiKey, magnetUri)
                        torrentId = created.torrentId
                        hash = created.hash ?: hash
                    } catch (e: TorBoxApiException) {
                        if (TorBoxLogic.isDuplicateTorrentError(e) && hash != null) {
                            torrent = TorBoxClient.listTorrents(apiKey, bypassCache = true)
                                .firstOrNull { it.hash.equals(hash, ignoreCase = true) }
                            torrentId = torrent?.id
                        } else {
                            throw e
                        }
                    }
                }
            } else {
                val bytes = readTorrentFile(item)
                    ?: return TorrentExpansion.Error(appContext.getString(R.string.torbox_error_read_torrent))
                onStatus?.invoke(appContext.getString(R.string.torbox_status_adding))
                val fileName = item.filename ?: item.title ?: "torrent.torrent"
                try {
                    val created = TorBoxClient.createTorrentFromBytes(apiKey, bytes, fileName)
                    torrentId = created.torrentId
                    hash = created.hash
                } catch (e: TorBoxApiException) {
                    if (TorBoxLogic.isDuplicateTorrentError(e)) {
                        hash = try {
                            TorrentInfo(bytes).infoHash().toHex().lowercase()
                        } catch (_: Throwable) {
                            null
                        }
                        if (hash != null) {
                            torrent = TorBoxClient.listTorrents(apiKey, bypassCache = true)
                                .firstOrNull { it.hash.equals(hash, ignoreCase = true) }
                            torrentId = torrent?.id
                        }
                    }
                    if (torrent == null && torrentId == null) throw e
                }
            }

            // Wait for TorBox to populate files and finish caching/downloading (up to 60s)
            val maxPolls = 30
            for (attempt in 0..maxPolls) {
                if (torrent == null || !torrent.isReady || torrent.files.isEmpty()) {
                    torrent = when {
                        torrentId != null -> TorBoxClient.getTorrent(apiKey, torrentId, bypassCache = true)
                        hash != null -> TorBoxClient.listTorrents(apiKey, bypassCache = true)
                            .firstOrNull { it.hash.equals(hash, ignoreCase = true) }
                        else -> null
                    }
                    if (torrent != null) torrentId = torrent.id
                }
                if (torrent != null && torrent.isReady && torrent.files.isNotEmpty()) break
                if (attempt < maxPolls) {
                    val statusMsg = if (torrent != null && torrent.progressPercent > 0) {
                        appContext.getString(R.string.torbox_status_downloading, torrent.progressPercent)
                    } else {
                        appContext.getString(R.string.torbox_status_preparing)
                    }
                    onStatus?.invoke(statusMsg)
                    delay(2000L)
                }
            }

            val resolved = torrent
                ?: return TorrentExpansion.Error(appContext.getString(R.string.torbox_error_not_found))
            item.posterUri?.toString()?.let { settingsRepo.recordTorrentPoster(resolved.hash.ifBlank { hash.orEmpty() }, it) }
            if (!resolved.isReady) {
                return TorrentExpansion.Error(
                    appContext.getString(R.string.torbox_status_added_downloading, resolved.progressPercent)
                )
            }
            val videos = resolved.videoFiles()
            if (videos.isEmpty()) {
                return TorrentExpansion.Error(appContext.getString(R.string.torbox_no_videos))
            }
            val titles = TorrentLogic.videoTitles(item.title, videos.map { it.displayName }, appContext.getString(R.string.video_default_title))
            val mediaItems = videos.mapIndexed { i, file ->
                val subs = TorBoxLogic.subtitlesFor(file, resolved.files).map { sub ->
                    SubtitleItem(
                        uri = TorBoxLogic.buildUri(resolved.id, sub.id, sub.displayName),
                        name = sub.displayName,
                        filename = sub.displayName
                    )
                }
                MediaItem(
                    uri = TorBoxLogic.buildUri(resolved.id, file.id, file.displayName),
                    title = titles[i],
                    filename = file.displayName,
                    posterUri = item.posterUri,
                    subtitles = subs
                )
            }
            TorrentExpansion.TorBox(mediaItems, resolved.id, resolved.name)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("PlayerManager", "TorBox torrent open failed: ${e.message}")
            val message = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            TorrentExpansion.Error(appContext.getString(R.string.torbox_error, message))
        }
    }

    /** A lazy playlist item's magnet, opened on its own: the item's file replaces the magnet's uri. */
    sealed class LazyResolution {
        data class Ready(val item: MediaItem, val torrent: TorrentExpansion) : LazyResolution()
        data class Failed(val message: String?) : LazyResolution()
    }

    /**
     * Opens one magnet of a lazy torrent playlist and picks its file ([TorrentLogic.pickFile]: `so`, then the item's
     * filename, then the first video). Keeps the item's own title, poster, headers and the rest; only uri and,
     * when the torrent knows them, subtitles change.
     */
    suspend fun resolveLazyTorrentItem(
        item: MediaItem, isWanted: () -> Boolean, onStatus: (String?) -> Unit
    ): LazyResolution {
        val viaTorBox = settingsRepo.shouldUseTorBoxForTorrents()
        // A local open is a blocking call that cannot be cancelled: let it finish, then close what it opened if nobody wants it
        val expansion = if (viaTorBox) expandTorrent(item, onStatus)
        else withContext(kotlinx.coroutines.NonCancellable) { expandTorrent(item, onStatus) }
        if (expansion is TorrentExpansion.Local && !isWanted()) {
            closeLocalTorrent(expansion.hash)
            throw kotlinx.coroutines.CancellationException("Lazy torrent item dropped")
        }
        val files = when (expansion) {
            is TorrentExpansion.Local -> expansion.items
            is TorrentExpansion.TorBox -> expansion.items
            is TorrentExpansion.Error -> return LazyResolution.Failed(expansion.message)
            null -> return LazyResolution.Failed(
                if (torrentEngineFailed) appContext.getString(R.string.torrent_engine_failed)
                else torrentOpenError ?: appContext.getString(R.string.torbox_no_videos)
            )
        }
        val indices = files.map { f ->
            TorrentLogic.parseUri(f.uri)?.fileIndex ?: TorBoxLogic.parseUri(f.uri)?.fileId
        }
        val so = TorrentLogic.magnetFileIndex(item.uri.toString())
        // pickFile already falls back to the filename when `so` matches no file id (TorBox ids may differ)
        val pick = TorrentLogic.pickFile(indices, files.map { it.filename }, so, item.filename)
        val file = files.getOrNull(pick) ?: return LazyResolution.Failed(null)
        return LazyResolution.Ready(
            item.copy(uri = file.uri, subtitles = item.subtitles.ifEmpty { file.subtitles }, filename = item.filename ?: file.filename),
            expansion
        )
    }

    fun closeLocalTorrent(hash: String) {
        kotlin.concurrent.thread(name = "TorrentClose") { TorrentEngine.close(hash) }
    }

    /** Торрент-движок не загрузился на этом устройстве. */
    @Volatile var torrentEngineFailed = false

    /** The built-in engine's own message from the last failed open (null: it opened but found no video). */
    @Volatile private var torrentOpenError: String? = null
        private set

    private fun readTorrentFile(item: MediaItem): ByteArray? {
        val scheme = item.uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            val builder = Request.Builder().url(item.uri.toString())
            requestHeaders(item.headers).forEach { (k, v) -> builder.header(k, v) }
            return okHttpClient.newCall(builder.build()).execute().use { response ->
                if (response.isSuccessful) readLimited(response.body.byteStream()) else null
            }
        }
        return appContext.contentResolver.openInputStream(item.uri)?.use { readLimited(it) }
    }

    /** Одна ссылка на .m3u/.m3u8 - ее нужно проверить на плейлист M3U. */
    fun isM3uCandidate(items: List<MediaItem>): Boolean {
        val item = items.singleOrNull() ?: return false
        return isM3uCandidate(item.uri)
    }

    private fun isM3uCandidate(uri: android.net.Uri): Boolean {
        val path = uri.path?.lowercase() ?: return false
        return path.endsWith(".m3u") || path.endsWith(".m3u8")
    }

    /**
     * Скачивает ссылку для проверки. Если это не плейлист M3U, сохраняет ответ для плеера.
     * @return текст ответа или null (не текст / ошибка / слишком большой).
     */
    private fun fetchForProbe(item: MediaItem): String? {
        val uriString = item.uri.toString()
        val requestBuilder = Request.Builder().url(uriString)
        item.headers.forEach { (k, v) -> requestBuilder.header(k, v) }
        if (item.headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            requestBuilder.header("User-Agent", USER_AGENT)
        }

        okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) return null
            // Видео/аудио по ссылке .m3u - не плейлист, плеер откроет его сам (audio/x-mpegurl - плейлист)
            if (M3uParser.isMediaContentType(response.header("Content-Type"))) return null
            val contentLength = response.body.contentLength()
            if (contentLength > MAX_PROBE_BYTES) return null

            val data = readLimited(response.body.byteStream()) ?: return null
            val text = data.toString(Charsets.UTF_8)

            if (!M3uParser.isPlaylist(text)) {
                // HLS и прочее: отдаем плееру уже скачанный ответ
                prefetchStore.put(
                    uriString,
                    PrefetchedResponse(data, response.request.url.toString().toUri(), response.headers.toMultimap())
                )
                if (text.contains("#EXT-X-")) {
                    probedMediaTypes[uriString] = MimeTypes.APPLICATION_M3U8
                }
            }
            return text
        }
    }

    private fun readLimited(input: InputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            total += count
            if (total > MAX_PROBE_BYTES) return null
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun buildExoItem(item: MediaItem): Media3MediaItem {
        val subConfigs = item.subtitles.map { sub ->
            Media3MediaItem.SubtitleConfiguration.Builder(sub.uri)
                .setMimeType(sub.mimeType)
                .setLanguage("ext")
                .setLabel(sub.name ?: sub.filename)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
        }

        val metadata = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtworkUri(item.posterUri)
            .build()

        // Даем плееру больше времени на "переваривание" битых кадров,
        // отодвигая точку воспроизведения дальше от края трансляции.
        val liveConfig = Media3MediaItem.LiveConfiguration.Builder()
            .setTargetOffsetMs(15000) // увеличили до 15 сек
            .setMaxOffsetMs(30000)    // Максимальное отставание
            .setMaxPlaybackSpeed(1.05f) // Разрешаем ускоряться до 1.05x чтобы догнать поток
            .build()

        return Media3MediaItem.Builder()
            .setMediaId(item.uuid)
            .setUri(item.uri)
//            .setMimeType(mimeType)
            .setMediaMetadata(metadata)
            .setSubtitleConfigurations(subConfigs)
            .setLiveConfiguration(liveConfig)
            .build()
    }

    /**
     * Перезагружает плейлист с измененными элементами (например, добавлены субтитры) с той же позиции.
     */
    fun reloadPlaylistItems(items: List<MediaItem>, index: Int, positionMs: Long) {
        headersByMediaId = items.associate { it.uuid to it.headers }
        audioOverlay?.setItems(items)
        reloadMediaItems(items.map { buildExoItem(it) }, index, positionMs)
    }

    fun loadPlaylist(items: List<MediaItem>, startIndex: Int, startPosMs: Long = 0) {
        trackInfoByUri.clear()
        resolvedMediaTypes.clear() // Очищаем кэш типов при новой загрузке
        resolvedMediaTypes.putAll(probedMediaTypes)
        probedMediaTypes.clear()

        val safeStartIndex = if (items.isEmpty()) 0 else startIndex.coerceIn(0, items.lastIndex)
        headersByMediaId = items.associate { it.uuid to it.headers }
        audioOverlay?.setItems(items)

        val exoItems = items.map { buildExoItem(it) }

        currentMediaItems = exoItems
        currentWindowIndex = safeStartIndex
        currentPosition = if (startPosMs <= 0L) C.TIME_UNSET else startPosMs
        playWhenReady = true
        // Новый плейлист снова может идти через несущую, даже если прошлое видео не подошло
        iecSink?.beginMediaItem()

        if (exoPlayer == null) {
            initializePlayer()
        } else {
            val sources = buildMediaSources(exoItems)
            exoPlayer?.setMediaSources(sources, safeStartIndex, currentPosition)
            exoPlayer?.playWhenReady = true
            exoPlayer?.prepare()
        }
    }

    /**
     * Перезагружает плейлист в текущий плеер (восстановление после ошибки).
     * Источники собираются через [buildMediaSources], чтобы сохранить
     * кастомные экстракторы и ParsingDataSource.
     * Пауза сохраняется (playWhenReady не меняется): соединение может оборваться, пока видео на паузе,
     * и восстановление не должно само запускать воспроизведение.
     */
    fun reloadMediaItems(items: List<Media3MediaItem>, index: Int, positionMs: Long) {
        val player = exoPlayer ?: return
        currentMediaItems = items
        currentWindowIndex = index
        currentPosition = positionMs
        player.setMediaSources(buildMediaSources(items), index, positionMs)
        player.prepare()
    }

    /**
     * Пересоздает аудиовыход, как "Выкл" и обратно в меню дорожек: новый AudioTrack заново выбирает маршрут
     * (A2DP вместо гарнитурного режима). Включение откладываем: два изменения параметров подряд плеер
     * объединил бы и ничего не пересоздал. Звук, выключенный пользователем, не трогаем.
     */
    private fun refreshAudioOutput(reason: String) {
        val player = exoPlayer ?: return
        val params = player.trackSelectionParameters
        if (C.TRACK_TYPE_AUDIO in params.disabledTrackTypes) return
        Log.i("PlayerManager", "Refreshing audio output: $reason")
        player.trackSelectionParameters = params.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        audioRefreshHandler.postDelayed({
            val current = exoPlayer ?: return@postDelayed
            current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                .build()
        }, AUDIO_REFRESH_DELAY_MS)
    }

    /**
     * Экран сменил режим (AFR), HDMI согласовался заново. Битстрим-выход, открытый до этого, на части
     * устройств после смены режима молчит (issue #42): пересоздаем его. Декодированный PCM не трогаем.
     */
    fun refreshDirectAudioOutput(reason: String) {
        if (isDirectAudioOutput) refreshAudioOutput(reason)
    }

    fun releasePlayer(isFinalRelease: Boolean = false, saveState: Boolean = true) {
        activeAudioTrackCount = 0
        isDirectAudioOutput = false
        audioDecoderActive = false
        sawDirectAudio = false
        audioRouteWatcher.stop()
        audioRefreshHandler.removeCallbacksAndMessages(null)
        exoPlayer?.let { player ->
            if (saveState) {
                currentWindowIndex = player.currentMediaItemIndex
                currentPosition = player.currentPosition
                playWhenReady = player.playWhenReady
            }
            playerListener?.let { player.removeListener(it) }
            debugLog?.finish()
            debugLog = null
            player.release()
        }
        mediaSession?.release()
        mediaSession = null
        audioOverlay?.release()
        audioOverlay = null
        loudnessEnhancer?.release()
        loudnessEnhancer = null
        exoPlayer = null
        audioSinks.clear()
        textRenderers.clear()
        textTrackSelector = null
        directAudioRecoveryProviders.clear()

        // Зануляем коллбеки ТОЛЬКО если это полное уничтожение плеера (выход из приложения),
        // чтобы не сломать "горячую перезагрузку" при смене настроек.
        if (isFinalRelease) {
            playerListener = null
            onMetadataAvailable = null
            onPlayerCreated = null
            onVideoFormatChanged = null
            onAudioOutputFormatChanged = null
            onTunnelingChanged = null
            onStopRequested = null
            iecSink = null
        }
    }

    /** Метаданные дорожек текущего видео (вызывать из главного потока). */
    fun getTrackMetadata(): Map<Int, UnifiedMetadataReader.TrackInfo> {
        val uri = exoPlayer?.currentMediaItem?.localConfiguration?.uri ?: return emptyMap()
        return trackInfoByUri[uri.toString()].orEmpty()
    }

    /**
     * Заполненность буфера (0-100) по объему, если для текущего сетевого видео задан размер в МБ.
     * null - режим "Авто" или локальный файл: процент считается по времени, как раньше.
     */
    fun getNetworkBufferFillPercent(): Int? {
        val player = exoPlayer ?: return null
        val allocator = bufferAllocator ?: return null
        if (networkBufferBytes == C.LENGTH_UNSET) return null
        val scheme = player.currentMediaItem?.localConfiguration?.uri?.scheme
        if (scheme.isNullOrEmpty() || scheme in DefaultLoadControl.LOCAL_PLAYBACK_SCHEMES) return null
        return ((allocator.totalBytesAllocated * 100L) / networkBufferBytes).toInt().coerceIn(0, 100)
    }

    fun togglePlayPause() {
        val player = exoPlayer ?: return
        // Ориентируемся на playWhenReady, а не на isPlaying: во время буферизации
        // isPlaying == false, но пользователь ожидает именно паузу.
        val state = player.playbackState
        if (player.playWhenReady && state != Player.STATE_ENDED && state != Player.STATE_IDLE) {
            player.pause()
        } else {
            when (state) {
                Player.STATE_ENDED -> player.seekToDefaultPosition()
                Player.STATE_IDLE -> player.prepare()
            }
            player.play()
        }
    }

    fun seekForward() {
        exoPlayer?.let {
            val target = it.currentPosition + it.seekForwardIncrement
            // Для потоков с неизвестной длительностью duration == C.TIME_UNSET,
            // а seekTo(C.TIME_UNSET) означает переход в начало.
            val duration = it.duration
            it.seekTo(if (duration != C.TIME_UNSET) target.coerceAtMost(duration) else target)
        }
    }

    fun seekBack() {
        exoPlayer?.let { it.seekTo((it.currentPosition - it.seekBackIncrement).coerceAtLeast(0)) }
    }
}