package se.gendut.klipp

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.Overlay
import se.gendut.klipp.engine.OverlayItem
import se.gendut.klipp.engine.PassTimes
import se.gendut.klipp.engine.ProgramPlayback
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.SafeZones

/** The program monitor over the real controller and playback: what lies on the picture, and what stands instead of one. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class K75RealMonitorTest {
    @get:Rule(order = 0) val fix = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private lateinit var playback: ProgramPlayback
    private val cover = SurfaceCover()
    private var gs by mutableStateOf<GradeState?>(null)
    private var there by mutableStateOf(true)
    private var imports = 0
    private var fullscreens = 0
    private val state get() = fix.state

    private fun text(id: Int) = fix.context.getString(id)
    private fun there(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).assertExists()
    private fun gone(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).assertDoesNotExist()

    /** The monitor with the playhead at [at], the timeline given to the player as the app does. */
    private fun monitor(at: Float = 1f, before: () -> Unit = {}) {
        state.playhead = at
        state.pictureAt = null
        before()
        playback = players.program()
        playback.update(fix.controller.snapshot, fix.controller::uriOf, state.monitorTime())
        rule.mainClock.autoAdvance = false
        rule.setContent {
            KlippTheme {
                if (there) ProgramMonitor(fix.controller, playback, state, gs, modifier = Modifier.size(320.dp, 180.dp).testTag("monitor"),
                    onFullscreen = { fullscreens++ }, cover = cover, onImport = { imports++ })
            }
        }
        rule.k75Step()
    }

    private fun moveTo(t: Float) {
        state.playhead = t
        rule.k75Step()
    }

    // ---------------------------------------------------------------- no picture

    @Test fun anEmptyProjectAsksForMedia() {
        fix.k75Open("new") { it.put("media", JSONArray()); it.k75NoClips("video"); it.k75NoClips("audio"); it.k75NoCaptions() }
        assertFalse(hasPicture(fix.controller))
        monitor(0f)
        rule.onNodeWithText(text(R.string.realmode_no_media)).assertExists()
        gone("programStack")
        rule.onNodeWithText(text(R.string.realmode_import_video)).performClick()
        rule.k75Step()
        assertEquals(1, imports)
    }

    @Test fun mediaWithoutClipsSaysTheTimelineIsEmpty() {
        fix.k75Open("empty") { it.k75NoClips("video"); it.k75NoClips("audio"); it.k75NoCaptions() }
        monitor(0f)
        rule.onNodeWithText(text(R.string.realmode_timeline_empty)).assertExists()
        rule.onNodeWithText(text(R.string.realmode_open_media)).performClick()
        rule.k75Step()
        assertEquals(1, imports)
    }

    @Test fun soundAloneIsNotCalledEmpty() {
        fix.k75Open("sound") { it.k75NoClips("video"); it.k75NoCaptions() }
        monitor(0f)
        rule.onNodeWithText(text(R.string.realmode_sound_only)).assertExists()
        rule.onNodeWithText(text(R.string.realmode_timeline_empty)).assertDoesNotExist()
    }

    @Test fun captionsAloneArePicture() {
        // (the sound stays and gives the film its length: the real engine counts the captions in it, the test engine only
        // clips – with none at all the film would be 0 s long here, and the black past its end lies over the captions)
        fix.k75Open("captions") { it.k75NoClips("video") }
        assertTrue(hasPicture(fix.controller))
        monitor(0.5f)
        there("programStack")
        there("noVideo")
        there("upperLayers")
        gone("pastEnd")
        // the text the monitor draws over the black, at its own times
        val plan = playback.shownPlan ?: CompositionBuilder.previewPlan(fix.controller.snapshot, fix.controller::uriOf)!!
        assertTrue("no picture under the text", plan.layers.isEmpty())
        fun textAt(t: Double) = plan.overlays.filter { it.shows(t, OverlayItem.MARGIN) }.map { (it.overlay as Overlay.Caption).text }
        assertEquals(listOf("Hello there friend"), textAt(0.5))
        assertEquals(emptyList<String>(), textAt(1.5))
        assertEquals(listOf("Second line"), textAt(2.5))
    }

    @Test fun aDisabledClipIsNoPicture() {
        fix.k75Open("off") { film ->
            film.k75NoCaptions()
            for (i in 0..1) film.k75Clips("video").getJSONObject(i).put("enabled", false)
        }
        assertFalse(hasPicture(fix.controller))
    }

    // ---------------------------------------------------------------- the picture

    @Test fun aGapAndTheFilmsEndAreBlack() {
        // Forest a second later: nothing at 2–3 s, the film ends at 6 s
        fix.k75Open("gap") { film -> for (kind in listOf("video", "audio")) film.k75Clips(kind).getJSONObject(1).put("start", 3.0) }
        monitor(1f)
        gone("noVideo")
        gone("pastEnd")
        moveTo(2.4f)
        there("noVideo")
        moveTo(4f)
        gone("noVideo")
        moveTo(8f)
        there("pastEnd")
        moveTo(1f)
        gone("pastEnd")
    }

    @Test fun theMonitorUsesASurfaceAndATextureOnlyWhereTheMagnifierReads() {
        fix.openFilm()
        monitor()
        assertNotNull(cover.surfaceView)
        // the surface has a size of its own, in the film's shape (16:9)
        val frame = cover.surfaceView!!.holder.surfaceFrame
        assertTrue("$frame", frame.width() > 0 && frame.height() > 0)
        assertEquals(16f / 9f, frame.width().toFloat() / frame.height(), 0.02f)
        assertNull(cover.textureView)
        assertFalse(cover.fixedTexture)
    }

    @Test fun placingATitlesCornersUsesATexture() {
        fix.openFilm()
        monitor { state.pinEdit = 999L }
        assertTrue(cover.fixedTexture)
        assertNotNull(cover.textureView)
        assertNull(cover.surfaceView)
    }

    @Test fun aMonitorThatGoesTakesItsHooksWithIt() {
        fix.openFilm()
        val color = GradeState()
        monitor { gs = color }
        assertNotNull(color.capture)
        assertNotNull(color.redraw)
        assertNotNull(cover.overlay)
        assertNotNull(playback.beforePictureChange)
        there = false
        rule.k75Step()
        assertNull(color.capture)
        assertNull(color.redraw)
        assertNull(cover.overlay)
        assertNull(cover.surfaceView)
        assertNull(playback.beforePictureChange)
        assertFalse(playback.canHideChange())
    }

    // ---------------------------------------------------------------- fingers

    @Test fun aDoubleTapOpensFullScreenUnlessTheClipsHandlesHaveThePicture() {
        fix.openFilm()
        monitor()
        rule.onNodeWithTag("monitor").performTouchInput { doubleClick() }
        rule.k75Step(500)
        assertEquals(1, fullscreens)
        state.selected = 100
        state.inspecting = true
        rule.k75Step()
        assertFalse(pictureZoomable(state, null))
        rule.onNodeWithTag("monitor").performTouchInput { doubleClick() }
        rule.k75Step(500)
        assertEquals("the clip's handles have the picture", 1, fullscreens)
    }

    @Test fun thePictureCanBeZoomedOnTheColorPageAndWhilePinning() {
        val st = EditorState(emptyList())
        val color = GradeState()
        assertTrue(pictureZoomable(st, null))
        st.inspecting = true
        assertFalse(pictureZoomable(st, null))
        assertTrue(pictureZoomable(st, color))
        color.active = false
        assertFalse(pictureZoomable(st, color))
        st.pinEdit = 1
        assertTrue(pictureZoomable(st, color))
    }

    // ---------------------------------------------------------------- what lies on the picture

    @Test fun safeZonesLieOnAPortraitPictureOnTheEditPageOnly() {
        val zone = SafeZones.Platform.TIKTOK.key
        fix.k75Open("portrait") { it.k75Sequence().put("width", 720).put("height", 1280) }
        monitor { state.safeZone = zone }
        there("safeZones:$zone")
        gone("safeZones:notVertical")
        gs = GradeState()
        rule.k75Step()
        gone("safeZones:$zone")
    }

    @Test fun aPortraitThatIsNot9By16SaysTheZonesAreStretched() {
        fix.k75Open("fourfive") { it.k75Sequence().put("width", 1080).put("height", 1350) }
        monitor { state.safeZone = SafeZones.Platform.REELS.key }
        there("safeZones:notVertical")
    }

    @Test fun aWidePictureHasNoSafeZones() {
        fix.openFilm()
        monitor { state.safeZone = SafeZones.Platform.TIKTOK.key }
        gone("safeZones:tiktok")
        assertFalse(cover.overlayShown)
    }

    @Test fun captionPlacingAndTheBoxLieOnThePictureOneAtATime() {
        fix.openFilm()
        monitor(0.4f) { state.captionPlacing = 40L }
        there("capPlaceOverlay")
        assertTrue(cover.overlayShown)
        state.selected = 100
        state.inspecting = true
        rule.k75Step()
        gone("capPlaceOverlay")
        state.boxPick = { _, _, _, _ -> }
        rule.k75Step()
        there("boxPick")
        state.boxPick = null
        state.inspecting = false
        state.captionPlacing = null
        rule.k75Step()
        gone("boxPick")
        assertFalse(cover.overlayShown)
    }

    @Test fun theProxyChipOpensAndClosesTheDiagnostics() {
        // Start with an idle queue. An earlier test can leave a proxy probe in the same sandbox.
        Proxies.clear(fix.context)
        fix.openFilm()
        val key = "k75real-proxy"
        try {
            monitor()
            gone("programChip")
            Proxies.progress[key] = 40
            rule.k75Step()
            rule.onNodeWithTag("programChip").assertTextContains("40 %", substring = true)
            rule.onNodeWithTag("programChip").performTouchInput { down(center) }
            rule.k75Step(1000)
            rule.onNodeWithTag("programChip").performTouchInput { up() }
            rule.k75Step(300)
            assertTrue("timings are measured while they are shown", PassTimes.enabled)
            assertEquals(1, rule.onAllNodesWithText("first frame: none yet", substring = true).fetchSemanticsNodes().size)
            // it stays open after the proxy is done, and a tap closes it
            Proxies.progress.remove(key)
            rule.k75Step()
            rule.onNodeWithTag("programChip").performTouchInput { down(center); up() }
            rule.k75Step(500)
            assertFalse(PassTimes.enabled)
            gone("programChip")
        } finally {
            Proxies.progress.remove(key)
        }
    }
}
