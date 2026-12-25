package se.gendut.klipp.engine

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
    /** Frames out of sight after which the person is given up (about 1.5 s at the analysed rate). */
    const val LOST_AFTER = 18

    /**
     * The box in [boxes] that is the person last seen as [last], [lost] analysed frames ago (0 = the frame before);
     * null = not in this frame.
     */
    fun same(last: PersonBox, boxes: List<PersonBox>, lost: Int = 0): PersonBox? {
        // (about the same size: someone much nearer or further is someone else)
        val alike = boxes.filter { b -> val k = b.h / last.h.coerceAtLeast(1e-4f); k > 0.5f && k < 2f }
        alike.maxByOrNull { it.iou(last) }?.takeIf { it.iou(last) >= SAME_IOU }?.let { return it }
        // (a little further for each frame out of sight – but never across the picture to someone else)
        val reach = REACH * (1f + 0.1f * lost).coerceAtMost(1.8f) * max(last.w, last.h)
        return alike.minByOrNull { hypot(it.cx - last.cx, it.cy - last.cy) }?.takeIf { hypot(it.cx - last.cx, it.cy - last.cy) <= reach }
    }

    /**
     * The person [start] – a box of [frames]`[at]` – through the frames: (source time, box) for every frame they were
     * found in, in time order.
     */
    fun follow(frames: List<Frame>, at: Int, start: PersonBox): List<Pair<Double, PersonBox>> {
        if (at !in frames.indices) return emptyList()
        fun run(order: Iterable<Int>): List<Pair<Double, PersonBox>> {
            val out = ArrayList<Pair<Double, PersonBox>>()
            var last = start
            var lost = 0
            for (i in order) {
                val hit = same(last, frames[i].boxes, lost)
                if (hit != null) { out += frames[i].t to hit; last = hit; lost = 0 }
                else if (!frames[i].extra && ++lost > LOST_AFTER) break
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
