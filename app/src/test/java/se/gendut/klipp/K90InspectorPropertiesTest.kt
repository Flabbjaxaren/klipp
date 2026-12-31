package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ChannelLayout
import se.gendut.klipp.engine.ChannelLayouts
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.KfEase
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.MaskKey

/** The clip's properties: a mask's and a crop's keyframes, simple mode, tracking's row, channel orders, and the sums behind them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90InspectorPropertiesTest {
    @get:Rule val rule = createComposeRule()

    private var fps = 25.0
    @Before fun rate() { fps = projectFps; projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps }

    private val fake = FakeProps().apply { p = p.copy(clipStart = 0f, clipEnd = 8f) }
    private val gs = GradeState()
    private val st = EditorState().apply { props = fake; selected = 1L; inspecting = true; playhead = 4f }
    private var steps = 0

    private fun open(tab: String? = null, layer: LayerFx? = null, clip: ColorClip = ColorClip(1L, "A003.mp4", 0f, 8f, null, 0.0, 0)) {
        if (layer != null) gs.set(1L, ClipGrade(layer = layer))
        gs.clipInfo = { id -> clip.takeIf { id == 1L } }
        gs.history = { _, _, _ -> steps++ }
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalGradeState provides gs) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } } }
        rule.waitForIdle()
        if (tab != null) press("propTab:$tab")
    }
    private fun press(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun gone(tag: String) = rule.onNodeWithTag(tag).assertDoesNotExist()
    private fun mask() = gs.of(1L).layer!!.mask!!
    private fun crop() = gs.of(1L).layer!!.crop!!
    private fun key(t: Double, cx: Float = 0.5f, w: Float = 0.4f, interp: Int = MaskKey.LINEAR) = MaskKey(t, cx, 0.5f, w, 0.4f, interp)

    // ---------------------------------------------------------------- a mask's keyframes

    @Test fun aMasksLaneStepsMovesAndRemovesKeyframes() {
        open("mask", LayerFx(mask = LayerMask(keys = listOf(key(2.0, 0.3f), key(6.0, 0.7f)))))
        fun hold(t: Float) { rule.onNodeWithTag("lane:mask").performScrollTo().performTouchInput { longClick(Offset(width * t / 8f, height / 2f)) }; rule.waitForIdle() }
        for (next in listOf(MaskKey.SMOOTH, MaskKey.HOLD, MaskKey.LINEAR)) {
            hold(2f); rule.onNodeWithTag("kfnextinterp").performClick(); rule.waitForIdle()
            assertEquals(next, mask().keys[0].interp)
        }
        assertEquals("each its own step", 3, steps)
        rule.onNodeWithTag("lane:mask").performTouchInput {
            down(Offset(width * 2f / 8f, height / 2f)); for (i in 1..8) moveTo(Offset(width * (2f + 2f * i / 8) / 8f, height / 2f)); up()
        }
        rule.waitForIdle()
        assertEquals(listOf(4.0, 6.0), mask().keys.map { Math.round(it.t * 25) / 25.0 })
        assertEquals("its place went along", 0.3f, mask().keys[0].cx, 0f)
        hold(6f); rule.onNodeWithTag("kfdelete").performClick(); rule.waitForIdle()
        assertEquals(4.0, mask().keys.single().t, 0.021)
        assertEquals(5, steps)
    }

    /** A keyframe at the clip's end stands on its last frame: the diamond there takes that one, not a new one beside it. */
    @Test fun theLastFramesDiamondTakesTheKeyframeAtTheEnd() {
        open("mask", LayerFx(mask = LayerMask(keys = listOf(key(2.0, 0.3f), key(8.0, 0.7f)))))
        rule.runOnIdle { st.playhead = lastFrame(0f, 8f) }
        press("kf:mask")
        assertEquals(listOf(2.0), mask().keys.map { it.t })
        press("kf:mask")
        assertEquals("then a new one, on the frame shown", listOf(2.0, 7.96), mask().keys.map { Math.round(it.t * 100) / 100.0 })
    }

    @Test fun soItDoesInTheGraphOfAReversedClip() {
        open("mask", LayerFx(mask = LayerMask(keys = listOf(key(0.0, 0.3f), key(6.0, 0.7f)))), ColorClip(1L, "A003.mp4", 0f, 8f, null, 0.0, 0, reverse = true))
        rule.runOnIdle { st.playhead = lastFrame(0f, 8f) }
        tap("propMode:graph"); tap("kf:mask.xy")
        assertEquals("backwards the file's start is the clip's end", listOf(6.0), mask().keys.map { it.t })
        rule.runOnIdle { st.playhead = 4f }
        rule.waitForIdle()
        tap("kf:mask.xy")
        assertEquals(listOf(4.0, 6.0), mask().keys.map { it.t })
    }

    @Test fun someOfACropsKeyframesAreEasedAndRemovedTogether() {
        val ks = listOf(1.0 to 0.8f, 4.0 to 0.6f, 6.0 to 0.4f).map { (t, w) -> MaskKey(t, 0.5f, 0.5f, w, 1f) }
        open("crop", LayerFx(crop = LayerMask(w = 0.8f, h = 1f, feather = 0f, keys = ks)))
        tap("propMode:graph")
        val (lo, hi) = graphRange(listOf(UiKf(0f, 0L, "Linear", listOf(10.0, 20.0, 30.0))))
        fun y(v: Double, h: Int) = (10f + (1 - (v - lo) / (hi - lo)) * (h - 20f)).toFloat()
        val graph = rule.onNodeWithTag("kfgraphview:crop.lr").performScrollTo()
        rule.mainClock.advanceTimeBy(1000)
        // called off half way: nothing saved, nothing left in the picture
        graph.performTouchInput { down(Offset(width / 2f, y(20.0, height))); for (i in 1..6) moveTo(Offset(width / 2f, y(20.0, height) + 10f * i)) }
        rule.waitForIdle()
        assertNotNull("seen while dragged", gs.live)
        graph.performTouchInput { cancel() }
        rule.waitForIdle()
        assertNull(gs.live); assertEquals(ks, crop().keys); assertEquals(0, steps)
        rule.mainClock.advanceTimeBy(1000)
        graph.performTouchInput { longClick(Offset(width / 8f, y(10.0, height))) }
        rule.waitForIdle(); rule.mainClock.advanceTimeBy(1000)
        graph.performTouchInput { click(Offset(width / 2f, y(20.0, height))) }
        rule.waitForIdle()
        for ((ease, interp) in listOf(KfEase.EASY to MaskKey.SMOOTH, KfEase.HOLD to MaskKey.HOLD, KfEase.LINEAR to MaskKey.LINEAR, KfEase.HOLD to MaskKey.HOLD)) {
            tap("graph:ease"); tap("graphEase:$ease")
            assertEquals("only the chosen ones", listOf(interp, interp, MaskKey.LINEAR), crop().keys.map { it.interp })
        }
        assertEquals("one step each", 4, steps)
        tap("graph:deleteChosen")
        assertEquals("the one not chosen is left as it was", listOf(ks[2]), crop().keys)
        assertEquals(5, steps)
    }

    // ---------------------------------------------------------------- tracking's row

    @Suppress("UNCHECKED_CAST")
    private fun <T> service(name: String) = MaskTrackService::class.java.getDeclaredField("$name\$delegate").apply { isAccessible = true }.get(MaskTrackService) as MutableState<T>

    @Test fun trackingsRowTellsHowItGoes() {
        val target = service<Long?>("target"); val progress = service<Float?>("progress"); val last = service<Long?>("lastClip"); val done = service<Boolean>("done")
        val hint = Str.t(R.string.properties_track_hint)
        fun says(s: String) { rule.waitForIdle(); rule.onNodeWithTag("mask:trackMsg").performScrollTo().assertTextEquals(s) }
        try {
            open("mask", LayerFx(mask = LayerMask(w = 0.4f)), ColorClip(1L, "A003.mp4", 0f, 8f, Uri.parse("content://k90/none"), 0.0, 0))
            rule.onNodeWithTag("mask:track").assertExists(); gone("mask:keysClear"); gone("mask:trackCancel")
            says(hint)
            rule.runOnIdle { target.value = 1L; progress.value = 0.4f; last.value = 1L }
            rule.waitForIdle()
            rule.onNodeWithTag("mask:trackCancel").assertExists(); gone("mask:track")
            rule.onNodeWithText(Str.t(R.string.properties_tracking_progress, 40f)).assertExists()
            rule.runOnIdle { target.value = null; progress.value = null; MaskTrackService.message = "Tappade föremålet" }
            says("Tappade föremålet")
            rule.runOnIdle { last.value = 2L }
            says(hint)
            // a finished track's message goes with its keyframes
            rule.runOnIdle { last.value = 1L; done.value = true }
            says(hint)
            rule.runOnIdle { gs.set(1L, ClipGrade(layer = LayerFx(mask = LayerMask(keys = listOf(key(0.0, 0.2f), key(8.0, 0.6f)))))) }
            says("Tappade föremålet")
            press("mask:keysClear")
            assertTrue("still, where it was at the playhead", !mask().animated && kotlin.math.abs(mask().cx - 0.4f) < 1e-3f)
            says(hint)
        } finally {
            rule.runOnIdle { target.value = null; progress.value = null; last.value = null; done.value = false; MaskTrackService.message = null }
        }
    }

    @Test fun aFreezeFrameHasNothingToTrack() {
        open("mask", LayerFx(mask = LayerMask()), ColorClip(1L, "A003.mp4", 0f, 8f, Uri.parse("content://k90/none"), 0.0, 0, hold = 2.0))
        rule.onNodeWithTag("prop:maskX").assertExists()
        gone("mask:track"); gone("mask:trackMsg")
    }

    // ---------------------------------------------------------------- simple mode, sound

    @Test fun simpleModeShowsWhatIsSetAndSaysWhyItIsHeld() {
        st.simple = true
        fake.p = fake.p.copy(rotation = 30f, kf = mapOf("scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)))))
        open()
        rule.onNodeWithTag("reason:motion").performScrollTo().assertTextEquals(Str.t(R.string.simple_reason_motion_keys))
        for (t in listOf("prop:x", "prop:scale", "prop:rotation")) rule.onNodeWithTag(t).assertIsNotEnabled()
        gone("stopwatch:scale"); gone("propMode:graph")
        rule.runOnIdle { fake.p = fake.p.copy(rotation = 0f, kf = emptyMap()) }
        rule.waitForIdle()
        gone("reason:motion"); gone("prop:rotation")
        rule.onNodeWithTag("prop:scale").performScrollTo().performTouchInput {
            down(Offset(width * 0.25f, height / 2f)); for (i in 1..10) moveTo(Offset(width * (0.25f + 0.025f * i), height / 2f)); up()
        }
        rule.waitForIdle()
        assertEquals("it can be set again", 200f, fake.p.scale, 6f)
    }

    @Test fun aChannelOrderFromTheFileOrChosenByHand() {
        val chosen = ArrayList<String?>()
        st.props = object : PropsBackend by fake {
            override fun setChannelLayout(item: Long, stream: Int, layout: ChannelLayout?) { chosen += "$item:$stream ${layout?.code}" }
        }
        fun sound(l: ChannelLayout) = ClipProps(1L, "film.mkv", true, null, null, layout = LayoutChoice(7, 1, l, ChannelLayouts.choices(l.count)))
        fake.p = sound(ChannelLayouts.fromMask(0xFC, 6)!!)
        open()
        fun why(id: Int) = rule.onNodeWithTag("channels:why").performScrollTo().assertTextEquals(Str.t(id))
        why(R.string.properties_channels_file); gone("channels:reset")
        rule.runOnIdle { fake.p = sound(ChannelLayouts.choices(4).last()) }
        rule.waitForIdle()
        why(R.string.properties_channels_chosen)
        rule.onNodeWithText(Str.t(R.string.properties_channels_separate)).assertExists()
        press("channels:reset"); press("channels:2")
        assertEquals(listOf<String?>("7:1 null", "7:1 FL,FR,FC,LFE"), chosen)
    }

    @Test fun aLevelLetGoIsToldToPlaybackBeforeItIsSaved() {
        fake.p = fake.p.copy(isAudio = true, levelDb = -2f)
        val told = ArrayList<Pair<Long, Float>>()
        st.onLevelSaving = { id, by -> assertEquals("not saved yet", -2f, fake.p.levelDb, 0f); told += id to by; null }
        open()
        rule.onNodeWithTag("prop:volume").performScrollTo().performTouchInput {
            down(Offset(width * 0.2f, height / 2f)); for (i in 1..10) moveTo(Offset(width * (0.2f + 0.06f * i), height / 2f)); up()
        }
        rule.waitForIdle()
        assertEquals(4f, fake.p.levelDb, 1f)
        assertEquals("the change, once", 1L to fake.p.levelDb + 2f, told.single())
    }

    @Test fun aLiveValueGoesAMomentLaterUnlessANewerCame() {
        lateinit var scope: CoroutineScope
        rule.setContent { scope = rememberCoroutineScope() }
        val newer = fake.p.copy(scale = 200f)
        rule.runOnIdle { st.setLive(fake.p); scope.launch { st.endLive() } }
        rule.mainClock.advanceTimeBy(400)
        rule.runOnIdle { assertNotNull(st.live); st.setLive(newer) }
        rule.mainClock.advanceTimeBy(1500)
        rule.runOnIdle { assertEquals("the newer drag's stays", newer, st.live); scope.launch { st.endLive() } }
        rule.mainClock.advanceTimeBy(1500)
        rule.runOnIdle { assertNull(st.live) }
    }

    // ---------------------------------------------------------------- a sheet's head and rail

    @Test fun aSheetsHeadSaysWhatItIsAboutAndCloses() {
        var under by mutableStateOf<String?>("A003")
        var closed = 0
        rule.setContent { KlippTheme { SheetHeader("Bild", under) { closed++ } } }
        rule.onNodeWithText("Bild").assertIsDisplayed(); rule.onNodeWithText("A003").assertIsDisplayed()
        rule.onNodeWithTag("sheet:done").performClick()
        rule.runOnIdle { assertEquals(1, closed); under = null }
        rule.onNodeWithText("A003").assertDoesNotExist()
    }

    @Test fun theRailSpreadsShrinksOrScrollsToFit() {
        var n by mutableIntStateOf(5)
        var high by mutableIntStateOf(320)
        var bar by mutableStateOf<Dp>(84.dp)
        var low by mutableStateOf(true)
        var chosen by mutableIntStateOf(0)
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalBarSpace provides bar) { Box(Modifier.height(high.dp)) {
            ToolRail(List(n) { ToolTab("V$it", Ic.Crop, "r:$it", marked = it == 1) }, chosen, { chosen = it }, dense = low, toBottom = low)
        } } } }
        fun box(i: Int): Rect { rule.waitForIdle(); return rule.onNodeWithTag("r:$i").fetchSemanticsNode().boundsInRoot }
        assertEquals(0f, box(0).top, 1f)
        assertEquals("the last one level with the bar's middle", 297f * 3, box(4).bottom, 4f)
        rule.runOnIdle { bar = 0.dp }
        assertEquals("no bar: close together from the top", 250f * 3, box(4).bottom, 4f)
        rule.onNodeWithTag("r:4").performClick()
        rule.onNodeWithTag("r:4").assertIsSelected()
        rule.runOnIdle { low = false; high = 200; n = 4; chosen = 0 }
        assertEquals("a little lower each, all in view", 600f, box(3).bottom, 4f)
        rule.runOnIdle { n = 8 }
        rule.waitForIdle()
        rule.onNodeWithTag("r:7").assertIsNotDisplayed()
        rule.runOnIdle { chosen = 7 }
        rule.waitForIdle()
        rule.onNodeWithTag("r:7").assertIsDisplayed()
    }

    // ---------------------------------------------------------------- the sums

    @Test fun aDraggedCurveGivesEachPropertyItsValueAtThePlayhead() {
        val p = ClipProps(1L, "a", false, 10f, 20f, scale = 70f, rotation = 5f, opacity = 60f, levelDb = -3f)
        // (out of order, as a dragged keyframe passing another leaves them)
        val ks = listOf(UiKf(4f, 400, "Linear", listOf(100.0, 0.0)), UiKf(0f, 0, "Linear", listOf(0.0, 50.0)))
        fun at(key: String, k: List<UiKf> = ks) = p.keyedAt(key, k, 2f, false)
        assertEquals(p.copy(x = 50f, y = 25f), at("position"))
        assertEquals(p.copy(scale = 50f), at("scale")); assertEquals(p.copy(rotation = 50f), at("rotation"))
        assertEquals(p.copy(opacity = 50f), at("opacity")); assertEquals(p.copy(levelDb = 50f), at("level"))
        assertSame(p, at("crop.lr"))
        for (k in listOf("position", "scale", "rotation", "opacity", "level")) assertEquals("no keyframes: as it was", p, at(k, emptyList()))
        assertEquals("one value of two: the other stays", p.copy(x = 7f), at("position", listOf(UiKf(1f, 100, "Linear", listOf(7.0)))))
    }

    @Test fun aMasksValuesStayInThePictureAndBecomeTheUsers() {
        val k = MaskKey(1.0, 0.25f, 0.75f, 0.4f, 0.3f, MaskKey.HOLD, tracked = true)
        assertEquals(listOf(25.0, 75.0), BoxPair.MASK_XY.read(k.cx, k.cy, k.w, k.h))
        assertEquals(listOf(40.0, 30.0), BoxPair.MASK_WH.read(k.cx, k.cy, k.w, k.h))
        assertEquals(k.copy(cx = 1f, cy = 0f, tracked = false), BoxPair.MASK_XY.write(k, listOf(140.0, -5.0)))
        assertEquals(k.copy(w = 1.5f, h = 0.02f, tracked = false), BoxPair.MASK_WH.write(k, listOf(900.0, 0.0)))
        for (short in listOf(emptyList(), listOf(10.0))) assertSame("a value missing: untouched", k, BoxPair.MASK_XY.write(k, short))
    }

    @Test fun valuesAloneMoveNoKeyframeAndAMovedOneReplacesTheOneItLandsOn() {
        val m = LayerMask(keys = listOf(key(1.0, 0.1f), key(2.0, 0.2f), key(3.0, 0.3f)))
        val src = { t: Float -> t.toDouble() }
        val valued = m.edited(listOf(KfEdit(2_000_000L, v = listOf(60.0, 50.0)), KfEdit(77L, v = listOf(1.0, 1.0))), 0.02, src, BoxPair.MASK_XY)
        assertEquals(m.copy(keys = listOf(m.keys[0], m.keys[1].copy(cx = 0.6f), m.keys[2])), valued)
        val moved = m.edited(listOf(KfEdit(1_000_000L, v = listOf(90.0, 50.0), t = 3f)), 0.02, src, BoxPair.MASK_XY)
        assertEquals(listOf(2.0 to 0.2f, 3.0 to 0.9f), moved.keys.map { it.t to it.cx })
    }
}
