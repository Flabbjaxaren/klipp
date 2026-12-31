package se.gendut.klipp

import android.app.Activity
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import java.lang.reflect.Proxy
import java.time.Duration

/** The prototype's monitor: the drawn scene of the clip under the playhead, its grade, and the title over it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-w411dp-h891dp-mdpi")
class K90MonitorSceneTest {
    @get:Rule(order = 0) val strings = StrUnset()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()

    @Before fun strings() = Str.init(RuntimeEnvironment.getApplication())

    private val grade = ColorGrade()
    private fun text(id: Int) = RuntimeEnvironment.getApplication().getString(id)
    private fun clip(id: Long, name: String, kind: ClipKind, track: Int, start: Float, length: Float, scene: Int = 0) =
        Clip(id, name, kind, track, start, length, 0f, 60f, scene)

    private fun show(state: EditorState, title: TitleState = TitleState()) = rule.setContent {
        KlippTheme { Monitor(state, grade, title, Modifier.testTag("monitor")) }
    }
    private fun there(text: String) = rule.onNodeWithText(text).assertExists()
    private fun gone(text: String) = rule.onNodeWithText(text).assertDoesNotExist()

    /** Red, green and blue of the sky, clear of the chips, the sun and the mountains. */
    private fun sky(): List<Int> {
        rule.waitForIdle()
        val b = rule.onNodeWithTag("monitor").captureToImage().asAndroidBitmap()
        val c = b.getPixel((b.width * 0.4f).toInt(), (b.height * 0.15f).toInt())
        return listOf(android.graphics.Color.red(c), android.graphics.Color.green(c), android.graphics.Color.blue(c))
    }
    private fun assertSky(what: String, vararg want: Int) {
        val got = sky()
        assertTrue("$what: $got, not ${want.toList()}", got.zip(want.toList()).all { (a, b) -> kotlin.math.abs(a - b) <= 3 })
    }

    @Test fun theClipUnderThePlayheadIsShownAndNoneIsSaid() {
        val v1 = DEFAULT_TRACKS.v1Row
        val state = EditorState(listOf(clip(1, "Boat", ClipKind.VIDEO, v1, 0f, 2f, scene = 1), clip(2, "Harbour", ClipKind.VIDEO, v1, 2f, 2f, scene = 7),
            clip(3, "Above", ClipKind.VIDEO, 0, 0f, 9f)))
        state.playhead = 1f
        show(state)
        there("Boat")
        there(text(R.string.monitor_program))
        gone(text(R.string.monitor_no_clip))
        assertSky("its scene", 0x1A, 0x22, 0x30)
        // the cut's frame is the next clip's; more clips than scenes: they start over
        state.playhead = 2f
        assertSky("the third scene", 0x23, 0x30, 0x25)
        there("Harbour")
        gone("Boat")
        // a clip on its way out is not in the picture any more
        state.removing += 2L
        assertSky("black", 0, 0, 0)
        gone("Harbour")
        there(text(R.string.monitor_no_clip))
        state.removing.clear()
        state.playhead = 4f
        rule.waitForIdle()
        there(text(R.string.monitor_no_clip))
    }

    @Test fun theGradeAndAnAdjustmentClipColourTheScene() {
        val state = EditorState(listOf(clip(1, "Boat", ClipKind.VIDEO, DEFAULT_TRACKS.v1Row, 0f, 4f), clip(2, "Adjust", ClipKind.ADJUST, 0, 2f, 2f)))
        state.playhead = 1f
        show(state)
        assertSky("as it is", 0x2F, 0x2A, 0x26)
        fun set(exposure: Float = 0f, contrast: Float = 0f, temp: Float = 0f, tint: Float = 0f, sat: Float = 0f) = rule.runOnIdle {
            runBlocking {
                grade.exposure.snapTo(exposure); grade.contrast.snapTo(contrast); grade.temp.snapTo(temp); grade.tint.snapTo(tint); grade.sat.snapTo(sat)
            }
        }
        set(exposure = 1f)
        assertSky("a stop up", 94, 84, 76)
        set(contrast = -1f)
        assertSky("towards middle gray", 95, 93, 92)
        set(temp = 1f)
        assertSky("warmer", 55, 42, 31)
        set(tint = 1f)
        assertSky("less green", 47, 37, 38)
        set(sat = -1f)
        sky().let { assertTrue("no colour left: $it", it.max() - it.min() <= 1) }
        set()
        state.playhead = 3f
        // 13 % of a warm colour over it
        assertSky("under the adjustment", 75, 61, 49)
    }

    @Test fun eachTemplateSaysItsOwnWords() {
        val title = TitleState().apply { name = "Eva"; role = "Pilot" }
        val state = EditorState(listOf(clip(1, "Boat", ClipKind.VIDEO, DEFAULT_TRACKS.v1Row, 0f, 4f), clip(2, "Title", ClipKind.TITLE, 0, 1f, 2f)))
        state.playhead = 1f
        show(state, title)
        there("Eva"); there("Pilot")
        title.template = 1
        rule.waitForIdle()
        there(text(R.string.monitor_sample_chapter)); there(text(R.string.monitor_sample_chapter_sub)); gone("Pilot")
        title.template = 2
        rule.waitForIdle()
        there(text(R.string.monitor_sample_credits)); there("Eva · Pilot")
        // the title's end: it fades away
        state.playhead = 3f
        rule.waitForIdle()
        gone("Eva · Pilot")
    }

    @Test fun eachStyleComesInItsOwnWay() {
        val title = TitleState().apply { name = "Eva" }
        val state = EditorState(listOf(clip(2, "Title", ClipKind.TITLE, 0, 0f, 4f)))
        state.playhead = 1f
        rule.mainClock.autoAdvance = false
        show(state, title)
        rule.k75Step(3000)
        fun place() = rule.onNodeWithText("Eva").fetchSemanticsNode().positionInRoot
        val rest = place()
        for (style in listOf(TitleStyle.SLIDE, TitleStyle.SCALE, TitleStyle.BOUNCE)) {
            title.style = style
            rule.k75Step(64)
            val early = place()
            when (style) {
                TitleStyle.SLIDE -> { assertTrue("$early", early.x < rest.x - 5); assertEquals(rest.y, early.y, 0.5f) }
                TitleStyle.SCALE -> assertTrue("$early: grows from its lower left corner", early.x < rest.x - 1 && early.y > rest.y + 1)
                TitleStyle.BOUNCE -> { assertTrue("$early", early.y > rest.y + 5); assertEquals(rest.x, early.x, 0.5f) }
            }
            rule.k75Step(3000)
            assertEquals("$style", rest.x, place().x, 0.5f)
            assertEquals("$style", rest.y, place().y, 0.5f)
        }
    }

    @Test fun aPreviewedTitleGoesByItself() {
        val title = TitleState().apply { name = "Eva" }
        rule.mainClock.autoAdvance = false
        show(EditorState(emptyList()), title)
        rule.k75Step(500)
        gone("Eva")
        title.previewKey++
        rule.k75Step(1000)
        there("Eva")
        // asked for again before it went: its time counts from then
        title.previewKey++
        rule.k75Step(2000)
        there("Eva")
        rule.k75Step(1500)
        gone("Eva")
    }

    // ---------------------------------------------------------------- the overlay's mirror (CaptureMirror)

    private class Ticking : MonotonicFrameClock {
        var frames = 0
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
            frames++
            ShadowSystemClock.advanceBy(Duration.ofMillis(16))
            return onFrame(frames * 16_000_000L)
        }
    }
    private class Stopped : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = awaitCancellation()
    }

    private val taken = ArrayList<View>()
    private val view by lazy { View(RuntimeEnvironment.getApplication()) }
    private fun window(fails: Boolean = false): CaptureMirror.Window {
        val wm = Proxy.newProxyInstance(WindowManager::class.java.classLoader, arrayOf(WindowManager::class.java)) { _, m, args ->
            check(m.name == "removeViewImmediate") { m.name }
            taken += args[0] as View
            if (fails) throw IllegalArgumentException("not attached to window manager")
            null
        } as WindowManager
        return CaptureMirror.Window(wm, view)
    }

    @Test fun theMirrorGoesOnlyWhenTheOverlayHasStoodSomeFrames() {
        val clock = Ticking()
        runBlocking(clock) { window().close() }
        // (three frames after the first look; 48 ms are more than the least time)
        assertEquals(CaptureMirror.SHOWN_FRAMES, clock.frames)
        assertEquals(listOf(view), taken)
        // its window already gone with the activity
        runBlocking(Ticking()) { window(fails = true).close() }
        assertEquals(2, taken.size)
    }

    @Test fun aMirrorNeverOutlivesAScreenThatStandsStillOrACancelledCopy() {
        runBlocking(Stopped()) { window().close() }
        assertEquals(listOf(view), taken)
        runBlocking {
            val job = launch(Stopped()) { window().close() }
            yield()
            assertEquals("still waiting", 1, taken.size)
            job.cancelAndJoin()
        }
        assertEquals(2, taken.size)
    }

    @Test fun aCancelledOpenHidesNothingAndAFailedCloseLosesNoPicture() = runBlocking<Unit> {
        val hidden = ArrayList<Boolean>()
        val e = runCatching {
            CaptureMirror.veiled<String, Int>(open = { throw CancellationException("left") }, hide = { hidden += it }, close = {}, take = { 1 })
        }.exceptionOrNull()
        assertTrue("$e", e is CancellationException)
        assertTrue(hidden.isEmpty())
        assertEquals(7, CaptureMirror.veiled(open = { "mirror" }, hide = { hidden += it }, close = { error("gone already") }, take = { 7 }))
        assertEquals(listOf(true, false), hidden)
    }

    @Test fun nothingToMirrorOpensNoWindow() {
        var there by mutableStateOf(true)
        lateinit var drawn: GraphicsLayer
        lateinit var empty: GraphicsLayer
        lateinit var at: LayoutCoordinates
        rule.setContent {
            drawn = rememberGraphicsLayer()
            empty = rememberGraphicsLayer()
            if (there) Box(Modifier.size(40.dp).onGloballyPositioned { at = it }.drawWithContent {
                drawn.record { this@drawWithContent.drawContent() }
                drawLayer(drawn)
            })
        }
        rule.waitForIdle()
        fun open(activity: Activity, layer: GraphicsLayer) = rule.runOnIdle { runBlocking(Ticking()) { CaptureMirror.open(activity, layer, at) } }
        assertTrue(at.isAttached)
        assertNull("never drawn", open(rule.activity, empty))
        // an activity that isn't on the screen has no window to lie over
        val hidden = Robolectric.buildActivity(Activity::class.java).create()
        try { assertNull(open(hidden.get(), drawn)) } finally { hidden.destroy() }
        there = false
        rule.waitForIdle()
        assertFalse(at.isAttached)
        assertNull("its place is gone", open(rule.activity, drawn))
    }
}
