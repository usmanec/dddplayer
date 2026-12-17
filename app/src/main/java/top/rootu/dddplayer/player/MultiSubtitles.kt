package top.rootu.dddplayer.player

import android.text.SpannableStringBuilder
import androidx.media3.common.C
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Timeline
import androidx.media3.common.AudioAttributes
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RendererConfiguration
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.exoplayer.trackselection.TrackSelectorResult
import androidx.media3.exoplayer.upstream.BandwidthMeter

/**
 * DefaultTrackSelector selects one text track. This wrapper hands extra text tracks (group, track index)
 * to the spare text renderers, so several subtitles show at once. The main one stays on the first text renderer.
 */
class MultiTextTrackSelector(
    private val base: DefaultTrackSelector,
    private val extras: () -> List<Pair<TrackGroup, Int>>
) : TrackSelector() {

    override fun init(listener: TrackSelector.InvalidationListener, bandwidthMeter: BandwidthMeter) {
        super.init(listener, bandwidthMeter)
        base.init(listener, bandwidthMeter)
    }

    override fun selectTracks(
        rendererCapabilities: Array<RendererCapabilities>,
        trackGroups: TrackGroupArray,
        periodId: MediaSource.MediaPeriodId,
        timeline: Timeline
    ): TrackSelectorResult {
        val result = base.selectTracks(rendererCapabilities, trackGroups, periodId, timeline)
        val extraTracks = extras()
        if (extraTracks.isEmpty() || C.TRACK_TYPE_TEXT in base.parameters.disabledTrackTypes) return result
        // A group can be enabled only once per period, and only if it belongs to this period
        val used = result.selections.mapNotNullTo(HashSet()) { it?.trackGroup }
        val wanted = extraTracks.filter { (group, _) -> trackGroups.indexOf(group) != C.INDEX_UNSET && used.add(group) }
        val free = rendererCapabilities.indices
            .filter { rendererCapabilities[it].trackType == C.TRACK_TYPE_TEXT && result.selections[it] == null }
            .toMutableList()
        // An extra keeps its renderer while others come and go, so its stream is not restarted
        val slots = HashMap<TrackGroup, Int>()
        for ((group, _) in wanted) rendererOf[group]?.takeIf { free.remove(it) }?.let { slots[group] = it }
        for ((group, track) in wanted) {
            val i = slots[group] ?: free.removeFirstOrNull()?.also { slots[group] = it } ?: continue
            result.selections[i] = FixedTrackSelection(group, track)
            result.rendererConfigurations[i] = RendererConfiguration.DEFAULT
        }
        rendererOf = slots
        return result
    }

    @Volatile private var rendererOf: Map<TrackGroup, Int> = emptyMap()

    fun invalidateExtras() = invalidate()

    override fun onSelectionActivated(info: Any?) = base.onSelectionActivated(info)
    override fun getParameters(): TrackSelectionParameters = base.parameters
    override fun setParameters(parameters: TrackSelectionParameters) = base.setParameters(parameters)
    override fun isSetParametersSupported() = true
    override fun setAudioAttributes(audioAttributes: AudioAttributes) = base.setAudioAttributes(audioAttributes)
    override fun getRendererCapabilitiesListener() = base.rendererCapabilitiesListener

    override fun release() {
        base.release()
        super.release()
    }
}

/** Joins the cues of several text renderers (slots) into one output. Called on the output looper. */
class CueMerger(private val output: TextOutput, slots: Int) {
    private val cues = Array<List<Cue>>(slots) { emptyList() }

    fun slot(index: Int) = object : TextOutput {
        override fun onCues(cueGroup: CueGroup) {
            cues[index] = cueGroup.cues
            val merged = mergeCues(cues.asList())
            @Suppress("DEPRECATION")
            output.onCues(merged)
            output.onCues(CueGroup(merged, cueGroup.presentationTimeUs))
        }
    }

    companion object {
        // Default position, or bottom-anchored in the lower half (SSA puts bottom lines at 0.95)
        private fun isBottom(cue: Cue) = cue.text != null && (cue.line == Cue.DIMEN_UNSET ||
            cue.lineType == Cue.LINE_TYPE_FRACTION && cue.lineAnchor == Cue.ANCHOR_TYPE_END && cue.line >= 0.5f)

        /**
         * Bottom cues of different slots would overlap, so when 2+ slots show such cues
         * their text becomes one cue: the main slot at the bottom, each next slot above. Others pass as they are.
         */
        fun mergeCues(slots: List<List<Cue>>): List<Cue> {
            val (bottom, placed) = slots.map { list -> list.partition(::isBottom) }.unzip()
            val shown = bottom.filter { it.isNotEmpty() }
            if (shown.size < 2) return slots.flatten()
            val text = SpannableStringBuilder()
            for (cue in shown.asReversed().flatten()) {
                if (text.isNotEmpty()) text.append('\n')
                text.append(cue.text)
            }
            return placed.flatten() + shown.first().last().buildUpon().setText(text).build()
        }
    }
}
