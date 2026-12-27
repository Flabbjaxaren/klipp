package se.gendut.klipp.engine

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** A person found in a frame: the box as fractions of the picture (0–1, upright), and how sure the detector is. */
data class PersonBox(val l: Float, val t: Float, val r: Float, val b: Float, val score: Float = 1f) {
    val w: Float get() = r - l
    val h: Float get() = b - t
    val cx: Float get() = (l + r) / 2f
    val cy: Float get() = (t + b) / 2f

    /** How much of the two boxes is shared (intersection over union). */
    fun iou(o: PersonBox): Float {
        val iw = min(r, o.r) - max(l, o.l)
        val ih = min(b, o.b) - max(t, o.t)
        if (iw <= 0f || ih <= 0f) return 0f
        val i = iw * ih
        return i / (w * h + o.w * o.h - i)
    }

    /**
     * Where a frame that follows the person aims: the middle of the box sideways, and the upper body – a third down
     * from its top, but never more than [AIM_DOWN_MOST] of the picture below it – so the head stays in the frame (the
     * box's own middle is the hips of someone standing). Without the limit a tall box – someone close, or standing in
     * a portrait clip framed for a landscape film – put the frame on the chest and cut the face off at its top (on
     * the vivo only the chin showed).
     */
    val aimX: Float get() = cx
    val aimY: Float get() = t + minOf(h * AIM_DOWN, AIM_DOWN_MOST)

    fun contains(x: Float, y: Float) = x in l..r && y in t..b

    companion object { const val AIM_DOWN = 0.3f; const val AIM_DOWN_MOST = 0.12f }
}

/**
 * Following one person through a clip (pure, testable): the detector finds every person in each analysed frame on its
 * own, and this keeps to the one that was chosen – the box that overlaps the last one, or the nearest of about its size –
 * forward and backward from the frame it was chosen in. A person out of sight for a moment (behind something, a missed
 * detection) is picked up again near where they were; one who is gone stays gone – the frame never jumps to someone
 * else across the picture.
 */
object PersonFollow {
    /**
     * One analysed frame: its source time (s in the file) and the persons found in it. [extra]: analysed besides the
     * regular ones ([Reframe.Sampler.extra]) – a person missing in it doesn't count towards [LOST_AFTER].
     */
    class Frame(val t: Double, val boxes: List<PersonBox>, val extra: Boolean = false)

    /** Overlap that counts as the same person at once. */
    private const val SAME_IOU = 0.2f
    /** Without overlap: how far the centre may have gone, in the last box's larger side (grows while the person is out of sight). */
    private const val REACH = 0.6f
    /**
     * The most that may be, as a fraction of the picture: a tall box (someone close) would otherwise reach across it to
     * someone else. What a person 0.6 of the picture high has from one frame to the next – far more than anyone moves
     * in a twelfth of a second.
     */
    private const val REACH_MOST = 0.36f
    /** Frames out of sight after which the person is given up (about 1.5 s at the analysed rate). */
    const val LOST_AFTER = 18

    /**
     * The box in [boxes] that is the person last seen as [last], [lost] analysed frames ago (0 = the frame before);
     * null = not in this frame.
     */
    fun same(last: PersonBox, boxes: List<PersonBox>, lost: Int = 0): PersonBox? {
        // (about the same size: someone much nearer or further is someone else)
        val alike = boxes.filter { alike(it, last) }
        alike.maxByOrNull { it.iou(last) }?.takeIf { it.iou(last) >= SAME_IOU }?.let { return it }
        return alike.minByOrNull { distance(it, last) }?.takeIf { distance(it, last) <= reach(last, lost) }
    }

    /** How far from [last] the person may be: a little further for each frame out of sight – but never across the picture to someone else. */
    private fun reach(last: PersonBox, lost: Int): Float =
        (REACH * (1f + 0.1f * lost).coerceAtMost(1.8f) * max(last.w, last.h)).coerceAtMost(REACH_MOST)

    private fun distance(a: PersonBox, b: PersonBox): Float = hypot(a.cx - b.cx, a.cy - b.cy)

