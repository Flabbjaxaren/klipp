package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90cTrackingGuardTest {
    private val a = Uri.parse("file:///media/a.mp4")
    private val b = Uri.parse("file:///media/b.mp4")
    private val c = Uri.parse("file:///media/c.mp4")
    private fun clip(uri: Uri = a, item: Long = 1, gen: Int = 2) = ColorClip(1L, "source", 0f, 1f, uri, 0.0, 0, item = item, gen = gen)
    private val box = PersonBox(0.4f, 0.2f, 0.6f, 0.6f)

    @Test fun missingUriNeverMatches() {
        assertFalse(AnalysisGuard.sameFile(null, a))
        assertFalse(AnalysisGuard.sameFile(a, null))
        assertFalse(AnalysisGuard.sameFile(null, null))
        assertTrue(AnalysisGuard.sameFile(a, a))
        assertFalse(AnalysisGuard.sameFile(a, b))
    }

    @Test fun unknownContentIsAcceptedButChangedContentIsNot() {
        assertTrue(AnalysisGuard.sameContent(null, 2))
        assertTrue(AnalysisGuard.sameContent(-1, 2))
        assertTrue(AnalysisGuard.sameContent(2, -1))
        assertTrue(AnalysisGuard.sameContent(2, 2))
        assertFalse(AnalysisGuard.sameContent(2, 3))
        assertFalse(AnalysisGuard.sameFile(AnalysisGuard.stamped(a, 2), AnalysisGuard.stamped(a, 3)))
    }

    @Test fun sourceChecksClipIdentity() {
        assertTrue(AnalysisGuard.sameSource(clip(), clip()))
        assertTrue(AnalysisGuard.sameSource(clip(item = -1), clip(item = 7)))
        assertTrue(AnalysisGuard.sameSource(clip(), clip(item = -1)))
        assertFalse(AnalysisGuard.sameSource(clip(), null))
        assertFalse(AnalysisGuard.sameSource(clip(), clip(item = 7)))
        assertFalse(AnalysisGuard.sameSource(clip(), clip(uri = b)))
        assertFalse(AnalysisGuard.sameSource(clip(), clip(gen = 3)))
    }

    @Test fun developChainKeepsAndRestoresIdentity() {
        val frames = SameFrames()
        assertNull(frames.identity(null))
        frames.replaced(a, b)
        frames.replaced(b, c)
        assertEquals(a, frames.identity(c))
        frames.replaced(c, a)
        assertEquals(a, frames.identity(a))
        frames.clear()
        assertEquals(c, frames.identity(c))
    }

    @Test fun reframeRejectsBadGeometry() {
        val centers = listOf(Triple(0.0, 0.3f, 0.5f), Triple(1.0, 0.7f, 0.5f))
        fun plan(aspect: Float = 16f / 9f, w: Int = 1080, h: Int = 1920) =
            Reframe.plan(centers, aspect, w, h, { it })
        for (bad in listOf(0, -1)) {
            assertNull(plan(w = bad))
            assertNull(plan(h = bad))
            assertNull(plan(aspect = bad.toFloat()))
        }
        assertFalse(plan()!!.keys.isEmpty())
    }

    @Test fun followRejectsBadIndexInNonEmptyList() {
        val frames = listOf(0.0, 0.1, 0.2).map { PersonFollow.Frame(it, listOf(box)) }
        for (at in listOf(Int.MIN_VALUE, -1, frames.size, Int.MAX_VALUE))
            assertTrue(PersonFollow.follow(frames, at, box).isEmpty())
        assertEquals(frames.map { it.t to box }, PersonFollow.follow(frames, 1, box))
    }
}
