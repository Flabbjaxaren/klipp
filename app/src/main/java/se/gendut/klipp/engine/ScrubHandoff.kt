package se.gendut.klipp.engine

/**
 * Scrubbing's hand-over from the app's still to the player's own picture (RealMode): the still over the monitor goes
 * only once the player has given THIS seek's frame to the screen. It went when a frame counter had moved (any frame –
 * of an earlier seek too), on READY, or when a timer ran out – and could uncover a frame of another place, or black.
 *
 * Each seek is a request with its own id ([begin]); what the player reports carries the paused pick's generation
 * (PausedPick) or the frame's own time, so nothing of an earlier seek ends a later one's wait.
 *
 * What counts as a receipt (and what doesn't):
 * - the player handing a frame to its surface for display (Media3's "frame about to be rendered", with the frame's
 *   timeline time; or, after the pick found its frame, the renderer's first frame after the seek): from the next screen
 *   refresh the surface shows that frame, unless the system drops it – the screen's own composition isn't reported
 *   back, hence the still goes [MARGIN_MS] after the receipt;
 * - not: the pick finding its frame in the effect chain ([pickFound]) – it says which frame comes next, it can still
 *   wait in the sink; not READY ([ready]) – a player is ready with whatever frame it last had.
 *
 * Bounded, with a defined end: each phase has a deadline ([deadline], [tick]); past it the request is
 * [Phase.UNCONFIRMED] – the still is NOT taken away (it is the playhead's own frame), a receipt that still comes
 * confirms it, and [Policy] says what the app does (one more seek, then the still stays until play or another seek).
 * Pure: the player's events and the clock are passed in (tested in ScrubHandoffTest).
 */
class ScrubHandoff {
    enum class Phase(val final: Boolean) {
        IDLE(true),
        /** The paused pick is choosing the slot's frame: nothing released counts (frames before the seek's flush are old ones). */
        PICKING(false),
        /** The pick found its frame: the next frame handed to the screen is it (the pick holds every other back). */
        FOUND(false),
        /** A plain seek (the pick gave up – its fallback – or the player wasn't paused): a frame at the target counts. */
        SEEKING(false),
        CONFIRMED(true),
        /** No receipt by the deadline: the still stays; a receipt that still comes confirms (see [Policy]). */
        UNCONFIRMED(true),
        /** Called off: play, another project, the view closed, a seek elsewhere not by the scrub. */
        CANCELLED(true),
    }

    /** What the app sees (one value: the request and how it stands). */
    data class View(val request: Int, val phase: Phase)

    var request = 0
        private set
    var phase = Phase.IDLE
        private set
    private var targetUs = 0L
    private var frameUs = 0L
    private var pickGen = NO_PICK
    private var repicks = 0
    private var deadlineAt = 0L
    /** What an [Phase.UNCONFIRMED] request still takes as its receipt: the phase it timed out in. */
    private var lateAs = Phase.IDLE

    val view: View get() = View(request, phase)

    /** Whether a frame handed to the screen could be a receipt now (the player reports them only then). */
    val listening: Boolean get() = phase == Phase.FOUND || phase == Phase.SEEKING || (phase == Phase.UNCONFIRMED && lateAs != Phase.PICKING)

    /** When the current phase times out ([tick]); null: nothing waits. */
    fun deadline(): Long? = if (phase.final) null else deadlineAt

    /**
     * A new seek to the frame slot at [targetUs] (timeline µs, the slot's start; [frameUs] one slot) at [nowMs]:
     * [paused] – a paused pick chooses its frame – or a plain seek. Returns its id; every earlier request is over.
     */
    fun begin(targetUs: Long, frameUs: Long, paused: Boolean, nowMs: Long, pickWaitMs: Long): Int {
        request++
        this.targetUs = targetUs
        this.frameUs = frameUs.coerceAtLeast(1L)
        pickGen = NO_PICK
        repicks = 0
        lateAs = Phase.IDLE
        this.pickWaitMs = pickWaitMs
        phase = if (paused) Phase.PICKING else Phase.SEEKING
        deadlineAt = nowMs + if (paused) pickWaitMs else SEEK_MS
        return request
    }

    private var pickWaitMs = 0L

    /**
     * A frame at [t] is the target slot's own: presented on the slot (up to half a slot after its start, as PausedPick
     * counts a slot's frame, and a millisecond's read-ahead). Not the frame after it: a plain seek shows the first frame
     * at or after its position, which can be the next slot's – a fallback at an edit point showed the next clip's second
     * frame (measured on the OnePlus), and that is not this place's picture.
     */
    private fun at(t: Long) = t >= targetUs - SLACK_US && t <= targetUs + frameUs / 2 + SLACK_US

    /** The same place (a pick for it again). */
    private fun samePlace(t: Long) = kotlin.math.abs(t - targetUs) <= frameUs / 2

