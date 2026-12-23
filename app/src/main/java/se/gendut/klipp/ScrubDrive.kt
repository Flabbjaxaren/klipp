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
         * Whether the player's picture takes over from the still. [seen]: the slot of the picture that is ON its surface –
         * drawn, and long enough ago to have reached the screen; one only released can still be on its way, and what the
         * still uncovered then was the frame before (the magnet held the finger on a cut: the clip before flashed). It takes
         * over on the finger's place, or nearer to it than the still ([still], its slot) – but never with a picture of other
         * clips than the place's ([same]), however near, while the still has the right ones.
         */
        fun reveals(together: Boolean, seen: Long?, target: Long, still: Long?, same: (Long, Long) -> Boolean): Boolean = when {
            !together || seen == null -> false
            seen == target -> true
            !same(seen, target) -> false
            still == null -> abs(seen - target) <= 1
            else -> !same(still, target) || abs(seen - target) < abs(still - target)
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
    private var sentAt = 0L

    fun issue(now: Long, target: Long, previous: Long?, layered: Boolean, together: Boolean): Boolean {
        if (mode != Mode.PLAYER || target == previous) return false
        if (layered && previous != null && !together && now - sentAt < LOCK_TIMEOUT) return false
        sentAt = now
        return true
    }

    private var changes = 0
    private var updates = 0
    private var previous: Long? = null
    private var lastShown: Long? = null

    /** Count distinct pictures only when the finger requested at least the minimum rate. */
    fun sample(now: Long, position: Double, shown: Long?, complete: Boolean, otherScene: Boolean = false): Mode {
        val slot = Math.round(position * fps)
        lag = shown?.let { abs(slot - it) } ?: 0
        if (history.isEmpty()) { since = now; entered = now }
        history.addLast(now to position)
        while (history.size > 1 && history[1].first <= now - WINDOW) history.removeFirst()
        val (start, from) = history.first()
        if (now - start >= WINDOW) speed = abs(position - from) * 1000 / (now - start)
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
            } else {
                if (now - since >= RATE_MS || stalled && !forced) {
                    if (!forced) meter.record(now - since, changes, updates)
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
            slow = if (speed < SLOW) slow ?: now else null
            slowTicks = if (slow == null) 0 else slowTicks + 1
            if (slowTicks >= SLOW_TICKS && slow?.let { now - it >= SLOW_MS } == true) {
                lagRetry = reason == "lag"
                switch(Mode.PLAYER, "slow", now)
            }
        }
        return mode
    }

    private fun switch(next: Mode, why: String, now: Long) {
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
