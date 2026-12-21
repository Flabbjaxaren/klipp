package se.gendut.klipp.engine

/**
 * A mask tracked on a stabilized clip. The mask is laid on the stabilized picture (moved, turned and zoomed), while the
 * tracker reads the clip's file: started at the mask's own place it looked at something else there, and what it followed
 * held the camera's shake the stabilization had taken away. [srcX], [srcY]: the mask's middle ([cx], [cy], fractions of
 * the picture) in the file at the reference frame [ref]; [shown]: the file's track as it goes over the stabilized picture.
 */
internal class MaskOnStab(private val stab: Stabilization, aspect: Float, private val cx: Float, private val cy: Float, ref: Double) {
    private val w = 1000f * aspect
    private val h = 1000f
    val srcX: Float
    val srcY: Float
    /** How much larger the stabilized picture shows the file at the reference frame. */
    val scaleAtRef: Float

    init {
        val t = stab.transform(ref, w, h)
        val p = t.inverse().map((cx - 0.5f) * w, (cy - 0.5f) * h)
        srcX = p[0] / w + 0.5f
        srcY = p[1] / h + 0.5f
        scaleAtRef = scaleOf(t)
    }

    private fun scaleOf(t: Affine) = kotlin.math.hypot(t.a, t.c).coerceAtLeast(1e-3f)

    /** [size]: whether the mask follows the object's size (else it keeps its own, whatever the stabilization does). */
    fun shown(track: WindowTrack, size: Boolean = true): WindowTrack {
        val n = track.size
        val dx = FloatArray(n); val dy = FloatArray(n); val s = FloatArray(n)
        for (i in 0 until n) {
            val t = stab.transform(track.t0 + i * track.dt, w, h)
            val p = t.map((srcX + track.dx[i] - 0.5f) * w, (srcY + track.dy[i] - 0.5f) * h)
            dx[i] = p[0] / w + 0.5f - cx
            dy[i] = p[1] / h + 0.5f - cy
            s[i] = if (size) track.s[i] * scaleOf(t) / scaleAtRef else track.s[i]
        }
        return WindowTrack(track.t0, track.dt, dx, dy, s, track.q, track.smooth, track.r)
    }
}