    private fun alike(b: PersonBox, last: PersonBox): Boolean { val k = b.h / last.h.coerceAtLeast(1e-4f); return k > 0.5f && k < 2f }

    /** How far someone goes in a second of the analysed direction (backward in time too), as fractions of the picture. */
    private class Speed(val x: Float, val y: Float)

    private fun speedOf(from: PersonBox, to: PersonBox, dt: Double): Speed? =
        if (dt <= 0.0) null else Speed(((to.cx - from.cx) / dt).toFloat(), ((to.cy - from.cy) / dt).toFloat())

    /** [box] after [dt] seconds at [speed] (null = not known: where it was). */
    private fun ahead(box: PersonBox, speed: Speed?, dt: Double): PersonBox {
        if (speed == null) return box
        val x = (speed.x * dt).toFloat(); val y = (speed.y * dt).toFloat()
        return box.copy(l = box.l + x, t = box.t + y, r = box.r + x, b = box.b + y)
    }

    /**
     * Someone else in the picture: [box] last confirmed at [seen], going at [speed]. [observed] keeps an uncertain
     * match in memory without counting it as evidence of its position or speed. [sure]: the sure frames in a row up to
     * then. A lone box at their place is theirs when it overlaps [box] more than [doubt] times what it overlaps the
     * followed person's last one: [ALONE], [BESIDE] or [COVERED].
     */
    private data class Other(val box: PersonBox, val seen: Double, val doubt: Float, val sure: Int, val speed: Speed? = null, val observed: Double = seen) {
        fun ahead(t: Double): PersonBox = ahead(box, speed, abs(t - seen))
    }

    /** Overlap from which a box can be a known other person's. */
    private const val OTHER_IOU = 0.35f
    /** The sure frames in a row before a lone box counts as the other's ([ALONE]); one could have been the followed person. */
    private const val SURE_AFTER = 2
    /** How much nearer (of the picture) a box must be to someone missing than to the followed one to be theirs. */
    private const val NEARER = 0.01f
    /** Overlaps this near each other are equally good. */
    private const val EVEN = 0.02f
    /** How far from a common movement someone may be, in their box's width. */
    private const val TOGETHER = 0.15f
    /** The other was surely seen in the last frames and the followed one wasn't: a box there is the other's. */
    private const val ALONE = 0f
    /** Both were seen (or neither): the box must be clearly nearer the other – two passing each other are easily mixed up. */
    private const val BESIDE = 1.5f
    /** The followed one stands in front of the other: a box that overlaps the followed one's last is theirs. */
    private const val COVERED = Float.MAX_VALUE
    /** How long (s) someone not found beside the followed one is remembered: an older place says nothing about where they are now. */
    private const val MISSED_FOR = 1.5
    /** The most of them remembered at once. */
    private const val MISSED_MOST = 3
    /** A box with this much of it (or of the followed one's) shared with the followed one's is another look at the same person. */
    private const val SAME_BODY = 0.75f

    /** How much of the smaller box lies in the other one. */
    private fun shared(a: PersonBox, b: PersonBox): Float {
        val i = (min(a.r, b.r) - max(a.l, b.l)).coerceAtLeast(0f) * (min(a.b, b.b) - max(a.t, b.t)).coerceAtLeast(0f)
        return i / min(a.w * a.h, b.w * b.h).coerceAtLeast(1e-6f)
    }

    /**
     * For each of [others] the index in [boxes] of the box that is theirs, -1 = none clearly is; no box is given to two.
     * [near]: how much each box overlaps the followed person's last one, [t]: this frame's time, [prev]: the time of the
     * last frame that was settled. A box counts as theirs where they were, or where they would be at the speed they had.
     *
     * The pairs are chosen together, for the most overlap in all. One at a time – even the best pair first – goes wrong
     * when a group moves or the camera pans: one of them takes the box of the next, whose own box is then left over and
     * looks like the followed person. So as many as possible of those seen in the frame before get a box; one who was
     * already missed then may still be missed, and doesn't push the others off their places.
     */
    private fun match(others: List<Other>, boxes: List<PersonBox>, near: List<Float>, prev: Double, t: Double): List<Int> {
        if (others.isEmpty()) return emptyList()
        val worth = others.map { o ->
            val ahead = o.ahead(t)
            boxes.mapIndexed { k, b ->
                val overlap = max(b.iou(o.box), b.iou(ahead))
                // (with another box where the followed one was, this one need only be nearer the other)
                val doubt = if (near.indices.any { it != k && near[it] >= SAME_IOU }) min(o.doubt, 1f) else o.doubt
                if (overlap < OTHER_IOU || overlap <= doubt * near[k]) 0.0 else overlap + if (o.seen == prev) 1.0 else 0.0
            }
        }
        return assign(worth, max(boxes.size, others.size)).mapIndexed { n, k -> if ((worth[n].getOrNull(k) ?: 0.0) > 0.0) k else -1 }
    }

