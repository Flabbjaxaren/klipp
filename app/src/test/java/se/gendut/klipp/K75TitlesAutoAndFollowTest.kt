package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Follow
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.HeardWords
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechModel
import se.gendut.klipp.engine.SpeechModels
import se.gendut.klipp.engine.SpeechSource
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTrack
import java.io.File
import java.io.RandomAccessFile

/** The automatic captions' card without a model or a network, and titles that follow a tracked window. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75TitlesAutoAndFollowTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val ui by lazy { K75TitlesHost(rule, f) }
    private val notices = ArrayList<String>()
    private var edits = 0

    @After fun nothingRunsOn() {
        AutoCaptions.cancel()
        until { !AutoCaptions.running }
        AutoCaptions.leave()
        TrackService.message = null
        for (m in SpeechModel.entries) SpeechModels.delete(f.context, m)
    }

    private fun until(done: () -> Boolean) = rule.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); done() }

    /** The chosen model as if it were downloaded: a file of its length, with nothing in it. */
    private fun modelReady(): SpeechModel = choice().model.also { m ->
        RandomAccessFile(SpeechModels.file(f.context, m), "rw").use { it.setLength(m.pack?.installedBytes ?: m.bytes) }
    }
    private fun choice() = AutoCaptionChoice.load(f.context)

    private fun speech() {
        f.state.onNotice = { notices += it }
        ui.show { CaptionsPartContent(f.state, f.controller, CaptionsPart.SPEECH, {}) { edits++ } }
    }

    // ---------------------------------------------------------------- automatic captions

    @Test fun withoutTheModelItIsOfferedAndTheChoicesAreKept() {
        AutoCaptionChoice("sv").save(f.context)
        f.openFilm()
        speech()
        assertTrue(ui.has("asr:download"))
        assertFalse(ui.has("asr:start"))
        val before = choice().model
        ui.tap("asr:text1")
        assertFalse(choice().wantsCondensed)
        assertTrue("another kind of text, another model", choice().model != before)
        ui.tap("asr:tier0")
        assertEquals(0, choice().tier)
        assertTrue("only looking: nothing was started", !AutoCaptions.running)
    }

    @Test fun aStoppedDownloadCanBeThrownAway() {
        AutoCaptionChoice("sv").save(f.context)
        val part = File(SpeechModels.file(f.context, choice().model).path + ".part").apply { writeText("half") }
        f.openFilm()
        speech()
        ui.tap("asr:advanced")
        ui.tap("asr:delete")
        assertTrue("asked first", part.exists())
        ui.press("asr:deleteConfirm")
        assertFalse(part.exists())
        assertFalse(ui.has("asr:delete"))
    }

    @Test fun captionsAreReplacedOnlyAfterTheQuestion() {
        AutoCaptionChoice("sv").save(f.context)
        modelReady()
        f.openFilm()
        speech()
        val before = f.seq
        // (A2 has no sound: the run says so and never needs the model)
        ui.tap("asr:track1")
        ui.tap("asr:start")
        assertTrue(ui.has("asr:replace"))
        assertFalse("advanced mode has the track menu for that", ui.has("asr:newTrack"))
        ui.press("asr:replace")
        assertFalse(ui.has("asr:replace"))
        assertFalse(AutoCaptions.running)
        assertTrue("why nothing came is said", ui.has("asr:msg"))
        assertEquals(before, f.seq)
    }

    @Test fun captionsChangedUnderTheQuestionAreAskedAboutAgain() {
        AutoCaptionChoice("sv").save(f.context)
        modelReady()
        f.openFilm()
        speech()
        ui.tap("asr:track1")
        ui.tap("asr:start")
        f.run { setCaptionText(400, "Ändrad under tiden") }
        ui.settle()
        ui.press("asr:replace")
        assertEquals(listOf(Str.t(R.string.capfind_changed)), notices)
        assertTrue("asked again about what is there now", ui.has("asr:replace"))
        ui.press("asr:replace")
        assertFalse(ui.has("asr:replace"))
        assertEquals("Ändrad under tiden", f.caption(400).text)
    }

    @Test fun simpleModeOffersANewTrackInstead() {
        AutoCaptionChoice("sv").save(f.context)
        modelReady()
        f.openFilm()
        f.state.simple = true
        speech()
        ui.tap("asr:track1")
        ui.tap("asr:start")
        ui.press("asr:newTrack")
        assertEquals(2, f.controller.captionTracks.size)
        assertEquals("the lines there were stay", 2, f.controller.captionTracks.first().count)
    }

    /** A run whose words are already heard (the film's clips play from 1 s into their files); [gate] holds it while they are read. */
    private class Heard(val gate: CompletableDeferred<Unit>? = null) : AutoCaptions.CaptionProject {
        var imports = 0
        override fun sameLoad() = true
        override fun importedTrack() = 40L
        override fun alignmentUnavailable() = true
        override suspend fun heard(sound: SpeechSource): HeardWords { gate?.await(); return HeardWords(listOf(SpeechLine(1.5, 1.9, "hej"), SpeechLine(2.0, 2.4, "allihop"))) }
        override suspend fun import(srt: File): Boolean { imports++; return true }
        override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("all of it is heard")
    }

    @Test fun aRunShowsItsProgressAndCanBeStopped() {
        f.openFilm()
        speech()
        val gate = CompletableDeferred<Unit>()
        val p = Heard(gate)
        rule.runOnIdle { AutoCaptions.captions(f.context, f.seq.audio.first().clips, p) }
        until { ui.has("asr:cancel") }
        assertFalse(ui.has("asr:download") || ui.has("asr:start"))
        ui.tap("asr:cancel")
        gate.complete(Unit)
        until { !AutoCaptions.running }
        ui.settle()
        assertEquals(0, p.imports)
        assertEquals(Str.t(R.string.transcribe_canceled), AutoCaptions.message)
        assertFalse(ui.has("asr:cancel"))
    }

    @Test fun theCaptionsToCheckAreSteppedThroughAndOpened() {
        f.openFilm()
        f.run { setCaptionText(400, "hej allihop") }
        val p = Heard()
        AutoCaptions.captions(f.context, f.seq.audio.first().clips.take(1), p)
        until { !AutoCaptions.running }
        assertEquals(1, p.imports)
        assertNotNull(AutoCaptions.report)
        ui.show { CaptionsPartContent(f.state, f.controller, CaptionsPart.EXISTING, {}) { edits++ } }
        assertTrue(ui.has("asr:reviewCount"))
        assertFalse("none chosen yet", ui.has("asr:reviewEdit"))
        ui.tap("asr:reviewNext")
        assertEquals(400L, f.state.selectedCaption)
        ui.tap("asr:reviewEdit")
        assertTrue(f.state.captionWriteShown)
        assertEquals(1, edits)
        f.run { setCaptionText(400, "Rättad") }
        ui.settle()
        assertFalse("rewritten: no longer asked about", ui.has("asr:review"))
    }

    // ---------------------------------------------------------------- a title that follows

    private val gs = GradeState()
    private fun window() = Window(shape = 2, track = WindowTrack(1.0, 0.04, FloatArray(3), FloatArray(3), FloatArray(3) { 1f }, FloatArray(3) { 1f }))

    private fun follow(): Long {
        f.openFilm()
        val id = f.makeTitle()
        ui.show { CompositionLocalProvider(LocalGradeState provides gs) { f.controller.props(id)?.let { TitleSection(f.state, it, f.controller, 2) } } }
        return id
    }

    @Test fun aTrackedWindowIsFollowedWithItsSizeAndTurn() {
        gs.grades[100L] = ClipGrade(nodes = listOf(GradeNode(1), GradeNode(2, "Hunden", win = window())))
        gs.grades[101L] = ClipGrade(nodes = listOf(GradeNode(1), GradeNode(3, win = window())))
        val id = follow()
        assertFalse(ui.has("follow:scale"))
        ui.tap("follow:100:2")
        assertEquals(Follow(100, 2), gs.follows[id])
        ui.tap("follow:scale"); ui.tap("follow:rotate")
        assertEquals(Follow(100, 2, scale = true, rotate = true), gs.follows[id])
        ui.tap("follow:101:3")
        assertEquals("another window keeps the choices", Follow(101, 3, scale = true, rotate = true), gs.follows[id])
        ui.tap("follow:none")
        assertNull(gs.follows[id])
        assertFalse(ui.has("follow:scale"))
    }

    @Test fun removingATrackLetsEveryTitleOnItGo() {
        gs.grades[100L] = ClipGrade(nodes = listOf(GradeNode(1), GradeNode(2, "Hunden", win = window()), GradeNode(3, sat = 0.2f, win = window())))
        val id = follow()
        ui.change { gs.setFollow(777, Follow(100, 2)) }
        ui.tap("follow:100:2")
        assertFalse("a node that grades is not removed from here", ui.has("follow:delete:100:3"))
        ui.tap("follow:delete:100:2")
        assertTrue(gs.follows.isEmpty())
        assertNull(gs.follows[id])
        assertEquals(listOf(1, 3), gs.of(100).nodes.map { it.id })
        assertFalse(ui.has("follow:100:2"))
    }

    @Test fun drawingABoxNeedsAClipWithAFile() {
        val id = follow()
        ui.tap("follow:draw")
        assertEquals(Str.t(R.string.titleui_follow_no_clip), TrackService.message)
        assertNull(f.state.boxPick)
        assertTrue(ui.has("follow:msg"))
        gs.clipInfo = { c -> ColorClip(c, "Forest", 2f, 5f, Uri.parse("content://k75/forest"), 1.0, 1) }
        f.state.playing = true
        // (the playhead stands after the title: the box is drawn on its last picture)
        ui.change { f.state.playhead = 30f }
        ui.tap("follow:draw")
        assertNotNull(f.state.boxPick)
        assertFalse(f.state.playing)
        assertTrue("inside the title: ${f.state.playhead}", f.state.playhead < f.clip(id).end)
        assertNull("nothing follows before a box is drawn", gs.follows[id])
        ui.change { f.state.boxPick = null }
    }

    @Test fun simpleModeHasNoFollowing() {
        f.state.simple = true
        follow()
        assertFalse(ui.has("follow:draw") || ui.has("pin:add"))
    }
}
