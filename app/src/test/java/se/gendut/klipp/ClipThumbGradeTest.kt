package se.gendut.klipp

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.Look
import se.gendut.klipp.engine.Wheel

@Implements(MediaMetadataRetriever::class)
class K90HoldFrameShadow {
    @Implementation fun setDataSource(context: Context, uri: Uri) {}
    @Implementation fun setDataSource(path: String) {}
    @Implementation fun getScaledFrameAtTime(timeUs: Long, option: Int, width: Int, height: Int): Bitmap =
        Bitmap.createBitmap(240, 135, Bitmap.Config.ARGB_8888).apply {
            eraseColor(if (option == MediaMetadataRetriever.OPTION_CLOSEST) 0xFF00FF00.toInt() else 0xFFFF0000.toInt())
        }
    @Implementation fun extractMetadata(key: Int): String? = null
    @Implementation fun release() {}
}

/**
 * The color page's small pictures of the clips show the clips as graded – the clip's grade and the timeline's look –
 * and follow a change. They were the source's own pictures, whatever the grade.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ClipThumbGradeTest {
    @get:Rule val rule = createComposeRule()
    private val uri = Uri.parse("file:///thumb-grade-test.mp4")
    private val clips = listOf(ColorClip(1, "a", 0f, 8f, uri, 0.0, 2), ColorClip(2, "b", 8f, 13f, uri, 0.0, 2))
    private val gray = Bitmap.createBitmap(240, 135, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF808080.toInt()) }.asImageBitmap()
    private val dark = ClipGrade(listOf(GradeNode(1, gain = Wheel(master = -0.5f))))
    private val bright = ClipGrade(listOf(GradeNode(1, gain = Wheel(master = 0.5f))))

    @Before fun pictures() { Thumbs.testSource = { _, _ -> gray } }
    @After fun files() { Thumbs.testSource = null }

    private fun strip(gs: GradeState, look: () -> Look = { Look.NONE }) {
        val st = EditorState().apply { playhead = 0f; selected = 1L }
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalTimelineLook provides look) { Box(Modifier.fillMaxSize()) { ClipStrip(clips, 1L, gs, st) {} } } } }
        rule.waitForIdle()
    }

    /** The green of the clip's picture in the strip, [x] of the way across it (0..255). */
    private fun level(clip: Long, x: Float = 0.5f): Int {
        val b = rule.onNodeWithTag("colorClip:$clip").captureToImage().asAndroidBitmap()
        return (b.getPixel((b.width * x).toInt(), b.height / 2) shr 8) and 255
    }
    private fun until(what: String, ok: () -> Boolean) {
        runCatching { rule.waitUntil(5000) { ok() } }
        assertTrue(what, ok())
    }

    @Test fun aGradedClipsPictureIsGraded() {
        val gs = GradeState().apply { set(2, dark, record = false) }
        strip(gs)
        until("the graded clip's picture is darker than its source (${level(2)})") { level(2) < 100 }
        // (the clip without a grade: the source's picture as it is)
        assertEquals(128f, level(1, 0.75f).toFloat(), 3f)
    }

    @Test fun thePictureFollowsTheGrade() {
        val gs = GradeState()
        strip(gs)
        until("ungraded: the source's picture (${level(2)})") { kotlin.math.abs(level(2) - 128) <= 3 }
        rule.runOnIdle { gs.set(2, dark, record = false) }
        until("graded darker: the picture is (${level(2)})") { level(2) < 100 }
        // a drag's live values, before anything is saved
        rule.runOnIdle { gs.setLive(2, bright) }
        until("dragged brighter: the picture is (${level(2)})") { level(2) > 150 }
        // the grade removed: the source's picture again
        rule.runOnIdle { gs.releaseOriginal(); gs.set(2, ClipGrade(), record = false) }
        until("reset: the source's picture (${level(2)})") { kotlin.math.abs(level(2) - 128) <= 3 }
    }

    @Test fun theSelectedClipsFilmstripIsGraded() {
        val gs = GradeState()
        strip(gs)
        until("ungraded (${level(1, 0.5f)}, ${level(1, 0.75f)})") { kotlin.math.abs(level(1, 0.5f) - 128) <= 3 && kotlin.math.abs(level(1, 0.75f) - 128) <= 3 }
        rule.runOnIdle { gs.set(1, dark, record = false) }
        until("graded darker: every part of the filmstrip is (${level(1, 0.5f)}, ${level(1, 0.75f)})") { level(1, 0.5f) < 100 && level(1, 0.75f) < 100 }
    }

    @Test fun theTimelineLookIsOnThePictures() {
        var look by mutableStateOf(Look.NONE)
        strip(GradeState()) { look }
        until("no look: the source's picture (${level(2)})") { kotlin.math.abs(level(2) - 128) <= 3 }
        rule.runOnIdle { look = Look(exposure = -1f) }
        until("a darker look: the pictures are (${level(2)}, ${level(1, 0.75f)})") { level(2) < 100 && level(1, 0.75f) < 100 }
    }

    @Test fun aPictureIsMadeOncePerGrade() {
        val raw = gray
        kotlinx.coroutines.runBlocking {
            // nothing colors it: the source's picture itself
            assertSame(raw, GradedThumbs.of("p", 0.0, raw, null, Look.NONE, 0))
            assertSame(raw, GradedThumbs.of("p", 0.0, raw, ClipGrade(), Look.NONE, 0))
            val a = GradedThumbs.of("p", 0.0, raw, dark, Look.NONE, 0)
            assertTrue("graded darker", (a.asAndroidBitmap().getPixel(10, 10) shr 8) and 255 < 100)
            assertSame("the same grade: the picture kept", a, GradedThumbs.of("p", 0.0, raw, dark, Look.NONE, 0))
            val b = GradedThumbs.of("p", 0.0, raw, bright, Look.NONE, 0)
            assertTrue("another grade: another picture", (b.asAndroidBitmap().getPixel(10, 10) shr 8) and 255 > 150)
            // another place has its own
            assertTrue(GradedThumbs.of("q", 0.0, raw, bright, Look.NONE, 0) !== b)
        }
    }

    @Test fun filmstripFollowsSameClipAfterSlipSpeedAndFreezeEdits() {
        var clip by mutableStateOf(Clip(1, "a", ClipKind.VIDEO, 0, 0f, 4f, 0f, 100f, 0))
        val requested = mutableListOf<Double>()
        Thumbs.testSource = { _, time -> requested += time; gray }
        rule.setContent {
            val c = clip
            Filmstrip(c, uri, { c.srcIn.toDouble() to (c.srcIn + c.length * c.speed).toDouble() },
                { 192f }, Modifier.fillMaxSize())
        }
        rule.runOnIdle {
            assertEquals(listOf(0.0, 1.0, 2.0, 3.0), requested)
            requested.clear()
            clip = clip.copy(srcIn = 10f, speed = 2f)
        }
        rule.runOnIdle {
            assertEquals(listOf(11.0, 13.0, 15.0, 17.0), requested)
            requested.clear()
            clip = clip.copy(hold = true, srcIn = 25f)
        }
        rule.runOnIdle { clip = clip.copy(srcIn = 35f) }
        rule.runOnIdle { assertEquals(listOf(25.0, 35.0), requested) }
    }

    @Test @Config(shadows = [K90HoldFrameShadow::class])
    fun oneSecondNormalFreezeNormal() = toggle(1, false)

    @Test @Config(shadows = [K90HoldFrameShadow::class])
    fun oneSecondFreezeNormalFreeze() = toggle(1, true)

    @Test @Config(shadows = [K90HoldFrameShadow::class])
    fun overlappingNormalFreezeNormal() = toggle(4, false)

    @Test @Config(shadows = [K90HoldFrameShadow::class])
    fun overlappingFreezeNormalFreeze() = toggle(4, true)

    private fun toggle(seconds: Int, startHold: Boolean) {
        Thumbs.testSource = null
        val file = java.io.File.createTempFile("k90-hold-", ".mp4", org.robolectric.RuntimeEnvironment.getApplication().cacheDir)
        val film = Uri.fromFile(file)
        var clip by mutableStateOf(
            Clip(1, "a", ClipKind.VIDEO, 0, 0f, seconds.toFloat(), 0f, 100f, 0).copy(hold = startHold)
        )
        rule.setContent {
            val c = clip
            Filmstrip(c, film, { c.srcIn.toDouble() to (c.srcIn + c.length * c.speed).toDouble() },
                { 192f }, Modifier.size((64 * seconds).dp, 36.dp).testTag("film"))
        }
        expect(seconds, startHold)
        rule.runOnIdle { clip = clip.copy(hold = !startHold) }
        expect(seconds, !startHold)
        rule.runOnIdle { clip = clip.copy(hold = startHold) }
        expect(seconds, startHold)
    }

    // Green for the exact frame, red for the nearest sync frame.
    private fun expect(tiles: Int, hold: Boolean) {
        val wanted = List(tiles) { if (hold) "grön" else "röd" }
        var seen = emptyList<String>()
        // The retriever runs on its own thread.
        try {
            rule.waitUntil(5_000) {
                val image = rule.onNodeWithTag("film").captureToImage().asAndroidBitmap()
                seen = List(tiles) { i ->
                    val p = image.getPixel((2 * i + 1) * image.width / (2 * tiles), image.height / 2)
                    val red = android.graphics.Color.red(p)
                    val green = android.graphics.Color.green(p)
                    when {
                        green > red + 100 -> "grön"
                        red > green + 100 -> "röd"
                        else -> "tom/annan"
                    }
                }
                seen == wanted
            }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("hold=$hold expected $wanted, saw $seen", e)
        }
    }

    private val requests = java.util.concurrent.ConcurrentLinkedQueue<Pair<Uri, Double>>()
    private fun record() { Thumbs.testSource = { u, at -> requests.add(u to at); gray } }
    private fun u(name: String) = Uri.parse("file:///k90ci-$name.mp4")
    private fun rev(uri: Uri, id: Long = 1) =
        ColorClip(id, "r", 0f, 4f, uri, 10.0, 2).copy(speed = 2.0, reverse = true)
    private fun gradedState(): GradeState = GradeState().apply { set(1, dark, record = false) }

    private fun awaitTimes(uri: Uri, vararg wanted: Double) {
        fun got() = requests.filter { it.first == uri }.map { it.second }.distinct().sorted()
        rule.waitUntil(5_000) { got().size >= wanted.size }
        assertEquals(wanted.size, got().size)
        wanted.sorted().zip(got()).forEach { (w, g) -> assertEquals(w, g, 1e-4) }
    }

    @Test fun stripTimesForReverseAndHold() {
        record()
        var clip by mutableStateOf(rev(u("strip")))
        val st = EditorState()
        rule.setContent { KlippTheme { ClipScrubStrip(st, clip, null, Modifier.size(168.dp, 40.dp)) } }
        awaitTimes(u("strip"), 18 - 4.0 / 3, 14.0, 18 - 20.0 / 3)
        rule.runOnIdle { clip = clip.copy(uri = u("held"), hold = 12.345) }
        rule.waitForIdle()
        awaitTimes(u("held"), 12.345)
    }

    @Test fun unselectedThumbTimes() {
        record()
        val list = listOf(
            ColorClip(1, "n", 0f, 4f, u("normal"), 20.0, 2),
            rev(u("rev"), 2),
            rev(u("short"), 3).copy(end = 0.1f),
            rev(u("hold"), 4).copy(hold = 12.345),
        )
        val st = EditorState().apply { selected = 99L }
        val gs = GradeState()
        rule.setContent { KlippTheme { ClipStrip(list, 99L, gs, st) {} } }
        awaitTimes(u("normal"), 20.2)
        awaitTimes(u("rev"), 17.8)
        awaitTimes(u("short"), 10.1)
        awaitTimes(u("hold"), 12.345)
    }

    @Test fun trackIsMirroredAndHoldIsAllOrNothing() {
        var clip by mutableStateOf(rev(u("track")))
        val st = EditorState()
        rule.setContent { KlippTheme { ClipScrubStrip(st, clip, 10.0..12.0, Modifier.size(100.dp, 40.dp)) } }
        fun expectTrack(from: Float, to: Float) {
            val s = rule.onNodeWithTag("scrub", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val t = rule.onNodeWithTag("scrub:track", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals(from, (t.left - s.left).value, 0.5f)
            assertEquals(to, (t.right - s.left).value, 0.5f)
        }
        expectTrack(75f, 100f)
        rule.runOnIdle { clip = clip.copy(hold = 11.0) }
        expectTrack(0f, 100f)
        rule.runOnIdle { clip = clip.copy(hold = 15.0) }
        rule.onNodeWithTag("scrub:track", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun markerStaysInsideNarrowStrip() {
        var width by mutableStateOf(100.dp)
        var mark = 0
        val st = EditorState().apply { playhead = 0f }
        rule.setContent { KlippTheme {
            mark = K.Mark.toArgb()
            ClipScrubStrip(st, rev(u("mark")), null, Modifier.size(width, 40.dp))
        } }
        for (w in listOf(100.dp, 10.dp, 2.dp)) for (p in listOf(0f, 2f, 4f)) {
            rule.runOnIdle { width = w; st.playhead = p }
            val img = rule.onNodeWithTag("scrub").captureToImage().asAndroidBitmap()
            val xs = (0 until img.width).filter { img.getPixel(it, img.height / 2) == mark }
            assertTrue("ingen markör vid $w, $p", xs.isNotEmpty())
            val half = minOf(img.width, 9) / 2f // 3 dp = 9 px vid xxhdpi
            val center = (img.width * p / 4f).coerceIn(half, img.width - half)
            assertEquals(center, (xs.first() + xs.last() + 1) / 2f, 1.5f)
        }
        rule.runOnIdle { width = 0.dp }
        rule.waitForIdle()
        assertEquals(0, rule.onNodeWithTag("scrub").fetchSemanticsNode().size.width)
    }

    @Test @Config(shadows = [K90HoldFrameShadow::class])
    fun exactToggleUngraded() = exactToggle(null)

    @Test @Config(shadows = [K90HoldFrameShadow::class])
    fun exactToggleGraded() = exactToggle(gradedState())

    private fun exactToggle(gs: GradeState?) {
        Thumbs.testSource = null
        val file = java.io.File.createTempFile("k90ci-", ".mp4",
            org.robolectric.RuntimeEnvironment.getApplication().cacheDir)
        var exact by mutableStateOf(false)
        val st = EditorState().apply { playhead = 0f }
        rule.setContent { KlippTheme {
            val c = ColorClip(1, "same", 0f, 2f, Uri.fromFile(file), 0.0, 2, hold = if (exact) 1.0 else null)
            ClipScrubStrip(st, c, null, Modifier.size(168.dp, 40.dp), gs)
        } }
        for (e in listOf(false, true, false)) {
            rule.runOnIdle { exact = e }
            rule.waitUntil(5_000) {
                val img = rule.onNodeWithTag("scrub").captureToImage().asAndroidBitmap()
                val p = img.getPixel(img.width / 2, img.height / 2)
                val r = android.graphics.Color.red(p)
                val g = android.graphics.Color.green(p)
                val color = if (e) g > r + 60 else r > g + 60
                color && (gs == null || maxOf(r, g) < 230)
            }
        }
    }
}