    /**
     * A column of its own for each row, with the greatest sum of [worth] (the Hungarian method). [columns]: at least as
     * many as the rows; those past the end of a row are worth nothing.
     */
    private fun assign(worth: List<List<Double>>, columns: Int): IntArray {
        // (rows and columns count from 1; 0 = none)
        val u = DoubleArray(worth.size + 1)
        val v = DoubleArray(columns + 1)
        val rowOf = IntArray(columns + 1)
        val from = IntArray(columns + 1)
        for (row in 1..worth.size) {
            rowOf[0] = row
            var c = 0
            val least = DoubleArray(columns + 1) { Double.POSITIVE_INFINITY }
            val done = BooleanArray(columns + 1)
            do {
                done[c] = true
                val r = rowOf[c]
                var step = Double.POSITIVE_INFINITY
                var next = 0
                for (k in 1..columns) if (!done[k]) {
                    val cost = -(worth[r - 1].getOrNull(k - 1) ?: 0.0) - u[r] - v[k]
                    if (cost < least[k]) { least[k] = cost; from[k] = c }
                    if (least[k] < step) { step = least[k]; next = k }
                }
                for (k in 0..columns) if (done[k]) { u[rowOf[k]] += step; v[k] -= step } else least[k] -= step
                c = next
            } while (rowOf[c] != 0)
            while (c != 0) { rowOf[c] = rowOf[from[c]]; c = from[c] }
        }
        val out = IntArray(worth.size)
        for (k in 1..columns) if (rowOf[k] != 0) out[rowOf[k] - 1] = k - 1
        return out
    }

    /** Everyone moved by ([dx], [dy]): [boxOf] is the index of each person's box, -1 = none. */
    private class Together(val boxOf: IntArray, val dx: Float, val dy: Float)

    /**
     * The smallest movement common to [people] that gives every one of [boxes] to one of them (null = there is none).
     * [needed]: that one must have a box.
     */
    private fun together(people: List<PersonBox>, boxes: List<PersonBox>, needed: Int = -1): Together? {
        val first = boxes[0]
        var best: Together? = null
        for (p in people) {
            if (!alike(first, p)) continue
            val dx = first.cx - p.cx; val dy = first.cy - p.cy
            if (best != null && hypot(dx, dy) >= hypot(best.dx, best.dy)) continue
            val boxOf = IntArray(people.size) { -1 }
            var all = true
            for ((k, b) in boxes.withIndex()) {
                var to = -1
                var least = Float.MAX_VALUE
                for ((n, q) in people.withIndex()) if (boxOf[n] < 0 && alike(b, q)) {
                    val off = hypot(b.cx - q.cx - dx, b.cy - q.cy - dy)
                    if (off <= TOGETHER * q.w && off < least) { least = off; to = n }
                }
                if (to < 0) { all = false; break }
                boxOf[to] = k
            }
            if (all && (needed < 0 || boxOf[needed] >= 0)) best = Together(boxOf, dx, dy)
        }
        return best
    }

    /** With the followed one at [who] and another at [other]: whether [hit] and [theirs] fit as well the other way round. */
    private fun swapped(who: PersonBox, other: PersonBox, hit: PersonBox, theirs: PersonBox): Boolean {
        val so = hit.iou(who) + theirs.iou(other)
        val swap = theirs.iou(who) + hit.iou(other)
        if (so > 0f || swap > 0f) return swap >= so - EVEN
        return distance(theirs, who) + distance(hit, other) < distance(hit, who) + distance(theirs, other) - NEARER
    }

