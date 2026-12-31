package se.gendut.klipp

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class K90dSourceDrawingTest {
    @get:Rule val rule = createComposeRule()

    private fun frames() = repeat(2) { rule.mainClock.advanceTimeByFrame() }
    private fun change(block: () -> Unit) {
        rule.runOnUiThread { block(); Snapshot.sendApplyNotifications() }
        frames()
    }
    private fun shot(tag: String) = rule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
    private fun Bitmap.near(x: Int, y: Int, c: Color): Boolean {
        val a = getPixel(x, y)
        val b = c.toArgb()
        return listOf(16, 8, 0).all { kotlin.math.abs((a shr it and 255) - (b shr it and 255)) <= 6 }
    }
    private fun Bitmap.area(xs: IntRange, c: Color) {
        for (x in xs) for (y in 18..26) assertTrue("fel färg vid $x,$y", near(x, y, c))
    }

    @Test fun scrubBarRitarMarkeringHuvudOchSpar() {
        var pos by mutableStateOf(80.0)
        var markIn by mutableStateOf(20.0)
        var markOut by mutableStateOf(60.0)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            KlippTheme {
                Box(Modifier.width(240.dp).background(Color.Black)) {
                    ScrubBar(100.0, pos, markIn, markOut, {}, {}, {}, {})
                }
            }
        }
        frames()
        shot("scrub").run {
            assertEquals(200, width)
            area(8..30, K.SurfaceHighest)
            area(39..40, K.Primary)
            area(50..110, K.PrimaryContainer)
            area(119..120, K.Primary)
            area(130..150, K.SurfaceHighest)
            area(159..160, K.OnSurface)
            area(170..190, K.SurfaceHighest)
        }
        change { pos = 30.0; markIn = 50.0; markOut = 90.0 }
        shot("scrub").run {
            area(8..50, K.SurfaceHighest)
            area(59..60, K.OnSurface)
            area(70..90, K.SurfaceHighest)
            area(99..100, K.Primary)
            area(110..170, K.PrimaryContainer)
            area(179..180, K.Primary)
        }
    }

    @Test fun wavyProgressRitarRattAndel() {
        var p by mutableStateOf(0.25f)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            KlippTheme {
                Box(Modifier.background(Color.Black)) {
                    WavyProgress(p, Modifier.size(200.dp, 20.dp).testTag("wave"))
                }
            }
        }
        frames()
        for (value in listOf(0.25f, 0.75f)) {
            change { p = value }
            val b = shot("wave")
            val end = (200 * value).toInt()
            val drawn = (0 until b.width).filter { x -> (0 until b.height).any { b.near(x, it, K.Primary) } }
            assertTrue("lucka i vågen", drawn.containsAll((5..end - 5).toList()))
            assertTrue("fel andel: ${drawn.maxOrNull()}", drawn.max() in end - 3..end + 3)
            for (x in end + 12..194) assertTrue("spår saknas vid $x", b.near(x, 10, K.PrimaryContainer))
        }
    }
}
