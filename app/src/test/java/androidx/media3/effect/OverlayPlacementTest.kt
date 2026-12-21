package androidx.media3.effect

import androidx.media3.common.util.Size
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Placement
import se.gendut.klipp.engine.toSettings

/** Media3's own matrix puts an overlay where the preview draws it: turned around the placement's anchor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayPlacementTest {
    private val w = 1920
    private val h = 1080

    private fun check(p: Placement, pw: Int, ph: Int) {
        val m = OverlayMatrixProvider().apply { configure(Size(w, h)) }
            .getTransformationMatrix(Size(pw, ph), p.toSettings(w.toFloat() / h, pw / w.toFloat(), ph / h.toFloat()))
        val th = Math.toRadians(p.rotation.toDouble())
        for ((x, y) in listOf(-1f to -1f, 1f to -1f, 0f to 0f, 1f to 1f)) {
            // px from the anchor, turned, at the anchor's place in the frame
            val dx = (x - p.ovX) / 2 * pw * p.scale
            val dy = (y - p.ovY) / 2 * ph * p.scale
            val wantX = (p.bgX + 1) / 2 * w + dx * cos(th) - dy * sin(th)
            val wantY = (p.bgY + 1) / 2 * h + dx * sin(th) + dy * cos(th)
            assertEquals("x of $x,$y in $p", wantX, (m[0] * x + m[4] * y + m[12] + 1.0) / 2 * w, 0.5)
            assertEquals("y of $x,$y in $p", wantY, (m[1] * x + m[5] * y + m[13] + 1.0) / 2 * h, 0.5)
        }
    }

    @Test fun anOverlayLandsWhereThePreviewDrawsIt() {
        for (rot in listOf(0f, 20f, -90f)) {
            check(Placement(0f, 0f, 0.3f, -0.2f, 0.7f, rot, 1f), w, h)
            check(Placement(-0.8f, -0.7f, -0.8f, -0.7f, 1f, rot, 1f), w, h)
            // a clip and a title partly outside the frame, and a tall roll on its way up
            check(Placement(0f, 0f, 1.4f, -1.2f, 0.8f, rot, 1f), w, h)
            check(Placement(-0.4f, -0.3f, -1.3f, -0.3f, 1f, rot, 1f), 2400, h)
            check(Placement(0f, 1f, 0f, 2.5f, 1f, rot, 1f), 1200, 4000)
        }
    }
}