    /**
     * Whether [hit] could as well be one of [others] ([theirs]: the index of each one's box, -1 = missing): judged both by
     * where everyone was and by where they were going. Two who pass each other look, by place alone, as if they turned back.
     */
    private fun unclear(hit: PersonBox, last: PersonBox, ahead: PersonBox, others: List<Other>, theirs: List<Int>, boxes: List<PersonBox>, t: Double): Boolean {
        for ((n, o) in others.withIndex()) {
            val to = o.ahead(t)
            if (theirs[n] >= 0) {
                val b = boxes[theirs[n]]
                if (swapped(last, o.box, hit, b) || swapped(ahead, to, hit, b)) return true
            } else if (o.doubt != COVERED && distance(to, o.box) > TOGETHER * o.box.w) {
                val overlap = hit.iou(to)
                if (overlap >= OTHER_IOU && overlap >= hit.iou(ahead) - EVEN) return true
            }
        }
        return false
    }

    /**
     * The person [start] – a box of [frames]`[at]` – through the frames: (source time, box) for every frame they were
     * found in, in time order. The others in the picture are kept track of from the frames the person is in: when only
     * someone standing near is left, that is not the person, however close. Those not found in a frame the person is in
     * (covered by them, or missed by the detector) are remembered for [MISSED_FOR], at most [MISSED_MOST] of them – so
     * the others are never more than the boxes of one frame and those.
     *
     * The most overlap in all decides; that everyone moved alike (a panning camera) decides only who the others are, and
     * when the two disagree, or two answers are as good, no one is taken in that frame and everyone is kept as they were.
     *
     * Known risk: someone who comes into the picture while the followed person is out of sight is not known as someone
     * else. Coming within reach of the place the person was last seen, before the person is given up ([LOST_AFTER]),
     * they are taken for them: the frame pans over to the wrong person and stays with them.
     */
    fun follow(frames: List<Frame>, at: Int, start: PersonBox): List<Pair<Double, PersonBox>> {
        if (at !in frames.indices) return emptyList()
        fun run(order: Iterable<Int>): List<Pair<Double, PersonBox>> {
            val out = ArrayList<Pair<Double, PersonBox>>()
            var last = start
            var lastAt = frames[at].t
            var speed: Speed? = null
            var lost = 0
            var others = frames[at].boxes.filter { it != start && shared(it, start) < SAME_BODY }.map { Other(it, lastAt, BESIDE, 1) }
            // (the last settled frame: one in doubt changes nothing, so the next is judged from the same places)
            var prev = lastAt
            var unsure = false
            var ambiguousPan = false
            for (i in order) {
                val t = frames[i].t
                val boxes = frames[i].boxes
                val near = boxes.map { it.iou(last) }
                var theirs = match(others, boxes, near, prev, t).toMutableList()
                val free = boxes.indices.filter { it !in theirs }
                val left = free.map { boxes[it] }
                // When a neighbour first enters, prefer a clear continuation of known motion
                // over a different face landing closer to the previous position.
                val predicted = ahead(last, speed, abs(t - lastAt))
                val continuing = if (others.isEmpty() && speed != null && left.size > 1)
                    left.singleOrNull { it.iou(predicted) >= SAME_BODY } else null
                var hit = continuing ?: same(last, left, lost)
                var pick = if (hit == null) -1 else free[left.indexOfFirst { it === hit }]
                // A stranger entering the frame gives no evidence about the previous pair.
                // Only a group match including the target can resolve an ambiguous pan.
                var needsGroupMatch = ambiguousPan
                var doubt = false
                var motionConfirmed = false

                // everyone moved alike: with no one gone, or without the followed one
                val known = others.indices.filter { others[it].seen == prev && others[it].sure > 0 }
                if (boxes.size >= 2 && known.isNotEmpty()) {
                    val people = known.map { others[it].box }
                    var moved: Together? = null
                    var withLast = false
                    if (boxes.size == known.size + 1) {
                        if (lastAt == prev && known.size == others.size) { moved = together(listOf(last) + people, boxes, 0); withLast = true }
                    } else if (boxes.size <= known.size) {
                        moved = together(people, boxes)
                        val stayed = if (moved != null && lastAt == prev) together(listOf(last) + people, boxes, 0) else null
                        if (moved != null && stayed != null) {
                            // (evenly spaced: the followed one gone in a pan, or another one missed – the speed so far tells)
                            val v = speed
                            if (v == null) doubt = true else {
                                val x = (v.x * abs(t - lastAt)).toFloat(); val y = (v.y * abs(t - lastAt)).toFloat()
                                val gone = hypot(moved.dx - x, moved.dy - y)
                                val here = hypot(stayed.dx - x, stayed.dy - y)
                                if (abs(gone - here) <= TOGETHER * last.w) doubt = true
                                else if (here < gone) { moved = stayed; withLast = true }
                            }
                        }
                    }
                    if (moved != null && !doubt) {
                        if (withLast) needsGroupMatch = false
                        val first = if (withLast) 1 else 0
                        if (withLast && moved.boxOf[0] != pick) {
                            // A neighbour may move exactly onto the target's old position.
                            // Without a motion history neither interpretation is safe.
                            val v = speed
                            val pan = moved.boxOf[0]
                            if (known.size != 1 || v == null || pick < 0 || pan < 0) {
                                doubt = true
                            } else if (distance(predicted, boxes[pan]) + NEARER < distance(predicted, boxes[pick])) {
                                motionConfirmed = true
                                pick = pan
                                hit = boxes[pan]
                                theirs[known.single()] = moved.boxOf[1]
                            } else if (distance(predicted, boxes[pick]) + NEARER >= distance(predicted, boxes[pan])) doubt = true
                        } else {
                            theirs = MutableList(others.size) { -1 }
                            known.forEachIndexed { k, n -> theirs[n] = moved.boxOf[k + first] }
                            if (!withLast) { hit = null; pick = -1 }
                        }
                    }
                }

                // Carry every unresolved group decision across missed detections.
                if (doubt) ambiguousPan = true
                if (needsGroupMatch) doubt = true
                val found = hit
                if (found != null && !doubt) {
                    // not where the followed one was, and nearer someone missing: theirs
                    val nearest = if (near[pick] >= SAME_IOU) null else others.indices.filter { theirs[it] < 0 && alike(found, others[it].box) }
                        .minByOrNull { distance(others[it].box, found) }
                        ?.takeIf { n -> distance(others[n].box, found).let { it <= reach(others[n].box, 0) && it < distance(last, found) - NEARER } }
                    if (nearest != null) { theirs[nearest] = pick; hit = null }
                    else if (!motionConfirmed) doubt = unclear(found, last, predicted, others, theirs, boxes, t)
                }

                // (once in doubt, a box that is no one's keeps it so)
                if (doubt || (unsure && hit == null && boxes.indices.any { it !in theirs })) {
                    unsure = true
                    if (abs(t - prev) > MISSED_FOR) break
                    others = others.filter { abs(t - it.observed) <= MISSED_FOR }
                    if (!frames[i].extra && ++lost > LOST_AFTER) break
                    continue
                }

                fun moveTo(o: Other, b: PersonBox, doubt: Float, sure: Int) =
                    Other(b, t, doubt, sure, if (o.seen == prev) speedOf(o.box, b, abs(t - o.seen)) else null)
                val now = hit
                if (now != null) {
                    ambiguousPan = false
                    out += t to now
                    speed = if (lastAt == prev) speedOf(last, now, abs(t - lastAt)) else null
                    last = now; lastAt = t; lost = 0; unsure = false
                    val seen = ArrayList<Other>()
                    boxes.forEachIndexed { k, b ->
                        if (k == pick) return@forEachIndexed
                        var n = theirs.indexOf(k)
                        if (n < 0 && shared(b, now) >= SAME_BODY) return@forEachIndexed
                        // (too fast to overlap: someone who was there a frame ago, for their speed)
                        if (n < 0) {
                            n = others.indices.filter { theirs[it] < 0 && others[it].seen == prev && alike(b, others[it].box) && distance(others[it].box, b) <= reach(others[it].box, 0) }
                                .minByOrNull { distance(others[it].box, b) } ?: -1
                            if (n >= 0) theirs[n] = k
                        }
                        seen += if (n >= 0) moveTo(others[n], b, BESIDE, 1) else Other(b, t, BESIDE, 1)
                    }
                    // (first those the search could reach from here, then the ones seen last, then the nearest)
                    val missing = others.filterIndexed { n, o -> theirs[n] < 0 && abs(t - o.observed) <= MISSED_FOR }
                    val missed = missing
                        .sortedWith(compareBy({ distance(it.box, now) > reach(now, LOST_AFTER) }, { abs(t - it.seen) }, { distance(it.box, now) }))
                        .take(MISSED_MOST)
                    others = seen + missed.map { it.copy(doubt = if (it.box.iou(now) > 0f) COVERED else BESIDE, sure = 0) }
                } else {
                    others = others.mapIndexedNotNull { n, o ->
                        val k = theirs[n]
                        val fresh = o.seen == prev && o.sure > 0
                        when {
                            k < 0 -> o.copy(doubt = BESIDE, sure = 0).takeIf { abs(t - o.observed) <= MISSED_FOR }
                            // sure: seen in the frame before too, or not nearer the followed one's place than they were
                            fresh || near[k] < SAME_IOU || near[k] < o.box.iou(last) -> {
                                val sure = (if (fresh) o.sure else 0) + 1
                                moveTo(o, boxes[k], if (sure >= SURE_AFTER) ALONE else BESIDE, sure)
                            }
                            // it may be the followed one: no one is moved there
                            else -> o.copy(doubt = BESIDE, sure = 0, observed = t)
                        }
                    }
                    if (!frames[i].extra && ++lost > LOST_AFTER) break
                }
                prev = t
            }
            return out
        }
        val after = run(at + 1 until frames.size)
        val before = run((at - 1 downTo 0))
        return before.asReversed() + (frames[at].t to start) + after
    }

