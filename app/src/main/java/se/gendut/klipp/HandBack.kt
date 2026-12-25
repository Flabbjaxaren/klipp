package se.gendut.klipp

/**
 * When the edit point layer gives the picture back to the main player: once that one has the new clip going – with its
 * film, if that was skipped under the layer – and plays on time. Paused before then, the layer keeps its frame until the
 * main player has drawn its own again.
 *
 * [mainFrames]: the frames the main player has made of a clip; [filmed]: those that went through its film; [show]: the
 * main player's film for a clip is no longer skipped. Times in ms on any steady clock.
 */
internal class HandBack(
    private val mainFrames: (Long) -> Long, private val filmed: (Long) -> Long, private val show: (Long) -> Unit,
    private val trace: (String, String) -> Unit = { _, _ -> },
) {
    /** The segment being covered (−1: none), the main player's frames of its clip when it began, when it had enough of them. */
    private var seg = -1
    private var framesBefore = 0L
    var readyAt = 0L; private set
    /** The layer has stood down for the rest of the segment. */
    var down = false; private set

    /** The clips whose film is skipped, their filmed frames when that ended, and when enough new ones had come. */
    private val covered = HashSet<Long>()
    private var filmedBefore = 0L
    private var filmedAt = 0L
    private var forced = false

    /** The segment kept on screen after a pause (−1: none). */
    var held = -1; private set
    private var heldUntil = 0L
    private val heldClips = HashSet<Long>()
    private var heldBefore = 0L
    private var heldFilmedAt = 0L

    private fun filmedOf(clips: Set<Long>) = clips.sumOf(filmed)

    /** The main player's film for [clip] is skipped: the layer covers all of it. */
    fun covers(clip: Long) { covered += clip }

    /** Every skipped film runs again. */
    fun release() { covered.forEach(show) }

    /** The playhead is in none of the layer's segments. */
    fun leave() {
        if (seg >= 0) release()
        seg = -1
    }

    /**
     * Playing in segment [i] of [clip], [into] seconds after the edit point: whether the layer is still used. [calm]: the
     * main player has dropped no frames lately; [starting]: another layer is just getting going.
     */
    fun plays(i: Int, clip: Long?, into: Double, now: Long, calm: Boolean, starting: Boolean): Boolean {
        if (i != seg) {
            if (seg >= 0) release()
            seg = i; framesBefore = clip?.let(mainFrames) ?: 0L; readyAt = 0L
            covered.clear(); filmedAt = 0L; forced = false
            // entered after the edit point (playback started, or a seek, inside the segment): the main player doesn't
            // switch clips here – nothing to cover, and the layer would only start up on top of it
            down = into > LATE_S
        }
        if (readyAt == 0L && clip != null && mainFrames(clip) - framesBefore >= FRAMES && calm && !starting) {
            ready(now)
            trace("handReady", "seg=$i into=$into")
        }
        if (readyAt != 0L && !down) {
            if (covered.isNotEmpty() && filmedAt == 0L && filmedOf(covered) - filmedBefore >= FILMED) filmedAt = now
            val done = if (covered.isEmpty()) now - readyAt >= SETTLE_MS else filmedAt != 0L && now - filmedAt >= FILMED_MS
            // (forced: the layer needed a seek – it goes as soon as the main player's frames are filmed)
            if (done && (calm || forced)) {
                down = true
                trace("handDown", "seg=$i into=$into forced=$forced")
            }
        }
        // once stood down it stays down for the rest of the segment: coming back (a late frame after the handover) meant
        // a seek in the paused player – itself a hitch
        return !down
    }

    private fun ready(now: Long) {
        readyAt = now
        release()
        filmedBefore = filmedOf(covered)
    }

    /**
     * The layer needs a seek. While the main player's film is skipped that would hide the layer and show a picture without
     * film: true = no seek, it stands down instead, still showing.
     */
    fun insteadOfSeek(now: Long): Boolean {
        if (covered.isEmpty() || down) return false
        if (readyAt == 0L) ready(now)
        forced = true
        return true
    }

    /** Paused: whether the layer is to be [held] until the main player, which has to draw its frame again, has done so. */
    fun paused(now: Long): Boolean {
        if (seg < 0 || covered.isEmpty() || down) return false
        release()
        held = seg; heldUntil = now + HELD_MS
        heldClips.clear(); heldClips += covered
        heldBefore = filmedOf(heldClips); heldFilmedAt = 0L
        covered.clear(); seg = -1
        return true
    }

    /** Whether the [held] segment still stays on screen; asked at every tick while there is one. */
    fun holds(now: Long, playing: Boolean): Boolean {
        val drawn = filmedOf(heldClips) > heldBefore
        if (drawn && heldFilmedAt == 0L) heldFilmedAt = now
        if (now < heldUntil && !(drawn && (playing || now - heldFilmedAt >= FILMED_MS))) return true
        held = -1
        return false
    }

    companion object {
        /** Main chain frames of the new clip before the layer stands down, and the wait after that. */
        const val FRAMES = 4L
        const val SETTLE_MS = 100L
        /** The layer only takes over when the playhead reaches its segment's start, not this much (s) later. */
        const val LATE_S = 0.15
        /**
         * After the main player's film runs again (see Occlusion.hideMain): frames through it before the layer stands down,
         * and the wait after that – the frames without film still queued for display are shown under the layer meanwhile
         * (from the film pass to the screen took at most 65 ms on the OnePlus 12, 39 ms on average).
         */
        const val FILMED = 2L
        const val FILMED_MS = 150L
        /** The longest a paused layer waits for the main player's frame. */
        const val HELD_MS = 1000L
    }
}
