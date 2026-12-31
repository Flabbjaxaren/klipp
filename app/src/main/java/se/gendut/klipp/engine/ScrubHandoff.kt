package se.gendut.klipp.engine

/**
 * Scrubbing's hand-over from the app's still to the player's own picture (RealMode): the still over the monitor goes
 * only once the player has given THIS seek's frame to the screen. It went when a frame counter had moved (any frame –
 * of an earlier seek too), on READY, or when a timer ran out – and could uncover a frame of another place, or black.
 *
 * Identity. Each seek is a request with its own id ([begin]); the paused pick it waits for has its generation, and the
 * composition the frames come from has one too (a rebuild makes a new one). A frame handed to the screen is reported
 * with the request and composition generation taken when it was reported – before it waits in the main thread's queue
 * – and with its own presentation time: it is the receipt only when all three are this request's, and its time is the
 * frame the pick found (that frame's own time on its way out of the effect chain, PausedPick.Result.Found.outUs – which
 * for a held frame lies before the slot) or, after a plain seek, the target slot's own frame.
 *
 * What a receipt guarantees (Media3 1.11.1, as vendored: VideoFrameRenderControl → DefaultVideoSink → the player's
 * VideoFrameMetadataListener): that frame is being released to the surface, to be shown at `releaseTimeNs`
 * (System.nanoTime's clock; the time it is released at when it goes out at once; C.TIME_UNSET for a frame redrawn
 * in the pipeline). The screen's own composition is not reported back, so the still goes [MARGIN_NS] after the release
 * time – never before it ([View.dropAtNs]); a release time not known or out of reason counts from when the frame was
 * reported. Not receipts: the pick finding its frame ([pickFound]) – it can still wait in the sink; READY ([ready]);
 * the renderer's "first frame" (it carries no time or request: which frame it was can't be told).
 *
 * Released is not drawn. The receipt comes before the chain draws the frame, and what it draws (a film, on a clip whose
 * effects were just built) the GPU finishes a while after the frame was queued for the surface – the screen keeps the
 * frame before until then. With the still gone at the release time, the clip before showed for 25–85 ms after another
 * clip was chosen on the color page (measured on the vivo). So the receipt only makes the request [Phase.RELEASED]: the
 * chain reports the frame once its picture is finished ([drawn] – it waits for the GPU while a request listens), and
 * the still goes [MARGIN_NS] after that. A chain that never reports it: the still goes [DRAWN_MS] after the receipt.
 *
 * Bounded, with a defined end: each phase has a deadline ([deadline], [tick]); past it the request is
 * [Phase.UNCONFIRMED] – the still is NOT taken away (it is the playhead's own frame), a receipt that still comes
 * confirms it, and [Policy] says what the app does (one more seek, then the still stays until play or another seek).
 * Pure: the player's events and the clocks are passed in (tested in ScrubHandoffTest).
 */
class ScrubHandoff {
    enum class Phase(val final: Boolean) {
        IDLE(true),
        /** The paused pick is choosing the slot's frame: nothing released counts (frames before the seek's flush are old ones). */
        PICKING(false),
        /** The pick found its frame: that frame, by its own time, handed to the screen is the receipt. */
        FOUND(false),
        /** A plain seek (the pick gave up – its fallback – or the player wasn't paused): the target slot's own frame counts. */
        SEEKING(false),
        /** The receipt is in – the frame was handed to the screen: the chain finishing its picture ([drawn]) confirms. */
        RELEASED(false),
        CONFIRMED(true),
        /** No receipt by the deadline: the still stays; a receipt that still comes confirms (see [Policy]). */
        UNCONFIRMED(true),
        /** Called off: play, another project, the view closed, a seek elsewhere not by the scrub. */
        CANCELLED(true),
    }

    /** What the app sees: the request, how it stands, and (confirmed) when the still may go (System.nanoTime). */
    data class View(val request: Int, val phase: Phase, val dropAtNs: Long = 0L)

