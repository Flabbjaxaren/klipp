package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A snap caught holds until the finger is well away: a finger resting at the edge of the reach doesn't buzz. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StickySnapTest {
    private val st = EditorState()
    private val cands = listOf(0f, 5f, 8f)

    @Test fun aCaughtPointHoldsPastTheReachItCaughtIn() {
        // caught within 0.1 s
        assertEquals(5f, st.stickySnap(5.09f, cands, 0.1f, null)!!.second, 1e-6f)
        // not caught at 0.12 s with nothing held …
        assertNull(st.stickySnap(5.12f, cands, 0.1f, null))
        // … but held there once caught, until past 1.8 × the reach
        assertEquals(5f, st.stickySnap(5.12f, cands, 0.1f, 5f)!!.second, 1e-6f)
        assertEquals(5f, st.stickySnap(5.17f, cands, 0.1f, 5f)!!.second, 1e-6f)
        assertNull(st.stickySnap(5.19f, cands, 0.1f, 5f))
    }

    @Test fun aFingerJitteringAtTheEdgeCatchesOnce() {
        var held: Float? = null
        var catches = 0
        for (i in 0 until 40) {
            val t = 5f + if (i % 2 == 0) 0.095f else 0.105f
            val s = st.stickySnap(t, cands, 0.1f, held)?.second
            if (s != held && s != null) catches++
            held = s
        }
        assertEquals(1, catches)
    }
}
