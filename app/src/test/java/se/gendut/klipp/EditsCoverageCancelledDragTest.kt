package se.gendut.klipp

import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import java.time.Duration

/**
 * A slider drag the system takes away in the clip sheet: nothing saved, and nothing left live – what stays live is
 * shown in the picture, and goes into the next change made in the same tool.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class EditsCoverageCancelledDragTest {
    @get:Rule val rule = createComposeRule()

    private val fake = FakeProps().apply { p = p.copy(clipStart = 0f, clipEnd = 8f) }
    private val gs = GradeState()
    private val st = EditorState().apply { props = fake; selected = 1L; inspecting = true }

    private fun open() {
        gs.clipInfo = { id -> if (id == 1L) ColorClip(1L, "A003.mp4", 0f, 8f, null, 0.0, 0) else null }
        gs.history = { l, u, r -> st.recordSide(l, u, r) }
        rule.setContent {
            KlippTheme { CompositionLocalProvider(LocalGradeState provides gs) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        }
        rule.waitForIdle()
    }

    /** Drags, checks with [during] that it is shown live, and lets the system cancel it. */
    private fun cancelled(tag: String, during: () -> Unit) {
        val s = rule.onNodeWithTag("prop:$tag").performScrollTo()
        s.performTouchInput { down(Offset(width * 0.3f, height / 2f)); for (i in 1..5) moveTo(Offset(width * (0.3f + 0.1f * i), height / 2f)) }
        rule.waitForIdle()
        during()
        s.performTouchInput { cancel() }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1200); rule.waitForIdle()
    }

    /** The engine still saving: the calls arrive, the clip's own values stay the old ones. */
    private fun savingSlowly(saves: MutableList<Float?>) {
        st.props = object : PropsBackend by fake {
            override fun setProps(id: Long, x: Float?, y: Float?, scale: Float?, rotation: Float?, opacity: Float?, levelDb: Float?) { saves += scale }
        }
    }

    /** Finger down on the slider and dragged to the right, still held. */
    private fun hold(tag: String) {
        rule.onNodeWithTag("prop:$tag").performScrollTo().performTouchInput {
            down(Offset(width * 0.3f, height / 2f)); for (i in 1..5) moveTo(Offset(width * (0.3f + 0.1f * i), height / 2f))
        }
        rule.waitForIdle()
    }

    private fun aSecondPasses() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000))
        rule.waitForIdle()
    }

    /** The scale let go and still being saved, then a rotation taken away: only the rotation goes. */
    @Test fun aChangeStillBeingSavedStaysShown() {
        val saves = mutableListOf<Float?>()
        savingSlowly(saves)
        open()
        hold("scale")
        rule.onNodeWithTag("prop:scale").performTouchInput { up() }; rule.waitForIdle()
        val released = st.live!!
        assertEquals(listOf<Float?>(released.scale), saves)
        assertTrue("not saved yet", released.scale > 200f && fake.p.scale == 100f)

        hold("rotation")
        assertTrue(st.live!!.rotation > 45f)
        assertEquals(released.scale, st.live!!.scale, 0f)
        rule.onNodeWithTag("prop:rotation").performTouchInput { cancel() }; rule.waitForIdle()

        assertEquals("the released scale without the rotation", released, st.live)
        assertEquals("the rotation isn't saved", 1, saves.size)
        aSecondPasses()
        assertNull("and it goes after its moment, as after any release", st.live)
    }

    /** Another clip selected mid-drag, with live values of its own: the drag called off leaves them alone. */
    @Test fun theNextClipsLiveValuesAreLeftAlone() {
        val saves = mutableListOf<Float?>()
        savingSlowly(saves)
        open()
        hold("scale")
        rule.onNodeWithTag("prop:scale").performTouchInput { up() }; rule.waitForIdle()
        hold("rotation")
        val next = fake.p.copy(id = 2L, scale = 50f)
        rule.runOnIdle { st.setLive(next); st.selected = 2L }
        rule.waitForIdle()
        rule.onNodeWithTag("prop:rotation").assertDoesNotExist()
        assertEquals(next, st.live)
        aSecondPasses()
        assertEquals("not by the first clip's timer either", next, st.live)
        assertEquals(1, saves.size)
    }

    @Test fun theVolumeGoesBack() {
        fake.p = fake.p.copy(isAudio = true, levelDb = -6f)
        open()
        cancelled("volume") { assertTrue(st.live!!.levelDb > 0f) }
        assertEquals(-6f, fake.p.levelDb, 0f)
        assertTrue(fake.log.toString(), fake.log.isEmpty())
        assertNull(st.live)
    }

    @Test fun theScaleGoesBack() {
        open()
        cancelled("scale") { assertTrue(st.live!!.scale > 200f) }
        assertTrue("nothing saved: ${fake.log}", fake.log.isEmpty())
        assertNull("no live scale left in the picture", st.live)
    }

    @Test fun aTitlesSizeGoesBack() {
        fake.p = fake.p.copy(title = "Hej", name = "Hej", textSize = 97f)
        st.openTab = "titleTab:1"
        open()
        cancelled("size") { assertTrue(st.live!!.textSize > 200f) }
        assertTrue("nothing saved: ${fake.log}", fake.log.isEmpty())
        assertNull("no live size left in the picture", st.live)
    }

    /** Two taps on the size in a portrait project: the size a new title gets there, by the shorter side. */
    @Test fun aPortraitTitlesSizeIsResetToItsOwn() {
        fake.p = fake.p.copy(title = "Hej", name = "Hej", textSize = 60f, seqW = 1080, seqH = 1920)
        st.openTab = "titleTab:1"
        open()
        rule.onNodeWithTag("prop:size").performScrollTo().performTouchInput { doubleClick(Offset(width * 0.2f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(listOf("settitle null 97.0 null null"), fake.log)
    }

    @Test fun aMasksPlaceGoesBackAndIsNotSavedByTheNextChange() {
        val saved = LayerMask(cx = 0.4f)
        gs.set(1L, ClipGrade(layer = LayerFx(mask = saved)))
        open()
        rule.onNodeWithTag("propTab:mask").performScrollTo().performClick(); rule.waitForIdle()
        cancelled("maskX") { assertNotNull(gs.live) }
        assertEquals("nothing saved", saved, gs.of(1L).layer!!.mask)
        assertEquals(0, st.undoCount)
        rule.onNodeWithTag("mask:invert").performScrollTo().performClick(); rule.waitForIdle()
        assertEquals("only inverted", saved.copy(invert = true), gs.of(1L).layer!!.mask)
    }

    @Test fun aCropsEdgeGoesBack() {
        val saved = LayerMask(w = 0.8f, h = 1f, feather = 0f)
        gs.set(1L, ClipGrade(layer = LayerFx(crop = saved)))
        open()
        rule.onNodeWithTag("propTab:crop").performScrollTo().performClick(); rule.waitForIdle()
        cancelled("cropL") { assertNotNull(gs.live) }
        assertEquals("nothing saved", saved, gs.of(1L).layer!!.crop)
        assertNull("no live crop left in the picture", gs.live)
    }
}
