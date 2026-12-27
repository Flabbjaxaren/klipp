package se.gendut.klipp

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Touches on the timeline all the way into the project: the real controller, its undo steps and its refusals. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class])
class K75TimelineProjectTest : K75TimelineBase() {
    private val project = ProjectCoverageFixture()
    override val rule = createComposeRule()
    @get:Rule val chain: RuleChain = RuleChain.outerRule(project).around(rule)

    /** The film (V1: 100 0–2 s, 101 2–5 s; A1: their sound 110, 111) at 40 dp a second, without the magnet. */
    private fun open(init: EditorState.() -> Unit = {}) {
        project.openFilm()
        val s = project.state
        s.magnet = false
        s.playhead = 0f
        s.timelineZoom.floatValue = 40f * project.context.resources.displayMetrics.density
        s.init()
        show(s)
    }

    /** What the touch asked for, done; the timeline shows it. */
    private fun done() { project.run { }; rule.waitForIdle() }

    /** [touch] is one undo step in the project, and Undo takes all of it back. */
    private fun oneStep(touch: () -> Unit, check: () -> Unit) {
        val before = project.seq
        val had = project.steps
        touch()
        done()
        assertEquals("${project.messages}", had + 1, project.steps)
        check()
        project.run { undo() }
        rule.waitForIdle()
        assertEquals(before, project.seq)
    }

    private fun menu(track: String, item: String) {
        rule.onNodeWithTag("trackHeader:$track").performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithTag(item).performClick()
        rule.waitForIdle()
    }

    @Test fun aTrimTakesTheLinkedSoundAlong() {
        open()
        oneStep({ drag(at(5f, inset = -4f), -1f * pps) }) {
            assertEquals(2.0, project.clip(101).duration, 0.03)
            assertEquals(2.0, project.clip(111).duration, 0.03)
            assertEquals(2.0, project.clip(100).duration, 1e-6)
        }
    }

    @Test fun aStartTrimMovesTheSourceIn() {
        open()
        oneStep({ drag(at(2f, inset = 4f), 1f * pps) }) {
            assertEquals(3.0, project.clip(101).start, 0.03)
            assertEquals(2.0, project.clip(101).sourceIn, 0.03)
            assertEquals(5.0, project.clip(111).let { it.start + it.duration }, 0.03)
        }
    }

    @Test fun aClipAndItsSoundGoOneTrackOutFromTheMiddle() {
        open()
        oneStep({ drag(at(3.5f), 0f, y("V2", 0.5f) - y("V1"), wait = 250) }) {
            assertEquals(listOf(101L), project.seq.video[1].clips.map { it.id })
            assertEquals(listOf(111L), project.seq.audio[1].clips.map { it.id })
            assertEquals(2.0, project.clip(101).start, 0.03)
        }
    }

    @Test fun aTouchCalledOffNeverReachesTheProject() {
        open()
        val before = project.seq
        val had = project.steps
        for (end in listOf(K75TimelineEnd.SECOND_FINGER, K75TimelineEnd.SYSTEM_CANCEL)) {
            drag(at(5f, inset = -4f), -1f * pps, end = end)
            drag(at(3.5f), 1f * pps, end = end)
            done()
        }
        assertEquals(before, project.seq)
        assertEquals(had, project.steps)
        assertTrue("${project.messages}", project.messages.isEmpty())
    }

    @Test fun aLockFromTheMenuHoldsInTheTimeline() {
        open { onNotice = { notices += it } }
        menu("V1", "trackFlag:V1:locked")
        done()
        assertTrue(project.seq.video[0].locked)
        assertTrue(st.locked(st.tracks.v1Row))
        val before = project.seq
        drag(at(3.5f), 1f * pps)
        done()
        assertEquals(before, project.seq)
        assertEquals(listOf(Str.t(R.string.timeline_track_locked)), notices)
    }

    @Test fun tracksAreAddedAndDeletedAsSteps() {
        open()
        oneStep({ menu("V2", "trackDelete:V2"); rule.onNodeWithTag("deleteTrackConfirm").performClick(); rule.waitForIdle() }) {
            assertEquals(1, project.seq.video.size)
            assertEquals("V1", st.tracks[project.ui(100).track].name)
        }
        oneStep({ rule.onNodeWithTag("addTrack:audio").performClick(); rule.waitForIdle() }) {
            assertEquals(3, project.seq.audio.size)
            assertEquals(3, st.tracks.audioCount)
        }
    }

    @Test fun aFadeFromTheDotIsOnTheClipAlone() {
        open { selected = 101 }
        oneStep({ drag(at(5f, inset = -9f, part = 0.12f), -1f * pps) }) {
            val fade = project.seq.video[0].transitions.single()
            assertEquals(101L, fade.from)
            assertNull(fade.to)
            assertEquals(1.0, fade.duration, 0.05)
            assertEquals("and the timeline shows it", 1, st.transitions.size)
        }
        assertTrue(st.transitions.isEmpty())
    }

    @Test fun aFadeAcrossTheCutJoinsTheClips() {
        open { selected = 101 }
        oneStep({ drag(at(2f, inset = 9f, part = 0.12f), -0.5f * pps) }) {
            val cross = project.seq.video[0].transitions.single()
            assertEquals(100L to 101L, cross.from to cross.to)
            assertEquals(1.0, cross.duration, 0.05)
        }
    }

    @Test fun theVolumeLineSetsTheSoundsLevel() {
        open { volLines = true }
        val top = y("A1", 0f) + 3f * dp
        val (bt, bb) = volBandOf(y("A1", 1f) - y("A1", 0f) - 6f * dp, dp)
        val line = androidx.compose.ui.geometry.Offset(x(1f), top + bb - ClipLevel.pos(0f) * (bb - bt))
        oneStep({ drag(line, 0f, -200f * dp) }) {
            assertEquals(15.0, project.clip(110).levelDb, 1e-6)
            assertEquals("the other clip keeps its own", 0.0, project.clip(111).levelDb, 1e-6)
            assertEquals(15f, st.clipLevels[110L]!!.db, 1e-4f)
        }
        // a tap on the line: a keyframe there
        oneStep({ tap(line) }) {
            assertEquals(1f, st.clipLevels[110L]!!.kf.single().t, 0.05f)
            assertFalse(st.clipLevels[111L]!!.animated)
        }
    }
}
