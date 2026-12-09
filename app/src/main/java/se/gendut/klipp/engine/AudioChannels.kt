package se.gendut.klipp.engine

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.util.UnstableApi

/**
 * Which sound an audio clip plays. The engine places a file with several audio streams (a camera's four mono
 * microphone tracks) or a multichannel stream as one clip per stream or channel: the clip carries the stream
 * (ClipSnap.audioStream, 0 = the first) and the stream's channels it plays (ClipSnap.sourceChannels; empty = the whole
 * stream – one of more than two channels, a film's 5.1, folded down to stereo by the mix, [Downmix]). Media3 plays only one audio track of a file and all its channels, so per piece:
 *  - a ProRes intermediate holds every stream side by side in one track ([ProRes.audioSlots]): the clip's channels
 *    are picked from its stream's slot;
 *  - another file's stream k ≥ 1 plays from a stand-in of just that stream ([AudioStreams]);
 *  - the channels are picked with Media3's ChannelMixingAudioProcessor ([processor]); one channel is mono, which the
 *    existing stereo upmix puts on both sides.
 * A file with one mono or stereo stream (and a clip of all of it) takes today's path: nothing is picked.
 */
@OptIn(UnstableApi::class)
object AudioChannels {
    /**
     * What a piece plays: [uri], and of its audio track the channels [picks] (empty = all of it, as it is; one or two:
     * those channels; more than two: those channels as one stream of that many, folded down to stereo as [Downmix] does –
     * a ProRes intermediate's 5.1 stream beside others in its one track).
     */
    data class Pick(val uri: Uri, val picks: List<Int>, val layout: ChannelLayout? = null)

    /** The largest input channel count a picker is prepared for (the intermediate keeps at most 64). */
    const val MAX_INPUT = 64

    /**
     * The channels of a track to take for a stream that starts at channel [first] with [count] channels: the clip's
     * [sourceChannels] (within the stream; at most two – left and right), or empty = the whole stream (more than two
     * channels: all of them, folded down to stereo – the alpha.15 review's F04: a ProRes intermediate's 5.1 stream played
     * its first two, and the centre's dialogue was gone). Channels beyond the stream are read as its last.
     */
    fun picks(first: Int, count: Int, sourceChannels: List<Int>): List<Int> {
        val n = count.coerceAtLeast(1)
        val own = if (sourceChannels.isEmpty()) (0 until n).toList() else sourceChannels.take(2).map { it.coerceIn(0, n - 1) }
        return own.map { first + it }
    }

    /** Nothing to pick: stream 0 of a file whose first stream has at most two channels, and the clip plays all of it. */
    fun isDefault(stream: Int, sourceChannels: List<Int>, streamChannels: Int?): Boolean =
        stream == 0 && (streamChannels == null || streamChannels <= 2) &&
            (sourceChannels.isEmpty() || (streamChannels != null && sourceChannels == (0 until streamChannels).toList()))

    /**
     * The mixing matrix for an input of [inputs] channels: one output per pick (a channel past the input's last reads
     * the last – a file that turns out to have fewer channels plays what it has instead of failing).
     */
    fun matrix(inputs: Int, picks: List<Int>, layout: ChannelLayout? = null): ChannelMixingMatrix {
        val out = picks.size.coerceIn(1, 2)
        val m = FloatArray(inputs * out)
        // more than two: those channels folded down to stereo, by where they play ([layout] – that stream's)
        if (picks.size > 2) {
            val lay = layout?.takeIf { it.count == picks.size } ?: ChannelLayouts.assumed(picks.size)
            for ((k, ch) in picks.withIndex()) {
                val (l, r) = Downmix.gains(lay, k)
                val inCh = ch.coerceIn(0, inputs - 1)
                m[inCh * 2] += l; m[inCh * 2 + 1] += r
            }
            return ChannelMixingMatrix(inputs, 2, m)
        }
        for (o in 0 until out) {
            val inCh = (picks.getOrNull(o) ?: picks.first()).coerceIn(0, inputs - 1)
            m[inCh * out + o] = 1f
        }
        return ChannelMixingMatrix(inputs, out, m)
    }

