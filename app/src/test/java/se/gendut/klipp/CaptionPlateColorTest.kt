package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CaptionPresets
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.OverlayRenderer
import kotlin.math.abs

/** The color of the plate behind the captions: any RGB, its transparency kept, one change for each choice (F0347). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
class CaptionPlateColorTest {
    @get:Rule val rule = createComposeRule()

    private var style by mutableStateOf(CaptionStyle())
    private val sets = ArrayList<Map<String, Any>>()

    /** The part on a track whose style takes what is set, as the engine's does. */
    private fun open(st: CaptionStyle = CaptionStyle()) {
        style = st
        rule.setContent {
            KlippTheme {
                Column {
                    CaptionPlatePart(style) { change ->
                        val v = change(style)
                        sets += v
                        style = style.copy(background = v["background"] as Boolean, backgroundColor = CaptionStyle.parseColor(v["backgroundColor"] as String?, style.backgroundColor))
                    }
                }
            }
        }
        rule.waitForIdle()
    }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    private fun typeHex(hex: String) { rule.onNodeWithTag("capPlateColor:picker:hex").performScrollTo().performTextReplacement(hex); rule.waitForIdle() }

    @Test fun aTypedHexCodeKeepsTheTransparencyAndIsOneChange() {
        open(CaptionStyle(backgroundColor = 0x80000000.toInt()))
        tap("capPlateColor:own")
        typeHex("12ab")
        typeHex("12AB34")
        assertTrue("nothing is set before Done", sets.isEmpty())
        tap("capPlateColor:pick")
        assertEquals(listOf(mapOf<String, Any>("background" to true, "backgroundColor" to "#12ab3480")), sets)
        rule.onNodeWithTag("capPlateColor:picker:hex").assertDoesNotExist()
        rule.onNodeWithTag("capPlateColor:own").assertIsSelected()
        rule.onNodeWithTag("capPlateColor:000000").assertIsNotSelected()
        rule.onNodeWithTag("capPlate:semi").assertIsSelected()
    }

    @Test fun leavingThePickerChangesNothing() {
        open()
        tap("capPlateColor:own")
        typeHex("12AB34")
        tap("capPlateColor:cancel")
        assertTrue(sets.toString(), sets.isEmpty())
    }

    @Test fun theTransparencyChipsKeepTheColor() {
        open()
        tap("capPlateColor:ffd43b")
        assertEquals("Standard's transparency", 0xBFFFD43B.toInt(), style.backgroundColor)
        tap("capPlate:solid")
        assertEquals(0xFFFFD43B.toInt(), style.backgroundColor)
        tap("capPlate:none")
        rule.onNodeWithTag("capPlateColor:ffd43b").assertIsNotSelected()
        tap("capPlate:semi")
        assertEquals(0xBFFFD43B.toInt(), style.backgroundColor)
        rule.onNodeWithTag("capPlateColor:ffd43b").assertIsSelected()
    }

    @Test fun aColorShowsThePlateWhenThereWasNone() {
        assertEquals(mapOf<String, Any>("background" to true, "backgroundColor" to "#4dabf7bf"), CaptionPlate.color(CaptionStyle(background = false), 0x4DABF7))
        // a plate that couldn't be seen: the color isn't chosen for nothing
        assertEquals("#4dabf7bf", CaptionPlate.color(CaptionStyle(backgroundColor = 0), 0x4DABF7)["backgroundColor"])
    }

    @Test fun theColorSurvivesTheProjectAndAPreset() {
        val hex = CaptionPlate.color(CaptionStyle(backgroundColor = 0x80000000.toInt()), 0x12AB34)["backgroundColor"] as String
        val st = CaptionStyle.fromJson(JSONObject().put("background", true).put("backgroundColor", hex))
        assertEquals(0x8012AB34.toInt(), st.backgroundColor)
        assertNull("a look of the track's own", CaptionPresets.of(st))
        assertEquals("kept beside a preset", hex, CaptionPresets.decode(CaptionPresets.encode(CaptionPresets.lookOf(st)))!!["backgroundColor"])
        assertEquals("the styles there were are what they were", CaptionPresets.Kind.STANDARD, CaptionPresets.of(CaptionStyle()))
    }

    /** What the preview, playback and the export all draw captions with. */
    @Test fun thePlateIsDrawnInItsColorAndTransparency() {
        for (alpha in listOf(0x80, 0xFF)) {
            val st = CaptionStyle(backgroundColor = 0x12AB34 or (alpha shl 24))
            val bmp = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
            OverlayRenderer.drawCaption(Canvas(bmp), "Hej", st, 1280, 720)
            // inside the plate's left edge, beside the text
            val r = OverlayRenderer.captionBounds("Hej", st, 1280, 720)!!
            val c = bmp.getPixel((r.left + 5f).toInt(), r.centerY().toInt())
            for ((shift, want) in listOf(24 to alpha, 16 to 0x12, 8 to 0xAB, 0 to 0x34)) {
                val got = (c ushr shift) and 255
                assertTrue("alpha $alpha, bits $shift: $got, not $want", abs(got - want) <= 2)
            }
        }
    }
}
