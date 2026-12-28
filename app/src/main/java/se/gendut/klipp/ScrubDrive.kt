package se.gendut.klipp

import kotlin.math.abs

/** One session per paused drag. All clocks are monotonic milliseconds. */
internal class ScrubDrive(private val fps: Double, policy: String, private val meter: Meter = Meter()) {
    companion object {
        // A known finger has its own lift signal. Only untracked moves
        // need a timer, with extra room for a slow PLAYER drag.
        fun quietMs(player: Boolean, finger: Boolean) = when {
            finger -> 0L
            player -> 160L
            else -> 70L
        }
        const val LOCK_TIMEOUT = 150L
        private const val WINDOW = 60L
        private const val FAST = 2.5
        private const val SLOW = 1.2
        private const val SLOW_MS = 120L
        /** So many display frames must say slow: one long gap (a busy main thread, no finger events) reads as standing still. */
        private const val SLOW_TICKS = 5
        /** The player's time to get going before it can be behind: a drag begins with the touch slop's leap, ten slots at once. */
        private const val FIRST_MS = 350L
        fun lagLimit(fps: Double, speed: Double) = maxOf(4.0, fps * speed * 0.170)
        private const val LAG_MS = 100L
        private const val RATE_MS = 750L
        /** Fewer pictures a second than this and the stills serve better (a slow drag shows about as many of them). */
        private const val MIN_RATE = 5.0
        /** So many slots behind and over an edit point: the wrong clip on the screen (a slow drag over a cut lags less). */
        private const val CUT_LAG = 5L
        /**
         * So long before a split (seconds) the player's seek stands still. A time, not slots: with 25 fps material the frame
         * 80 ms before it never came, and a drag asks for that frame from half a slot past the one before (120 ms) on – two
         * slots at 25 fps, but six at 60 (the vivo: slot 161 of 168 was the last shown).
         */
        private const val SPLIT_S = 0.105
        /** Slower than this (seconds per second) the finger rests: the player's sharp picture may take its time. */
        private const val REST = 0.15
        /** So long at most a still stands for the player to catch up with it: its lead (80 ms) and the player's lag (90 ms). */
        const val HOLD_MS = 200L
        /** So long after the switch the player waits rather than step back; then the nearer picture shows (a creeping finger). */
        const val ONWARD_MS = 500L

        /**
         * The slots just before the places where a move on a clip's own start or end (whip, push …) splits the clip into two
         * items of the main player: a paused seek there showed nothing for 0.28–0.35 s, and the drag jumped seven frames.
         * [plan]: what the player plays (ProgramPlayback.shownPlan) – a pre-rendered move has no such split. Cuts between
         * clips are not among them (see otherScene), nor the older fades and transitions, which the stills don't draw.
         */
        fun splitSlots(plan: se.gendut.klipp.engine.LayerPlan?, fps: Double): Set<Long> {
            val out = HashSet<Long>()
            if (fps <= 0.0) return out
            fun first(sec: Double) = kotlin.math.ceil(sec * fps - 1e-3).toLong()
            val before = maxOf(2L, (SPLIT_S * fps).toLong())
            val segs = plan?.layers?.lastOrNull()?.segs.orEmpty()
            for (i in 1 until segs.size) {
                val a = segs[i - 1]
                val b = segs[i]
                val move = a.fx?.edgeMove == true || b.fx?.edgeMove == true
                val sameClip = a.clip != null && a.clip.id == b.clip?.id && abs(a.end - b.start) <= 1e-6
                if (move && sameClip && a.fx != b.fx && a.windows.isEmpty() && b.windows.isEmpty()) {
                    val split = first(b.start)
                    for (slot in maxOf(first(a.start), split - before) until split) out += slot
                }
            }
            return out
        }

        /**
         * Whether the player's picture takes over from the still. [seen]: the slot of the picture that is ON its surface –
         * drawn, and long enough ago to have reached the screen; one only released can still be on its way, and what the
         * still uncovered then was the frame before (the magnet held the finger on a cut: the clip before flashed). It takes
         * over on the finger's place, or no farther from it than the still ([still], its slot; the player's is the sharper) – but never with a picture of other
         * clips than the place's ([same]), however near, while the still has the right ones. [onward]: the finger's way (1, -1;
         * 0 = none): the picture never steps back against it, unless the still is of the wrong clip.
         */
        fun reveals(together: Boolean, seen: Long?, target: Long, still: Long?, same: (Long, Long) -> Boolean, onward: Int = 0): Boolean = when {
            !together || seen == null -> false
            !same(seen, target) -> false
            still == null -> abs(seen - target) <= 1
            !same(still, target) -> true
            (seen - still) * onward < 0 -> false
            else -> abs(seen - target) <= abs(still - target)
        }
    }

