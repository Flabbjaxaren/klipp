package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * The monitor changes size while a kept picture stands on it (Write closed on a cut, a panel, full screen): the picture
 * fills the new size as one drawn for it does. It stood at its old size in the upper left corner, over the player's own –
 * the same frame and the same caption twice. Every way a kept picture is shown is read from the screen here.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [ProjectCoverageEngineShadow::class, K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class])
class PreviewResizeTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }

    // (9:16 in whole pixels: not quite the same shape)
    private val small = IntSize(149, 265)
    private val big = IntSize(271, 482)
    private var monitor by mutableStateOf(small)

    /** Another colour in each quarter: red, green / blue, yellow. */
    private fun quarters(): Uri = stage.picture { x, y -> quarter(x < 32, y < 18) }
    private fun quarter(left: Boolean, top: Boolean) =
        if (top) { if (left) Color.RED else Color.GREEN } else if (left) Color.BLUE else Color.YELLOW

    /**
     * Portrait, as the film it was seen in: a landscape picture (0–2 s) that fills the height and reaches far outside the
     * sides, [next] (2–4 s), and green (4–6 s). The caption lasts through the first. [alone]: V1 is the only track.
     */
    private fun open(next: Uri = stage.plain(Color.GREEN), alone: Boolean = false, caption: Boolean = true) =
        stage.open(mapOf(1L to quarters(), 2L to next, 3L to stage.plain(Color.GREEN)), listOf(
            stage.clip(100, 1, 0.0, 2.0, "scale" to 320.0), stage.clip(101, 2, 2.0, 2.0, "scale" to 320.0),
            stage.clip(102, 3, 4.0, 2.0, "scale" to 320.0)), captions = true) { q ->
            q.put("width", 720).put("height", 1280)
            q.put("captions", if (!caption) JSONArray() else JSONArray(listOf(
                JSONObject().put("id", 400L).put("start", 0.0).put("duration", 2.0).put("text", "HEJ HEJ").put("track", 40L))))
            if (alone) for (i in 1 until q.getJSONArray("video").length()) q.getJSONArray("video").getJSONObject(i).put("enabled", false)
        }

    private fun preview() = rule.setContent {
        Box(Modifier.size(monitor.width.dp, monitor.height.dp).background(androidx.compose.ui.graphics.Color(K75LayersStage.BEHIND)).testTag(K75LayersStage.TAG)) {
            LivePreview(p.controller, p.state)
        }
    }

    private fun scrubTo(t: Float) { p.state.scrubbing = true; p.state.playhead = t }
    private fun resize(to: IntSize) { monitor = to; stage.frames(3) }

    /** The picture at 1 s drawn anew for each size, the last of them [last] – the one then kept. */
    private fun drawnFor(sizes: List<IntSize>, last: IntSize, caption: Boolean = true): Map<IntSize, Bitmap> {
        monitor = sizes.first()
        preview()
        scrubTo(1f)
        stage.untilColor(Color.RED, 0.25f, 0.25f)
        if (caption) stage.until("the caption") { stage.count(K75LayersStage::white) > 10 }
        return (sizes - last + last).associateWith { s ->
            resize(s)
            stage.shot().also { if (caption) assertTrue("the caption at $s", letters(it) != null) }
        }
    }

    /** The box around the white letters. */
    private fun letters(b: Bitmap): android.graphics.Rect? {
        var r: android.graphics.Rect? = null
        for (y in 0 until b.height) for (x in 0 until b.width) if (K75LayersStage.white(b.getPixel(x, y)))
            r = (r ?: android.graphics.Rect(x, y, x, y)).apply { union(x, y) }
        return r
    }

    private fun assertLike(what: String, want: Bitmap, got: Bitmap = stage.shot()) {
        assertEquals("$what: width", want.width, got.width)
        assertEquals("$what: height", want.height, got.height)
        var off = 0
        for (y in 0 until want.height) for (x in 0 until want.width) if (!K75LayersStage.near(want.getPixel(x, y), got.getPixel(x, y), 60)) off++
        val part = off.toDouble() / (want.width * want.height)
        assertTrue("$what: ${"%.1f".format(part * 100)} % of the picture is another", part < 0.02)
        val a = letters(want)
        val b = letters(got)
        assertEquals("$what: a caption", a != null, b != null)
        if (a != null && b != null) assertTrue("$what: the caption at $b, not $a",
            listOf(a.left - b.left, a.top - b.top, a.right - b.right, a.bottom - b.bottom).all { abs(it) <= 4 })
        assertNoneOfThePlayer(what)
    }

    private fun assertNoneOfThePlayer(what: String) =
        assertEquals("$what: the player's picture beside it", 0, stage.count { K75LayersStage.near(it, K75LayersStage.BEHIND, 40) })

    /** Up, down and up again with the kept picture; then the next one arrives and is alone. */
    private fun keptAt(drawn: Map<IntSize, Bitmap>, arrive: () -> Unit) {
        assertLike("kept", drawn.getValue(monitor))
        for (s in listOf(big, small, big)) {
            resize(s)
            assertTrue("the kept picture shows", stage.shown("livepreview"))
            assertTrue(p.state.previewCovers)
            assertLike("$s", drawn.getValue(s))
        }
        arrive()
        stage.until("the new picture, all over") { stage.count { K75LayersStage.near(it, Color.GREEN) } == monitor.width * monitor.height }
        resize(small)
        assertEquals("the new picture, smaller", small.width * small.height, stage.count { K75LayersStage.near(it, Color.GREEN) })
    }

    private fun goOn() {
        p.state.holdStill = false
        p.state.landing = null
        p.state.playerScrub = false
        p.state.hidePlayer = false
        scrubTo(5f)
    }

    // ---------------------------------------------------------------- each way a kept picture is shown

    /** As filmed: at rest, the still held for want of the player's frame. */
    @Test fun aHeldStillFillsTheNewSize() {
        open()
        val drawn = drawnFor(listOf(big, small), small)
        p.state.landing = 1.0
        p.state.holdStill = true
        p.state.scrubbing = false
        stage.frames(5)
        keptAt(drawn, ::goOn)
    }

    @Test fun aSmallerMonitorShowsAllOfAHeldStill() {
        open()
        val drawn = drawnFor(listOf(big, small), big)
        p.state.landing = 1.0
        p.state.holdStill = true
        p.state.scrubbing = false
        stage.frames(5)
        resize(small)
        assertLike("smaller", drawn.getValue(small))
    }

    @Test fun thePictureOfASeekThatLandsFillsTheNewSize() {
        open()
        val drawn = drawnFor(listOf(big, small), small)
        p.state.landing = 1.0
        stage.frames(3)
        keptAt(drawn, ::goOn)
    }

    @Test fun thePictureOverThePlayersOwnScrubFillsTheNewSize() {
        open()
        val drawn = drawnFor(listOf(big, small), small)
        p.state.playerScrub = true
        p.state.hidePlayer = true
        stage.frames(3)
        keptAt(drawn, ::goOn)
    }

    /** Scrubbed into a clip whose picture never comes: the last whole one stands. */
    @Test fun withoutTheNextClipsPictureTheLastOneFillsTheNewSize() {
        open(next = stage.damaged(), alone = true)
        val drawn = drawnFor(listOf(big, small), small)
        scrubTo(3f)
        stage.frames(20)
        keptAt(drawn, ::goOn)
    }

    @Test fun withoutTheNextClipsPictureTheLastOneFillsTheNewSizeWithSeveralTracks() {
        open(next = stage.damaged())
        val drawn = drawnFor(listOf(big, small), small)
        scrubTo(3f)
        stage.frames(20)
        keptAt(drawn, ::goOn)
    }

    // ---------------------------------------------------------------- the shape

    /** Whole pixels make every size another shape by a hair: no black line and nothing of the player along an edge. */
    @Test fun noLineAtTheEdgesFromRounding() {
        open(caption = false)
        val sizes = listOf(small, IntSize(150, 266), IntSize(203, 361), big, IntSize(360, 640))
        drawnFor(sizes, sizes.first(), caption = false)
        for (from in sizes) {
            p.state.landing = null
            resize(from)
            p.state.landing = 1.0
            stage.frames(3)
            for (to in sizes) {
                resize(to)
                assertNoneOfThePlayer("$from to $to")
                assertEquals("$from to $to: black", 0, stage.count { K75LayersStage.near(it, Color.BLACK, 60) })
                stage.assertColor("$from to $to", Color.RED, 0.45f, 0.45f)
                stage.assertColor("$from to $to", Color.YELLOW, 0.55f, 0.55f)
            }
        }
    }

    /** Another shape: evenly scaled between black sides – and what the clip has outside the picture stays out of them. */
    @Test fun anotherShapeIsNotStretched() {
        stage.open(mapOf(1L to quarters()), listOf(stage.clip(100, 1, 0.0, 4.0, "scale" to 200.0)))
        monitor = IntSize(320, 180)
        preview()
        scrubTo(1f)
        stage.untilColor(Color.RED, 0.25f, 0.25f)
        p.state.landing = 1.0
        stage.frames(3)
        fun looks(what: String, x: Float, y: Float) {
            for (left in listOf(true, false)) for (top in listOf(true, false)) {
                // the outermost and the innermost point of each quarter, [x] and [y] being the sides' share
                for (d in listOf(0.03f, 0.44f)) {
                    val px = x + (1 - 2 * x) * d
                    val py = y + (1 - 2 * y) * d
                    stage.assertColor(what, quarter(left, top), if (left) px else 1 - px, if (top) py else 1 - py)
                }
            }
            if (x > 0) for (s in listOf(x / 2, 1 - x / 2)) stage.assertColor("$what: a side", Color.BLACK, s, 0.4f)
            if (y > 0) for (s in listOf(y / 2, 1 - y / 2)) stage.assertColor("$what: a side", Color.BLACK, 0.4f, s)
            assertNoneOfThePlayer(what)
        }
        looks("as recorded", 0f, 0f)
        resize(IntSize(320, 240)); looks("taller", 0f, 0.125f)
        resize(IntSize(400, 180)); looks("wider", 0.1f, 0f)
        resize(IntSize(160, 160)); looks("smaller and taller", 0f, 0.21875f)
        resize(IntSize(320, 180)); looks("back", 0f, 0f)
    }

    // ---------------------------------------------------------------- the copy that stands in while the surface changes

    /** As a copy of the surface is: the clip in the upper two thirds, below it nothing – transparent, black on the surface. */
    private fun surfaceCopy(clip: Int): Bitmap = Bitmap.createBitmap(36, 64, Bitmap.Config.ARGB_8888).apply {
        for (y in 0 until 42) for (x in 0 until 36) setPixel(x, y, clip)
    }

    /** As filmed: the old frame, cropped to the new buffer, was seen through the black below the clip. */
    @Test fun nothingOfTheChangingSurfaceIsSeenThroughItsStandIn() {
        var copy by mutableStateOf(surfaceCopy(Color.RED).asImageBitmap())
        monitor = big
        rule.setContent {
            Box(Modifier.size(monitor.width.dp, monitor.height.dp).background(androidx.compose.ui.graphics.Color(K75LayersStage.BEHIND)).testTag(K75LayersStage.TAG)) {
                StandInImage(copy, "surfaceStandIn")
            }
        }
        // the size changes with every frame, both ways, and another copy comes in the middle of it
        val sizes = listOf(big, IntSize(240, 427), IntSize(203, 361), small, IntSize(150, 266), big, small, big)
        for ((clip, name) in listOf(Color.RED to "first", Color.GREEN to "second")) {
            copy = surfaceCopy(clip).asImageBitmap()
            for (s in sizes) {
                monitor = s
                stage.frames(1)
                assertNoneOfThePlayer("$name at $s")
                stage.assertColor("$name at $s", clip, 0.5f, 0.3f)
                for (x in listOf(0.02f, 0.5f, 0.98f)) for (y in listOf(0.75f, 0.98f))
                    stage.assertColor("$name at $s: below the clip", Color.BLACK, x, y)
            }
        }
    }

    /** Half transparent (a clip that fades): as dark as the surface shows it, nothing of what lies behind in it. */
    @Test fun aFadedPictureStandsInAsTheSurfaceShowsIt() {
        rule.setContent {
            Box(Modifier.size(small.width.dp, small.height.dp).background(androidx.compose.ui.graphics.Color(K75LayersStage.BEHIND)).testTag(K75LayersStage.TAG)) {
                StandInImage(surfaceCopy(0x80FF0000.toInt()).asImageBitmap(), "surfaceStandIn")
            }
        }
        stage.frames(1)
        stage.assertColor("half", 0xFF800000.toInt(), 0.5f, 0.3f)
        assertNoneOfThePlayer("half")
    }

    // ---------------------------------------------------------------- the copy that stands in for a change of players

    @Test fun theZoomedStandInFollowsTheSize() {
        val image = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
        for (y in 0 until 36) for (x in 0 until 64) image.setPixel(x, y, quarter(x < 32, y < 18))
        var part by mutableStateOf<Rect?>(Rect(0.25f, 0.25f, 0.75f, 0.75f))
        monitor = IntSize(320, 180)
        rule.setContent {
            Box(Modifier.size(monitor.width.dp, monitor.height.dp).testTag(K75LayersStage.TAG)) { PictureStandIn(image.asImageBitmap(), part) }
        }
        for (s in listOf(IntSize(320, 180), IntSize(160, 90), IntSize(400, 225))) {
            resize(s)
            stage.assertColor("$s", Color.RED, 0.3f, 0.3f)
            stage.assertColor("$s", Color.GREEN, 0.7f, 0.3f)
            stage.assertColor("$s", Color.BLUE, 0.3f, 0.7f)
            stage.assertColor("$s", Color.YELLOW, 0.7f, 0.7f)
            stage.assertColor("$s: outside it", Color.BLACK, 0.2f, 0.5f)
            stage.assertColor("$s: outside it", Color.BLACK, 0.5f, 0.8f)
        }
        part = null
        stage.frames(2)
        stage.assertColor("all of it", Color.RED, 0.02f, 0.03f)
        stage.assertColor("all of it", Color.YELLOW, 0.98f, 0.97f)
    }
}
