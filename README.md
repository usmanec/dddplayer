<div align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher_round.webp" width="128" height="128" alt="DDD Player Logo"/>
  <h1>DDD Player Plus</h1>

  <p>
    <a href="LICENSE">
      <img src="https://img.shields.io/badge/License-GPLv3-blue.svg?style=flat-square" alt="License GPL v3"/>
    </a>
    <a href="https://github.com/EdemBey/dddplayer/actions/workflows/android-build.yml">
      <img src="https://github.com/EdemBey/dddplayer/actions/workflows/android-build.yml/badge.svg" alt="Android Build"/>
    </a>
    <a href="README_RU.md">
      <img src="https://img.shields.io/badge/Lang-Русский-red.svg?style=flat-square" alt="Читать на русском"/>
    </a>
  </p>

  <p>
    <b>Advanced 3D & HDR Video Player for Android TV and Mobile</b>
    <br>
    <i>Supports Android 6.0 (API 23) and above.</i>
  </p>
</div>

---

**DDD Player Plus** is an advanced video player for Android (TV and Mobile): torrent streaming, anime-friendly chapters and opening/ending skipping, voiceovers, quality switching, HDR / Dolby Vision, plus stereoscopic video pairs for an immersive 3D effect.

To experience the 3D effect, you will need **anaglyph glasses** (e.g., Red-Cyan) or **Cardboard VR-compatible equipment**.

### Key Features

*   **Torrents**:
    *   Opens magnet links and `.torrent` files right away, without TorrServer or other apps: a built-in libtorrent engine streams the file while it downloads.
    *   Multi-file torrents become a playlist of episodes; the next episode starts by itself.
    *   Fast start: the file header and the container index are fetched first, a preload is waited for only when the connection is slower than the video (playback speed included).
    *   "Torrents" screen with every opened torrent; the torrent being watched is in "Continue watching" and resumes from the same episode.
*   **Chapters**: container chapters in the menu and on the seek bar, next/previous chapter buttons and hotkeys.
*   **Opening / ending / recap skipping**: segments from the launching app (`X-DDD-Segments`), AniSkip, TheIntroDB / IntroDB; skip button, marks on the seek bar, optional auto-skip with a delay, per-type colours and settings.
*   **Voiceovers and audio overlays** as separate audio streams (`X-DDD-Voiceover-Path`, `X-DDD-Audio-Overlay`).
*   **Quality selection by URL** (`ddd_quality`, `X-DDD-Quality`, per-episode qualities) and CDN failover.
*   **Seeking**: tap and hold to seek, a seek strip without the full HUD, configurable step, optional film strip of previews (MP4, MKV/WebM, HLS, DASH, torrents) and seeking after OK.

*   **Stereo Formats Support**:
    *   Side-by-Side: SBS and anamorphic HSBS (Half SBS)
    *   Over-Under: OU and anamorphic HOU (Half OU)
    *   Interlaced
    *   3D(z)Tiled (720p in 1080p)
    *   Auto-detection from container metadata and file name markers (`sbs`, `ou`, `tb`, ...).
*   **Output Modes**:
    *   **Anaglyph**: High-quality Dubois algorithm with customizable color matrices (Red-Cyan, Green-Magenta, Yellow-Blue, Red-Blue).
    *   **VR / Cardboard**: Lens distortion correction for VR headsets, profile import from Cardboard QR codes.
    *   **Mono**: Watch 3D content in 2D (Left or Right eye only).
