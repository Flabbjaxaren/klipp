package se.gendut.klipp.engine

import kotlin.math.abs

/** The project's frames for captions: whole frames at the exact rate (23.976 = 24000/1001 …), [frames] of them. */
internal class CaptionGrid(fps: Double, duration: Double, lastWord: Double) {
    private val rate = FrameTime.rate(fps)
    private val perSecond = rate.first.toDouble() / rate.second

    /** The project's length; not known: ten seconds past the last word. (Always one frame, or there is nowhere to show a word.) */
    val frames: Long = floor(if (duration.isFinite() && duration > 0.0) duration else lastWord + 10.0).coerceAtLeast(1L)
    val seconds: Double get() = time(frames)

    fun time(frame: Long): Double = frame.toDouble() * rate.second / rate.first
    fun floor(sec: Double): Long = Math.floor(sec * perSecond + EPS).toLong()
    fun ceil(sec: Double): Long = Math.ceil(sec * perSecond - EPS).toLong()
    fun near(sec: Double): Long = Math.round(sec * perSecond)

    private companion object { const val EPS = 1e-4 }
}

/**
 * When finished blocks of text are on screen: with their speech, long enough to be read, on whole frames, at the visible
 * cuts nearby, [CaptionProfile.gapFrames] apart or clearly apart.
 */
internal class CaptionTiming(private val p: CaptionProfile, private val grid: CaptionGrid, cuts: List<Double>) {
    /** A block: when its words are spoken (s) and its number of characters. */
    class Block(val start: Double, val end: Double, val chars: Int)

    private val cutFrames = cuts.filter { it.isFinite() && it > 0.0 }.map { grid.near(it) }.filter { it in 1 until grid.frames }.distinct().sorted().toLongArray()
    private val gap = p.gapFrames.toLong()
    private val least = grid.ceil(p.minSeconds).coerceAtLeast(1L)
    private val most = maxOf(grid.floor(p.maxSeconds), least)
    private val near = grid.floor(p.snapSeconds)

    /** The cut nearest [frame], no further than the profile's distance; -1: none. */
    private fun cutNear(frame: Long): Long {
        if (!p.snap || cutFrames.isEmpty()) return -1L
        val at = cutFrames.binarySearch(frame).let { if (it < 0) -it - 1 else it }
        var best = -1L
        for (k in at - 1..at) {
            val c = cutFrames.getOrNull(k) ?: continue
            if (abs(c - frame) <= near && (best < 0 || abs(c - frame) < abs(best - frame))) best = c
        }
        return best
    }

    private fun toRead(b: Block, cps: Double) = grid.ceil(b.chars / cps).coerceIn(least, most)

    /** Each block's first frame and the frame after its last. At most [CaptionGrid.frames] blocks. */
    fun place(blocks: List<Block>): List<Pair<Long, Long>> {
        val n = blocks.size
        if (n == 0) return emptyList()
        require(n <= grid.frames) { "more captions than frames" }
        val need = LongArray(n) { toRead(blocks[it], p.maxCps) }
        val spoken = LongArray(n) { grid.ceil(blocks[it].end).coerceIn(1L, grid.frames) }
        val pinned = BooleanArray(n)
        val s = LongArray(n) { i ->
            // Start on the frame containing the onset, including a half-frame onset.
            val own = grid.floor(blocks[i].start).coerceIn(0L, grid.frames - 1)
            val c = cutNear(own)
            // (not onto a cut the words are over by, where the next block begins, or while the block before is still said)
            val next = blocks.getOrNull(i + 1)?.let { grid.floor(it.start) } ?: grid.frames
            val said = if (i == 0) 0L else spoken[i - 1] - grid.floor(CUT_SHORT)
            if (c >= 0 && (if (c <= own) c >= said else c < minOf(spoken[i], next))) { pinned[i] = true; c } else own
        }
        share(s, need, spoken, pinned)
        val at = spread(s, blocks, need)
        return List(n) { i -> at[i] to endOf(i, at, blocks, need, spoken) }
    }

