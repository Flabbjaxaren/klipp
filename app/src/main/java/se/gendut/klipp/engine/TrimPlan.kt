package se.gendut.klipp.engine

import kotlin.math.abs

/**
 * A trim as the engine takes it: which edge moves, and by how many ticks ([delta], later on the timeline = positive).
 * The edge lands on a whole frame, but never beyond what the file holds.
 */
internal data class TrimPlan(val startEdge: Boolean, val delta: Long) {
    companion object {
        /**
         * [inDelta]: how far the clip's start is dragged (s); when it isn't, [lengthDelta]: how much longer the clip gets.
         * [c]: the clip as the engine has it (null = not known: no limits). [mediaLen]: the file's length, asked only
         * when it is the limit; null = not known, no limit.
         */
        fun of(c: ClipSnap?, inDelta: Float, lengthDelta: Double, fps: Double, mediaLen: () -> Double?): TrimPlan =
            if (abs(inDelta) > 0.0001f) TrimPlan(true, startDelta(c, inDelta, fps, mediaLen))
            else TrimPlan(false, endDelta(c, lengthDelta, fps, mediaLen))

        private fun startDelta(c: ClipSnap?, moved: Float, fps: Double, mediaLen: () -> Double?): Long {
            if (c == null) return FrameTime.ticks(moved.toDouble(), fps)
            val delta = FrameTime.ticks(c.start + moved, fps) - secToTicks(c.start)
            if (c.text != null || c.hold != null) return delta
            val speed = abs(c.speed).coerceAtLeast(1e-6)
            // a reversed clip's start reads from after its source out
            val room = (if (c.reverse) mediaLen()?.let { len -> (len - (c.sourceIn + c.duration * speed)).coerceAtLeast(0.0) } else c.sourceIn)
                ?: return delta
            return delta.coerceAtLeast(-secToTicks(room / speed))
        }

        private fun endDelta(c: ClipSnap?, longer: Double, fps: Double, mediaLen: () -> Double?): Long {
            if (c == null) return FrameTime.ticks(longer, fps)
            val end = c.start + c.duration
            val delta = FrameTime.ticks(end + longer, fps) - secToTicks(end)
            if (c.text != null) return delta
            val speed = abs(c.speed).coerceAtLeast(1e-6)
            val room = outEdgeRoom(c.reverse, c.hold != null, c.sourceIn, c.duration, speed, mediaLen) ?: return delta
            val most = secToTicks(room / speed)
            // (a clip already past its file's end isn't cut shorter by a drag that makes it longer)
            return if (delta > most) most.coerceAtLeast(minOf(0L, delta)) else delta
        }
    }
}
