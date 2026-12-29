# Playback (`player/`)

## PlayerManager

`PlayerManager` owns the ExoPlayer instance. Only `PlayerViewModel` talks to it.

- `initializePlayer()` builds the player from the current settings:
  - `MediaCodecSelector`: a request for a Dolby Vision decoder is replaced with HEVC according to `dv_mode` — always, never or
    "auto" (if there is no DV decoder or the display does not report DV support, `isDolbyVisionSupported`);
    the selector sees only the MIME type, so when substituting, the video renderer is replaced with `DolbyVisionVideoRenderer`:
    for profiles without a compatible HEVC layer (5, 9, 10, see `DolbyVisionLogic`) it uses the normal decoder selection;
  - `dv_mode` = 3: `ExtractorsFactory` wraps MKV/MP4 in `DoviExtractorWrapper`. For `dvhe.07` the RPU
    is converted to 8.1 (libdovi, mode 2, like Kodi's `convertdovi`), the EL layer is dropped, and the format
    becomes `dvhe.08`. Profiles 5/8 pass through unchanged (in the log `DoviConvertTrack: DV ...: native`).
    The native part (`libdovi_bridge.so`: the `DoviBridge` JNI bridge and the static libdovi from quietvoid/dovi_tool)
    is built by the separate `dovi` module into `app/libs/lib-dovi-release.aar` (`./gradlew -Pdovi=true
    :dovi:assembleRelease`, see `app/libs/README.md`). Without the AAR `DoviBridge.isAvailable()` = false: the item
    is hidden in settings, and a saved `dv_mode` = 3 works as "auto";
  - `hdr10plus_enabled` = false (#10, like Kodi): MKV/MP4/fMP4/TS are wrapped in `Hdr10PlusExtractorWrapper`,
    video tracks go through `Hdr10PlusStrippingTrackOutput`. `Hdr10PlusStripper` removes ITU-T T.35 HDR10+
    (country 0xB5, provider 0x003C, application 4): in HEVC — prefix SEI messages (a mixed SEI is rebuilt),
    in AV1 — metadata OBUs; for VP9 from MKV the additional sample data is dropped. Only the
    start of a frame up to the first slice is scanned. T.35 Dolby Vision is left alone. HLS and DASH are not processed;
  - `DefaultTrackSelector`: tunneling, preferred audio and subtitle languages (`""` — default,
    `device` — system languages), `exceedRendererCapabilitiesIfNecessary`. Whether tunneling really turned on
    is visible in `AudioTrackConfig.tunneling` (`onAudioTrackInitialized`): then the video badge in the info panel has `↳`.
    The audio badge shows the track and the output format (`AC3 5.1 > AC3 5.1` — passthrough, `> PCM` — the player decodes);
  - `DefaultRenderersFactory`: priority of extension decoders separately for video (`video_decoder_priority`, AV1) and audio
    (`audio_decoder_priority`, ffmpeg) — passed to `buildVideoRenderers`/`buildAudioRenderers`,
    `enableDecoderFallback`. MPEG-4 Part 2 (XviD/DivX) uses the hardware decoder, and without one, or when it fails, the built-in FFmpeg (`Mpeg4VideoRenderer`): Android's software decoder knows only Simple Profile and is skipped. dav1d runs as `Av1LightRenderer` (relief, see `av1_relief`); its ready-frame queue is sized by `Av1OutputBuffers`: a quarter of the heap divided by the frame size, 6 to 16 frames, so short heavy scenes do not stutter. On 32-bit Android 6–7 every `AudioTrack` gets a position notification period (`AudioTrackWakeFix`): otherwise the system AudioTrack thread overflows its wait time and spins a whole core during playback. With `stereo_downmix` a custom `DefaultAudioSink` is attached with
    `ChannelMixingAudioProcessor` (matrices from `AudioMixerLogic`) and an audio buffer of at most 256 KB
    so as not to run out of memory. Without downmix the standard sink is used, and passthrough works;
  - `hd_audio_iec`: the selected sink is wrapped in `IecCarrierSink` (`IecCarrierOutput.wrap`). DTS-HD MA and
    TrueHD are packed into IEC 61937 (`DtsHdIecPacker`, `TrueHdMatPacker`, a port from plezy, byte-for-byte identical to FFmpeg)
    and go through a separate `DefaultAudioSink` without processors with an `AudioTrack` in `ENCODING_IEC61937`
    192 kHz/7.1. Everything else goes as before. Why: Fire OS accepts raw `ENCODING_DTS_HD`, but passes
    only the DTS core (and silence on some receivers), and raw TrueHD is not passed everywhere. Downmix does not
    affect the bitstream, as with AC3/DTS passthrough. The carrier is not used with tunneling, with a speed other than 1.0x,
    with 44.1 kHz family rates, and if the HDMI route does not accept IEC 61937 192 kHz/7.1. If the route accepts the carrier
    but it is unavailable right now, TrueHD and DTS-HD are decoded (the raw stream is silent there); with no carrier on the
    route (Android < 10, no IEC 61937) — the old path, as with the option off. A track labeled A_DTS
    (MKV) is checked by its first block: without an HD part it goes to the regular sink (we offer it the carrier only
    if the regular sink accepts DTS directly; the error of such a switch arrives as `InitializationException`).
  - Speed change with a bitstream needs no prompt and no player restart (`SpeedDecodeSink`): while the speed chosen by
    the user (`PlayerManager.requestedSpeed`, not the clock speed: live `LivePlaybackSpeedControl` drifts around 1x)
    is not 1x, the outer sink refuses the bitstream and reports `onAudioCapabilitiesChanged`, so the audio is decoded
    (FFmpeg) and sped up; at 1x it returns to passthrough. `TranscodingAudioSink` and the IEC carrier yield to PCM the
    same way. With `speed_channels_mode` = stereo (default) `SpeedStereoMixer` downmixes to stereo while sped up,
    since multichannel PCM does not pass over optical or ARC. Without a built-in decoder ("device decoders only")
    `SpeedDecodeSink` is not used and the old prompt turns passthrough off for the session (`bitstreamDisabledForSession`).
    With the carrier the audio badge shows `TrueHD (IEC 61937)` / `DTS-HD (IEC 61937)` (`carrierCodecLabel`).
    The stream mismatch latch is reset in `loadPlaylist` and on `onMediaItemTransition`;
  - `NetworkBufferLoadControl` (see below);
  - `LoudnessEnhancer` by `audioSessionId` (`loudness_boost`), `skipSilence`, seek step 15 s.
- `loadPlaylist(items, startIndex, startPosMs)` turns `MediaItem` into `Media3MediaItem`
  (`mediaId = uuid`, metadata, external subtitles, `LiveConfiguration`: target offset 15 s,
  max 30 s, speed-up to 1.05x) and calls `setMediaSources`.
- `buildMediaSources` picks the HLS factory if the type is `application/x-mpegURL`. The type is determined
  by the OkHttp interceptor from Content-Type or extension after redirects, by the M3U probe, or by extension.
  For everything else `DefaultMediaSourceFactory` is used. Both factories work through `ParsingDataSource`.
- `reloadMediaItems` reloads the sources from a position when recovering from an error.
- `releasePlayer(isFinalRelease, saveState)`: with `saveState` the index and position
  needed for a hot restart are remembered.
- `applyLiveSettings()` applies settings that do not need a restart: tracks, skip silence, volume.

### Network

- One `OkHttpClient`: redirects, connection retry, 60 s timeouts (120 s for reading).
- **TLS trust-all and `hostnameVerifier { true }` are intentional.** On old Android the root
  certificates are outdated, and opening the video matters more than verifying the certificate. Do not change this.
- An application interceptor records the HLS, DASH or SmoothStreaming MIME type by Content-Type and the final URL
  in `resolvedMediaTypes`. This way the right factory is chosen after a redirect on reload.
- The HTTP headers of an item (`MediaItem.headers` from the Intent `headers` or from M3U `#EXTVLCOPT`/`#EXTHTTP`)
  are bound to the item itself: `buildMediaSources` takes them by `mediaId` (`headersByMediaId`), and the source
  factory of that item (`createParsingDataSourceFactory(headers)`, `ResolvingDataSource`) adds them
  to every request: the HLS playlist, segments, subtitles, metadata reading. We do not switch them globally on `onMediaItemTransition`:
  the player starts loading the next item earlier. The default User-Agent is
  `App.USER_AGENT`, only if the source did not set its own (`requestHeaders`). We do not call `setUserAgent` on
  `OkHttpDataSource.Factory`: it adds User-Agent as a second header on top of the given one, and the server answers 403.

### DataSource chain

```
ParsingDataSource → PrefetchingDataSource → DefaultDataSource (file/content/asset) → OkHttpDataSource
```

- **`PrefetchingDataSource` / `PrefetchStore`.** If the response was already downloaded by the M3U probe and turned out not to be M3U
  (for example, HLS), it is handed to the player without a repeated request. The response is single-use and lives 30 s. `getUri()`
  returns the URI after redirects so that relative paths in HLS resolve correctly.
  This matters for links with one-time tokens.
- **`ParsingDataSource`** copies the first bytes through `TeeDataSource` into a pipe (64 KB, at most 50 MB)
  and parses MKV/MP4 metadata in a separate coroutine (`UnifiedMetadataReader`: track names and languages
  that ExoPlayer does not provide). Each session has its own pipes, so a repeated `open` does not break the previous one.

### Extractors

- TS: HDMV DTS, non-IDR keyframes, detect access units, ignore splice info, extended timestamp
  search. This is needed for broken IPTV streams. HLS uses the same flags (`DefaultHlsExtractorFactory`).
- MP4: `FLAG_READ_WITHIN_GOP_SAMPLE_DEPENDENCIES(_H265)`. Seeking is enabled for CBR.
- `DefaultLoadErrorHandlingPolicy`: at least 5 load retries.

## Buffer: NetworkBufferLoadControl

A subclass of `DefaultLoadControl` that calls its protected constructor.

| Mode | Network | Local files |
|:---|:---|:---|
| "Auto" (`target_buffer_mb = -1`) | 15–50 s by time (the old parameters) | 15–50 s |
| N MB | target size N MB, the time limit is removed | 15–50 s (default) |

- Playback starts after 0.5 s of buffer, after a rebuffer — after 5 s.
- In any mode the size is limited by `maxBufferBytesForHeap()`: reserve = `clamp(heap / 2, 64 MB, 160 MB)`,
  buffer = `heap − reserve`, but at least 16 MB. Examples: heap 100 MB → 36 MB, 192 → 96, 512 → 352, 1024 → 864.
  Without this, 4K remuxes crashed with `OutOfMemoryError` on TVs with a small heap.
- `prioritizeTimeOverSizeThresholds = false` in all modes: time must not inflate the buffer beyond the size.
- The options in settings (`getTargetBufferOptions`) are filtered by the same limit. If the saved value
  is no longer available, `getTargetBufferCorrectMB()` returns "Auto".
- The audio buffer with downmix is limited to 256 KB, and this limit stays.
- The fill percentage for the UI is returned by `getNetworkBufferFillPercent()`. Where it is shown is set by
  `buffer_display_mode`: off, in the panel or next to the clock (single clock and info panel).

## Error recovery (`PlayerViewModel.tryRecoverFromError`)

- `HlsPlaylistTracker.PlaylistStuckException`: for live the player jumps to the live edge, for VOD — to the current position,
  then `prepare()` again.
- IO errors (`IO_UNSPECIFIED`, `NETWORK_CONNECTION_FAILED/TIMEOUT`) are retried up to 3 times from the current position
  via `reloadMediaItems`. While the reload runs, `isRecoveringFromError = true`, and a transition to the same
  item does not reset the counter and settings.
- `PARSING_CONTAINER_UNSUPPORTED` (HLS or DASH is hidden behind the link): if the interceptor learned the real type,
  the problem item gets the MIME type, and the playlist is reloaded.
- Video renderer error: the video track is disabled, the sound keeps playing (`videoDisabledError`
  and a toast). On a switch to another item the video is enabled back.
- Audio renderer error: audio is turned off, a toast suggests choosing another track.
- The error screen shows the code, message and cause chain (`PlaybackErrorLogic.causeLines`), a long press
  copies the details. For an IO error when reading via another app's provider (`content://`) a
  hint is added: such apps often serve the file without seeking.

## AFR and FPS

- `utils/afr/*` switches the display mode to the video's frame rate (optionally the resolution too).
  There is 23.976/29.97 correction, rate doubling, skipping 24 Hz, a pause on switching and skipping short videos.
- `RuntimeFpsDetector` measures FPS from rendering if the container has none.
- The AFR pause resumes only its own pause: a video paused by the user or by the resume dialog is not started.
- After a mode switch HDMI renegotiates, and on some devices a bitstream output opened before it stays silent.
  When the display has actually switched (`AutoFrameRateListener.onModeApplied`) it is reopened
  (`PlayerManager.refreshDirectAudioOutput`); decoded PCM is untouched. If the output died or fell back to PCM
  instead, `DirectAudioRecoveryProvider` probes and restores passthrough in place.

## Updates

Each time the player or its settings open, `UpdateManager` asks `https://github.com/EdemBey/dddplayer/releases/latest`
where it leads: the tag of the latest release. Only for a newer one it reads
`https://api.github.com/repos/EdemBey/dddplayer/releases` (60 requests an hour per IP address),
downloads the APK and starts the installation (`REQUEST_INSTALL_PACKAGES`, `FileProvider`).
The player tells about a new version once: one found earlier as soon as it opens, one found now when the control panel is shown, not over the film.


## Chapters

Media3 does not expose container chapters, so the player reads them itself:

- `logic/ChapterParser` — parsing Matroska (`Chapters`/`ChapterAtom`) and MP4 (`chpl`), navigating via `SeekHead` and restoring double-encoded titles;
- `player/ChapterLoader` — a range request for the first 6 MB (or reading a local file), then `SeekHead`, and if it is absent — walking the top-level elements skipping the payload by size; cached by URL;
- `PlayerViewModel.chapters` — the list is loaded asynchronously on start and on playlist item change;
- a "Chapters" item appears in the main menu, navigation is done via `seekTo`.

`Chapters` is not always in the first megabytes: in some releases it sits after the clusters (for example, at the 50th MB). `SeekHead` gives the exact offset, and the fallback walk repeats the behavior of a full EBML parser.

The parser is covered by unit tests (`ChapterParserTest`): nested `ChapterAtom`, `SeekHead` beyond the window, a secondary `SeekHead`, a walk without `SeekHead`, mojibake and MP4 `chpl`.

## Seek previews

Option `seek_preview`, off by default. `PlayerUiController.onSeekTarget` reports the target while the seek overlay is shown
(remote, swipe, dragging the seek bar). `SeekPreviewLoader` collects small frames, `SeekPreviewStrip` draws them as a film strip above
the progress bar. The playing video is not touched until the seek is finished.

- Three looks (`seek_preview_style`): a single frame and a frame with two neighbours stay in place and change without moving, the film strip
  slides. While a button is held a still frame changes 3 times a second at most; if the needed one is not there yet, the old one is dimmed for
  0.4 s and then goes away (`HeldPicture`).
- One tile is one seek step, at least 5 s. A tile shows the nearest keyframe; if that frame belongs to a neighbour (the video has no keyframe of
  its own there), the tile is dimmed. A frame that is not loaded is only a small time without a tile; without any frames
  the strip shrinks to a thin line.
- `seekToPreviewed`: playback goes on from the keyframe in the middle of the strip, not from the exact target, so the first picture is the one
  that was on the tile.
- Online video (`http`, `https`, TorBox, torrents) without further options gives only frames of what the player has loaded for itself:
  `KeyframeTap` stands between the extractor and the buffer (files, HLS, DASH) and copies the keyframes, `PreviewGrid` gives them to the tiles.
  No requests to the server. Everything watched and the buffer ahead have them.
  The pictures are kept apart from the buffer (up to 200) and stay after a seek, a change of quality and leaving the player.
- `seek_preview_online`, off by default: frames of the whole video are loaded separately, as for files of the device and SMB. While the strip is
  open only what is on the screen, from the target to the edges, 2 pieces at a time; passed frames are dropped even in the middle of a download.
  While playing, one frame at a time with pauses: first every 32nd frame, then every 16th and so on. A long film gets rarer frames, about one in
  a minute or so.
- `seek_preview_alloha`, off by default, only for Alloha (`/play.m3u8` of LampaX's local server): it blocks a viewer who takes pieces from all
  over the episode, so `seek_preview_online` does not apply to it. 0.7 s after the user stops, the target and 3 tiles after it are loaded one by
  one, by requests without a range, like the player's own. Any error ends the loading. With the remote such a seek waits for OK,
  as with `seek_confirm`: otherwise it would come before the frames. `SeekPreviewLogic.loading` chooses the way.
- Fast seeking zooms the strip out: every other tile is squeezed out between its neighbours (`SeekPreviewLogic.zoom`, `stride`). Those that stay
  are the ones loaded first.
- `KeyframeDecoder`: one `MediaCodec` for all the frames. A software decoder is preferred: on Amlogic a second hardware one next to the playing
  video was followed by sound out of sync. A hardware one is used only for what software cannot do (10-bit HEVC), only while the strip is open.
- Sources (`PreviewSource`) go through the player's headers, SMB and TorBox:
  - `HlsPreviewSource`, `DashPreviewSource`: the quality being played for HLS (a server may give access to one at a time), the lightest one for
    DASH. For fragmented MP4 `FragmentKeyframes` reads the table of the segment (`logic/Mp4Fragments`) and downloads only the needed keyframe;
    a TS segment is read until its first keyframe. If the server answers 401, 403, 410 or 429, nothing more is asked for.
  - `FilePreviewSource`: MP4, MKV and others with an index, by Media3's extractors. A server without ranges and TorrServer are refused.
  - `TorrentPreviewSource`: reads the file without a `FileStream`, which would move the download window. Missing pieces are asked for one at a
    time, the one with the target first. While the player has all that is close ahead of it such a piece goes first, otherwise after the
    player's pieces; in advance only when everything the player wants is downloaded.
- No previews (only times): protected video, SmoothStreaming, files without an index. No strip at all for live streams.

Option `seek_confirm`, off by default: with the remote ←/→ only choose the moment, OK goes there, Back cancels, 15 s without an answer too.

## Portrait and the rotate button (phones)

The activity declares `fullUser` and handles `orientation|screenSize` itself, so rotation does not restart playback and
`layout-port` is not re-applied. `PlayerFragment.onConfigurationChanged` calls `PortraitLayout.apply` (when width < height),
which changes the `ConstraintLayout`/`LinearLayout` params in code and restores the saved landscape ones on the way back
(landscape and TV are untouched):

- top panel: poster, title (one line) and clock on the first row, the format/audio/subtitle chips on a second full-width row;
- bottom panel: seek row, transport row (chapters, rewind, play/pause, forward), a row of secondary buttons
  (speed, zoom, PiP, quality, playlist, audio, subtitles, rotate, settings), then the version/update button on one line;
- side menus become a bottom sheet: full width, 55% of the height (`applySideMenuWindow`), so the video stays visible.

The **rotate button** (`button_rotate`) is hidden on TV (`FEATURE_LEANBACK` / `UI_MODE_TYPE_TELEVISION`). A tap from "auto"
(`SCREEN_ORIENTATION_FULL_USER`, as in the manifest) locks the opposite of the current orientation (portrait -> landscape,
landscape -> portrait, sensor-flippable); a tap in a locked state returns to auto. The icon shows the lock. The mode lives
for the session only (`OrientationLogic`, covered by `OrientationLogicTest`).

**Portrait panel buttons** (Settings, phones only; `portrait_control_buttons`, default `rotate`): which of speed, zoom, PiP, quality, audio, subtitles and rotate sit in the transport row. `PortraitLayout` puts the first half (rounded up) before the transport buttons and the rest after them, settings always last; the other buttons stay in the ⚙ menu. A button hidden in "Control panel buttons" or not applicable (quality with one track) stays gone. "Rotate screen" can now be hidden there too.

**Find subtitles** (subtitle menu) first shows "Search", the title (OK edits it: "Title", "Title (1999)" or "Title S01E05") and the languages with flags (`logic/SubtitleLanguages`; the ticked ones are remembered in `subtitle_search_languages`). An untouched title is searched by the TMDB number from `X-DDD-Ids` if there is one, then by name if that finds nothing; a typed one by itself only. By name `logic/SubtitleSearch` reads the title, year and season/episode from the file name or title, looks up the IMDb id in Cinemeta and asks SubtitleDB (no keys). With the user's OpenSubtitles.com API key (Settings → Subtitles; `SettingsRepository.getOpenSubtitlesApiKey`, kept out of backups) it asks there too; each download from it counts against the daily limit. The picked file is downloaded to the cache and added like "Load from file". A name without the show's title (Lampa's "S2 / Серия 3") cannot be searched until the title is typed.

## Files without an index

MKV, fragmented MP4 and FLV without an index (broken off downloads, unfinished recordings, the format itself) can be seeked: `SeekableExtractor`
learns the real duration from the last cluster and jumps to the place, getting closer by the time it finds there (`ContainerMarks`, Media3's
`BinarySearchSeeker`). AVI has no times inside: `LenientAviExtractor` jumps by the share of bytes to the nearest keyframe. Over HTTP this works
only if the server has announced ranges. Live streams and the rest cannot be seeked, the player says so.
