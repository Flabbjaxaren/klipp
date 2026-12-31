package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import se.gendut.klipp.TrackCoverageStage.Companion.box
import se.gendut.klipp.TrackCoverageStage.Companion.film
import se.gendut.klipp.TrackCoverageStage.Companion.pass
import se.gendut.klipp.TrackCoverageStage.Companion.until
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.TrackCloud
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.CornerPin
import se.gendut.klipp.engine.Follow
import se.gendut.klipp.engine.TitleFollow
import se.gendut.klipp.engine.WindowTracker

/** The title panel's Follow and Pin parts while the tracking they start really runs, on a synthetic film. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [
    TrackCoverageShadows.Extractor::class, TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class,
    TrackCoverageShadows.Native::class, TrackCoverageShadows.Faces::class, TrackCoverageShadows.Persons::class,
])
class K90TitlePanelTrackTest {
    @get:Rule val rule = createComposeRule()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val file: Uri = TrackCoverageStage.newFile()
    private val gs = GradeState()
    private val asked = ArrayList<Long>()
    private val fake = FakeProps().apply { p = ClipProps(5, "Skylt", false, null, null, title = "Skylt") }

    private val title = Clip(5, "Skylt", ClipKind.TITLE, 0, 0f, 2f, 0f, 5f, 0)
    private val upper = Clip(1, "Övre", ClipKind.VIDEO, 1, 0f, 2f, 0f, 2f, 0)
    private val lower = Clip(2, "Undre", ClipKind.VIDEO, 2, 0f, 1f, 0f, 2f, 0)
    private var state by mutableStateOf(EditorState(listOf(title, upper, lower)))

    @Before fun setUp() {
        TrackCoverageStage.reset(ctx)
        WindowTracker.faces = false
        PinTrackService.message = null
        TrackService.message = null
        TitleFollow.publish(emptyMap(), emptyMap(), null)
        film { t -> listOf(box(0.4 + 0.1 * (t - 0.5), 0.5)) }
        gs.clipInfo = { id -> asked += id; ColorClip(id, "v$id", 0f, 2f, file, 0.0, 1, item = id) }
        state.playhead = 0.5f
    }

    @After fun tearDown() {
        Film.open.countDown()
        PinTrackService.leave()
        TrackService.leave()
        until("nothing runs") { PinTrackService.target == null && TrackService.target == null && Film.codecs.get() == 0 && Film.extractors.get() == 0 }
        pass(1000)
        PinTrackService.message = null
        TrackService.message = null
        TitleFollow.publish(emptyMap(), emptyMap(), null)
    }

    private fun show() {
        rule.setContent {
            KlippTheme { CompositionLocalProvider(LocalGradeState provides gs) {
                Column(Modifier.verticalScroll(rememberScrollState())) { TitleSection(state, fake.p, fake, 2) }
            } }
        }
        rule.waitForIdle()
    }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** A box drawn on the picture, as the program monitor hands it over. */
    private fun draw(cx: Float) {
        tap("follow:draw")
        rule.runOnIdle { val pick = state.boxPick!!; state.boxPick = null; pick(cx, 0.5f, 0.06f, 0.1f) }
        rule.waitForIdle()
    }
    /** The tracking's end: what it showed live stays up a moment first. */
    private fun followed() {
        until("the object is tracked") { pass(50); TrackService.target == null }
        rule.waitForIdle()
    }

    /** The topmost clip that can be seen is the one tracked; under none, that is said and nothing is asked of a file. */
    @Test fun bothTrackTheTopmostClipThatIsSeen() {
        gs.setPin(5, CornerPin.of(0.3f, 0.3f, 0.7f, 0.7f))
        gs.clipInfo = { id -> asked += id; ColorClip(id, "v$id", 0f, 2f, null, 0.0, 1, item = id) }
        show()
        fun askedFor(s: EditorState, at: Float): List<Long> {
            rule.runOnIdle { s.playhead = at; state = s; asked.clear(); PinTrackService.message = null; TrackService.message = null }
            tap("pin:track")
            tap("follow:draw")
            assertEquals(Str.t(R.string.titleui_follow_no_clip), PinTrackService.message)
            assertEquals(Str.t(R.string.titleui_follow_no_clip), TrackService.message)
            assertNull("no box to draw", s.boxPick)
            return asked.toList()
        }
        assertEquals(listOf(1L, 1L), askedFor(state, 0.5f))
        assertEquals("switched off", listOf(2L, 2L), askedFor(EditorState(listOf(title, upper.copy(enabled = false), lower)), 0.5f))
        val hidden = EditorState(listOf(title, upper, lower)).apply { trackStates = trackStates.mapIndexed { i, t -> if (i == 1) t.copy(enabled = false) else t } }
        assertEquals("its track hidden", listOf(2L, 2L), askedFor(hidden, 0.5f))
        assertEquals("the lower clip has ended", emptyList<Long>(), askedFor(EditorState(listOf(title, lower)), 1.5f))
        rule.onNodeWithTag("pin:msg").assertTextEquals(Str.t(R.string.titleui_follow_no_clip))
    }

    @Test fun aDrawnBoxIsTrackedAndANewOneReplacesIt() {
        show()
        state.playing = true
        draw(0.4f)
        assertFalse(state.playing)
        assertEquals(Follow(1, 2), gs.follows[5])
        followed()
        val first = gs.of(1).nodes.last()
        assertEquals(2, first.id)
        assertEquals(Str.t(R.string.titleui_follow_node_label, "Skylt"), first.label)
        assertEquals("the object went 0.1 to the right in a second", 0.1f, first.win.track!!.at(1.5)[0], 0.01f)
        assertEquals("the playhead is back where the box was drawn", 0.5f, state.playhead, 1e-4f)
        assertTrue(has("follow:1:2") && has("follow:msg"))
        draw(0.4f)
        assertEquals("a number no title has followed", Follow(1, 4), gs.follows[5])
        assertEquals("the old window went with its track", listOf(1, 4), gs.of(1).nodes.map { it.id })
        followed()
        assertFalse(has("follow:1:2"))
        assertTrue(has("follow:1:4"))
    }

    @Test fun followingCanBeStoppedWhileItRuns() {
        show()
        Film.gateAt = 30
        draw(0.4f)
        until("the film's thirtieth frame") { Film.reached.count == 0L }
        rule.waitForIdle()
        assertFalse("one at a time", has("follow:draw"))
        tap("follow:cancel")
        Film.open.countDown()
        followed()
        rule.onNodeWithTag("follow:msg").assertTextEquals(Str.t(R.string.colortools_tracking_cancelled))
        assertTrue(has("follow:draw"))
        assertNull(gs.of(1).nodes.last().win.track)
    }

    private fun grab(tag: String) = checkNotNull(rule.onNodeWithTag(tag)
        .fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action)

    private fun restartWindow(node: Int) = TrackService.start(
        ctx, gs, checkNotNull(gs.clipInfo?.invoke(1L)), node, state.playhead,
    )

    private fun restartFollow(fresh: Boolean) {
        show()
        Film.gateAt = 30
        draw(0.4f)
        until("first follow blocked") { Film.reached.count == 0L }
        rule.waitForIdle()
        val old = grab("follow:cancel")
        rule.runOnIdle {
            restartWindow(checkNotNull(TrackService.target).second)
            old()
        }
        if (fresh) {
            rule.waitForIdle()
            tap("follow:cancel")
        }
        Film.open.countDown()
        followed()
        val result = gs.of(1).nodes.last().win.track
        if (fresh) assertNull(result) else assertNotNull(result)
    }

    @Test fun obsoleteFollowCancelLetsTheNewRunFinish() = restartFollow(false)
    @Test fun freshFollowCancelStopsTheNewRun() = restartFollow(true)

    private fun staleWindow(tag: String, idle: Boolean = false) {
        val n = GradeNode(1, win = Window(shape = 2, cx = 0.4f, cy = 0.5f, rx = 0.06f, ry = 0.1f))
        gs.set(1, ClipGrade(nodes = listOf(n)), record = false)
        val commits = mutableListOf<GradeNode>()
        val clip = checkNotNull(gs.clipInfo?.invoke(1L))
        rule.setContent {
            KlippTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    WindowEditor(1, n, gs, {}, { commits += it }, clip, playhead = { state.playhead }, part = 2)
                }
            }
        }
        Film.gateAt = 30
        if (!idle) {
            tap("win:track")
            until("first window blocked") { Film.reached.count == 0L }
        }
        rule.waitForIdle()
        val old = grab(tag)
        rule.runOnIdle {
            restartWindow(n.id)
            val cloud = TrackCloud(emptyList())
            TrackService.clouds[1L to n.id] = cloud
            old()
            assertTrue(cloud === TrackService.clouds[1L to n.id])
            assertTrue(commits.isEmpty())
        }
        Film.open.countDown()
        followed()
        assertNotNull(gs.of(1).nodes.single().win.track)
    }

    @Test fun obsoleteWindowCancelLetsTheNewRunFinish() = staleWindow("win:trackCancel")
    @Test fun obsoleteWindowResetKeepsNewTrack() = staleWindow("win:reset")
    @Test fun resetFromBeforeTrackingKeepsNewTrack() = staleWindow("win:reset", idle = true)

    private fun obsoletePin(tag: String, change: () -> Unit) {
        gs.setPin(5, CornerPin.of(0.3f, 0.3f, 0.7f, 0.7f))
        show()
        val click = grab(tag)
        rule.runOnIdle {
            state.playing = true
            change()
            val current = checkNotNull(gs.pins[5])
            asked.clear()
            click()
            assertTrue(current === gs.pins[5])
            assertNull(state.pinEdit)
            assertTrue(state.playing)
            assertNull(PinTrackService.target)
            assertTrue(asked.isEmpty())
        }
    }

    @Test fun obsoleteRemoveCannotDeleteReplacementPin() = obsoletePin("pin:remove") {
        gs.setPin(5, CornerPin.of(0.2f, 0.3f, 0.6f, 0.7f))
    }
    @Test fun obsoleteEditCannotOpenAnotherProject() = obsoletePin("pin:edit") {
        val pin = gs.pins[5]
        gs.load(null)
        gs.setPin(5, pin)
    }
    @Test fun obsoleteTrackCannotStartAfterRemoval() = obsoletePin("pin:track") {
        state.commit(state.clips - title)
    }
    @Test fun obsoleteRemoveCannotAffectOtherClipTypes() = obsoletePin("pin:remove") {
        state.commit(listOf(title.copy(kind = ClipKind.VIDEO), upper, lower))
    }
    @Test fun obsoleteTrackCannotStartAfterMove() = obsoletePin("pin:track") {
        state.commit(listOf(title.copy(start = 0.25f), upper, lower))
    }
    @Test fun obsoleteEditCannotOpenTrimmedTitle() = obsoletePin("pin:edit") {
        state.commit(listOf(title.copy(length = 1f), upper, lower))
    }

    @Test fun trackUsesTheVisibleVideoAtPressTime() {
        gs.setPin(5, CornerPin.of(0.3f, 0.3f, 0.7f, 0.7f))
        gs.clipInfo = { id -> asked += id; null }
        show()
        val click = grab("pin:track")
        rule.runOnIdle {
            state.commit(listOf(title, upper.copy(enabled = false), lower))
            asked.clear()
            click()
            assertEquals(listOf(2L), asked)
        }
    }

    private fun restartPin(cancelAgain: Boolean) {
        gs.setPin(5, CornerPin.of(0.3f, 0.3f, 0.7f, 0.7f))
        show()
        Film.gateAt = 30
        tap("pin:track")
        until("first track blocked") { Film.reached.count == 0L }
        rule.waitForIdle()
        val old = grab("pin:cancel")
        rule.runOnIdle {
            PinTrackService.start(ctx, gs, title, checkNotNull(gs.clipInfo?.invoke(1L)), state.playhead)
            old()
        }
        if (cancelAgain) {
            rule.waitForIdle()
            tap("pin:cancel")
        }
        Film.open.countDown()
        until("pin tracking ended") { PinTrackService.target == null }
        if (cancelAgain) {
            assertNull(gs.pins[5]!!.track)
            assertEquals(Str.t(R.string.colortools_tracking_cancelled), PinTrackService.message)
        } else assertNotNull(gs.pins[5]!!.track)
    }

    @Test fun obsoleteCancelCannotStopRestartedPinTrack() = restartPin(false)
    @Test fun freshCancelStopsRestartedPinTrack() = restartPin(true)

    @Test fun thePinsTrackingShowsItsCancelAndThenTrackAgain() {
        val pin = CornerPin.of(0.3f, 0.3f, 0.7f, 0.7f)
        gs.setPin(5, pin)
        show()
        rule.onNodeWithText(Str.t(R.string.titlepin_track)).assertExists()
        rule.runOnIdle { state.pinEdit = 5; state.playing = true }
        Film.gateAt = 30
        tap("pin:track")
        assertNull("the corners are not dragged meanwhile", state.pinEdit)
        assertFalse(state.playing)
        until("the film's thirtieth frame") { Film.reached.count == 0L }
        rule.waitForIdle()
        for (t in listOf("pin:track", "pin:edit", "pin:remove", "pin:add")) assertFalse(t, has(t))
        tap("pin:cancel")
        Film.open.countDown()
        until("it has stopped") { PinTrackService.target == null }
        rule.waitForIdle()
        rule.onNodeWithTag("pin:msg").assertTextEquals(Str.t(R.string.colortools_tracking_cancelled))
        assertEquals(pin, gs.pins[5])
        tap("pin:track")
        until("the corners are tracked") { PinTrackService.target == null }
        rule.waitForIdle()
        assertNotNull(gs.pins[5]!!.track)
        rule.onNodeWithText(Str.t(R.string.titlepin_retrack)).assertExists()
        rule.onNodeWithTag("pin:msg").assertTextEquals(PinTrackService.message!!)
    }

    @Test fun redrawingOneTitleKeepsTheSharedTrack() {
        show(); draw(0.4f); followed()
        rule.runOnIdle { gs.handOn(5, listOf(777L)); gs.setFollow(5, Follow(1, 2, scale = true)) }
        val other = Follow(1, 2)
        val shared = gs.of(1).nodes.single { it.id == 2 }
        draw(0.4f)
        assertEquals(other, gs.follows[777])
        assertEquals(Follow(1, 3), gs.follows[5])
        assertEquals(listOf(1, 2, 3), gs.of(1).nodes.map { it.id })
        assertEquals(shared, gs.of(1).nodes.single { it.id == 2 })
        followed()
    }

    @Test fun otherNodeOrOtherClipDoesNotBlockReplacement() {
        show(); draw(0.4f); followed()
        rule.runOnIdle {
            gs.setFollow(777, Follow(1, 1))           // annan nod, samma klipp
            gs.setFollow(778, Follow(2, 2))           // samma nodnummer, annat klipp
        }
        draw(0.4f)
        assertEquals(Follow(1, 4), gs.follows[5])
        assertEquals(listOf(1, 4), gs.of(1).nodes.map { it.id })
        assertEquals(Follow(1, 1), gs.follows[777])
        assertEquals(Follow(2, 2), gs.follows[778])
        followed()
    }

    @Test fun theFollowIsReadWhenTheBoxIsDone() {
        show(); draw(0.4f); followed()
        tap("follow:draw")
        rule.runOnIdle {
            gs.setFollow(5, null)
            val pick = state.boxPick!!; state.boxPick = null
            pick(0.4f, 0.5f, 0.06f, 0.1f)
        }
        rule.waitForIdle()
        assertEquals(listOf(1, 2, 3), gs.of(1).nodes.map { it.id })
        assertEquals(Follow(1, 3), gs.follows[5])
        followed()
    }

    private fun stale(change: () -> Unit) {
        show(); tap("follow:draw")
        rule.runOnIdle {
            val pick = state.boxPick!!
            change()
            state.boxPick = null
            pick(0.4f, 0.5f, 0.06f, 0.1f)
        }
        rule.waitForIdle()
        assertNull(gs.follows[5L])
        assertNull(TrackService.target)
        assertEquals(listOf(1), gs.of(1).nodes.map { it.id })
        assertEquals(listOf(1), gs.of(2).nodes.map { it.id })
    }

    @Test fun aBoxFromAnotherSessionIsDropped() = stale { gs.load(null) }
    @Test fun aBoxForARemovedTitleIsDropped() = stale { state.commit(state.clips - title) }
    @Test fun aBoxForAMovedTitleIsDropped() = stale {
        state.commit(listOf(title.copy(start = 0.25f), upper, lower))
    }
    @Test fun aBoxOverAHiddenClipIsDropped() = stale {
        state.commit(listOf(title, upper.copy(enabled = false), lower))
    }
    @Test fun aBoxAfterThePlayheadMovedIsDropped() = stale { state.playhead = 0.8f }


    @Test fun aTrimDuringDrawingInvalidatesTheBox() = stale {
        state.commit(listOf(title, upper.copy(srcIn = 0.5f), lower))
    }

    @Test fun aReplacedSourceAtTheSameAddressDropsTheBox() {
        var generation = 1
        gs.clipInfo = { id -> ColorClip(id, "v$id", 0f, 2f, file, 0.0, 1, item = id, gen = generation) }
        stale { generation++ }
    }

    @Test fun smallPlayheadMovementOnTheSameFrameKeepsTheBox() {
        show()
        tap("follow:draw")
        rule.runOnIdle {
            val pick = state.boxPick!!
            state.playhead = (playheadSec(state.playhead) + 0.25 / projectFps).toFloat()
            state.boxPick = null
            pick(0.4f, 0.5f, 0.06f, 0.1f)
        }
        followed()
        assertEquals(Follow(1, 2), gs.follows[5])
        assertNotNull(gs.of(1).nodes.last().win.track)
    }

    @Test fun cancellingBeforeTrackingStartsClearsTheWindowAndPreview() {
        val window = se.gendut.klipp.engine.Window(shape = 2)
        gs.set(1, gs.of(1).copy(nodes = listOf(se.gendut.klipp.engine.GradeNode(1, win = window))))
        for (leave in listOf(false, true)) {
            TrackService.start(ctx, gs, gs.clipInfo!!(1)!!, 1, 0.5f)
            assertEquals(1L to 1, TrackService.target)
            if (leave) TrackService.leave() else TrackService.cancel()
            pass(1000)
            assertNull(TrackService.target)
            assertNull(TrackService.progress)
            assertNull(TrackService.partial)
            assertNull(TrackService.partialBase)
            assertEquals(Str.t(if (leave) R.string.analysis_left_project else R.string.colortools_tracking_cancelled), TrackService.message)
            assertEquals(window, gs.of(1).nodes.single().win)
        }
    }

    @Test fun anOldCancellationCannotEraseAnotherCloud() {
        show()
        Film.gateAt = 30
        draw(0.4f)
        val key = 1L to 2
        until("points from the first pass") { pass(250); Film.reached.count == 0L && TrackService.clouds[key] != null }
        val newer = se.gendut.klipp.engine.TrackCloud(emptyList())
        TrackService.clouds[key] = newer
        TrackService.cancel()
        Film.open.countDown()
        followed()
        pass(1000)
        assertTrue(TrackService.clouds[key] === newer)
        assertNull(TrackService.progress)
    }

    @Test fun redrawingKeepsANodeChangedAfterDrawingStarted() {
        show(); draw(0.4f); followed()
        tap("follow:draw")
        lateinit var changed: se.gendut.klipp.engine.GradeNode
        rule.runOnIdle {
            val g = gs.of(1)
            changed = g.nodes.single { it.id == 2 }.copy(sat = 0.3f, mix = 0f)
            gs.set(1, g.copy(nodes = g.nodes.map { if (it.id == 2) changed else it }))
        }
        rule.waitForIdle()
        rule.runOnIdle { val pick = state.boxPick!!; state.boxPick = null; pick(0.4f, 0.5f, 0.06f, 0.1f) }
        rule.waitForIdle()
        assertEquals(Follow(1, 3), gs.follows[5])
        assertEquals(listOf(1, 2, 3), gs.of(1).nodes.map { it.id })
        assertEquals(changed, gs.of(1).nodes.single { it.id == 2 })
        followed()
    }

    @Test fun aTitleShorterThanAMillisecondOpensItsPanel() {
        state = EditorState(listOf(title.copy(length = 0.0005f), upper, lower))
        show()
        rule.runOnIdle { state.playhead = 1f }
        rule.waitForIdle()
        assertTrue(has("follow:draw"))
        assertTrue(has("pin:add"))
    }

    @Test fun cancelIsOfferedOnlyForTheActualTrackedWindow() {
        show()
        Film.gateAt = 30
        try {
            draw(0.4f)
            until("tracking in progress") { Film.reached.count == 0L }
            rule.waitForIdle()
            assertTrue(has("follow:cancel"))
            for (other in listOf(null, Follow(2, 2), Follow(1, 1))) {
                rule.runOnIdle { gs.setFollow(5, other) }
                rule.waitForIdle()
                assertFalse(has("follow:cancel"))
                assertTrue(has("follow:draw"))
                assertEquals(1L to 2, TrackService.target)
            }
            rule.runOnIdle { gs.setFollow(5, Follow(1, 2)) }
            rule.waitForIdle()
            tap("follow:cancel")
        } finally {
            Film.open.countDown()
        }
        followed()
        assertNull(gs.of(1).nodes.last().win.track)
        rule.onNodeWithTag("follow:msg").assertTextEquals(Str.t(R.string.colortools_tracking_cancelled))
    }

    @Test fun pinOverAGapKeepsEditingAndDoesNotSeekAnotherClip() {
        state = EditorState(listOf(title))
        val pin = CornerPin(floatArrayOf(.2f, .2f, .8f, .2f, .8f, .8f, .2f, .8f))
        gs.setPin(5, pin)
        state.pinEdit = 5
        state.playhead = 1.5f
        show()
        tap("pin:track")
        rule.onNodeWithTag("pin:msg").assertTextEquals(Str.t(R.string.titleui_follow_no_clip))
        assertTrue(asked.isEmpty())
        assertNull(PinTrackService.target)
        assertTrue(gs.pins[5] === pin)
        assertEquals(5L, state.pinEdit)
        assertEquals(1.5f, state.playhead, 0f)
    }
}