*   **Rendering**: OpenGL ES 3.0 shaders with linear-light anaglyph blending and automatic fallback to OpenGL ES 2.0 (can be forced in settings).
*   **HDR Support**: Direct rendering via SurfaceView for native HDR / Dolby Vision playback on supported displays (when in 2D mode). Optional Dolby Vision → HEVC compatibility mode and an option to ignore HDR10+ dynamic metadata (play as HDR10).
*   **Audio**: AC3/DTS 5.1 passthrough to receivers via HDMI/Optical, built-in FFmpeg audio decoders, stereo downmix with an adjustable mixer, loudness boost, skip silence.
*   **Advanced Subtitles**: Correctly renders subtitles in 3D modes; external subtitles via Intent, from files next to a local video (`movie.srt`, `movie.en.srt`) or loaded from a file in the subtitles menu; customizable style (font, size, colors, background, outline, position) with live preview.
*   **Playlists & IPTV**:
    *   Playlists passed by other apps (see Intent API) with posters and subtitles.
    *   M3U / M3U8 playlists with groups (`group-title`, `#EXTGRP`), logos and per-channel HTTP headers (`#EXTVLCOPT`, `#EXTHTTP`). HLS streams are detected and played without a second request.
    *   Start screen: continue watching, saved playlist links (M3U/IPTV) and a built-in file browser for internal storage, SD cards, USB drives, SMB network folders and DLNA media servers; the last watched M3U channel is restored.
    *   Optional **live mode** for playlists with live streams: OK opens the channel list, Left/Right switch channels, Up shows the info panel.
*   **Playback**:
    *   Resume playback (ask / always / never), optional prompt for a position passed by another app.
    *   Configurable network buffer size in MB (limited to the available memory), buffer indicator.
    *   Auto Frame Rate (AFR): switches the display refresh rate (and optionally resolution) to match the video.
    *   Picture-in-Picture (optional auto PiP).
    *   Forced aspect ratio (4:3, 16:9, 1.85, 2.35, 2.39), fit / crop / stretch / custom zoom modes.
    *   Playback speed, audio and subtitle track selection with preferred languages.
*   **TV-friendly UI**: remote-control navigation, configurable OK/Up buttons, on-screen clock, exit confirmation, pause dimming for OLED screens; touch gestures on phones (seek, volume, brightness, playlist swipe, pinch to zoom and move the picture).
*   **Customization**:
    *   Adjustable 3D depth (parallax).
    *   Swap Left/Right eyes.
    *   Custom anaglyph color tuning (Hue, Leakage).
    *   VR lens distortion parameters (K1, K2, Scale).
*   **Calibration wizards** for Cardboard VR (screen separation, lens distortion, scale) and anaglyph glasses (lens colors and order, ghosting, hue) with generated test images; reset to defaults at any time.
*   **Built-in updates** from GitHub Releases.
*   **Languages**: English, Russian, Ukrainian, Belarusian, Chinese (Simplified).

### Screenshots

| Anaglyph |                 Cardboard VR                  |             Player UI             |
|:---:|:---------------------------------------------:|:---------------------------------:|
| ![Anaglyph](screenshots/anaglyph.png) | ![Cardboard VR](screenshots/cardboard-vr.png) | ![Player](screenshots/player.png) |

