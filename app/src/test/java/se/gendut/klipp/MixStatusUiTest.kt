package se.gendut.klipp

import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.mix.ContinuousOrder
import se.gendut.klipp.engine.mix.ContinuousPreview
import se.gendut.klipp.engine.mix.MixPlan
import se.gendut.klipp.engine.mix.MixPreview
import se.gendut.klipp.engine.mix.PcmSource
import se.gendut.klipp.engine.mix.PlannedVoice
import se.gendut.klipp.engine.mix.TrackFormat
import se.gendut.klipp.engine.mix.TrackPlan

/**
 * F68 step 6 C: what the preview's sound is doing is said beside "Program" – preparing, continuous (a seek too: it
 * starts where it is, nothing to catch up), the old path (a decision made before it plays), failed (an error, never the old path instead) – and
 * the export says the sound being mixed first, with its own progress.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class MixStatusUiTest {
    @get:Rule val rule = createComposeRule()
    private val s = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))
    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }

    private class Slow : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) { Thread.sleep(5); java.util.Arrays.fill(dest, 0, frames * 2, 0.1f) }
    }

    @After fun clean() = MixPreview.leaveAll()

    private fun label() { rule.setContent { KlippTheme { Text(mixStatusLabel() ?: "av", Modifier.testTag("mix")) } } }

    private fun text(): String = runCatching {
        rule.onNodeWithTag("mix").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString()
    }.getOrDefault("")

    private fun says(text: String) {
        rule.waitUntil(5000) { runCatching { rule.onNodeWithTag("mix").assertTextEquals(text) }.isSuccess }
    }

    @Test fun eachStateIsSaid() {
        val gate = java.util.concurrent.CountDownLatch(1)
        var answer: () -> ContinuousOrder = { error("unset") }
        val p = ContinuousPreview(ApplicationProvider.getApplicationContext(), { true }, { _, _, _, _ -> gate.await(); answer() })
        label()
        try {
            answer = { ContinuousOrder.Ready(MixPlan(TrackFormat(1000, 2), 60_000, listOf(TrackPlan(5, listOf(PlannedVoice(11, 0, 60_000, { Slow() })), null, { 1f })), monoFold = false)) }
            p.update(s, uriOf, "st#1", 1f)
            says("ljud: förbereds")
            gate.countDown()
            rule.waitUntil(5000) { p.update(s, uriOf, "st#1", 1f) != null }
            says("ljud: kontinuerligt")
            // a seek far in: a session starts there – nothing to catch up, still continuous
            val e = MixPreview.entryOf(p.update(s, uriOf, "st#1", 1f)!!.uri!!)!!
            val me = Any()
            e.attach(me).seek(55_000, se.gendut.klipp.engine.mix.MixFeeder.Seek.START)
            Thread.sleep(200)
            says("ljud: kontinuerligt")
            e.detach(me)
            p.leave()
            // the old path, said – and a failure, said as one
            answer = { ContinuousOrder.Unsupported("denoise as a track insert") }
            p.update(s, uriOf, "st#2", 1f)
            says("ljud: gamla vägen")
            answer = { throw IllegalStateException("a bug") }
            p.update(s, uriOf, "st#3", 1f)
            says("ljud: fel")
            p.update(s, uriOf, null, 1f)
            says("av")
        } finally { gate.countDown(); p.release() }
    }

    @Test fun filmPreparationIsShownBeforeEncoding() {
        rule.mainClock.autoAdvance = false
        var film: Int? by androidx.compose.runtime.mutableStateOf(50)
        rule.setContent { KlippTheme { ExportOverlay(0, film = film) } }
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("exportProgress", useUnmergedTree = true).assertTextEquals("Förbereder filmeffekter · 50 %")
        film = null
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("exportProgress", useUnmergedTree = true).assertTextEquals("0 %")
    }

    @Test fun theExportSaysTheSoundBeingMixedFirst() {
        // (the progress line's wave moves for ever: the clock is stepped by hand)
        rule.mainClock.autoAdvance = false
        var mixing: Int? by androidx.compose.runtime.mutableStateOf(42)
        rule.setContent { KlippTheme { ExportOverlay(0, mixing = mixing) } }
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("exportProgress", useUnmergedTree = true).assertTextEquals("Mixar ljudet · 42 %")
        mixing = null
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("exportProgress", useUnmergedTree = true).assertTextEquals("0 %")
    }
}