    var request = 0
        private set
    var phase = Phase.IDLE
        private set
    private var targetUs = 0L
    private var firstSlot = false
    private var frameUs = 0L
    private var pickGen = NO_PICK
    /** The composition the awaited frames come from (a rebuild's new one when the pick is started again for it). */
    private var compGen = 0
    /** The frame the pick found: its time on its way out (timeline µs). */
    private var foundUs = Long.MIN_VALUE
    private var repicks = 0
    private var deadlineAt = 0L
    private var dropAtNs = 0L
    /** What an [Phase.UNCONFIRMED] request still takes as its receipt: the phase it timed out in. */
    private var lateAs = Phase.IDLE
    private var pickWaitMs = 0L

    /** A frame handed to the screen (this request's, this composition's) before the pick's result was in. */
    private class Report(val timelineUs: Long, val releaseNs: Long, val reportedNs: Long)
    /** The last few, matched against the frame the pick then reports found (both come through the main thread's queue). */
    private val early = ArrayDeque<Report>()

    /** A frame whose picture the chain finished ([drawn]) before its receipt was in (the pick's result comes last). */
    private class Drawn(val timelineUs: Long, val presentNs: Long, val doneNs: Long)
    private val drawnEarly = ArrayDeque<Drawn>()
    /** The receipt's frame, while its picture is awaited ([Phase.RELEASED]): its time, its release time, when the still could go by them. */
    private var releasedUs = 0L
    private var releasedNs = 0L
    private var releasedDropNs = 0L

    val view: View get() = View(request, phase, dropAtNs)

    /** Whether a frame handed to the screen could be a receipt now (the player reports them only then). */
    val listening: Boolean get() = phase == Phase.PICKING || phase == Phase.FOUND || phase == Phase.SEEKING || phase == Phase.UNCONFIRMED

    /** Whether a frame's finished picture is awaited (the chain waits for the GPU and reports its frames only then). */
    val awaitsDrawn: Boolean get() = listening || phase == Phase.RELEASED

    /** When the current phase times out ([tick]); null: nothing waits. */
    fun deadline(): Long? = if (phase.final) null else deadlineAt

