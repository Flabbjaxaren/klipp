package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.SourcePlayback
import java.io.File

/** The source monitor with a sound file and at the file's end, the marks' pull to the playhead, and the thumbnails' files. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [K75LayersFrameGrabber::class, K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class])
class K90PreviewSourceTest {
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private val ctx get() = RuntimeEnvironment.getApplication()
    private val movie = MediaInfo(1, "beach.mp4", null, 10.0, true, true, 1280, 720, 25.0, null, null)
    private val log = ArrayList<String>()
    private lateinit var source: SourcePlayback

    private fun panel(m: MediaInfo, magnetic: Boolean = false) {
        source = players.source()
        val connect: ((() -> Unit) -> Unit)? = if (magnetic) { done -> log += "connect"; done() } else null
        rule.setContent {
            KlippTheme {
                Column(Modifier.fillMaxSize()) {
                    SourcePanel(m, Uri.parse("file:///k90-none"), source, EditorState(), setMarks = { _, _ -> log += "marks"; true },
                        edit = { _, done -> log += "edit"; done() }, onClose = { log += "close" }, connect = connect, onFullscreen = { log += "fullscreen" })
                }
            }
        }
        rule.waitForIdle()
    }

    /** A player at its end stays there: play begins again from the in point. */
    @Test fun playAtTheEndBeginsAgainAtTheInPoint() {
        panel(movie.copy(markIn = 2.0))
        rule.onNodeWithTag("scrub").performTouchInput {
            val y = 22f * density
            down(Offset(width - 100f, y))
            for (i in 1..15) moveTo(Offset(width - 100f + 10f * i, y))
            up()
        }
        rule.waitForIdle()
        assertEquals("dragged past the end", 10.0, source.positionSec, 1e-3)
        rule.mainClock.autoAdvance = false
        rule.onNodeWithContentDescription(ctx.getString(R.string.realmode_play)).performClick()
        rule.k75Step()
        assertTrue(source.player.playWhenReady)
        assertEquals(2.0, source.positionSec, 0.2)
    }

    /** A sound has a wave to seek in instead of a picture to enlarge, and on the magnetic timeline it can only be connected. */
    @Test fun aSoundIsSoughtInItsWaveAndOnlyConnected() {
        panel(movie.copy(name = "song.wav", hasVideo = false), magnetic = true)
        rule.onNodeWithText(ctx.getString(R.string.medialibrary_kind_audio) + " · ", substring = true).assertExists()
        rule.onNodeWithTag("source:picture").performTouchInput { doubleClick() }
        rule.waitForIdle()
        assertTrue("no full screen: $log", log.isEmpty())
        assertEquals("the middle of the wave", 5.0, source.positionSec, 0.1)
        rule.onNodeWithText(ctx.getString(R.string.realmode_insert)).assertDoesNotExist()
        rule.onNodeWithText(ctx.getString(R.string.realmode_overwrite)).assertDoesNotExist()
        rule.onNodeWithTag("source:connect").performClick()
        rule.waitForIdle()
        assertEquals(listOf("marks", "connect", "close"), log)
    }

    /** Near the playhead a mark lands on it exactly, from either side, with only the one mark set. */
    @Test fun aMarkNearThePlayheadLandsOnIt() {
        var a by mutableStateOf<Double?>(4.0)
        var b by mutableStateOf<Double?>(null)
        rule.setContent {
            KlippTheme { ScrubBar(40.0, 20.0, a, b, onScrub = { log += "scrub" }, onMoveIn = { a = it }, onMoveOut = { b = it }, onMarksDone = { log += "done" }) }
        }
        fun drag(from: Double, to: Double) {
            rule.onNodeWithTag("scrub").performTouchInput {
                fun at(t: Double) = Offset((width * t / 40.0).toFloat(), 50f * density)
                down(at(from))
                for (i in 1..20) moveTo(at(from + (to - from) * i / 20))
                up()
            }
            rule.waitForIdle()
        }
        drag(4.0, 19.6)
        assertEquals(20.0, a!!, 0.0)
        drag(20.0, 26.0)
        assertEquals("and lets go again", 26.0, a!!, 0.1)
        a = null; b = 30.0
        rule.waitForIdle()
        drag(30.0, 20.4)
        assertEquals(20.0, b!!, 0.0)
        assertNull(a)
        assertEquals("the playhead stood still", listOf("done", "done", "done"), log)
    }

    // ------------------------------------------------------------------ thumbnails

    private fun file(name: String, text: String): Uri = Uri.fromFile(File(ctx.cacheDir, "k90-$name").apply { writeText(text) })
    private fun load(u: Uri, at: Double, exact: Boolean = false): ImageBitmap? = runBlocking { Thumbs.load(ctx, u, at, exact) }
    private fun shows(what: String, color: Int, img: ImageBitmap?) {
        val c = img!!.asAndroidBitmap().getPixel(2, 2)
        assertTrue("$what: ${K75LayersStage.hex(c)}", K75LayersStage.near(c, color, 2))
    }

    @Test fun aThumbnailIsItsOwnFilesFrame() {
        val before = Thumbs.testSource
        Thumbs.testSource = null
        try {
            val films = (1..3).map { file("film$it.mp4", K75LayersFrameGrabber.FILM + it) }
            val first = load(films[0], 1.0)
            shows("the first", K75LayersFrameGrabber.colorOf(1, 25), first)
            assertSame("as good as the same time", first, load(films[0], 1.04))
            shows("a freeze frame is its very own", K75LayersFrameGrabber.colorOf(1, 26), load(films[0], 1.04, exact = true))
            // (two readers are kept open: the first one's is let go for the third, and opened anew)
            for (i in 1..2) shows("film ${i + 1}", K75LayersFrameGrabber.colorOf(i + 1, 25), load(films[i], 1.0))
            shows("the first again", K75LayersFrameGrabber.colorOf(1, 50), load(films[0], 2.0))

            val late = file("late.mp4", "still being copied")
            assertNull(load(late, 1.0))
            file("late.mp4", K75LayersFrameGrabber.FILM + 2)
            shows("asked for again when it is whole", K75LayersFrameGrabber.colorOf(2, 25), load(late, 1.0))

            val png = File(ctx.cacheDir, "k90-logo.png")
            png.outputStream().use { Bitmap.createBitmap(480, 270, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val logo = load(Uri.fromFile(png), 3.0)
            shows("a picture needs no video reader", Color.GREEN, logo)
            assertEquals("small", 240, logo!!.width)
        } finally { Thumbs.testSource = before }
    }
}
