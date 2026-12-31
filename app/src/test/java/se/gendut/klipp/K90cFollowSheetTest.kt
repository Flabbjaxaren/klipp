package se.gendut.klipp

import android.content.Context
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.TrackCoverageStage.Companion.film
import se.gendut.klipp.TrackCoverageStage.Companion.until

/** The follow sheet when its clip is gone, frozen or swapped. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [TrackCoverageShadows.Extractor::class,
    TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class, TrackCoverageShadows.Native::class, TrackCoverageShadows.Persons::class])
class K90cFollowSheetTest {
    @get:Rule val rule = createComposeRule()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var stage: TrackCoverageStage? = null
    @Before fun setUp() { TrackCoverageStage.reset(ctx); film { t -> listOf(person(0.2), person(0.55 + 0.1 * t)) } }
    @After fun tearDown() {
        Film.open.countDown(); FollowPerson.leave()
        try { until("the film is let go") { Film.codecs.get() == 0 && Film.extractors.get() == 0 } } finally { stage?.close() }
    }
    private fun person(x: Double) = TrackCoverageStage.box(x, 0.5, 0.06, 0.3)
    private fun on(vararg clips: StageClip) = TrackCoverageStage(clips = arrayOf(*clips)).also { stage = it }
    private fun await(what: String, done: () -> Boolean) { until(what) { rule.waitForIdle(); done() }; rule.waitForIdle() }
    private fun sheet(s: TrackCoverageStage, id: () -> Long) =
        rule.setContent { KlippTheme { FollowPersonSheet(s.state, s.controller, id()) {} } }
    private val button = hasClickAction() and SemanticsMatcher("followPerson button") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("followPerson:") == true
    }

    @Test fun aClipGoneBeforeTheLook() {
        val s = on(StageClip(1))
        val before = s.changed()
        sheet(s) { 99L }
        rule.waitForIdle()
        assertNull(FollowPerson.choice)
        assertFalse(FollowPerson.looking)
        rule.runOnUiThread { FollowPerson.follow(ctx, s.controller) }
        assertNull(FollowPerson.progress)
        assertEquals(before, s.changed())
    }

    @Test fun aClipRemovedBetweenLookAndFollow() {
        val s = on(StageClip(1))
        sheet(s) { 1L }
        await("looked") { FollowPerson.choice != null && !FollowPerson.looking }
        val choice = FollowPerson.choice!!
        assertTrue(choice.boxes.isNotEmpty())
        rule.runOnUiThread { s.edit() }
        rule.waitForIdle()
        assertNull(s.controller.find(1))
        // the same project load: it is the missing clip that stops the follow
        assertEquals(choice.epoch, s.controller.projectEpoch)
        val before = s.changed()
        rule.runOnUiThread { FollowPerson.follow(ctx, s.controller) }
        rule.waitForIdle()
        assertNull(FollowPerson.progress)
        assertNull(FollowPerson.tracks[1L])
        assertEquals(before, s.changed())
    }

    @Test fun aFreezeFrameHasAHintAndNoButtons() {
        val s = on(StageClip(1, hold = 0.5))
        val why = checkNotNull(AnalysisGuard.reframeBlocked(0.5))
        sheet(s) { 1L }
        await("blocked") { FollowPerson.blocked != null }
        rule.onNodeWithTag("followPerson:hint").assertTextEquals(why)
        rule.onAllNodes(button).assertCountEquals(0)
        assertNull(FollowPerson.choice)
        assertFalse(FollowPerson.looking)
    }

    @Test fun anotherClipWithoutClosingTheSheet() {
        val s = on(StageClip(1), StageClip(2, start = 2.0))
        val id = mutableLongStateOf(1L)
        sheet(s) { id.longValue }
        await("first look") { FollowPerson.choice?.clip == 1L && !FollowPerson.looking }
        rule.runOnUiThread { s.state.playhead = 2.5f; s.state.playing = true; id.longValue = 2L }
        await("second look") { FollowPerson.choice?.clip == 2L && !FollowPerson.looking }
        assertEquals(2L, FollowPerson.choice!!.clip)
        assertFalse(s.state.playing)
    }
}
