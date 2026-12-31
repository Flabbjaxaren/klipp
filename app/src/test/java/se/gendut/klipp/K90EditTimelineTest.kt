package se.gendut.klipp

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import se.gendut.klipp.K75PropsPaint.shows
import se.gendut.klipp.engine.*
import java.io.File

/** What the timeline and the simple strip paint: read from the picture, where the times and tracks are. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90EditTimelineTest : K75TimelineBase() {
    @get:Rule override val rule = createComposeRule()
    private val red = Color(0xFFFF6B6B)
    private fun rendering(part: Pair<Double, Double>?, done: Float) {
        ReflectionHelpers.callInstanceMethod<Any?>(RenderCache, "setCurrent", ClassParameter.from(Pair::class.java, part))
        ReflectionHelpers.callInstanceMethod<Any?>(RenderCache, "setCurrentDone", ClassParameter.from(Float::class.javaPrimitiveType, done))
    }
    @After fun clean() { Thumbs.testSource = null; WaveDetail.current = WaveDetail.NORMAL; RenderCache.states = emptyList(); rendering(null, 0f) }
    private fun picture(): Bitmap = lanes.captureToImage().asAndroidBitmap()
    private fun ui(f: () -> Unit) { rule.runOnIdle(f); settle() }
    private fun tagged(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)
    private fun top(n: SemanticsNode) = n.positionInRoot.y - lanes.fetchSemanticsNode().positionInRoot.y

    @Test fun theRenderBarTellsReadyHeavyAndHowFarTheCurrentPartIs() {
        RenderCache.states = listOf(RenderCache.ChunkState(0.0, 2.0, true, true), RenderCache.ChunkState(2.0, 4.0, false, true), RenderCache.ChunkState(4.0, 6.0, false, false), RenderCache.ChunkState(900.0, 902.0, true, true))
        rendering(6.0 to 10.0, 0.5f)
        show(state(clip(1, V1, 0f, 10f)))
        val p = picture()
        val seen = listOf(1f, 3f, 5f, 7f, 9f).map { t -> listOf(0xFF4CAF7A, 0xFFD9534F, 0xFFE0A93B).indexOfFirst { p.shows(Color(it), x(t), 26.5f * dp, 3) } }
        assertEquals("ready, heavy, plain, done, still to do", listOf(0, 1, -1, 2, -1), seen)
    }

    @Test fun editPointsFadeDotsLocksAndConnectionsAreMarked() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 4f, 4f), clip(3, V2, 1f, 2.5f)) { props = FakeProps(); selectedCut = UiCut(V1, 4f, 1, 2) })
        assertTrue("the chosen + in the accent", picture().shows(K.Primary, x(4f), y("V1", 0.5f), 2))
        fun dot() = picture().shows(K.Mark, x(4f, -9f), y("V1", 0f) + 3 * dp, 2)
        ui { st.selectedCut = null; st.selected = 1 }
        assertTrue(dot())
        fun outlined() = picture().let { p -> (0..20).any { p.shows(K.Mark, x(2f + it * 0.05f), y("V2", 0f) + 3 * dp, 2) } }
        assertFalse(outlined())
        ui { st.props = null; st.magnetic = true }
        assertFalse("nothing to fade with", dot())
        assertTrue("the clip that follows clip 1", outlined())
        ui { st.selected = null; st.selectedCut = UiCut(V1, 4f, 1, 2) }
        assertTrue("without a +: a marker over the cut", picture().shows(K.Mark, x(4f, 3f), y("V1", 0.2f), 2))
        fun shades() = picture().let { p -> (x(8.5f).toInt()..x(10f).toInt()).map { p.getPixel(it, y("V1", 0.5f).toInt()) }.toSet().size }
        assertEquals(1, shades())
        ui { st.setTrackFlag(V1, "locked", true) }
        assertTrue("stripes", shades() > 1)
    }

    @Test fun captionsAreFramedGreyedAndOpened() {
        show(state(clip(1, V1, 0f, 9f)) { hasCaptionLane = true; captions =listOf(UiCaption(1, 1f, 7f, "ord ".repeat(30)), UiCaption(2, 8f, 14f, "b", hidden = true)); selectedCaption = 1 })
        val p = picture()
        assertTrue("its handle", p.shows(K.Primary, x(1f, 3f), 43 * dp, 2)); assertFalse(p.shows(K.Primary, x(8f, 3f), 43 * dp, 2))
        assertTrue(p.shows(CaptionBg, x(6f), 34 * dp)); assertFalse("hidden", p.shows(CaptionBg, x(12f), 34 * dp))
        assertFalse(p.shows(CaptionBg, x(6f), 80 * dp)); ui { st.captionLaneOpen = true }
        assertTrue("two lines high", picture().shows(CaptionBg, x(6f), 80 * dp))
    }

    @Test fun aHeldTrimAndASnapDrawTheirLinesAndLeaveNone() {
        show(state(clip(1, V1, 0f, 8f)) { markers = listOf(6f) })
        // Sample below the trim magnifier, which obscures the audio tracks.
        fun line(c: Color, t: Float) = picture().let { it.shows(c, x(t), it.height - 16 * dp, 3) }
        drag(at(8f, inset = -4f), -3 * pps, end = K75TimelineEnd.HOLD)
        assertTrue("where it ends now", line(K.Primary, 5f))
        assertTrue("what goes", picture().let { p -> (0..40).any { p.shows(K.Outline, x(5.5f + it * 0.05f), y("V1", 0f) + 3 * dp, 2) } })
        lanes.performTouchInput { cancel() }; settle()
        assertFalse(line(K.Primary, 5f)); assertPlace(1, 0f, 8f)
        ui { st.magnet = true }; drag(at(2f), 5.9f * pps, end = K75TimelineEnd.HOLD)
        assertTrue("on the marker", line(K.Mark, 6f))
        lift(); assertPlace(1, 6f, 8f); assertFalse(line(K.Mark, 6f))
    }

    @Test fun waveAndVolumeLineFollowTheFileAndTheKeys() {
        val uri = Uri.parse("file:///k90/${System.nanoTime()}.m4a"); val key = "$uri|${SourceIds.tag(uri)}"
        // full level up to source time 10 s (5 s into the clip), then silence
        File(RuntimeEnvironment.getApplication().cacheDir, "peaks").apply { mkdirs() }.resolve(Peaks.fileName(key)).writeBytes(Peaks.pack(key, ByteArray(20_000) { if (it < 10_000) -1 else 0 }))
        val level = ClipLevel(0f, listOf(UiKf(2f, 0, "linear", listOf(0.0)), UiKf(6f, 1, "linear", listOf(-60.0))))
        show(state(clip(11, A1, 0f, 8f)) { uriOfItem = { uri }; clipLevels = mapOf(11L to level); toggleOpen(A1) })
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("wave:11", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val n = tagged("volline:11").fetchSemanticsNode(); val h = n.size.height.toFloat(); val (bt, bb) = volBandOf(h, dp)
        fun onLine(t: Float, db: Float) = picture().shows(Color(0xFFFFE08A), x(t), top(n) + bb - ClipLevel.pos(db) * (bb - bt), 3)
        assertEquals(listOf(true, true, false), listOf(onLine(2f, 0f), onLine(6f, -60f), onLine(2f, -60f)))
        val wave = ClipKind.AUDIO.fg.copy(alpha = 0.55f).compositeOver(ClipKind.AUDIO.bg)
        for (d in WaveDetail.entries) { ui { WaveDetail.current = d }; assertEquals("$d", listOf(true, false), listOf(1f, 7f).map { picture().shows(wave, x(it), top(n) + h * 0.7f, 4) }) }
    }

    @Test fun theStripsTrimAndCutAreShownAndCalledOff() {
        st = EditorState(listOf(clip(1, V1, 0f, 4f, 1f, 10f), clip(2, V1, 4f, 6f, 1f, 10f))).apply { switchMode(true); playhead = 0f; selected = 2 }
        rule.setContent { KlippTheme { SimpleStrip(st) } }; rule.waitForIdle()
        fun shot(part: Float, down: Float) = tagged("simpleClip:2").fetchSemanticsNode().boundsInRoot.let { Offset(it.left + it.width * part, it.top + it.height * down) }
        fun root() = rule.onRoot().captureToImage().asAndroidBitmap()
        fun pixel(part: Float) = shot(part, 0.85f).let { root().getPixel(it.x.toInt(), it.y.toInt()) }
        val before = pixel(0.2f); fun pull(edge: String, dx: Float) { tagged("simpleHandle:$edge").performTouchInput { down(center); repeat(8) { advanceEventTime(16); moveBy(Offset(dx * dp, 0f)) } }; rule.waitForIdle() }
        pull("start", 12f); tagged("simpleClip:cut").assertExists(); assertNotEquals("striped", before, pixel(0.2f))
        tagged("simpleHandle:start").performTouchInput { cancel() }; rule.waitForIdle()
        pull("end", 12f); tagged("simpleClip:back").assertExists()
        tagged("simpleHandle:end").performTouchInput { cancel() }; rule.waitForIdle()
        tagged("simpleClip:back").assertDoesNotExist(); assertPlace(2, 4f, 6f)
        tagged("simpleClip:2").performTouchInput { down(center); repeat(2) { advanceEventTime(16); moveBy(Offset(1f, 15 * dp)) } }; rule.waitForIdle()
        tagged("simpleStrip:knife").assertExists(); assertTrue(shot(0.5f, 0.2f).let { root().shows(red, it.x, it.y, 4) })
        tagged("simpleClip:2").performTouchInput { down(1, center + Offset(20 * dp, 0f)); up(1); up(0) }; rule.waitForIdle()
        tagged("simpleStrip:knife").assertDoesNotExist(); assertEquals(2, st.clips.size); assertEquals(0, st.undoCount)
    }
}