    /**
     * The player started paused pick [gen] for [targetUs]: the request's own (its first), or the player choosing that
     * place's frame again (a rebuild, a repaint) – the wait starts over a bounded number of times. A pick for another
     * place: the request is over (a seek that isn't the scrub's took the player elsewhere).
     */
    fun pickStarted(gen: Int, targetUs: Long, nowMs: Long) {
        if (phase.final && phase != Phase.UNCONFIRMED) return
        if (!samePlace(targetUs)) { cancel(); return }
        val first = pickGen == NO_PICK
        pickGen = gen
        if (first) return
        // (the frames of the pick before don't count any more: this pick's are awaited)
        if (phase == Phase.UNCONFIRMED) { lateAs = Phase.PICKING; return }
        phase = Phase.PICKING
        if (repicks >= MAX_REPICKS) return
        repicks++
        deadlineAt = nowMs + pickWaitMs
    }

    /** Pick [gen] found the slot's frame: the next frame handed to the screen is the receipt. */
    fun pickFound(gen: Int, nowMs: Long) {
        if (gen != pickGen) return
        when (phase) {
            Phase.PICKING -> { phase = Phase.FOUND; deadlineAt = nowMs + FOUND_MS }
            Phase.UNCONFIRMED -> lateAs = Phase.FOUND
            else -> {}
        }
    }

    /** Pick [gen] gave up and sought the place plainly (its defined fallback): a frame at the target is the receipt. */
    fun pickFailed(gen: Int, nowMs: Long) {
        if (gen != pickGen) return
        when (phase) {
            Phase.PICKING, Phase.FOUND -> { phase = Phase.SEEKING; deadlineAt = nowMs + SEEK_MS }
            Phase.UNCONFIRMED -> lateAs = Phase.SEEKING
            else -> {}
        }
    }

    /** A frame at [timelineUs] was handed to the screen. Returns whether that confirmed the request. */
    fun released(timelineUs: Long): Boolean {
        val as_ = if (phase == Phase.UNCONFIRMED) lateAs else phase
        val ok = when (as_) {
            Phase.FOUND -> true
            Phase.SEEKING -> at(timelineUs)
            else -> false
        }
        if (ok) phase = Phase.CONFIRMED
        return ok
    }

    /** The renderer's first frame after a seek: a receipt once the pick has found its frame (it is that frame). */
    fun renderedFirst(): Boolean {
        val as_ = if (phase == Phase.UNCONFIRMED) lateAs else phase
        if (as_ != Phase.FOUND) return false
        phase = Phase.CONFIRMED
        return true
    }

    /** The player is READY: never a receipt on its own (see the class). */
    fun ready() {}

    /** Past the deadline: [Phase.UNCONFIRMED]. Returns whether that happened now. */
    fun tick(nowMs: Long): Boolean {
        if (phase.final || nowMs < deadlineAt) return false
        lateAs = phase
        phase = Phase.UNCONFIRMED
        return true
    }

    /** Called off (play, another project, the view closed): nothing waits, nothing confirms any more. */
    fun cancel() {
        if (phase == Phase.CONFIRMED || phase == Phase.IDLE) return
        phase = Phase.CANCELLED
        lateAs = Phase.IDLE
    }

    /** What the app does when its request stands at a final phase (RealMode's settle). */
    object Policy {
        enum class Action {
            /** The frame is on the screen: the still goes [MARGIN_MS] later. */
            DROP_STILL,
            /** Timed out the first time: seek the same place once more (a new request). */
            SEEK_AGAIN,
            /**
             * Timed out again: the still stays – it is the playhead's own frame (from the clips), never an unknown
             * one – until the player's frame comes after all, play is pressed or the playhead moves. Nothing is retried.
             */
            KEEP_STILL,
            /** Called off: the scrub is over (play, another project, the view gone) – nothing of it stays. */
            END,
        }

        fun next(phase: Phase, soughtAgain: Boolean): Action = when (phase) {
            Phase.CONFIRMED -> Action.DROP_STILL
            Phase.UNCONFIRMED -> if (soughtAgain) Action.KEEP_STILL else Action.SEEK_AGAIN
            else -> Action.END
        }
    }

    companion object {
        private const val NO_PICK = Int.MIN_VALUE
        /** A plain seek's frame (and a pick's fallback): a slow decoder (4K, APV) takes a while. */
        const val SEEK_MS = 3000L
        /** From the pick finding its frame to that frame on the surface. */
        const val FOUND_MS = 1500L
        /** After the receipt, before the still goes: the surface shows the frame from the next refresh (two at 60 Hz). */
        const val MARGIN_MS = 40L
        /** How often the player may choose the same place's frame again (rebuilds) before the deadline stops moving. */
        const val MAX_REPICKS = 3
        /** A frame's time against the target: half a frame, and Media3's millisecond positions. */
        private const val SLACK_US = 2_000L
    }
}
