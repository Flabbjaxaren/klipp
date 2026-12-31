package se.gendut.klipp

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.Meters
import kotlin.math.abs

/**
 * The level meters as drawn: the colour zones a level reaches, the held peak, the clip lamp, and the fall to rest after
 * playback stops. The display's clock is stepped by hand; the sound heard is one long level, so it doesn't matter how
 * fast the test runs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90MeterLevelsTest {
    @get:Rule val rule = createComposeRule()
    private var playing by mutableStateOf(true)
    private var sounding = false

    private val green = 0xFF5BC27A.toInt()
    private val yellow = 0xFFE2C15B.toInt()
    private val red get() = K.Error.toArgb()

    @Before fun byHand() { Meters.playing(false); Meters.clear(); rule.mainClock.autoAdvance = false }
    @After fun silence() { Meters.playing(false); Meters.clear() }

    /** Blocks of two seconds around the place heard. */
    private fun blocks(report: (Long) -> Unit) { for (k in 0 until 200) report(1_000_000L + k * 10_000L) }
    private fun sound(on: Boolean) { sounding = on; if (on) Meters.position(1_500_000L); Meters.playing(on) }

    private fun frames(n: Int) = repeat(n) {
        // (the sink says its position every few ms; one too old counts as silence)
        if (sounding) Meters.position(1_500_000L)
        rule.mainClock.advanceTimeByFrame()
    }

    private fun shot(tag: String): Bitmap = rule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
    private fun near(a: Int, b: Int) = listOf(0, 8, 16).all { s -> abs((a shr s and 255) - (b shr s and 255)) <= 12 }
    private fun dark(c: Int) = listOf(0, 8, 16).all { s -> (c shr s and 255) < 60 }
    private fun assertColor(what: String, want: Int, got: Int) = assertTrue("$what: ${Integer.toHexString(got)}, not ${Integer.toHexString(want)}", near(want, got))
    private fun assertDark(what: String, got: Int) = assertTrue("$what: ${Integer.toHexString(got)}", dark(got))

    // ---- the program's meter: 48 × 600 px, bars at x 9–21 and 27–39 from y 27 down to 591, lamps at y 9–21

    private val left = 15
    private val right = 33
    private fun Bitmap.at(x: Int, frac: Double) = getPixel(x, (27 + 564 * (1 - frac)).toInt())

    private fun program() {
        rule.setContent { KlippTheme { Box(Modifier.background(Color.Black)) { ProgramMeter(playing, Modifier.size(16.dp, 200.dp)) } } }
        frames(10)
    }

    @Test fun eachSideShowsItsOwnLevelInItsZones() {
        blocks { Meters.reportMaster(it, 0.1f, 1f) }

        sound(true)
        program()
        rule.onNodeWithTag("programMeter").assertContentDescriptionEquals(RuntimeEnvironment.getApplication().getString(R.string.meter_program))
        val b = shot("programMeter")
        assertEquals(48 to 600, b.width to b.height)
        // −20 dB on the left: green to two thirds, nothing above
        assertColor("left, low", green, b.at(left, 0.3))
        assertColor("left, just under its level", green, b.at(left, 0.63))
        assertDark("left, above its level", b.at(left, 0.75))
        assertDark("left lamp", b.getPixel(left, 15))
        // full scale on the right: green, yellow from −12, red from −3, and the lamp
        assertColor("right, low", green, b.at(right, 0.5))
        assertColor("right at −7.5 dB", yellow, b.at(right, 0.875))
        assertColor("right at −1.8 dB", red, b.at(right, 0.97))
        assertColor("right lamp", red, b.getPixel(right, 15))
    }

    @Test fun afterPlaybackTheBarFallsThePeakStaysThenAllRests() {
        blocks { Meters.reportMaster(it, 0f, 1f) }

        sound(true)
        program()
        sound(false)
        rule.runOnIdle { playing = false }
        rule.mainClock.advanceTimeBy(1000)
        // a second later: 24 dB down, the peak still marked at the top, the lamp still lit
        shot("programMeter").let { b ->
            assertColor("the bar on its way", green, b.at(right, 0.5))
            assertDark("fallen from here", b.at(right, 0.7))
            assertColor("the held peak", red, b.getPixel(right, 26))
            assertColor("the lamp", red, b.getPixel(right, 15))
        }
        rule.mainClock.advanceTimeBy(6000)
        fun rests(what: String) = shot("programMeter").let { b ->
            assertDark("$what: bar", b.at(right, 0.05))
            assertDark("$what: held peak", b.getPixel(right, 26))
            assertDark("$what: lamp", b.getPixel(right, 15))
        }
        rests("at rest")
        // at rest nothing is read any more (a paused screen draws no frames) …

        sound(true)
        frames(10)
        rests("still paused")
        // … until it plays again
        rule.runOnIdle { playing = true }
        rule.mainClock.advanceTimeBy(48)
        rule.waitForIdle()
        assertEquals(1f, Meters.master().second, 0f)
        frames(10)
        assertColor("playing again", yellow, shot("programMeter").at(right, 0.875))
    }

    // ---- a track's meter: 120 × 12 px, from the left

    @Test fun aTrackIsDrawnInTheColourOfItsLevel() {
        val levels = listOf(0.1f, 0.5f, 1.2f, 0.0012f)
        blocks { t -> levels.forEachIndexed { track, peak -> Meters.report(track, t, peak) } }

        sound(true)
        rule.setContent { KlippTheme { Column { for (t in 0..levels.size) TrackMeter(t, playing, Modifier.size(40.dp, 4.dp)) } } }
        frames(10)
        val ground = rule.runOnIdle { K.SurfaceHighest.toArgb() }
        val rows = (0..levels.size).map { shot("trackMeter:$it") }
        fun at(track: Int, x: Int) = rows[track].getPixel(x, 6)
        assertEquals(120 to 12, rows[0].width to rows[0].height)
        assertColor("−20 dB", green, at(0, 40))
        assertColor("−20 dB ends at two thirds", ground, at(0, 100))
        assertColor("−6 dB", yellow, at(1, 60))
        assertColor("−6 dB leaves the top", ground, at(1, 114))
        assertColor("over full scale", red, at(2, 60))
        assertColor("and its end marked", red, at(2, 118))
        assertColor("hardly heard: still a dot", green, at(3, 6))
        assertColor("no more than a dot", ground, at(3, 40))
        assertColor("silent", ground, at(4, 6))
    }

    @Test fun aTrackFallsToRestAndKeepsItsPeakAWhile() {
        blocks { Meters.report(0, it, 0.5f) }

        sound(true)
        rule.setContent { KlippTheme { TrackMeter(0, playing, Modifier.size(40.dp, 4.dp)) } }
        frames(10)
        sound(false)
        rule.runOnIdle { playing = false }
        rule.mainClock.advanceTimeBy(1200)
        val ground = rule.runOnIdle { K.SurfaceHighest.toArgb() }
        // −6 dB less 29: under half; the peak's line stays at nine tenths
        shot("trackMeter:0").let { b ->
            assertColor("what is left is green", green, b.getPixel(20, 6))
            assertColor("fallen from here", ground, b.getPixel(80, 6))
            assertColor("the held peak", yellow, b.getPixel(107, 6))
        }
        rule.mainClock.advanceTimeBy(5000)
        shot("trackMeter:0").let { b -> for (x in listOf(6, 20, 107)) assertColor("at rest, $x", ground, b.getPixel(x, 6)) }
    }
}
