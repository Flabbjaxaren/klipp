package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The alpha.14 review's B03–B05: a drag the system takes away (ACTION_CANCEL – Compose ends it with a synthetic release)
 * is undone, never saved – the mixer's faders, the color picker's field and hue strip, a keyframe on its lane.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class GestureCancelReviewTest {
    @get:Rule val rule = createComposeRule()

    /** B03: a fader dragged and cancelled goes back where it was; nothing is committed. A real release still is. */
    @Test fun aCancelledFaderDragIsNotSaved() {
        val mix = AudioMix()
        val commits = mutableListOf<Double>()
        mix.onCommit = { i -> if (i == 0) commits += mix.db(0) }
        rule.setContent { KlippTheme { AudioPanel(mix, EditorState()) } }
        rule.waitForIdle()
        rule.runOnIdle { runBlocking { mix.gains[0].snapTo(0.5f) } }
        val fader = rule.onNodeWithTag("fader:A1").performScrollTo()
        fader.performTouchInput {
            down(center)
            for (i in 1..10) moveTo(Offset(center.x, center.y - height * 0.03f * i))
            cancel()
        }
        rule.waitForIdle()
        assertEquals("not saved", 0, commits.size)
        assertEquals("back where it was", 0.5f, mix.gains[0].value, 1e-4f)
        // (and a released drag is saved as before)
        fader.performTouchInput {
            down(center)
            for (i in 1..10) moveTo(Offset(center.x, center.y - height * 0.03f * i))
            up()
        }
        rule.waitForIdle()
        assertEquals(1, commits.size)
        assertTrue(mix.gains[0].value > 0.5f)
    }

    /** B04: the saturation/brightness field and the hue strip – cancelled, the color goes back (live too), none committed. */
    @Test fun aCancelledColorDragIsNotSaved() {
        val start = 0x3366CC
        val commits = mutableListOf<Int>()
        val lives = mutableListOf<Int>()
        rule.setContent { KlippTheme { ColorPicker(start, "c", onLive = { lives += it }) { commits += it } } }
        rule.waitForIdle()
        for (part in listOf("c:sv", "c:hue")) {
            lives.clear()
            rule.onNodeWithTag(part).performTouchInput {
                down(Offset(width * 0.2f, height * 0.5f))
                for (i in 1..8) moveTo(Offset(width * (0.2f + 0.08f * i), height * 0.5f))
                cancel()
            }
            rule.waitForIdle()
            assertEquals("$part: not saved", 0, commits.size)
            assertTrue("$part: it was shown live meanwhile", lives.size > 1)
            assertEquals("$part: the color it started from, shown again", start, lives.last())
        }
        // a released drag is committed
        rule.onNodeWithTag("c:sv").performTouchInput {
            down(Offset(width * 0.2f, height * 0.5f)); moveTo(Offset(width * 0.7f, height * 0.3f)); up()
        }
        rule.waitForIdle()
        assertEquals(1, commits.size)
        assertFalse(commits[0] == start)
    }

    /** B05: a keyframe dragged along its lane and cancelled stays where it was – no move step. */
    @Test fun aCancelledKeyframeDragDoesntMoveIt() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(UiKf(1f, 100L, "Linear"), UiKf(4f, 400L, "AutoBezier"))))
        }
        val st = EditorState().apply { props = fake; selected = 1L; inspecting = true; playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.waitForIdle()
        rule.onNodeWithTag("propTab:motion").performClick(); rule.waitForIdle()
        // (the lanes are in the sheet's graph)
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        // (scale's curve open has its keyframes: closed, they are on its lane)
        rule.onNodeWithTag("kfgraph:scale").performClick(); rule.waitForIdle()
        val before = fake.log.size
        rule.onNodeWithTag("lane:scale").performTouchInput {
            val x4 = width * 4f / 8f
            down(Offset(x4, height / 2f))
            for (i in 1..10) moveTo(Offset(x4 + width / 8f * i / 10, height / 2f))
            cancel()
        }
        rule.waitForIdle()
        assertTrue("no move: ${fake.log.drop(before)}", fake.log.drop(before).none { it.startsWith("move ") })
        // a released drag still moves it
        rule.onNodeWithTag("lane:scale").performTouchInput {
            val x4 = width * 4f / 8f
            down(Offset(x4, height / 2f))
            for (i in 1..10) moveTo(Offset(x4 + width / 8f * i / 10, height / 2f))
            up()
        }
        rule.waitForIdle()
        assertTrue(fake.log.last(), fake.log.last().startsWith("move scale 400 -> "))
    }
}