    /** The aim points of a followed person, as [Reframe.plan] takes them: (source time, x, y as fractions of the picture). */
    fun centers(track: List<Pair<Double, PersonBox>>): List<Triple<Double, Float, Float>> = track.map { (t, b) -> Triple(t, b.aimX, b.aimY) }

    /** The followed person's box at source time [t] (between two analysed frames: in between); null outside the track or in a gap of over a second. */
    fun at(track: List<Pair<Double, PersonBox>>, t: Double): PersonBox? {
        if (track.isEmpty()) return null
        val i = track.binarySearch { it.first.compareTo(t) }
        if (i >= 0) return track[i].second
        val n = -i - 1
        if (n == 0) return track.first().second.takeIf { track.first().first - t < 0.25 }
        if (n == track.size) return track.last().second.takeIf { t - track.last().first < 0.25 }
        val (ta, a) = track[n - 1]; val (tb, b) = track[n]
        if (tb - ta > 1.0) return null
        val u = ((t - ta) / (tb - ta)).toFloat()
        fun mix(x: Float, y: Float) = x + (y - x) * u
        return PersonBox(mix(a.l, b.l), mix(a.t, b.t), mix(a.r, b.r), mix(a.b, b.b), mix(a.score, b.score))
    }

    /**
     * The persons of a frame worth showing to choose from: sure enough ([SHOWN_SCORE]; a box filling most of the frame
     * [WHOLE_SCORE] – a blurred room with no one in it came out as a "person" filling the frame at 0.48 on the vivo,
     * while a real person filling it scored 0.89 and one seated in profile against the light less than 0.55), not tiny,
     * the most certain first, at most [most]. Following one through the clip still takes the detector's lower scores.
     */
    fun shown(boxes: List<PersonBox>, most: Int = 6): List<PersonBox> =
        boxes.filter { it.score >= (if (it.w * it.h >= WHOLE_AREA) WHOLE_SCORE else SHOWN_SCORE) && it.h >= 0.08f && it.w >= 0.02f }
            .sortedByDescending { it.score }.take(most).sortedBy { it.cx }

    const val SHOWN_SCORE = 0.4f
    const val WHOLE_SCORE = 0.6f
    const val WHOLE_AREA = 0.7f
}