    enum class Mode { PLAYER, STILL }
    /** Accumulate even the short runs that end in a lag switch. Exclude fast throws and taps. */
    class Meter {
        var limited = false
            private set
        private var elapsed = 0L
        private var requested = 0
        private var shown = 0
        fun record(ms: Long, changes: Int, updates: Int) {
            elapsed += ms
            requested += changes
            shown += updates
            if (elapsed < RATE_MS) return
            val minimum = kotlin.math.floor(elapsed * MIN_RATE / 1000).toInt()
            if (requested >= minimum && shown < minimum) limited = true
            elapsed = 0L
            requested = 0
            shown = 0
        }
    }

    val limited get() = meter.limited
    private val forced = policy == "on"
    private val disabled = policy == "off" || limited && !forced
    var mode = if (disabled) Mode.STILL else Mode.PLAYER
        private set
    var reason = if (policy == "off") "off" else if (disabled) "rate" else "start"
        private set
    var speed = 0.0
        private set
    /** The finger's way: 1 forwards, -1 back, 0 at rest. */
    private var direction = 0
    /** The way the picture must not step back against when the player is uncovered, see [reveals]. */
    var onward = 0
        private set
    /** When the player's first picture behind the still was seen, since the last switch. */
    private var caught: Long? = null
    var lag = 0L
        private set
    var rate = 0.0
        private set
    private val history = ArrayDeque<Pair<Long, Double>>()
    private var behind: Long? = null
    private var slow: Long? = null
    private var slowTicks = 0
    private var entered = 0L
    private var since = 0L
    private var lagRetry = false
    /** Back from the stills of a split, no picture of the player's yet: its way back says nothing about its rate. */
    private var returning = false
    private var sentAt = 0L

    fun issue(now: Long, target: Long, previous: Long?, layered: Boolean, together: Boolean): Boolean {
        if (mode != Mode.PLAYER || target == previous) return false
        if (layered && previous != null && !together && now - sentAt < LOCK_TIMEOUT) return false
        sentAt = now
        return true
    }

    /**
     * Whether the still in sight stands: the player is drawing again ([seen], null until its first picture after the
     * switch) but hasn't come as far as the [still]. Replaced by the next one ahead of the finger the still would always
     * be ahead of the player too. Before that first picture nothing waits: it came 57–133 ms after the switch, or – the
     * vivo at 60 fps, another split in the way – never, and the picture stood 307 ms instead of 173.
     */
    fun holds(now: Long, seen: Long?, still: Long): Boolean {
        if (mode != Mode.PLAYER || seen == null) return false
        val from = caught ?: now.also { caught = it }
        return now - from < HOLD_MS && (still - seen) * onward > 0
    }

    private var changes = 0
    private var updates = 0
    private var previous: Long? = null
    private var lastShown: Long? = null