    /**
     * A new seek to the frame slot at [targetUs] (timeline µs, the slot's start; [frameUs] one slot) at [nowMs], the
     * frames coming from composition [composition]: [paused] – a paused pick chooses its frame – or a plain seek.
     * Returns its id; every earlier request is over.
     */
    fun begin(targetUs: Long, frameUs: Long, paused: Boolean, nowMs: Long, pickWaitMs: Long, composition: Int = 0, firstSlot: Boolean = false): Int {
        request++
        this.targetUs = targetUs
        this.firstSlot = firstSlot
        this.frameUs = frameUs.coerceAtLeast(1L)
        pickGen = NO_PICK
        compGen = composition
        foundUs = Long.MIN_VALUE
        repicks = 0
        lateAs = Phase.IDLE
        dropAtNs = 0L
        early.clear()
        drawnEarly.clear()
        this.pickWaitMs = pickWaitMs
        phase = if (paused) Phase.PICKING else Phase.SEEKING
        deadlineAt = nowMs + if (paused) pickWaitMs else SEEK_MS
        return request
    }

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
     * The player started paused pick [gen] for [targetUs], its frames from composition [composition]: the request's own
     * (its first), or the player choosing that place's frame again (a rebuild, a repaint) – the wait starts over a
     * bounded number of times, and only the new pick's frames count. A pick for another place: the request is over (a
     * seek that isn't the scrub's took the player elsewhere).
     */
    fun pickStarted(gen: Int, targetUs: Long, nowMs: Long, composition: Int = compGen) {
        if (phase.final && phase != Phase.UNCONFIRMED) return
        if (!samePlace(targetUs)) { cancel(); return }
        val first = pickGen == NO_PICK
        pickGen = gen
        compGen = composition
        foundUs = Long.MIN_VALUE
        early.clear()
        drawnEarly.clear()
        if (first) return
        if (phase == Phase.UNCONFIRMED) { lateAs = Phase.PICKING; return }
        phase = Phase.PICKING
        if (repicks >= MAX_REPICKS) return
        repicks++
        deadlineAt = nowMs + pickWaitMs
    }

    /** Pick [gen] found the slot's frame, going out at [outUs] (timeline µs): that frame on the screen is the receipt. */
    fun pickFound(gen: Int, outUs: Long, nowMs: Long) {
        if (gen != pickGen) return
        when (phase) {
            Phase.PICKING -> { phase = Phase.FOUND; foundUs = outUs; deadlineAt = nowMs + FOUND_MS }
            Phase.UNCONFIRMED -> if (lateAs == Phase.PICKING) { lateAs = Phase.FOUND; foundUs = outUs }
            else -> return
        }
        // (its frame on the screen may have been reported first)
        early.firstOrNull { kotlin.math.abs(it.timelineUs - foundUs) <= SLACK_US }?.let { receipt(it.timelineUs, it.releaseNs, it.reportedNs, nowMs) }
        early.clear()
    }

    /** Pick [gen] gave up and sought the place plainly (its defined fallback): the target slot's own frame is the receipt. */
    fun pickFailed(gen: Int, nowMs: Long): Boolean {
        if (gen != pickGen) return false
        val late = phase == Phase.UNCONFIRMED
        val previous = if (late) lateAs else phase
        if (previous != Phase.PICKING && previous != Phase.FOUND) return false
        // The fallback is a new seek. Its frame can have the same timestamp as one
        // from the abandoned pick, especially when the GPU reports no presentation time.
        early.clear()
        drawnEarly.clear()
        foundUs = Long.MIN_VALUE
        if (late) lateAs = Phase.SEEKING
        else {
            phase = Phase.SEEKING
            deadlineAt = nowMs + SEEK_MS
        }
        return true
    }

    /**
     * A frame at [timelineUs] was handed to the screen, to be shown at [releaseNs] – reported (at [reportedNs]) while
     * request [request] and composition [composition] were the current ones. Returns whether it was the request's receipt
     * (the request is then [Phase.RELEASED], or confirmed if its picture was already reported finished). [nowMs]: the
     * clock of [begin] and [tick] – the same one as [reportedNs] on Android.
     */
    fun released(request: Int, composition: Int, timelineUs: Long, releaseNs: Long, reportedNs: Long, nowMs: Long = reportedNs / 1_000_000): Boolean {
        if (request != this.request || composition != compGen) return false
        // Never let timestamp slack confirm a different item, even for an
        // early callback queued before the paused pick or for a fallback seek.
        if (firstSlot && timelineUs < targetUs) return false
        val as_ = if (phase == Phase.UNCONFIRMED) lateAs else phase
        val ok = when (as_) {
            Phase.FOUND -> kotlin.math.abs(timelineUs - foundUs) <= SLACK_US
            Phase.SEEKING -> at(timelineUs)
            Phase.PICKING -> {
                // (kept: the pick's result may come after its frame's report)
                early.addLast(Report(timelineUs, releaseNs, reportedNs))
                while (early.size > EARLY_KEPT) early.removeFirst()
                false
            }
            else -> false
        }
        if (ok) receipt(timelineUs, releaseNs, reportedNs, nowMs)
        return ok
    }

    /** The receipt: the frame at [timelineUs] was handed to the screen – confirmed once its picture is finished. */
    private fun receipt(timelineUs: Long, releaseNs: Long, reportedNs: Long, nowMs: Long) {
        early.clear()
        releasedUs = timelineUs
        releasedNs = releaseNs
        releasedDropNs = dropAt(releaseNs, reportedNs)
        val done = drawnEarly.lastOrNull { isReleased(it.timelineUs, it.presentNs) }
        drawnEarly.clear()
        if (done != null) { confirm(done.doneNs); return }
        phase = Phase.RELEASED
        lateAs = Phase.IDLE
        deadlineAt = nowMs + DRAWN_MS
    }

    /**
     * The chain's frame is the receipt's: the same time, and to be shown at the receipt's release time (the chain is
     * given that very time for it) – another player's chain (an upper layer's) has its own. A time not known on either
     * side (a frame redrawn in the pipeline, one shown at once) doesn't tell them apart: the frame's own time decides.
     */
    private fun isReleased(timelineUs: Long, presentNs: Long): Boolean =
        kotlin.math.abs(timelineUs - releasedUs) <= SLACK_US && (presentNs <= 0L || releasedNs <= 0L || releasedNs == TIME_UNSET || presentNs == releasedNs)

    /**
     * The chain finished the picture of the frame at [timelineUs] (to be shown at [presentNs], as the chain was told; not
     * positive: at once) at [doneNs] – the GPU's work for it done, the frame queued for the surface – reported while
     * request [request] and composition [composition] were the current ones. Returns whether it confirmed the request.
     */
    fun drawn(request: Int, composition: Int, timelineUs: Long, presentNs: Long, doneNs: Long): Boolean {
        if (request != this.request || composition != compGen) return false
        // Never let timestamp slack confirm a different item, even for an
        // early callback queued before the paused pick or for a fallback seek.
        if (firstSlot && timelineUs < targetUs) return false
        when (phase) {
            Phase.RELEASED -> if (isReleased(timelineUs, presentNs)) { confirm(doneNs); return true }
            // (kept: its receipt – or the pick's result, which makes one of an earlier report – may come after it)
            Phase.PICKING, Phase.FOUND, Phase.SEEKING, Phase.UNCONFIRMED -> {
                drawnEarly.addLast(Drawn(timelineUs, presentNs, doneNs))
                while (drawnEarly.size > EARLY_KEPT) drawnEarly.removeFirst()
            }
            else -> {}
        }
        return false
    }

    /** Confirmed: the still goes after the frame's release time and after its picture was finished ([doneNs]), whichever is later. */
    private fun confirm(doneNs: Long) {
        phase = Phase.CONFIRMED
        dropAtNs = maxOf(releasedDropNs, doneNs + MARGIN_NS)
        early.clear()
        drawnEarly.clear()
    }

    /** The player is READY: never a receipt on its own (see the class). */
    fun ready() {}

    /**
     * Past the deadline: [Phase.UNCONFIRMED] – returns whether that happened now. A receipt whose picture was never
     * reported finished (a chain that reports none) is confirmed by its release time instead: the still goes.
     */
    fun tick(nowMs: Long): Boolean {
        if (phase.final || nowMs < deadlineAt) return false
        if (phase == Phase.RELEASED) { phase = Phase.CONFIRMED; dropAtNs = releasedDropNs; drawnEarly.clear(); return false }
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
            /** The frame is on its way to the screen: the still goes at [View.dropAtNs]. */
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
        /** After the frame's release time, before the still goes: the surface shows it from that refresh on (two at 60 Hz). */
        const val MARGIN_NS = 34_000_000L
        /** From the receipt to the chain reporting the frame's picture finished (a film at full size takes a few hundred ms). */
        const val DRAWN_MS = 1000L
        /** A release time further ahead than this (or behind) is out of reason: counted from the report instead. */
        const val RELEASE_SANE_NS = 1_000_000_000L
        /** Media3's C.TIME_UNSET (a frame redrawn in the pipeline has no release time). */
        const val TIME_UNSET = Long.MIN_VALUE + 1
        /** How often the player may choose the same place's frame again (rebuilds) before the deadline stops moving. */
        const val MAX_REPICKS = 3
        /** Reports kept while the pick chooses (the frames it lets through are few: its own and old ones before the flush). */
        private const val EARLY_KEPT = 4
        /** A frame's time against the target: Media3's millisecond positions and the 1 ms read-ahead. */
        private const val SLACK_US = 2_000L

        /**
         * When the still may go for a frame to be shown at [releaseNs], reported at [reportedNs]: the release time plus the
         * margin; not known ([TIME_UNSET] – a redrawn frame – or none), or more than [RELEASE_SANE_NS] off: the report plus
         * the margin. Never before the report plus the margin.
         */
        fun dropAt(releaseNs: Long, reportedNs: Long): Long {
            val known = releaseNs != TIME_UNSET && releaseNs > 0L && kotlin.math.abs(releaseNs - reportedNs) <= RELEASE_SANE_NS
            return maxOf(reportedNs, if (known) releaseNs else reportedNs) + MARGIN_NS
        }
    }
}
