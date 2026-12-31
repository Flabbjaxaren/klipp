package se.gendut.klipp

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.TrackCoverageStage.Companion.assertAllClosed
import se.gendut.klipp.TrackCoverageStage.Companion.box
import se.gendut.klipp.TrackCoverageStage.Companion.film
import se.gendut.klipp.TrackCoverageStage.Companion.until
import kotlin.math.roundToInt

/** Follow person from the sheet's opening to the engine's keyframes, on a synthetic film of two persons. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [
    TrackCoverageShadows.Extractor::class, TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class,
    TrackCoverageShadows.Native::class, TrackCoverageShadows.Faces::class, TrackCoverageShadows.Persons::class,
])
class TrackCoverageFollowTest {
    @get:Rule val rule = createComposeRule()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var stage: TrackCoverageStage? = null

    /** One stands at the left; the other, nearer the middle, walks to the right. */
    private val walk = { t: Double -> 0.55 + 0.1 * t }
    private fun person(x: Double) = box(x, 0.5, 0.06, 0.3)

    @Before fun setUp() {
        TrackCoverageStage.reset(ctx)
        film { t -> listOf(person(0.2), person(walk(t))) }
    }

    @After fun tearDown() {
        Film.open.countDown()
        FollowPerson.leave()
        try {
            until("nothing runs") { Film.codecs.get() == 0 && Film.extractors.get() == 0 }
        } finally {
            stage?.close()
        }
    }

    private fun on(vararg clips: StageClip): TrackCoverageStage {
        stage?.close()
        return TrackCoverageStage(clips = clips).also { stage = it }
    }

    private fun look(s: TrackCoverageStage, clip: Long = 1, playhead: Float = 0f) {
        FollowPerson.look(ctx, s.controller, clip, playhead)
        until("the picture is looked through") { !FollowPerson.looking }
    }

    private fun follow(s: TrackCoverageStage) {
        FollowPerson.follow(ctx, s.controller)
        assertEquals(0f, FollowPerson.progress)
        until("the following ends") { FollowPerson.progress == null }
    }

    @Test fun thePersonNearestTheMiddleIsChosenAndFollowed() {
        val s = on(StageClip(1))
        look(s)
        val ch = FollowPerson.choice!!
        assertEquals(listOf(0.2f, 0.55f), ch.boxes.map { (it.cx * 100).roundToInt() / 100f })
        assertEquals(1, FollowPerson.chosen)
        assertEquals(320 to 180, ch.picture.width to ch.picture.height)
        follow(s)
        s.assertFramed("the walking one", 1, face = walk)
        assertEquals(listOf(Str.t(R.string.followperson_title)), s.undoSteps())
        assertEquals(Str.t(R.string.followperson_done, s.keys().size), FollowPerson.message)
        // the chosen frame, then at 30 fps every third (the first at least a twelfth of a second on) and each one in the
        // clip's last twelfth; never frame 60, the next clip's
        val track = FollowPerson.tracks[1]!!
        assertEquals(listOf(0L) + ((0..57 step 3) + listOf(58, 59)).map { it * 1_000_000L / 30 }, track.map { Math.round(it.first * 1e6) })
        for ((t, b) in track) assertEquals("at $t", walk(t), b.cx.toDouble(), 0.01)
        assertAllClosed()
    }

    /** The other one chosen instead, in a clip played backwards from a playhead inside it. */
    @Test fun theOtherPersonOfAReversedClipIsFollowedFromThePlayhead() {
        val s = on(StageClip(1, start = 3.0, reverse = true))
        look(s, playhead = 3.5f)
        assertEquals("the frame shown there", 1.5, FollowPerson.choice!!.at, 1e-4)
        FollowPerson.chosen = 0
        follow(s)
        s.assertFramed("the one standing", 1) { 0.2 }
    }

    /** A file stored on its side: the persons are found, and framed, upright. */
    @Test fun aFileStoredOnItsSideIsFollowedUpright() {
        Film.width = 180; Film.height = 320; Film.rotation = 90
        val s = on(StageClip(1))
        look(s)
        assertEquals(320, FollowPerson.choice!!.picture.width)
        follow(s)
        s.assertFramed("turned", 1, face = walk)
    }

    @Test fun whoLeavesThePictureIsFollowedAsFarAsTheyWereSeen() {
        film { t -> listOfNotNull(person(walk(t)).takeIf { t < 0.8 }) }
        val s = on(StageClip(1))
        look(s)
        assertEquals(1, FollowPerson.choice!!.boxes.size)
        follow(s)
        val track = FollowPerson.tracks[1]!!
        assertTrue("in time order", track.zipWithNext().all { (a, b) -> a.first <= b.first })
        for ((t, b) in track) assertEquals("at $t", walk(t), b.cx.toDouble(), 0.01)
        // the last analysed frame they are in: 21, at 0.7 s of the clip's 2
        assertEquals(0.0, track.first().first, 1e-6)
        assertEquals(0.7, track.last().first, 1e-6)
        assertEquals(Str.t(R.string.followperson_done_part, 35), FollowPerson.message)
        assertEquals("nothing is made up after", 0.7, s.keys().last().first, 1e-3)
    }

    /** Someone else stands across the picture all along: the frame doesn't go over to them when the followed one is gone. */
    @Test fun whoLeavesThePictureIsNotSwappedForTheOneStillInIt() {
        film { t -> listOfNotNull(person(0.1), person(walk(t)).takeIf { t < 0.8 }) }
        val s = on(StageClip(1))
        look(s)
        assertEquals(2, FollowPerson.choice!!.boxes.size)
        assertEquals("the walking one", 1, FollowPerson.chosen)
        follow(s)
        val track = FollowPerson.tracks[1]!!
        for ((t, b) in track) assertEquals("at $t", walk(t), b.cx.toDouble(), 0.01)
        assertEquals(0.0, track.first().first, 1e-6)
        assertEquals(0.7, track.last().first, 1e-6)
        assertEquals(Str.t(R.string.followperson_done_part, 35), FollowPerson.message)
        assertEquals("no pan to the other one", 0.7, s.keys().last().first, 1e-3)
        assertAllClosed()
    }

    /** The same with the other one standing near, well within reach of where the followed one was. */
    @Test fun whoLeavesThePictureIsNotSwappedForTheOneBesideThem() {
        film { t -> listOfNotNull(person(0.3), person(walk(t)).takeIf { t < 0.8 }) }
        val s = on(StageClip(1))
        look(s)
        assertEquals(2, FollowPerson.choice!!.boxes.size)
        assertEquals("the walking one", 1, FollowPerson.chosen)
        follow(s)
        val track = FollowPerson.tracks[1]!!
        for ((t, b) in track) assertEquals("at $t", walk(t), b.cx.toDouble(), 0.01)
        assertEquals(0.7, track.last().first, 1e-6)
        assertEquals(Str.t(R.string.followperson_done_part, 35), FollowPerson.message)
        assertEquals("no pan to the other one", 0.7, s.keys().last().first, 1e-3)
        assertAllClosed()
    }

    /** Gone in the very next analysed frame: who the other one is, is known from the picture the person was chosen in. */
    @Test fun whoIsGoneRightAfterTheChosenPictureIsNotSwapped() {
        film { t -> listOfNotNull(person(0.3), person(walk(t)).takeIf { t < 0.68 }) }
        val s = on(StageClip(1))
        look(s, playhead = 0.67f)
        val ch = FollowPerson.choice!!
        assertEquals(2, ch.boxes.size)
        assertEquals("the walking one", 1, FollowPerson.chosen)
        follow(s)
        val track = FollowPerson.tracks[1]!!
        for ((t, b) in track) assertEquals("at $t", walk(t), b.cx.toDouble(), 0.01)
        assertEquals(0.0, track.first().first, 1e-6)
        assertEquals("the chosen picture is the last they are in", ch.at, track.last().first, 1e-6)
    }

    /** Out of sight for a while beside someone who stays: picked up again, with nothing of the other in between. */
    @Test fun whoComesBackBesideSomeoneIsFollowedToTheEnd() {
        film { t -> listOfNotNull(person(0.3), person(walk(t)).takeIf { t < 0.8 || t > 1.25 }) }
        val s = on(StageClip(1))
        look(s)
        follow(s)
        val track = FollowPerson.tracks[1]!!
        for ((t, b) in track) assertEquals("at $t", walk(t), b.cx.toDouble(), 0.01)
        assertTrue("nothing while out of sight", track.none { it.first > 0.75 && it.first < 1.25 })
        assertEquals("to the clip's last frame", 59 / 30.0, track.last().first, 1e-5)
        assertEquals(Str.t(R.string.followperson_done, s.keys().size), FollowPerson.message)
    }

    @Test fun aPictureThatCannotBeLookedThroughSaysWhy() {
        val s = on(StageClip(1), StageClip(2, item = 2, start = 2.0), StageClip(3, item = 3, start = 4.0), StageClip(4, item = 4, start = 6.0, hold = 1.0))
        fun refused(clip: Long, why: String) {
            look(s, clip)
            assertNull(FollowPerson.choice)
            assertEquals(why, FollowPerson.message)
        }
        Film.noStill = true
        refused(1, Str.t(R.string.followperson_failed, Str.t(R.string.reframe_no_picture)))
        Film.noStill = false
        Film.detectorFails = true
        refused(2, Str.t(R.string.followperson_failed, "no detector"))
        Film.detectorFails = false
        s.link(3, null)
        refused(3, Str.t(R.string.followperson_failed, Str.t(R.string.masktrack_file_missing)))
        refused(99, Str.t(R.string.followperson_failed, Str.t(R.string.masktrack_file_missing)))
        assertNull(FollowPerson.blocked)
        refused(4, Str.t(R.string.analysis_freeze_frame))
        assertEquals(Str.t(R.string.analysis_freeze_frame), FollowPerson.blocked)
        // (and a picture that can be: the refusal goes)
        look(s, 1)
        assertNull(FollowPerson.blocked)
        assertNull(FollowPerson.message)
        assertNotNull(FollowPerson.choice)
    }

    @Test fun anEmptyPictureGivesNobodyToFollow() {
        film { emptyList() }
        val s = on(StageClip(1))
        look(s)
        assertTrue(FollowPerson.choice!!.boxes.isEmpty())
        FollowPerson.follow(ctx, s.controller)
        assertNull(FollowPerson.progress)
        assertTrue(s.changed().isEmpty())
    }

    /** Persons found for a project that is no longer open are not offered in the next one. */
    @Test fun aProjectOpenedWhileLookingGetsNoChoice() {
        val s = on(StageClip(1))
        Film.onDetect = Runnable { s.anotherProject() }
        look(s)
        assertNull(FollowPerson.choice)
        assertNull(FollowPerson.message)
    }

    /** The sheet closed and opened again while the detector works: the first search's end is not the second one's. */
    @Test fun aSearchCalledOffDoesNotEndTheNextOne() {
        val s = on(StageClip(1))
        val begun = java.util.concurrent.atomic.AtomicInteger()
        val gates = List(2) { java.util.concurrent.CountDownLatch(1) }
        Film.onDetect = Runnable { gates.getOrNull(begun.getAndIncrement())?.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            FollowPerson.look(ctx, s.controller, 1, 0f)
            until("the first search works") { begun.get() == 1 }
            FollowPerson.close()
            FollowPerson.look(ctx, s.controller, 1, 0f)
            until("the second search works") { begun.get() == 2 }
            gates[0].countDown()
            // (the first one's end reaches the main thread)
            val end = System.nanoTime() + 500_000_000L
            until("a while has passed") { System.nanoTime() > end || !FollowPerson.looking }
            assertTrue("still looking", FollowPerson.looking)
            assertNull(FollowPerson.choice)
            gates[1].countDown()
            until("the second search ends") { !FollowPerson.looking }
            assertEquals(2, FollowPerson.choice!!.boxes.size)
        } finally {
            gates.forEach { it.countDown() }
        }
    }

    /** The choice belongs to the clip and the file it was made on. */
    @Test fun aChoiceMadeOnSomethingElseIsNotFollowed() {
        val s = on(StageClip(1))
        fun nothing(name: String, message: String?) {
            FollowPerson.follow(ctx, s.controller)
            assertNull(name, FollowPerson.progress)
            assertEquals(name, message, FollowPerson.message)
            assertTrue(name, s.changed().isEmpty())
            assertEquals("$name: the film isn't read", 0, Film.codecs.get())
        }
        look(s)
        s.link(1, TrackCoverageStage.newFile())
        nothing("relinked", Str.t(R.string.analysis_not_kept))
        look(s)
        s.edit(StageClip(1, hold = 0.5))
        nothing("a freeze frame", Str.t(R.string.analysis_freeze_frame))
        s.edit(StageClip(1))
        look(s)
        s.link(7, TrackCoverageStage.newFile())
        s.edit(StageClip(1, item = 7))
        nothing("another item", null)
        look(s)
        s.edit(StageClip(2))
        nothing("the clip is gone", null)
        s.edit(StageClip(1))
        look(s)
        s.anotherProject()
        nothing("another project", null)
    }

    @Test fun aFilmThatBreaksEndsItWithTheReason() {
        val s = on(StageClip(1))
        look(s)
        Film.failAt = 15
        follow(s)
        assertEquals(Str.t(R.string.followperson_failed, "the decoder broke"), FollowPerson.message)
        assertNull(FollowPerson.tracks[1])
        Film.failAt = -1
        Film.sizeUnknown = true
        follow(s)
        assertEquals(Str.t(R.string.followperson_failed, Str.t(R.string.reframe_no_picture)), FollowPerson.message)
        assertTrue(s.changed().isEmpty())
        assertAllClosed()
    }

    private fun midway(s: TrackCoverageStage) {
        look(s)
        Film.gateAt = 25
        FollowPerson.follow(ctx, s.controller)
        until("the film's 25th frame") { Film.reached.count == 0L && FollowPerson.progress!! > 0f }
    }

    @Test fun stoppedOrLeftMidwayNothingLands() {
        for (leave in listOf(false, true)) {
            Film.reset()
            film { t -> listOf(person(0.2), person(walk(t))) }
            val s = on(StageClip(1))
            midway(s)
            if (leave) FollowPerson.leave() else FollowPerson.cancel()
            assertNull(FollowPerson.progress)
            assertEquals("the choice stays only in its project", leave, FollowPerson.choice == null)
            Film.open.countDown()
            val why = Str.t(if (leave) R.string.analysis_left_project else R.string.masktrack_canceled)
            until("it says why it stopped") { FollowPerson.message == why }
            assertTrue(s.changed().isEmpty())
            assertFalse(1L in FollowPerson.tracks)
            assertAllClosed()
        }
    }

    @Test fun aClipMovedMeanwhileKeepsItsFraming() {
        val s = on(StageClip(1))
        midway(s)
        s.edit(StageClip(1, start = 1.0))
        Film.open.countDown()
        until("it ends") { FollowPerson.progress == null }
        assertEquals(Str.t(R.string.analysis_not_kept), FollowPerson.message)
        assertTrue(s.changed().isEmpty())
        assertNull(FollowPerson.tracks[1])
    }

    /** The sheet itself: it looks when it opens, follows at the button, shows who is followed, and looks again. */
    @Test fun theSheetLooksFollowsAndLooksAgain() {
        val s = on(StageClip(1))
        fun hint(text: Int) = rule.onNodeWithTag("followPerson:hint").assertTextEquals(Str.t(text))
        // (rule.waitUntil moves Compose's clock but doesn't run the main looper, where the analysis hands over its result)
        fun await(what: String, done: () -> Boolean) = until(what) { rule.waitForIdle(); done() }
        rule.setContent { KlippTheme { FollowPersonSheet(s.state, s.controller, 1) {} } }
        await("the persons are found") { FollowPerson.choice != null && !FollowPerson.looking }
        rule.waitForIdle()
        hint(R.string.followperson_choose)
        rule.onNodeWithTag("followPerson:box:0").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertEquals(0, FollowPerson.chosen)
        rule.onNodeWithTag("followPerson:go").performSemanticsAction(SemanticsActions.OnClick)
        await("the following ends") { FollowPerson.message != null && FollowPerson.progress == null }
        assertEquals(Str.t(R.string.followperson_done, s.keys().size), FollowPerson.message)
        s.assertFramed("the one tapped", 1) { 0.2 }
        // one frame is left: the followed person's, where they are at the playhead
        await("the followed person's picture") { rule.onAllNodesWithTag("followPerson:go").fetchSemanticsNodes().isEmpty() }
        hint(R.string.followperson_follows)
        assertEquals(1, rule.onAllNodesWithTag("followPerson:box:0").fetchSemanticsNodes().size)
        assertTrue(rule.onAllNodesWithTag("followPerson:box:1").fetchSemanticsNodes().isEmpty())
        rule.onNodeWithTag("followPerson:again").performSemanticsAction(SemanticsActions.OnClick)
        await("it has looked again") { !FollowPerson.looking && 1L !in FollowPerson.tracks && FollowPerson.message == null }
        await("the choice is offered again") { rule.onAllNodesWithTag("followPerson:go").fetchSemanticsNodes().isNotEmpty() }
        hint(R.string.followperson_choose)
    }

    private fun currentJob() = org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.Job>(FollowPerson::class.java, "job")

    private fun finish(old: kotlinx.coroutines.Job) {
        Film.open.countDown()
        until("the old job ends") { old.isCompleted }
    }

    private fun withFreeze() = on(StageClip(1), StageClip(2, item = 2, start = 2.0, hold = 1.0))

    @Test fun stoppedOrLeftBeforeDispatchSaysWhyAtOnce() {
        val s = on(StageClip(1))
        for (leave in listOf(false, true)) {
            look(s)
            FollowPerson.follow(ctx, s.controller)
            val old = currentJob()
            if (leave) FollowPerson.leave() else FollowPerson.cancel()
            val why = Str.t(if (leave) R.string.analysis_left_project else R.string.masktrack_canceled)
            assertEquals(why, FollowPerson.message)
            assertNull(FollowPerson.progress)
            finish(old)
            assertEquals(why, FollowPerson.message)
            assertTrue(s.changed().isEmpty())
        }
    }

    @Test fun closedMidwayStaysSilent() {
        val s = on(StageClip(1))
        midway(s)
        val old = currentJob()
        FollowPerson.close()
        assertNull(FollowPerson.message)
        finish(old)
        assertNull(FollowPerson.message)
        assertNull(FollowPerson.progress)
        assertTrue(s.changed().isEmpty())
    }

    @Test fun freezeReasonSurvivesCancelThenLook() = freezeLook(cancelFirst = true)

    @Test fun freezeReasonSurvivesLookWhileFollowing() = freezeLook(cancelFirst = false)

    private fun freezeLook(cancelFirst: Boolean) {
        val s = withFreeze()
        midway(s)
        val old = currentJob()
        if (cancelFirst) FollowPerson.cancel()
        FollowPerson.look(ctx, s.controller, 2, 0f)
        val why = FollowPerson.blocked!!
        assertEquals(why, FollowPerson.message)
        finish(old)
        assertEquals(why, FollowPerson.message)
        assertEquals(why, FollowPerson.blocked)
        assertNull(FollowPerson.progress)
        assertTrue(s.changed().isEmpty())
    }
}