    /** A block with too little time to be read takes some from its neighbours, where they can spare it. */
    private fun share(s: LongArray, need: LongArray, spoken: LongArray, pinned: BooleanArray) {
        val early = grid.floor(EARLY); val late = grid.floor(LATE)
        for (i in s.indices) {
            fun lacks() = need[i] - ((if (i + 1 < s.size) s[i + 1] - gap else grid.frames) - s[i])
            if (lacks() > 0 && !pinned[i]) {
                val free = if (i == 0) 0L else maxOf(s[i - 1] + need[i - 1], spoken[i - 1]) + gap
                s[i] -= minOf(lacks(), early, s[i] - free).coerceAtLeast(0L)
            }
            if (lacks() > 0 && i + 1 < s.size && !pinned[i + 1]) {
                val room = (if (i + 2 < s.size) s[i + 2] - gap else grid.frames) - s[i + 1] - need[i + 1]
                s[i + 1] += minOf(lacks(), late, room).coerceAtLeast(0L)
            }
        }
    }

    /**
     * The starts moved as little as it takes for every block to have a place inside the project: later first, and back from
     * the project's end. Less time each when there isn't room; at last one frame each without gaps.
     */
    private fun spread(s: LongArray, blocks: List<Block>, need: LongArray): LongArray {
        val floors = LongArray(s.size) { i ->
            val b = blocks[i]
            // (words heard in no time at all: their times say nothing, so they are given what it takes to read them)
            if (b.chars > (b.end - b.start) * p.maxCps * IMPOSSIBLE) need[i] else minOf(need[i], Math.ceil(least * HELD).toLong())
        }
        for (k in doubleArrayOf(1.0, 0.5, 0.25, 0.0)) tryPlace(s, LongArray(s.size) { (floors[it] * k).toLong().coerceAtLeast(1L) }, gap)?.let { return it }
        return checkNotNull(tryPlace(s, LongArray(s.size) { 1L }, 0L))
    }

    private fun tryPlace(from: LongArray, floors: LongArray, gap: Long): LongArray? {
        val s = from.copyOf()
        s[0] = s[0].coerceAtLeast(0L)
        for (i in 1 until s.size) s[i] = maxOf(s[i], s[i - 1] + floors[i - 1] + gap)
        var limit = grid.frames
        for (i in s.indices.reversed()) {
            s[i] = minOf(s[i], limit - floors[i])
            limit = s[i] - gap
        }
        return s.takeIf { it[0] >= 0L }
    }

    private fun endOf(i: Int, s: LongArray, blocks: List<Block>, need: LongArray, spoken: LongArray): Long {
        val last = i == s.size - 1
        // (with no room for the gap either, [spread] left the blocks edge to edge)
        val limit = if (last) grid.frames else (s[i + 1] - gap).let { if (it > s[i]) it else s[i + 1] }
        val top = minOf(limit, s[i] + most)
        val held = maxOf(spoken[i] + grid.floor(p.extension), s[i] + least)
        var e = maxOf(spoken[i], minOf(s[i] + toRead(blocks[i], p.targetCps), held)).coerceIn(s[i] + 1, maxOf(top, s[i] + 1))
        val close = grid.floor(CLOSE)
        // a short gap reads as flicker
        if (!last && limit - e <= close && limit <= top) e = limit
        val c = cutNear(e)
        if (c > s[i]) {
            val to = c - gap
            val clear = last || limit - to == 0L || limit - to > close
            if (clear && to in s[i] + 1..top && to - s[i] >= minOf(e - s[i], need[i]) && to >= spoken[i] - grid.floor(CUT_SHORT)) e = to
        }
        return e
    }

    private companion object {
        /** How much before its speech a block may begin, and how much after, to be readable (s). */
        const val EARLY = 0.2
        const val LATE = 0.16
        /** The part of the shortest time a block keeps although the next one's speech begins. */
        const val HELD = 0.7
        /** Speech this many times faster than the highest reading speed isn't speech. */
        const val IMPOSSIBLE = 2.2
        /** Gaps up to this long are closed (s). */
        const val CLOSE = 0.4
        /** How much before the last word's end a block may end to be off at a cut (s). */
        const val CUT_SHORT = 0.08
    }
}
