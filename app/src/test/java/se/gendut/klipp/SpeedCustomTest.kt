package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * Speed › Custom: any speed for a clip, or the length it is to have (fit to duration) – the dock's steps are six
 * speeds, and a shot that must fill four seconds or play at 80 % had no way.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SpeedCustomTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @After fun resetRate() { projectFps = 25.0 }

    @Test fun theSpeedForALengthAndTheLengthAtASpeed() {
        // a 5 s clip at normal speed, to 4 s: 125 %; a 6 s clip already at 50 % (3 s of the file), to 2 s: 150 %
        assertEquals(125.0, SpeedFit.percentFor(5.0, 1.0, 4.0)!!, 1e-9)
        assertEquals(150.0, SpeedFit.percentFor(6.0, 0.5, 2.0)!!, 1e-9)
        assertEquals(4.0, SpeedFit.lengthAt(5.0, 1.0, 125.0), 1e-9)
        assertNull(SpeedFit.percentFor(5.0, 1.0, 0.0))
        assertTrue(SpeedFit.allowed(5.0)); assertTrue(SpeedFit.allowed(1000.0))
        assertFalse(SpeedFit.allowed(4.9)); assertFalse(SpeedFit.allowed(1000.1)); assertFalse(SpeedFit.allowed(Double.NaN))
    }

    @Test fun aTypedSpeedIsReadAndShown() {
        assertEquals(73.5, SpeedFit.parsePercent("73,5")!!, 1e-9)
        assertEquals(73.5, SpeedFit.parsePercent(" 73.5 % ")!!, 1e-9)
        assertNull(SpeedFit.parsePercent("fast")); assertNull(SpeedFit.parsePercent("0")); assertNull(SpeedFit.parsePercent("-20"))
        assertEquals("80", SpeedFit.text(80.0)); assertEquals("80", SpeedFit.text(79.999999))
        assertEquals("73.5", SpeedFit.text(73.5, Locale.US)); assertEquals("111,61", SpeedFit.text(111.6071, Locale.forLanguageTag("sv")))
        assertTrue(SpeedFit.isStep(50.2, listOf(25, 50))); assertFalse(SpeedFit.isStep(80.0, listOf(25, 50, 100)))
    }

    /** Without an engine (the model itself): the clip gets the length asked for, to the frame; out of range, nothing. */
    @Test fun fitLengthSetsTheSpeedThatGivesTheLength() {
        val state = EditorState()
        val c = state.clips.first { it.kind == ClipKind.VIDEO }
        val notices = ArrayList<String>()
        state.onNotice = { notices += it }
        state.fitLength(c.id, c.length / 2.0 + 0.004)
        val now = state.clips.first { it.id == c.id }
        assertEquals(Math.round(c.length / 2.0 * 25) / 25.0, now.length.toDouble(), 1e-3)
        assertEquals(c.length / now.length * c.speed, now.speed, 1e-3f)
        // a length that needs more than 1000 %: refused, told
        state.fitLength(c.id, now.length / 500.0)
        assertEquals(now.length, state.clips.first { it.id == c.id }.length, 0f)
        assertEquals(1, notices.size)
    }

    private fun open(speed: Float, simple: Boolean = false): Triple<EditorState, MutableList<Double>, MutableList<Double>> {
        val state = EditorState(EditorState.initialClips().map { if (it.id == 2L) it.copy(speed = speed, length = 5f) else it })
        val speeds = mutableListOf<Double>(); val lengths = mutableListOf<Double>()
        state.onSpeed = { _, p -> speeds += p }
        state.onFitLength = { _, s -> lengths += s }
        rule.setContent { KlippTheme { KlippApp(state, AppUi()) } }
        rule.waitForIdle()
        rule.runOnUiThread { if (simple) state.switchMode(true); state.selected = 2L }
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:speed").performClick()
        rule.waitForIdle()
        return Triple(state, speeds, lengths)
    }

    // (the dialog itself is not opened here: a dialog with a text field never comes to rest in this test environment –
    // its fields and what they give are tested as they are, and the dialog on the phone)

    @Test fun aTypedSpeedIsSet() {
        val ask = SpeedAsk(5f, 1f)
        assertEquals("100", ask.pct)
        ask.typeSpeed("80")
        // 5 s at 80 % = 6 s 06 frames
        assertTrue(ask.ok); assertEquals(6.25, ask.result, 1e-9)
        val speeds = ArrayList<Double>(); val lengths = ArrayList<Double>()
        ask.apply({ speeds += it }, { lengths += it })
        assertEquals(listOf(80.0), speeds); assertEquals(emptyList<Double>(), lengths)
    }

    @Test fun aTypedLengthAsksForThatLength() {
        val ask = SpeedAsk(5f, 1f)
        // the app's timecode entry: 400 = 4 s 00 frames → 125 %, shown in the speed's field
        ask.typeLength("400")
        assertTrue(ask.ok); assertEquals("125", ask.pct); assertEquals(4.0, ask.result, 1e-6)
        val speeds = ArrayList<Double>(); val lengths = ArrayList<Double>()
        ask.apply({ speeds += it }, { lengths += it })
        assertEquals(1, lengths.size); assertEquals(4.0, lengths[0], 1e-6); assertEquals(emptyList<Double>(), speeds)
        // twelve frames longer than it is (relative, as in the app's other timecode fields)
        ask.typeLength("+12")
        assertEquals(5.48, ask.wanted!!, 1e-5)
        // a speed typed after: the speed decides again, and the length field is left to show what it gives
        ask.typeSpeed("50")
        assertFalse(ask.byLength); assertEquals("", ask.len); assertEquals(10.0, ask.result, 1e-9)
    }

    @Test fun anErasedLengthGivesBackTheTypedSpeed() {
        val ask = SpeedAsk(5f, 1f)
        ask.typeSpeed("80")
        // "400" typed and erased digit by digit: "4" alone is four frames, 3125 %
        for (t in listOf("4", "40", "400", "40", "4")) ask.typeLength(t)
        assertEquals("3125", ask.pct); assertFalse(ask.ok)
        ask.typeLength("")
        assertEquals("80", ask.pct); assertTrue(ask.ok); assertEquals(6.25, ask.result, 1e-9)
        val speeds = ArrayList<Double>(); val lengths = ArrayList<Double>()
        ask.apply({ speeds += it }, { lengths += it })
        assertEquals(listOf(80.0), speeds); assertEquals(emptyList<Double>(), lengths)
        // no speed typed: the clip's own
        val own = SpeedAsk(5f, 0.5f)
        own.typeLength("400"); own.typeLength("")
        assertEquals("50", own.pct); assertEquals(5.0, own.result, 1e-9)
    }

    @Test fun numbersInAnotherLanguagesDigitsAreReadBack() {
        assertEquals(73.5, SpeedFit.parsePercent("\u0667\u0663\u066B\u0665")!!, 1e-9)
        assertEquals(-12.5, parseKfNumber("\u200E\u2212\u06F1\u06F2\u066B\u06F5 %", " %")!!, 1e-9)
        val was = Locale.getDefault()
        try {
            for (tag in listOf("ar-EG-u-nu-arab", "fa-IR-u-nu-arabext", "sv-SE", "en-US")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                val shown = SpeedFit.text(73.5)
                assertEquals("$tag: $shown has no zero at its end", 4, shown.length)
                assertEquals(tag, 73.5, SpeedFit.parsePercent(shown)!!, 1e-9)
                // the custom speed's dialog opens on the clip's own speed, ready to use
                assertTrue(tag, SpeedAsk(5f, 0.735f).ok)
                // a keyframe's value as its dialog fills it in
                for (v in listOf(-12.345, 0.0, 40.0)) assertEquals(tag, v, parseKfNumber(plainNumber(v))!!, 1e-9)
            }
        } finally {
            Locale.setDefault(was)
        }
    }

    @Test fun aSpeedOutOfRangeIsNotSet() {
        val ask = SpeedAsk(5f, 1f)
        ask.typeSpeed("2000")
        assertFalse(ask.ok)
        // a length that takes less than 5 %: neither
        ask.typeLength("20000")
        assertFalse(ask.ok)
        ask.typeSpeed("abc")
        assertNull(ask.percent); assertFalse(ask.ok)
        var called = 0
        ask.apply({ called++ }, { called++ })
        assertEquals(0, called)
    }

    @Test fun theFieldsSayWhatTheyGive() {
        val ask = SpeedAsk(5f, 1f)
        rule.setContent { KlippTheme { SpeedFields(ask) } }
        rule.waitForIdle()
        rule.onAllNodes(hasSetTextAction())[0].performTextReplacement("80")
        rule.waitForIdle()
        rule.onNodeWithTag("speed:result").assertTextEquals("80 % · 00:00:06:06 long")
        rule.onAllNodes(hasSetTextAction())[1].performTextReplacement("400")
        rule.waitForIdle()
        rule.onNodeWithTag("speed:result").assertTextEquals("125 % · 00:00:04:00 long")
        assertEquals("125", ask.pct)
        rule.onAllNodes(hasSetTextAction())[0].performTextReplacement("2000")
        rule.waitForIdle()
        rule.onNodeWithTag("speed:result").assertTextEquals("The speed can be 5–1000 %")
    }

    @Test fun aSpeedThatIsNoStepShowsLit() {
        open(0.8f)
        rule.onNodeWithTag("speed:custom").assertTextEquals("80%")
    }

    @Test fun simpleModeKeepsToTheSteps() {
        open(1f, simple = true)
        rule.onNodeWithTag("speed:custom").assertDoesNotExist()
    }
}
