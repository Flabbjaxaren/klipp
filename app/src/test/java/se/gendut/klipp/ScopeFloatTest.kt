package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The color page's scope floats over the whole screen: moved, sized by its corner, kept per user, double tap = back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w400dp-h800dp-mdpi")
class ScopeFloatTest {
    @get:Rule val rule = createComposeRule()
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun aPlaceIsKeptOnTheScreenAndReadable() {
        val p = ScopePlace.fit(ScopePlace.Place(0.9f, 0.95f, 50f, 30f), 400f, 800f)
        assertEquals(ScopePlace.MIN_W, p.wDp, 0.01f); assertEquals(ScopePlace.MIN_H, p.hDp, 0.01f)
        assertTrue("inside", p.x * 400f + p.wDp <= 400.01f && p.y * 800f + p.hDp <= 800.01f)
        val big = ScopePlace.fit(ScopePlace.Place(0f, 0f, 900f, 2000f), 400f, 800f)
        assertEquals(400f, big.wDp, 0.01f); assertEquals(800f, big.hDp, 0.01f)
    }

    @Test fun movedSizedKeptAndPutBack() {
        ScopePlace.save(ctx, null)
        rule.setContent { FloatingScope(Rect(0f, 100f, 400f, 325f)) { m -> Box(m.background(Color.Gray)) } }
        rule.waitForIdle()
        val b0 = rule.onNodeWithTag("scopeFloat").getBoundsInRoot()
        assertEquals("starts over the picture's top left", 8f, b0.left.value, 1f)
        assertEquals(108f, b0.top.value, 1f)
        // moved down and right
        rule.onNodeWithTag("scopeFloat").performTouchInput { down(Offset(20f, 20f)); for (i in 1..10) moveBy(Offset(10f, 30f)); up() }
        rule.waitForIdle()
        val b1 = rule.onNodeWithTag("scopeFloat").getBoundsInRoot()
        assertEquals(108f, b1.left.value, 2f); assertEquals(408f, b1.top.value, 2f)
        // larger by its corner
        rule.onNodeWithTag("scopeResize").performTouchInput { down(center); for (i in 1..10) moveBy(Offset(5f, 5f)); up() }
        rule.waitForIdle()
        val b2 = rule.onNodeWithTag("scopeFloat").getBoundsInRoot()
        assertEquals((b1.right - b1.left).value + 50f, (b2.right - b2.left).value, 2f)
        // kept for the user
        val kept = ScopePlace.load(ctx)
        assertNotNull(kept); assertEquals((b2.right - b2.left).value, kept!!.wDp, 2f)
        // double tap: back over the picture, nothing kept
        rule.onNodeWithTag("scopeFloat").performTouchInput { click(Offset(20f, 20f)); advanceEventTime(80); click(Offset(20f, 20f)) }
        rule.waitForIdle()
        assertEquals(108f, rule.onNodeWithTag("scopeFloat").getBoundsInRoot().top.value, 1f)
        assertNull(ScopePlace.load(ctx))
    }
}