### Last release links:
- [Release page](https://github.com/EdemBey/dddplayer/releases/latest)
- [Direct apk download link](https://github.com/EdemBey/dddplayer/releases/latest/download/app-release.apk)

Since v1.12.1 the package is `io.github.edembey.dddplayer`: the app installs next to the original DDD Video Player. Fork builds up to v1.12.0 used the original package `top.rootu.dddplayer`; the built-in update installs v1.12.1 as a separate app, then remove the old one (settings and history are not carried over).

### Intent API (Integration)

You can launch DDD Player from external applications using `Intent.ACTION_VIEW`.

#### Basic Launch (Single Video)
```kotlin
val intent = Intent(Intent.ACTION_VIEW)
intent.setDataAndType(Uri.parse("https://example.com/video.mp4"), "video/*")
intent.setPackage("io.github.edembey.dddplayer") // optional: skip the app chooser
intent.putExtra("title", "Big Buck Bunny")
intent.putExtra("thumbnail", "https://example.com/poster.jpg")
intent.putExtra("position", 60_000L) // start at 1:00
startActivity(intent)
```

A single link to an `.m3u`/`.m3u8` file is checked automatically: an M3U channel list opens as a playlist, an HLS stream plays as a video.

#### Supported Extras (Single Video)

| Key | Type | Description |
| :--- | :--- | :--- |
| `title` | String | Video title displayed in the UI (`android.intent.extra.TITLE` is also accepted). If missing, the file name is used. |
| `thumbnail` | String | URL of the poster image. |
| `poster` | String | Poster URL if `thumbnail` is absent (the TorrServe key, sent by NUM). |
| `position` | Long / Int / String | Start position in milliseconds. Depending on the "Position from another app" setting it is applied immediately (default) or offered in the resume dialog. |
| `headers` | String[] | HTTP headers as an array: `["Key1", "Val1", "Key2", "Val2"]`. |
| `return_result`| Boolean | If true, the player returns the playback result to the calling app (see below). |
| `ddd_quality` | String (JSON) | Alternative URLs for the same video. Format: `[{"name":"1080p","url":"..."}]` or `{"1080p":"..."}`. When more than one option is present, the player shows a quality button. `quality` (JSON string or Bundle) is also accepted. |

#### Subtitles (Single Video)
To add external subtitles to a single video, use the following extras:

| Key | Type | Description |
| :--- | :--- | :--- |
| `subs` | Parcelable[] (Uri) | Array of Uris to subtitle files. |
| `subs.name` | String[] | Array of display names (e.g., "English", "Russian"). |
| `subs.filename` | String[] | Array of filenames (optional fallback for name). |

**Example:**
```kotlin
val subUris = arrayOf(Uri.parse(".../sub_en.srt"), Uri.parse(".../sub_ru.srt"))
val subNames = arrayOf("English", "Russian")
intent.putExtra("subs", subUris)
intent.putExtra("subs.name", subNames)
```

#### Playlist Support
To pass a playlist, use the `video_list` extra (ParcelableArray of URIs) along with parallel arrays for metadata.

| Key | Type | Description |
| :--- | :--- | :--- |
| `video_list` | Parcelable[] (Uri) | **Required.** List of video URLs (an `ArrayList<String>` is also accepted). |
| `video_list.name` | String[] | List of titles. |
| `video_list.filename` | String[] | List of filenames (used as titles if names are missing). |
| `video_list.thumbnail` | String[] | List of poster URLs. |
| `video_list.subtitles` | ArrayList&lt;Bundle&gt; | List of subtitles for each video item. |
| `start_index` | Int | Fallback start item index, used only when the intent data does not match any item (otherwise the first item). |
| `headers` | String[] | HTTP headers applied to every item. |
| `position` | Long / Int / String | Start position for the item whose URI equals the intent data. |

**Start item:** playback starts from the item whose URI equals the intent data (`setDataAndType`). `start_index` is only a fallback for when the data is not set or not found in the list; if neither is given, the first item is played.

`ddd_quality` / `quality` in playlist mode is applied only to the start item: the qualities belong to the current episode, not to the whole list.

If the calling app can only pass HTTP headers (for example, Lampa Android), use the `X-DDD-Quality` header with the same JSON. It is stripped before the video request.

Voiceovers that are separate streams of the same video (the audio is muxed into the video, so it cannot be switched as a track) are passed with the `X-DDD-Voiceover-Path` header, for example `/voiceovers`: the voiceovers of an item are returned by the item's own URL with this path (the query stays the same). When there is more than one, the audio button lists them. The response format is described in [docs/en/intent-api.md](docs/en/intent-api.md).

Opening and ending segments are passed with the `X-DDD-Segments` header: `{"0":[{"type":"op","startTime":0,"endTime":89}],"1":"https://..."}` — per playlist item, ready segments in seconds, a URL the player downloads them from, or both as `{"segments":[...],"url":"..."}` (downloaded segments are added unless they overlap a ready one by more than 5 s). While a segment plays, a "Skip opening/ending" button is shown (OK on a remote), and the seek bar marks the segments. Auto-skip is a setting. Details in [docs/en/intent-api.md](docs/en/intent-api.md).

**Playlist Subtitles Structure:**
The `video_list.subtitles` extra is an `ArrayList` where each `Bundle` corresponds to a video at the same index.
Inside each Bundle:
*   `uris`: Parcelable[] (Uri) - Subtitle files.
*   `names`: String[] - Subtitle names.

**Example (Playlist):**
```kotlin
val videoUris = arrayOf(Uri.parse(".../vid1.mp4"), Uri.parse(".../vid2.mp4"))
val titles = arrayOf("Movie 1", "Movie 2")

// Subtitles for Video 1
val subs1 = Bundle()
subs1.putParcelableArray("uris", arrayOf(Uri.parse(".../vid1_sub.srt")))
subs1.putStringArray("names", arrayOf("English"))

// Subtitles for Video 2 (No subs)
val subs2 = Bundle() 

val subsList = ArrayList<Bundle>()
subsList.add(subs1)
subsList.add(subs2)

// Start from "Movie 2": the intent data selects the start item
intent.setDataAndType(videoUris[1], "video/*")
intent.putExtra("video_list", videoUris)
intent.putExtra("video_list.name", titles)
intent.putParcelableArrayListExtra("video_list.subtitles", subsList)
```

`X-DDD-Ids` (in `headers`) — TMDB numbers for "Find subtitles", by `video_list` index: `{"0":{"tmdb":1396,"type":"tv","season":2,"episode":3}}`, for a film `{"tmdb":603,"type":"movie"}`.

#### Playback Result
When started with `startActivityForResult` and `return_result = true`, the player finishes with `RESULT_OK` and returns:

| Key | Type | Description |
| :--- | :--- | :--- |
| `data` | Uri | URI of the current (last played) item. |
| `position` | Long | Playback position in milliseconds (equals the duration when the video ended). |
| `duration` | Long | Video duration in milliseconds (0 when unknown, e.g. live). |
| `end_by` | String | `completion` if the video finished (the player closes automatically), `user` if the user exited. |

### Tech Stack

*   **Language**: Kotlin
*   **Player Core**: Media3 (ExoPlayer) 1.9 with HLS, DASH, SmoothStreaming and RTSP; FFmpeg audio and AV1 decoder extensions
*   **Networking**: OkHttp
*   **Rendering**: OpenGL ES 3.0 / 2.0 (custom shaders for 3D/Anaglyph/VR), SurfaceView for 2D/HDR
*   **UI**: Android Views, ConstraintLayout, Leanback
*   **Image Loading**: Coil
*   **Database**: Room
*   **Architecture**: MVVM (ViewModel, LiveData, Coroutines)

### Building

*   Requirements: JDK 17, Android SDK (compileSdk 36). Min SDK 23.
*   Unit tests: `./gradlew testDebugUnitTest` (JUnit + Robolectric).
*   Debug build: `./gradlew assembleDebug`. The APK is written to `app/build/outputs/apk/debug/`.
*   The version is taken from git (`versionCode` = commit count, `versionName` = `git describe --tags`), so clone with full history.
*   Every push and pull request to `main` is built by [GitHub Actions](https://github.com/EdemBey/dddplayer/actions/workflows/android-build.yml); the debug APK is attached to the run as an artifact.
*   Releases are published by the [Release workflow](.github/workflows/release.yml) when a `vX.Y.Z` tag is pushed: it builds a signed `app-release.apk` and attaches it to a GitHub Release (used by the in-app updater). Signing reads `KEYSTORE_FILE` (relative to `app/`), `KEYSTORE_PASSWORD`, `RELEASE_SIGN_KEY_ALIAS` and `RELEASE_SIGN_KEY_PASSWORD` from the environment; without them the release build is unsigned.
*   The FFmpeg and AV1 decoder AARs and the Dolby Vision conversion AAR (`lib-dovi-release.aar`, module `dovi`, built with `./gradlew -Pdovi=true :dovi:assembleRelease`) in `app/libs` are prebuilt; see [docs/en/native-libs.md](docs/en/native-libs.md) to rebuild them.
*   Developer documentation: [AGENTS.md](AGENTS.md) and [docs/](docs/README.md).

### Contributing & Feedback

We welcome contributions from the community! Don't be shy to improve the code, fix bugs, or suggest new features.

*   **Bug Reports**: Found an issue? Please open a [GitHub Issue](https://github.com/EdemBey/dddplayer/issues).
*   **Pull Requests**: Want to fix a bug or add a feature? Fork the repository, make your changes, and submit a Pull Request. We appreciate all improvements!
*   **Ideas**: Have a suggestion? Let's discuss it in the Issues section.

### License

This project is licensed under the **GNU General Public License v3.0 (GPLv3)**.

See the [LICENSE](LICENSE) file for details.