    /**
     * Count distinct pictures only when the finger requested at least the minimum rate. [beforeSplit]: the finger is on one
     * of the [splitSlots] – the stills take over before the seek there is asked for, and stay until the finger has passed.
     */
    fun sample(now: Long, position: Double, shown: Long?, complete: Boolean, otherScene: Boolean = false, beforeSplit: Boolean = false): Mode {
        val slot = Math.round(position * fps)
        lag = shown?.let { abs(slot - it) } ?: 0
        if (history.isEmpty()) { since = now; entered = now }
        history.addLast(now to position)
        while (history.size > 1 && history[1].first <= now - WINDOW) history.removeFirst()
        val (start, from) = history.first()
        if (now - start >= WINDOW) {
            speed = abs(position - from) * 1000 / (now - start)
            direction = if (speed <= REST) 0 else if (position > from) 1 else -1
        }
        onward = if (now - entered < ONWARD_MS) direction else 0
        if (disabled || limited && !forced) return mode
        if (mode == Mode.PLAYER) {
            if (previous != null && previous != slot) changes++
            previous = slot
            if (complete && shown != null && shown != lastShown) {
                if (lastShown != null) updates++
                lastShown = shown
            }
            if (now > since) rate = updates * 1000.0 / (now - since)
            behind = if (lag > lagLimit(fps, speed) && now - entered >= FIRST_MS) behind ?: now else null
            val stalled = behind?.let { now - it >= LAG_MS } == true
            if (!forced && speed > FAST) {
                switch(Mode.STILL, "fast", now)
            } else if (!forced && otherScene && lag >= CUT_LAG) {
                // the player still shows another clip than the finger is on: not waited out, as a slow picture of the same is
                switch(Mode.STILL, "cut", now)
            } else if (!forced && beforeSplit && speed > REST) {
                switch(Mode.STILL, "split", now)
            } else {
                if (now - since >= RATE_MS || stalled && !forced) {
                    if (!forced && !(returning && updates == 0)) meter.record(now - since, changes, updates)
                    returning = false
                    since = now
                    changes = 0
                    updates = 0
                }
                if (!forced && limited) switch(Mode.STILL, "rate", now)
                else if (!forced && stalled) switch(Mode.STILL, "lag", now)
            }
        } else {
            // A continually stalled decoder must not oscillate between modes every 180 ms.
            if (reason == "lag" && lagRetry && speed < SLOW) return mode
            if (speed >= SLOW) lagRetry = false
            slow = if (speed < SLOW && !(beforeSplit && speed > REST)) slow ?: now else null
            slowTicks = if (slow == null) 0 else slowTicks + 1
            if (slowTicks >= SLOW_TICKS && slow?.let { now - it >= SLOW_MS } == true) {
                lagRetry = reason == "lag"
                switch(Mode.PLAYER, "slow", now)
            }
        }
        return mode
    }

    private fun switch(next: Mode, why: String, now: Long) {
        returning = next == Mode.PLAYER && reason == "split"
        caught = null
        onward = direction
        mode = next
        reason = why
        slow = null
        slowTicks = 0
        behind = null
        entered = now
        since = now
        previous = null
        lastShown = null
        changes = 0
        updates = 0
    }
}

/** One ticket per visible video surface. Never wait on the UI or decoder thread.
 * Independent GL queues may miss a frame, so the first timeout frees everyone. */
internal class ScrubSwap(private val participants: List<(Long) -> Boolean>, private val budgetMs: Long = 24) {
    private val ready = java.util.concurrent.CountDownLatch(participants.size)
    private val arrived = BooleanArray(participants.size)

    internal fun arrive(stamp: Long): Boolean {
        if (ready.count == 0L) return false
        val index = participants.indexOfFirst { it(stamp) }
        if (index < 0) return false
        synchronized(arrived) {
            if (arrived[index]) return false
            arrived[index] = true
            ready.countDown()
            return ready.count != 0L
        }
    }

    fun beforeSwap(stamp: Long) {
        if (!arrive(stamp)) return
        try {
            if (!ready.await(budgetMs, java.util.concurrent.TimeUnit.MILLISECONDS)) cancel()
        } catch (_: InterruptedException) {
            cancel()
            Thread.currentThread().interrupt()
        }
    }

    fun cancel() { while (ready.count > 0) ready.countDown() }
}