    /** Media3's channel mixer for [picks], ready for any input channel count up to [MAX_INPUT]. */
    fun processor(picks: List<Int>, layout: ChannelLayout? = null): ChannelMixingAudioProcessor = ChannelMixingAudioProcessor().apply {
        for (n in 1..MAX_INPUT) putChannelMixingMatrix(matrix(n, picks, layout))
    }

    /**
     * What a piece of stream [stream], channels [sourceChannels] plays: [play] is the file the piece's item decodes
     * (uriOf), [layout] the file whose streams the clip counts (the same, or – for a reversed clip or one with rendered
     * effects – the file those were made from: they hold the clip's stream of it, all its channels). null = nothing to
     * play yet (a stand-in being made) or at all (a stream the intermediate didn't keep).
     */
    fun resolve(play: Uri, layout: Uri, stream: Int, sourceChannels: List<Int>): Pick? {
        // a ProRes intermediate: every stream in one track (a stream's layout is its source file's)
        ProRes.audioSlots(layout)?.let { slots ->
            if (slots.isEmpty()) return if (stream == 0) Pick(play, if (sourceChannels.isEmpty()) emptyList() else picks(0, 2, sourceChannels)) else null
            val slot = slots.getOrNull(stream) ?: return null
            val lay = if (sourceChannels.isEmpty()) ChannelLayouts.of(ProRes.originalOf(layout) ?: layout, stream, slot.count) else null
            return Pick(play, picks(slot.first, slot.count, sourceChannels), lay)
        }
        val counts = AudioStreams.cached(layout)
        // the stream's layout, when the whole of it plays (more than two channels are folded down by it – F15)
        fun lay(n: Int?) = if (sourceChannels.isEmpty() && n != null) ChannelLayouts.of(layout, stream, n) else null
        if (stream == 0 || play != layout) {
            // the first stream, or a reversed or rendered file made of the clip's stream (Reversals reverses the clip's
            // own stream; AudioRenders renders from what that resolves to): its channels are that stream's
            val n = counts?.getOrNull(stream)
            if (isDefault(0, sourceChannels, n)) return Pick(play, emptyList())
            // no channels chosen: the whole stream (more than two are folded down to stereo – before, only the first two
            // played, and a film's dialogue in the centre was gone)
            if (sourceChannels.isEmpty()) return Pick(play, emptyList(), lay(n))
            return Pick(play, picks(0, n ?: (sourceChannels.maxOrNull()?.plus(1) ?: 2), sourceChannels))
        }
        // stream k ≥ 1 of an ordinary file: its stand-in, which holds just that stream
        val n = counts?.getOrNull(stream) ?: return null
        val file = AudioStreams.standIn(layout, stream) ?: return null
        return Pick(file, if (sourceChannels.isEmpty() || (n <= 2 && sourceChannels == (0 until n).toList())) emptyList() else picks(0, n, sourceChannels), lay(n))
    }

    /**
     * What a piece plays in the player (preview and export): as [resolve], except that a file's first stream whose timing
     * is off ([AudioStreams.timing]: it starts late or has a gap – Media3 would play it by its sample count, early)
     * plays from its stand-in, which has every block at its own time; while that is being made, or when the file
     * couldn't be checked, nothing (null) – never the file's sound known to be off. A file still being checked plays
     * as it is (the export always waits for the check, [AudioStreams.await]). Only the file itself is put in time:
     * a reversed or rendered file ([play] ≠ [layout]), a stand-in and a ProRes intermediate are already made by the
     * stream's times and play as they are – nothing is shifted twice.
     */
    fun played(play: Uri, layout: Uri, stream: Int, sourceChannels: List<Int>): Pick? {
        val pick = resolve(play, layout, stream, sourceChannels) ?: return null
        if (stream != 0 || play != layout || pick.uri != play || ProRes.audioSlots(layout) != null) return pick
        return when (AudioStreams.timing(layout)) {
            // (uncertain: the file as it is – the preview warns, the export stops; [AudioStreams.Timing.UNCERTAIN])
            null, AudioStreams.Timing.REGULAR, AudioStreams.Timing.UNCERTAIN -> pick
            // (the stand-in holds the first stream with all its channels: the same picks)
            AudioStreams.Timing.IRREGULAR -> AudioStreams.standIn(layout, 0)?.let { Pick(it, pick.picks, pick.layout) }
            AudioStreams.Timing.FAILED -> null
        }
    }
}
