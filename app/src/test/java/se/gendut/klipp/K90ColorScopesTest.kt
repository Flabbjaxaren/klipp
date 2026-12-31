package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import se.gendut.klipp.engine.SourceIds
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.Look
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "mdpi", shadows = [K75LayersFrameGrabber::class, K90MonitorChainShadow::class, K90MonitorKeyframes::class])
class K90ColorScopesTest {
    @get:Rule val rule = createComposeRule()

    private val state = EditorState(emptyList()).apply { playhead = 0f }
    private val grades = GradeState()
    private var kind by mutableStateOf(1)
    private var look by mutableStateOf(Look.NONE)
    private var clip by mutableStateOf(clipOf(1, null))

    @Before fun init() {
        K90MonitorChain.reset()
        K90MonitorChain.usable = false
    }

    @After fun reset() = K90MonitorChain.reset()

    private fun file(n: Int) = File(
        RuntimeEnvironment.getApplication().filesDir, "k90-${UUID.randomUUID()}.mp4"
    ).apply { writeText(K75LayersFrameGrabber.FILM + n) }

    private fun film(n: Int): Uri = Uri.fromFile(file(n))

    private fun clipOf(id: Long, uri: Uri?, gen: Int = 1) =
        ColorClip(id, "c$id", 0f, 10f, uri, 0.0, 0, gen = gen)

    private fun show() = rule.setContent {
        Scopes(clip, state, grades, kind, look, Modifier.size(256.dp, 128.dp))
    }

    private fun shot() = rule.onNodeWithTag("scope").captureToImage().asAndroidBitmap()

    private fun pixels() = shot().let { b ->
        IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
    }

    private fun await(condition: () -> Boolean) = rule.waitUntil(5_000) { condition() }

    // Waveform: film 1 ligger på y=121, film 2 på y=115.
    private fun awaitTrace(row: Int?) = await {
        val b = shot()
        listOf(121, 115).all { y -> (Color.green(b.getPixel(128, y)) > 80) == (y == row) }
    }

    private fun play(on: Boolean) = rule.runOnIdle { state.playing = on }

    private fun label() =
        RuntimeEnvironment.getApplication().getString(R.string.colorpage_live)

    private fun awaitLive() = await {
        rule.onAllNodesWithText(label()).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun pausedScopeFollowsClip() {
        clip = clipOf(1, film(1))
        show()
        awaitTrace(121)
        clip = clipOf(2, film(2))
        awaitTrace(115)
    }

    @Test fun clipWithoutUriClearsScope() {
        clip = clipOf(1, film(1))
        show()
        awaitTrace(121)
        clip = clipOf(2, null)
        awaitTrace(null)
    }

    @Test fun replacedContentAtSameUriUpdatesScope() {
        val source = file(1)
        val uri = Uri.fromFile(source)
        val ctx = RuntimeEnvironment.getApplication()
        SourceIds.validate(ctx, listOf(uri), full = false)
        clip = clipOf(1, uri)
        show()
        awaitTrace(121)
        source.writeText(K75LayersFrameGrabber.FILM + "02")
        SourceIds.validate(ctx, listOf(uri), full = false)
        assertEquals(2, SourceIds.gen(uri))
        clip = clipOf(1, uri, gen = SourceIds.gen(uri))
        awaitTrace(115)
    }

    @Test fun playingFallbackFollowsClip() {
        grades.capture = { null }
        clip = clipOf(1, film(1))
        show()
        awaitTrace(121)
        play(true)
        rule.mainClock.advanceTimeBy(500)
        awaitTrace(121)
        clip = clipOf(2, film(2))
        awaitTrace(115)
        rule.onNodeWithText(label()).assertDoesNotExist()
        clip = clipOf(3, null)
        awaitTrace(null)
    }

    @Test fun playbackFallbackTracksExposureChanges() {
        clip = clipOf(1, film(1))
        state.playing = true
        grades.capture = { null }
        show()
        awaitTrace(121)
        rule.runOnIdle { look = Look(exposure = 1f) }
        awaitTrace(115)
        rule.runOnIdle { look = Look.NONE }
        awaitTrace(121)
    }

    @Test fun playingWithNoSourceNeverLeavesTheLiveLabelBehind() {
        val live = Bitmap.createBitmap(256, 144, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.rgb(120, 0, 0)) }
        grades.capture = { live }
        clip = clipOf(1, film(1))
        state.playing = true
        show()
        awaitTrace(115)
        awaitLive()
        rule.runOnIdle { grades.capture = { null }; clip = clipOf(2, null) }
        awaitTrace(null)
        rule.onNodeWithText(label()).assertDoesNotExist()
    }

    @Test fun liveCaptureShowsLabelAndStopRestoresStill() {
        val live = Bitmap.createBitmap(256, 144, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.rgb(120, 0, 0)) }
        grades.capture = { live }
        clip = clipOf(1, film(1))
        show()
        awaitTrace(121)
        play(true)
        awaitTrace(115)
        awaitLive()
        play(false)
        awaitTrace(121)
        rule.onNodeWithText(label()).assertDoesNotExist()
    }

    @Test fun vectorscopeFollowsClip() {
        kind = 3
        show()
        val blank = pixels()
        clip = clipOf(1, film(1))
        await { !pixels().contentEquals(blank) }
        val first = pixels()
        clip = clipOf(2, film(2))
        await { pixels().let { !it.contentEquals(blank) && !it.contentEquals(first) } }
    }

    // Raden med flest rödtonade pixlar i vänstra tredjedelen.
    private fun redRow(): Int {
        val b = shot()
        fun count(y: Int) = (4..80).count { x ->
            val p = b.getPixel(x, y)
            Color.red(p) > Color.green(p) + 40
        }
        val y = (2..125).maxByOrNull(::count)!!
        return if (count(y) > 0) y else -1
    }

    @Test fun paradeRedTraceRisesWithLevel() {
        kind = 2
        clip = clipOf(1, film(1))
        show()
        await { redRow() >= 0 }
        val first = redRow()
        clip = clipOf(2, film(2))
        await { redRow() in 0 until first - 10 }
    }
}
