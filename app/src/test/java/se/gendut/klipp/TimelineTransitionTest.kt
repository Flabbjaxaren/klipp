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
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Transitions directly in the timeline: drag the fade handles and the edges, tap to select. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class TimelineTransitionTest {
    @get:Rule
    val rule = createComposeRule()
    private val dir = "build/shots"

    /** A point in the timeline: second and height in dp below the ruler (V1 starts 80 dp down). pps = 16 dp/s. */
    private fun pt(sec: Float, yDp: Float): Offset {
        val d = rule.density.density
        return Offset(sec * 16f * d, (28f + yDp) * d)
    }

    private fun setUp(fake: FakeProps, init: EditorState.() -> Unit = {}): EditorState {
        val st = EditorState().apply { props = fake; playhead = 30f; init() }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        return st
    }

    @Test
    fun draggingTheFadeHandleIntoItsClipFadesThatClipAloneBesideANeighbour() {
        val fake = FakeProps()
        val st = setUp(fake) { selected = 2L } // B-roll 8–13 s on V1, A003 ends at 8 s
        rule.onRoot().captureRoboImage("$dir/25_toningshandtag.png")
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(8.3f, 88f)
            down(from)
            for (i in 1..12) moveTo(Offset(from.x + 16f * density * 2f * i / 12, from.y))
            up()
        }
        rule.waitForIdle()
        // the dot dragged 2 s into the clip, away from the cut: a 2 s fade in on B-roll alone (A003 is not touched)
        val last = fake.log.last()
        assertTrue(last, last.startsWith("onesided in "))
        assertEquals(2.0f, last.removePrefix("onesided in ").toFloat(), 0.05f)
        assertEquals("the clip did not move", 8f, st.clips.first { it.id == 2L }.start, 0.001f)
    }

    @Test
    fun draggingTheFadeHandleAcrossTheCutCreatesACrossfadeWithTheNeighbour() {
        val fake = FakeProps()
        val st = setUp(fake) { selected = 2L }
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(8.3f, 88f)
            down(from)
            // across the cut at 8 s and 2 s into A003
            for (i in 1..12) moveTo(Offset(from.x - 16f * density * 2.3f * i / 12, from.y))
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/26_korstoning_dras.png")
        rule.onNodeWithTag("timeline").performTouchInput { up() }
        rule.waitForIdle()
        // 2.3 s past the cut = a 4.6 s cross dissolve centered on the edit point
        val last = fake.log.last()
        assertTrue(last, last.startsWith("fade in "))
        assertEquals(4.6f, last.removePrefix("fade in ").toFloat(), 0.1f)
        assertEquals("the clip did not move", 8f, st.clips.first { it.id == 2L }.start, 0.001f)
    }

    @Test
    fun fadeInWithoutNeighbourIsAnchoredAtTheStart() {
        val fake = FakeProps()
        setUp(fake) { selected = 1L } // A003 0–8 s, nothing before
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(0.3f, 88f)
            down(from)
            for (i in 1..12) moveTo(Offset(from.x + 16f * density * 2f * i / 12, from.y))
            up()
        }
        rule.waitForIdle()
        val last = fake.log.last()
        assertTrue(last, last.startsWith("onesided in "))
        assertEquals(2.0f, last.removePrefix("onesided in ").toFloat(), 0.05f)
    }

    /**
     * The dot sits in the clip's corner and moves with the finger from there: a short drag gives a short fade. Only
     * within a few pixels of the edge does it snap to none (the fade jumped to nothing below 0.15 s).
     */
    @Test
    fun aShortDragGivesAShortFadeAndOnlyTheLastPixelsSnapToNone() {
        val fake = FakeProps()
        setUp(fake) { selected = 2L } // B-roll 8–13 s; its dot 9 dp inside its start
        fun drag(sec: Float) = rule.onNodeWithTag("timeline").performTouchInput {
            val from = Offset(pt(8f, 88f).x + 9f * density, pt(8f, 88f).y)
            down(from)
            // (out past the touch slop, then back to where it is let go)
            for (i in 1..8) moveTo(Offset(from.x + 16f * density * 1.5f * i / 8, from.y))
            for (i in 1..8) moveTo(Offset(from.x + 16f * density * (1.5f + (sec - 1.5f) * i / 8), from.y))
            up()
        }
        // half a second (8 dp at this zoom): a half-second fade
        drag(0.5f)
        rule.waitForIdle()
        assertEquals("onesided in 0.5", fake.log.last().let { l -> "onesided in " + "%.1f".format(java.util.Locale.ROOT, l.removePrefix("onesided in ").toFloat()) })
        // a fifth of a second (3 dp): none – nothing placed
        val before = fake.log.size
        drag(0.2f)
        rule.waitForIdle()
        assertEquals(fake.log.toString(), before, fake.log.size)
    }

    /** A fade there is: the dot sits at its end, and dragged back to the corner it removes the fade. */
    @Test
    fun theDotSitsAtTheFadesEndAndDraggedToTheCornerRemovesIt() {
        val fake = FakeProps()
        // a 2 s fade in on B-roll (8–13 s)
        setUp(fake) { selected = 2L; transitions = listOf(UiTransition(9, 2, 8f, 10f, -1, 8f, to = 2L)) }
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = Offset(pt(10f, 88f).x + 9f * density, pt(10f, 88f).y)
            down(from)
            for (i in 1..10) moveTo(Offset(from.x - 16f * density * 2f * i / 10, from.y))
            up()
        }
        rule.waitForIdle()
        assertEquals("fade in null", fake.log.last())
    }

    @Test
    fun draggingATransitionEdgeResizesItAndTapSelectsIt() {
        val fake = FakeProps()
        val st = setUp(fake) { transitions = listOf(UiTransition(7, 2, 12f, 14f, 0, 13f)) }
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(14f, 106f)
            down(from)
            for (i in 1..10) moveTo(Offset(from.x + 16f * density * 1.5f * i / 10, from.y))
            up()
        }
        rule.waitForIdle()
        assertTrue(fake.log.last(), fake.log.last().startsWith("resize 7 "))
        assertEquals(5.0f, fake.log.last().removePrefix("resize 7 ").toFloat(), 0.05f)
        // tap the middle of the transition = select it (and not the clip below)
        rule.onNodeWithTag("timeline").performTouchInput { down(pt(13.3f, 106f)); up() }
        rule.waitForIdle()
        assertEquals(7L, st.selectedTransition)
        assertEquals(null, st.selected)
        rule.onRoot().captureRoboImage("$dir/27_overtoning_markerad.png")
        // drag the edge all the way in → removed
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(14f, 106f)
            down(from)
            moveTo(Offset(from.x + 16f * density * 1.5f, from.y))
            for (i in 1..10) moveTo(Offset(from.x + 16f * density * (1.5f - 2.45f * i / 10), from.y))
            up()
        }
        rule.waitForIdle()
        assertEquals("remove 7", fake.log.last())
    }

    /**
     * A low track (V2, 40 dp): the edge of a selected clip trims – the fade dots took the top 24 dp and 17 dp to each side,
     * nearly all of the edge, so a drag there gave a fade out instead. The dot itself still fades.
     */
    @Test
    fun onALowTrackTheEdgeTrimsAndOnlyTheDotFades() {
        // (a title far off on V3 keeps that track full height: empty tracks shrink to a slim lane)
        fun clips() = listOf(Clip(1, "A003", ClipKind.VIDEO, 2, 0f, 20f, 0f, 30f, 0), Clip(2, "logo", ClipKind.VIDEO, 1, 4f, 8f, 0f, 30f, 0),
            Clip(3, "Titel", ClipKind.TITLE, 0, 40f, 5f, 0f, 5f, 0))
        val fake = FakeProps()
        val st = EditorState(clips()).apply { props = fake; playhead = 20f; selected = 2L }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        fun drag(sec: Float, yDp: Float, by: Float) = rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(sec, yDp)
            down(from)
            for (i in 1..12) moveTo(Offset(from.x + 16f * density * by * i / 12, from.y))
            up()
        }
        val noFade = { fake.log.none { it.startsWith("onesided") || it.startsWith("fade") } }
        // V2 is 40–80 dp down; the clip ends at 12 s. Its right edge, 2 dp inside, halfway down: a trim to 10 s
        drag(12f - 2f / 16f, 60f, -2f)
        rule.waitForIdle()
        assertTrue(fake.log.toString(), noFade())
        assertEquals(6f, st.clips.first { it.id == 2L }.length, 0.1f)
        // just outside the edge, near the top: a trim too (the dot's zone reached past the clip)
        drag(10f + 2f / 16f, 46f, -2f)
        rule.waitForIdle()
        assertTrue(fake.log.toString(), noFade())
        assertEquals(4f, st.clips.first { it.id == 2L }.length, 0.1f)
        // the dot (9 dp in from the top corner): a fade out
        drag(8f - 9f / 16f, 44f, -1.5f)
        rule.waitForIdle()
        assertTrue(fake.log.toString(), fake.log.lastOrNull()?.startsWith("onesided ut ") == true)
    }

    @Test
    fun linkedAudioFollowsTrimWhileDragging() {
        val clips = listOf(
            Clip(1, "A003", ClipKind.VIDEO, 2, 0f, 8f, 0f, 20f, 0, item = 1, link = 7),
            Clip(2, "A003", ClipKind.AUDIO, 3, 0f, 8f, 0f, 20f, 0, item = 1, link = 7),
        )
        val st = EditorState(clips).apply { playhead = 20f; selected = 1L }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        // drag the right edge (the lower part of the clip – the top corners are fade handles) from 8 s to 5 s
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(8f, 120f)
            down(from)
            for (i in 1..12) moveTo(Offset(from.x - 16f * density * 3f * i / 12, from.y))
        }
        rule.mainClock.advanceTimeBy(600)
        rule.onRoot().captureRoboImage("$dir/30_lankad_trim.png")
        rule.onNodeWithTag("timeline").performTouchInput { up() }
        rule.waitForIdle()
        // linked selection off: only the video
        st.linkedSelection = false
        assertTrue(st.partnersOf(st.clips.first { it.id == 1L }).isEmpty())
        st.linkedSelection = true
        assertEquals(listOf(2L), st.partnersOf(st.clips.first { it.id == 1L }).map { it.id })
    }

    @Test
    fun audioClipsGetFadeHandlesToo() {
        val fake = FakeProps()
        setUp(fake) { selected = 7L } // the first audio clip on A1 (0–8 s)
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(0.3f, 136f) // A1 starts 132 dp down
            down(from)
            for (i in 1..12) moveTo(Offset(from.x + 16f * density * 2f * i / 12, from.y))
            up()
        }
        rule.waitForIdle()
        // (nothing before it: a fade in on the clip alone)
        assertTrue(fake.log.lastOrNull() ?: "", fake.log.lastOrNull()?.startsWith("onesided in ") == true)
    }

    @Test
    fun tappingTheCutBetweenTwoClipsSelectsItAndAddsAnyTransition() {
        val fake = FakeProps()
        val st = EditorState().apply { props = fake; playhead = 30f }
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize().background(K.Bg)) {
                    Timeline(st, Tool.SELECT, Modifier.fillMaxSize())
                    CutBar(st, Modifier.align(androidx.compose.ui.Alignment.BottomCenter))
                }
            }
        }
        rule.waitForIdle()
        // in the middle of the clip: the clip is selected as before
        rule.onNodeWithTag("timeline").performTouchInput { down(pt(4f, 106f)); up() }
        rule.waitForIdle()
        assertEquals(1L, st.selected); assertEquals(null, st.selectedCut)
        // right next to the edit point at 8 s (A003 | B-roll on V1): the edit point, not the clip – even when the clip is selected
        rule.onNodeWithTag("timeline").performTouchInput { down(pt(7.6f, 106f)); up() }
        rule.waitForIdle()
        assertEquals(UiCut(2, 8f, 1L, 2L), st.selectedCut)
        assertEquals(null, st.selected)
        rule.onNodeWithTag("cutbar").assertIsDisplayed()
        rule.onRoot().captureRoboImage("$dir/28_klippning_markerad.png")
        // choose length and type: the transition is added and becomes selected
        rule.onNodeWithTag("cutlen:2.0").performClick()
        rule.onNodeWithTag("cut:cross_zoom").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("addcut 2 cross_zoom 2.0", fake.log.last())
        assertEquals(42L, st.selectedTransition)
        assertEquals(null, st.selectedCut)
        // an edit point that already has a transition: the transition is selected
        st.transitions = listOf(UiTransition(7, 2, 7.5f, 8.5f, 0, 8f))
        st.clearSelection()
        rule.waitForIdle()
        rule.onNodeWithTag("timeline").performTouchInput { down(pt(8.05f, 106f)); up() }
        rule.waitForIdle()
        assertEquals(7L, st.selectedTransition); assertEquals(null, st.selectedCut)
        // tapping a clip deselects the edit point
        st.selectCut(UiCut(2, 8f, 1L, 2L))
        rule.onNodeWithTag("timeline").performTouchInput { down(pt(3f, 106f)); up() }
        rule.waitForIdle()
        assertEquals(null, st.selectedCut); assertEquals(1L, st.selected)
    }

    @Test
    fun tappingAClipNextToATransitionSelectsTheClip() {
        val fake = FakeProps()
        // transition 12–14 s (edit point 13 s) on V1; B-roll 8–13 s
        val st = setUp(fake) { transitions = listOf(UiTransition(7, 2, 12f, 14f, 0, 13f, from = 2, to = 3)) }
        for (sec in listOf(9f, 10f, 11f, 11.5f)) {
            st.clearSelection()
            rule.onNodeWithTag("timeline").performTouchInput { down(pt(sec, 106f)); up() }
            rule.waitForIdle()
            assertEquals("tap at $sec s", null, st.selectedTransition)
            assertEquals("tap at $sec s", 2L, st.selected)
        }
    }

    /**
     * Magnetic: a storyline clip dragged past the film's end. While it is held, the clips connected to it (its title, a
     * sound under it) are shown where they will land – with the clip's landing place, not the finger; let go, they are
     * there.
     */
    @Test
    fun magneticDragShowsConnectedClipsWhereTheyLand() = magneticDrag(together = false)

    /** The same with the clip, its title and its sound selected and dragged together: they land with the clip too. */
    @Test
    fun magneticDragOfAClipWithItsConnectedClipsSelected() = magneticDrag(together = true)

    private fun magneticDrag(together: Boolean) {
        fun clip(id: Long, kind: ClipKind, track: Int, start: Float, len: Float, link: Long? = null) =
            Clip(id, "c$id", kind, track, start, len, 0f, 100f, 0, item = 1, link = link)
        val st = EditorState(listOf(
            clip(1, ClipKind.VIDEO, 2, 0f, 3.4f, 1), clip(101, ClipKind.AUDIO, 3, 0f, 3.4f, 1),
            clip(2, ClipKind.VIDEO, 2, 3.4f, 2.5f, 2), clip(102, ClipKind.AUDIO, 3, 3.4f, 2.5f, 2),
            clip(3, ClipKind.VIDEO, 2, 5.9f, 2.2f, 3), clip(103, ClipKind.AUDIO, 3, 5.9f, 2.2f, 3),
            clip(10, ClipKind.TITLE, 0, 0f, 3.4f), clip(20, ClipKind.MUSIC, 4, 0.1f, 0.3f),
        )).apply { magnetic = true; playhead = 20f; if (together) { multi = setOf(1L, 101L, 10L, 20L); selected = 1L } }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        fun x(id: Long) = rule.onNodeWithTag("clip:$id", useUnmergedTree = true).fetchSemanticsNode().positionInRoot.x
        val pps = (x(3) - x(2)) / 2.5f
        val x0 = x(1)
        // clip 1's body (the lower part: its top corners are the fade handles) held and dragged 6.1 s to the right
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(1.5f, 118f)
            down(from); advanceEventTime(600)
            for (i in 1..20) { advanceEventTime(16); moveTo(Offset(from.x + 6.1f * 16f * density * i / 20, from.y)) }
        }
        rule.mainClock.advanceTimeBy(1200)
        rule.waitForIdle()
        val heldTitle = (x(10) - x0) / pps; val heldSound = (x(20) - x0) / pps
        rule.onNodeWithTag("timeline").performTouchInput { up() }
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
        assertEquals("the clip landed last", 4.7f, st.clips.first { it.id == 1L }.start, 0.01f)
        assertEquals("the title shown where it landed", 4.7f, (x(10) - x0) / pps, 0.1f)
        assertEquals("the sound shown where it landed", 4.8f, (x(20) - x0) / pps, 0.1f)
        // (dragged alone, they are shown where they will land while it is held; selected with it, they go with the finger)
        if (!together) {
            assertEquals("held: the title where it will land", 4.7f, heldTitle, 0.1f)
            assertEquals("held: the sound where it will land", 4.8f, heldSound, 0.1f)
        }
    }
}
