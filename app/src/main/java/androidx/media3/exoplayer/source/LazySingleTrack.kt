package androidx.media3.exoplayer.source

import androidx.media3.common.Format

/**
 * What DefaultMediaSourceFactory does with external subtitles: the video does not wait for them and does not fail with them.
 * The method is visible only in this package.
 */
fun ProgressiveMediaSource.Factory.lazySingleTrack(format: Format): ProgressiveMediaSource.Factory = enableLazyLoadingWithSingleTrack(0, format)
