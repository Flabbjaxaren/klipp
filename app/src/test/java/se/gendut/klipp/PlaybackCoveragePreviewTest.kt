package se.gendut.klipp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.PlaybackCoverageFixture.uriOf
import se.gendut.klipp.engine.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the paused preview draws: which tracks can be seen, the time its titles are drawn for, and its stills. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaybackCoveragePreviewTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val fps = projectFps

    @Before fun sizes() { projectFps = 25.0; for (i in 1L..3L) CoverSizes.putForTest(uriOf(i)!!, StackCover.Picture(1280, 720)) }
    @After fun forget() { projectFps = fps; for (i in 1L..3L) CoverSizes.putForTest(uriOf(i)!!, null) }

    // ------------------------------------------------------------------------------------------- covered tracks

    private val low = clip(1, 0.0, 4.0)
    private val high = clip(2, 0.0, 4.0)

    private fun from(top: ClipSnap = high, live: Set<Long> = emptySet(), grades: Map<Long, ClipGrade>? = emptyMap(), transitions: List<TransitionSnap> = emptyList(), t: Double = 1.0): Int {
        val q = snap(listOf(track(1, listOf(low)), track(2, listOf(top), transitions))).sequence!!
        return coverFrom(q, listOf(low, top), t, live, grades, uriOf)
    }

    @Test fun onlyAWholeOpaquePictureHidesWhatIsUnderIt() {
        assertEquals(1, from())
        assertEquals(0, from(high.copy(opacity = 99.0)))
        assertEquals(0, from(high.copy(scale = 90.0)))
        assertEquals(1, from(high.copy(scale = 120.0)))
        assertEquals(0, from(grades = mapOf(2L to ClipGrade(layer = LayerFx(mask = LayerMask())))))
        assertEquals("the grades aren't read yet", 0, from(grades = null))
        assertEquals("a finger is opening it up", 0, from(live = setOf(2L)))
        CoverSizes.putForTest(uriOf(2)!!, StackCover.Picture(1280, 720, mayHaveAlpha = true))
        assertEquals(0, from())
    }

    @Test fun aClipInATransitionHidesNothingUntilItIsOver() {
        val fade = listOf(TransitionSnap(7, "cross_dissolve", 0.0, 1.0, null, 2))
        assertEquals(0, from(transitions = fade, t = 0.5))
        assertEquals("on its last moment too", 0, from(transitions = fade, t = 1.0))
        assertEquals(1, from(transitions = fade, t = 1.04))
    }

    /** The answer is the track in the sequence, not the clip's place among those showing. */
    @Test fun theLowestSeenTrackIsCountedAmongAllTracks() {
        val top = track(3, listOf(clip(3, 1.0, 1.0)))
        fun at(slot: Long, t: TrackSnap = top) =
            visibleTracksFrom(snap(listOf(track(1, listOf(low)), track(2, emptyList()), t)).sequence!!, slot, 25.0, emptySet(), emptyMap(), uriOf)
        assertEquals(0, at(24))
        assertEquals(2, at(25))
        assertEquals(2, at(49))
        assertEquals("its end is the next picture's", 0, at(50))
        assertEquals("nothing there", 0, at(500))
        assertEquals("the eye is off", 0, at(25, top.copy(enabled = false)))
    }

    // ------------------------------------------------------------------------------------------- the titles' time

    @Test fun titlesKeepToThePictureUntilItHasCaughtUp() {
        val s = EditorState()
        s.pictureAt = null
        s.playing = true
        s.playhead = 1.013f
        assertEquals("playing: the running clock", 1.013f.toDouble(), s.overlayTime(), 0.0)
        s.playing = false
        assertEquals("paused: the frame", 1.0, s.overlayTime(), 0.0)
        s.playhead = 3f
        assertEquals("the old picture is still up", 1.0, s.overlayTime(), 0.0)
        s.pictureAt = null
        assertEquals(3.0, s.overlayTime(), 0.0)
        s.scrubbing = true
        s.pictureAt = 2.013f
        assertEquals("a scrub's picture lags behind the finger", 2.0, s.overlayTime(), 0.0)
        s.playing = true
        assertEquals(2.013f.toDouble(), s.overlayTime(), 0.0)
    }

    // ------------------------------------------------------------------------------------------- stills

    @Test fun aFileThatIsGoneGivesNoStillAndLeavesNone() = runBlocking {
        val gone = Uri.fromFile(File(context.cacheDir, "coverage-gone.mp4"))
        assertNull(Frames.load(context, gone, 1.0))
        assertNull(Frames.load(context, gone, 1.0, exact = false, lo = 0.5, hi = 2.0))
        assertNull(Frames.loadAlike(context, gone, 1.0, null))
        assertNull(Frames.cached(gone, 1.0))
        assertNull(Frames.cachedDeep(gone, 1.0, film = true))
    }

    /** A red picture as an uncompressed RGB TIFF: Klipp reads those itself (Robolectric's ImageDecoder opens no file). */
    private fun redTiff(w: Int, h: Int): ByteArray {
        val tags = listOf(256 to w, 257 to h, 258 to 8, 259 to 1, 262 to 2, 273 to 128, 277 to 3, 278 to h, 279 to w * h * 3)
        val b = ByteBuffer.allocate(128 + w * h * 3).order(ByteOrder.LITTLE_ENDIAN)
        b.put("II".toByteArray()).putShort(42).putInt(8).putShort(tags.size.toShort())
        // (the depths of the three samples don't fit in their entry: they lie after the directory, at 122)
        for ((tag, v) in tags) b.putShort(tag.toShort()).putShort(if (tag == 258) 3 else 4).putInt(if (tag == 258) 3 else 1).putInt(if (tag == 258) 122 else v)
        b.putInt(0)
        repeat(3) { b.putShort(8) }
        repeat(w * h) { b.put(-1).put(0).put(0) }
        return b.array()
    }

    @Test fun aPictureIsReadOnceAndABrokenOneIsNotKept() = runBlocking {
        val whole = redTiff(40, 20)
        val f = File(context.cacheDir, "coverage-photo.tif").apply { writeBytes(whole) }
        val broken = File(context.cacheDir, "coverage-broken.tif").apply { writeBytes(whole.copyOf(60)) }
        val junk = File(context.cacheDir, "coverage-junk.png").apply { writeBytes(ByteArray(64) { 7 }) }
        try {
            val img = Frames.loadPicture(context, Uri.fromFile(f))!!
            assertEquals(40 to 20, img.width to img.height)
            assertEquals(Color.RED, img.asAndroidBitmap().getPixel(20, 10))
            assertSame(img, Frames.cachedPicture(Uri.fromFile(f)))
            assertSame(img, Frames.loadPicture(context, Uri.fromFile(f)))
            for (bad in listOf(broken, junk)) {
                assertNull(bad.name, Frames.loadPicture(context, Uri.fromFile(bad)))
                assertNull(bad.name, Frames.cachedPicture(Uri.fromFile(bad)))
            }
            // the copy has come through since: the failure isn't remembered
            broken.writeBytes(whole)
            assertEquals(40, Frames.loadPicture(context, Uri.fromFile(broken))?.width)
        } finally { f.delete(); broken.delete(); junk.delete() }
    }

    /** Left half [left], right half [right]. */
    private fun halves(w: Int, h: Int, left: Int, right: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        eraseColor(right)
        Canvas(this).drawRect(0f, 0f, w / 2f, h.toFloat(), Paint().apply { color = left })
    }

    @Test fun theKeyTakesTheScreenOutOfTheStill() {
        val key = ChromaKey()
        val a = LayerAlpha.make(LayerFx(key = key), halves(960, 540, key.color, Color.RED).asImageBitmap()).asAndroidBitmap()
        assertEquals("small enough to work out while a finger moves", 480 to 270, a.width to a.height)
        assertEquals(0, Color.alpha(a.getPixel(100, 135)))
        assertEquals(255, Color.alpha(a.getPixel(400, 135)))
    }

    @Test fun theLayersPictureIsCutToItsAlpha() {
        val alpha = halves(80, 40, Color.BLACK, Color.TRANSPARENT).asImageBitmap()
        val out = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        Canvas(out).drawRect(0f, 0f, 160f, 80f, LayerAlpha.paint(alpha, IntOffset(40, 20), IntSize(80, 40)))
        assertEquals(Color.WHITE, out.getPixel(60, 40))
        assertEquals(0, Color.alpha(out.getPixel(100, 40)))
        // the edge's value goes on outside the alpha image
        assertEquals(Color.WHITE, out.getPixel(5, 5))
        assertEquals(0, Color.alpha(out.getPixel(155, 75)))
    }
}
