package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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

    private fun readyToGenerate() {
        AutoCaptionChoice("sv").save(f.context)
        modelReady()
        f.openFilm()
        f.state.simple = true
        AutoCaptions.leave()
    }

    private fun askOnEmptyAudio(): () -> Unit {
        readyToGenerate()
        speech()
        ui.tap("asr:track1")
        val start = action("asr:start")
        ui.tap("asr:start")
        assertTrue(ui.has("asr:newTrack"))
        return start
    }

    @Test fun autoNewTrackDoubleTapCreatesOnlyOneTrack() {
        askOnEmptyAudio()
        burst("asr:newTrack", "asr:newTrack")
        assertEquals(1, f.engine.calls("captions.newTrack").size)
        assertEquals(2, f.controller.captionTracks.size)
        assertEquals(Str.t(R.string.transcribe_no_audio, 2), AutoCaptions.message)
    }

    @Test fun autoNewTrackDoesNotReopenTheQuestionWhileCreating() {
        val start = askOnEmptyAudio()
        val make = action("asr:newTrack")
        ui.change { make(); start() }
        assertFalse(ui.has("asr:replace"))
        assertEquals(1, f.engine.calls("captions.newTrack").size)
        assertEquals(Str.t(R.string.transcribe_no_audio, 2), AutoCaptions.message)
    }

    @Test fun autoCancelledQuestionIgnoresDelayedNewAndReplace() {
        askOnEmptyAudio()
        val make = action("asr:newTrack")
        val replace = action("asr:replace")
        val cancel = checkNotNull(rule.onNodeWithText(Str.t(R.string.titleui_cancel))
            .fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        ui.change { check(cancel()); make(); replace() }
        assertFalse(ui.has("asr:replace"))
        assertEquals(1, f.controller.captionTracks.size)
        assertNull(AutoCaptions.message)
    }

    @Test fun autoOldQuestionCannotReachTheNextProjectWithIdenticalTracks() {
        askOnEmptyAudio()
        f.write("andra", "Andra")
        f.run { openProject("andra") }
        ui.settle()
        assertEquals("andra", f.controller.currentId)
        assertEquals(1, f.controller.captionTracks.size)
        assertFalse(ui.has("asr:replace"))
        assertNull(AutoCaptions.message)
    }

    @Test fun autoReopenedPanelDoesNotResumeAnOldQuestion() {
        readyToGenerate()
        val open = androidx.compose.runtime.mutableStateOf(true)
        ui.show {
            if (open.value) CaptionsPartContent(f.state, f.controller, CaptionsPart.SPEECH, {}, {})
        }
        ui.tap("asr:track1")
        ui.tap("asr:start")
        ui.change { open.value = false }
        ui.change { open.value = true }
        assertFalse(ui.has("asr:replace"))
        assertEquals(1, f.controller.captionTracks.size)
        assertNull(AutoCaptions.message)
    }

    @Test fun autoNewStartsOnTheNewTrackAndHonoursItsLock() {
        val desk = K75ControllerDesk(f)
        try {
            readyToGenerate()
            desk.after("captions.newTrack") { _, project ->
                val tracks = project.getJSONObject("sequence").getJSONArray("captionTracks")
                tracks.getJSONObject(tracks.length() - 1).put("locked", true)
            }
            val open = androidx.compose.runtime.mutableStateOf(true)
            ui.show {
                if (open.value) CaptionsPartContent(f.state, f.controller, CaptionsPart.SPEECH, {}, {})
            }
            ui.tap("asr:start")
            val make = action("asr:newTrack")
            rule.runOnIdle { make(); open.value = false }
            rule.waitForIdle()
            assertTrue(f.engine.calls("captions.newTrack").isEmpty())
            ui.settle()
            assertEquals(1, f.engine.calls("captions.newTrack").size)
            assertEquals(listOf(false, true), f.seq.captionTracks.map { it.locked })
            assertEquals(Str.t(R.string.projectcontroller_track_locked), AutoCaptions.message)
            assertFalse(AutoCaptions.running)
        } finally {
            desk.close()
        }
    }

    @Test fun autoReopeningDuringTrackCreationCannotQueueAnotherRun() {
        readyToGenerate()
        val open = androidx.compose.runtime.mutableStateOf(true)
        ui.show {
            if (open.value) CaptionsPartContent(f.state, f.controller, CaptionsPart.SPEECH, {}, {})
        }
        ui.tap("asr:track1")
        ui.tap("asr:start")
        val make = action("asr:newTrack")
        // Recreate the composition before the controller's dispatcher gets to run.
        rule.runOnIdle { make(); open.value = false }
        rule.waitForIdle()
        rule.runOnIdle { open.value = true }
        rule.waitForIdle()
        assertTrue(f.engine.calls("captions.newTrack").isEmpty())
        val start = action("asr:start")
        ui.change { start() }
        assertFalse(ui.has("asr:replace"))
        assertEquals(1, f.engine.calls("captions.newTrack").size)
        assertEquals(2, f.controller.captionTracks.size)
        assertEquals(Str.t(R.string.transcribe_no_audio, 2), AutoCaptions.message)
    }

    @Test fun autoRefusedNewTrackLeavesTheNextAttemptAvailable() {
        askOnEmptyAudio()
        f.engine.refuse("captions.newTrack", "full")
        ui.press("asr:newTrack")
        assertNull(AutoCaptions.message)
        assertEquals(1, f.controller.captionTracks.size)
        f.engine.accept()
        ui.tap("asr:start")
        ui.press("asr:newTrack")
        assertEquals(2, f.engine.calls("captions.newTrack").size)
        assertEquals(2, f.controller.captionTracks.size)
        assertEquals(Str.t(R.string.transcribe_no_audio, 2), AutoCaptions.message)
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

    @Test fun onlyAPlainWindowCanBeRemoved() {
        val plain = GradeNode(2, "Hunden", win = window())
        val kept = listOf(
            GradeNode(3, mix = 0f, win = window()),
            GradeNode(4, enabled = false, win = window()),
            GradeNode(5, filmOff = se.gendut.klipp.engine.Film(), win = window()),
            GradeNode(6, film = se.gendut.klipp.engine.Film(), enabled = false, win = window()),
            GradeNode(7, lut = "x", lutMix = 0f, win = window()),
            GradeNode(8, qual = se.gendut.klipp.engine.Qualifier(on = true), win = window()),
        )
        gs.grades[100L] = ClipGrade(nodes = listOf(GradeNode(1), plain) + kept)
        follow()
        assertTrue(ui.has("follow:delete:100:2"))
        for (n in kept) assertFalse("node ${n.id}", ui.has("follow:delete:100:${n.id}"))
        // the button comes and goes as the node is changed
        ui.change { gs.set(100, ClipGrade(nodes = listOf(GradeNode(1), plain.copy(sat = 0.3f, mix = 0f)) + kept)) }
        assertFalse(ui.has("follow:delete:100:2"))
        ui.change { gs.set(100, ClipGrade(nodes = listOf(GradeNode(1), plain) + kept)) }
        ui.tap("follow:delete:100:2")
        assertEquals(listOf(1) + kept.map { it.id }, gs.of(100).nodes.map { it.id })
    }

    private fun matchingNodeNumbers() {
        for (c in listOf(100L, 101L))
            gs.grades[c] = ClipGrade(nodes = listOf(GradeNode(1), GradeNode(2, win = window())))
    }

    @Test fun scaleAndTurnSwitchOffSeparately() {
        matchingNodeNumbers()
        val id = follow()
        ui.tap("follow:100:2")
        ui.tap("follow:scale")
        ui.tap("follow:rotate")
        ui.tap("follow:scale")
        assertEquals(Follow(100, 2, scale = false, rotate = true), gs.follows[id])
        ui.tap("follow:scale")
        ui.tap("follow:rotate")
        assertEquals(Follow(100, 2, scale = true, rotate = false), gs.follows[id])
    }

    @Test fun pickingAgainKeepsChoicesButNoneForgetsThem() {
        matchingNodeNumbers()
        val id = follow()
        ui.tap("follow:100:2")
        ui.tap("follow:scale")
        ui.tap("follow:rotate")
        ui.tap("follow:100:2")
        assertEquals(Follow(100, 2, scale = true, rotate = true), gs.follows[id])
        ui.tap("follow:none")
        ui.tap("follow:100:2")
        assertEquals(Follow(100, 2), gs.follows[id])
    }

    @Test fun removalStaysOnItsClipWhenNodeNumbersMatch() {
        matchingNodeNumbers()
        val id = follow()
        ui.change { gs.setFollow(777, Follow(100, 2)) }
        ui.tap("follow:101:2")
        ui.tap("follow:delete:100:2")
        assertNull(gs.follows[777L])
        assertEquals(Follow(101, 2), gs.follows[id])
        assertEquals(listOf(1), gs.of(100).nodes.map { it.id })
        assertEquals(listOf(1, 2), gs.of(101).nodes.map { it.id })
        assertTrue(ui.has("follow:101:2"))
    }

    @Test fun removingTheOnlyNodeLeavesAPlainOne() {
        gs.grades[100L] = ClipGrade(nodes = listOf(GradeNode(2, win = window())))
        follow()
        ui.tap("follow:delete:100:2")
        assertFalse(ui.has("follow:100:2"))
        assertEquals(ClipGrade(), gs.of(100))
    }

    private fun action(tag: String): () -> Unit {
        val a = checkNotNull(rule.onNodeWithTag(tag).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        return { check(a()) }
    }
    private fun followed(): Long {
        matchingNodeNumbers()
        val id = follow()
        ui.tap("follow:100:2")
        return id
    }
    private fun burst(vararg tags: String) {
        val actions = tags.map(::action)
        ui.change { actions.forEach { it() } }
    }

    private fun forest() {
        gs.clipInfo = { c -> ColorClip(c, "Forest", 0f, 5f, Uri.parse("content://k90/$c"), 0.0, 1) }
    }

    private fun staleDraw(mutate: (Long) -> Unit) {
        val id = follow()
        forest()
        ui.tap("follow:draw")
        val keep = checkNotNull(f.state.boxPick)
        val old = action("follow:draw")
        ui.change {
            val position = f.state.playhead
            f.state.playing = true
            TrackService.message = "keep"
            mutate(id)
            old()
            assertTrue(f.state.boxPick === keep)
            assertEquals(position, f.state.playhead, 0f)
            assertTrue(f.state.playing)
            assertEquals("keep", TrackService.message)
            f.state.boxPick = null
        }
    }

    private fun edit(id: Long, change: (Clip) -> Clip) {
        f.state.commit(f.state.clips.map { if (it.id == id) change(it) else it })
    }

    @Test fun staleDrawAfterLoad() = staleDraw { gs.load(null); forest() }
    @Test fun staleDrawWithNoSourceInNewSession() = staleDraw { gs.load(null); gs.clipInfo = null }
    @Test fun staleDrawAfterTitleRemoval() = staleDraw { id -> f.state.commit(f.state.clips.filterNot { it.id == id }) }
    @Test fun staleDrawAfterTrim() = staleDraw { id -> edit(id) { it.copy(length = it.length / 2) } }
    @Test fun staleDrawAfterIdReuse() = staleDraw { id -> edit(id) { it.copy(kind = ClipKind.VIDEO) } }
    @Test fun staleDrawAfterVideoHidden() = staleDraw {
        edit(checkNotNull(f.state.topVideoAt(f.state.playhead)).id) { it.copy(enabled = false) }
    }
    @Test fun staleDrawAfterAnotherVideoCoversTheFirst() = staleDraw {
        val current = checkNotNull(f.state.topVideoAt(f.state.playhead))
        f.state.commit(listOf(current.copy(id = 900, track = 0)) + f.state.clips)
        assertEquals(900L, f.state.topVideoAt(f.state.playhead)?.id)
    }

    private fun delayedDraw(at: Float) {
        val id = follow()
        val title = f.state.clips.single { it.id == id }
        val click = action("follow:draw")
        val target = title.titleTime(at)
        val expected = checkNotNull(f.state.topVideoAt(target)).id
        if (at > 2f) assertTrue(expected != f.state.topVideoAt(0f)?.id)
        var asked: Long? = null
        gs.clipInfo = { c ->
            asked = c
            ColorClip(c, "Forest", 0f, 5f, Uri.parse("content://k90/$c"), 0.0, 1)
        }
        ui.change {
            f.state.playing = true
            f.state.playhead = at
            click()
            assertEquals(expected, asked)
            assertEquals(target, f.state.playhead, 0f)
            assertTrue(f.state.playhead < title.end)
            assertFalse(f.state.playing)
            assertNotNull(f.state.boxPick)
            f.state.boxPick = null
        }
    }

    @Test fun drawOnTheCurrentFrame() = delayedDraw(0.5f)
    @Test fun drawOnTheCurrentVideoAfterACut() = delayedDraw(2.5f)
    @Test fun drawOnTheLastPictureAfterPassingTheTitle() = delayedDraw(30f)
    @Test fun obsoleteDrawCannotReportMissingVideoInAnotherProject() {
        follow()
        val click = action("follow:draw")
        ui.change {
            gs.load(null)
            gs.clipInfo = null
            TrackService.message = null
            click()
            assertNull(TrackService.message)
            assertNull(f.state.boxPick)
            assertTrue(gs.grades.isEmpty())
        }
    }

    @Test fun noFileOnTheNextClipLeavesThePlayheadRunning() {
        follow()
        val click = action("follow:draw")
        gs.clipInfo = { c -> ColorClip(c, "Forest", 0f, 5f, null, 0.0, 1) }
        ui.change {
            f.state.playing = true
            f.state.playhead = 2.5f
            click()
            assertEquals(Str.t(R.string.titleui_follow_no_clip), TrackService.message)
            assertTrue(f.state.playing)
            assertEquals(2.5f, f.state.playhead, 0f)
            assertNull(f.state.boxPick)
        }
    }

    @Test fun freshDrawAfterLoad() {
        follow()
        ui.change { gs.load(null); forest() }
        ui.tap("follow:draw")
        assertNotNull(f.state.boxPick)
        ui.change { f.state.boxPick = null }
    }
    @Test fun rotateAfterDetach() {
        val id = followed()
        burst("follow:none", "follow:rotate")
        assertNull(gs.follows[id])
    }
    @Test fun doubleRotate() {
        val id = followed()
        burst("follow:rotate", "follow:rotate")
        assertEquals(Follow(100, 2), gs.follows[id])
    }
    @Test fun rotateAfterLoad() = afterLoad("follow:rotate")

    @Test fun scaleAndRotateInOneFrame() {
        val id = followed()
        burst("follow:scale", "follow:rotate")
        assertEquals(Follow(100, 2, scale = true, rotate = true), gs.follows[id])
    }
    @Test fun doubleScaleInOneFrame() {
        val id = followed()
        burst("follow:scale", "follow:scale")
        assertEquals(Follow(100, 2), gs.follows[id])
    }
    @Test fun switchThenToggle() {
        val id = followed()
        burst("follow:101:2", "follow:scale")
        assertEquals(Follow(101, 2, scale = true), gs.follows[id])
    }
    @Test fun toggleThenSwitch() {
        val id = followed()
        burst("follow:scale", "follow:101:2")
        assertEquals(Follow(101, 2, scale = true), gs.follows[id])
    }
    @Test fun noneBeforeLateToggle() {
        val id = followed()
        burst("follow:none", "follow:scale")
        assertNull(gs.follows[id])
    }
    @Test fun lateDeleteKeepsGradedNode() {
        val id = followed()
        val delete = action("follow:delete:100:2")
        ui.change {
            val g = gs.of(100L)
            gs.set(100L, g.copy(nodes = g.nodes.map {
                if (it.id == 2) it.copy(sat = 0.2f) else it
            }))
            delete()
        }
        assertTrue(gs.of(100L).nodes.any { it.id == 2 && it.sat == 0.2f })
        assertEquals(Follow(100, 2), gs.follows[id])
    }
    @Test fun oldDeleteCannotTouchNewSession() {
        val id = followed()
        val delete = action("follow:delete:100:2")
        ui.change {
            val old = gs.session
            val same = gs.of(100L)
            gs.load(null)
            assertTrue(old != gs.session)
            gs.set(100L, same)
            gs.setFollow(id, Follow(100, 2))
            delete()
        }
        assertTrue(gs.of(100L).nodes.any { it.id == 2 })
        assertEquals(Follow(100, 2), gs.follows[id])
    }

    @Test fun lateChoiceCannotRestoreARemovedTrack() {
        val id = followed()
        burst("follow:delete:100:2", "follow:100:2")
        assertNull(gs.follows[id])
        assertFalse(gs.of(100L).nodes.any { it.id == 2 })
    }

    @Test fun delayedDeleteKeepsAReplacementWithTheSameNodeNumber() {
        val id = followed()
        val delete = action("follow:delete:100:2")
        val track = WindowTrack(1.0, 0.04, floatArrayOf(0f, 0.1f, 0.2f), FloatArray(3), FloatArray(3) { 1f }, FloatArray(3) { 1f })
        ui.change {
            val grade = gs.of(100L)
            gs.set(100L, grade.copy(nodes = grade.nodes.map {
                if (it.id == 2) it.copy(win = it.win.copy(track = track)) else it
            }))
            assertTrue(gs.of(100L).nodes.single { it.id == 2 }.win.track === track)
            delete()
        }
        assertTrue(gs.of(100L).nodes.any { it.id == 2 && it.win.track === track })
        assertEquals(Follow(100, 2), gs.follows[id])
    }

    // The title and the movie can both change before the panel recomposes. Neither a choice
    // nor deletion of a shared window may reach an option that's no longer on offer.
    private fun staleOption(change: (Long) -> Unit) {
        val id = followed()
        val shared = Follow(101, 2, scale = true)
        val choose = action("follow:101:2")
        val delete = action("follow:delete:101:2")
        val window = gs.of(101).nodes.single { it.id == 2 }
        ui.change {
            gs.setFollow(777, shared)
            change(id)
            choose()
            assertEquals("invalid choice", Follow(100, 2), gs.follows[id])
            delete()
        }
        assertEquals(shared, gs.follows[777])
        assertEquals(window, gs.of(101).nodes.single { it.id == 2 })
        assertFalse(ui.has("follow:101:2"))
        assertFalse(ui.has("follow:delete:101:2"))
    }

    @Test fun delayedChoiceAfterVideoRemoval() = staleOption {
        f.state.commit(f.state.clips.filterNot { it.id == 101L })
    }
    @Test fun delayedChoiceAfterVideoIdReuse() = staleOption { edit(101) { it.copy(kind = ClipKind.AUDIO) } }
    @Test fun delayedChoiceAfterVideoMovedPastTitle() = staleOption { id ->
        val end = f.state.clipsById.getValue(id).end
        edit(101) { it.copy(start = end) }
    }
    @Test fun delayedChoiceAfterTrimmingTitleToCut() = staleOption { id -> edit(id) { it.copy(length = 2f) } }
    @Test fun delayedChoiceAfterTitleMovedToVideoEnd() = staleOption { id -> edit(id) { it.copy(start = 5f) } }
    @Test fun delayedChoiceAfterVideoTrim() = staleOption { id ->
        edit(id) { it.copy(start = 2.5f) }
        edit(101) { it.copy(length = 0.5f) }
    }

    @Test fun delayedDeleteAloneCannotRemoveAnotherTitlesWindow() {
        val id = followed()
        val delete = action("follow:delete:101:2")
        ui.change {
            gs.setFollow(777, Follow(101, 2))
            edit(id) { it.copy(length = 1f) }
            delete()
        }
        assertEquals(Follow(101, 2), gs.follows[777])
        assertNotNull(gs.of(101).nodes.single { it.id == 2 }.win.track)
        assertEquals(Follow(100, 2), gs.follows[id])
    }

    @Test fun shiftedTitleWithOneFrameOfOverlapCanStillUseTheWindow() {
        val id = followed()
        val choose = action("follow:101:2")
        ui.change {
            edit(id) { it.copy(start = 4.96f) }
            choose()
        }
        assertEquals(Follow(101, 2), gs.follows[id])
        assertTrue(ui.has("follow:101:2"))
        assertFalse(ui.has("follow:100:2"))
    }

    @Test fun freshOptionIsOfferedWhenTheTitleGrowsAcrossTheCut() {
        val id = followed()
        ui.change { edit(id) { it.copy(length = 2f) } }
        assertFalse(ui.has("follow:101:2"))
        ui.change { edit(id) { it.copy(length = 2.04f) } }
        ui.tap("follow:101:2")
        assertEquals(Follow(101, 2), gs.follows[id])
    }

    @Test fun detachedControlsLeaveRemovedTitlesHistoryAlone() {
        val id = followed()
        val actions = listOf("follow:scale", "follow:rotate", "follow:none").map(::action)
        ui.change {
            f.state.commit(f.state.clips.filterNot { it.id == id })
            actions.forEach {
                it()
                assertEquals(Follow(100, 2), gs.follows[id])
            }
        }
    }

    @Test fun deletedTitleCannotAcquireAFollow() {
        matchingNodeNumbers()
        val id = follow()
        val select = action("follow:100:2")
        ui.change {
            f.state.commit(f.state.clips.filterNot { it.id == id })
            select()
        }
        assertNull(gs.follows[id])
    }

    private fun afterLoad(tag: String) {
        val id = followed()
        val oldAction = action(tag)
        ui.change {
            gs.load(null)
            matchingNodeNumbers()
            gs.setFollow(id, Follow(100, 2))
            oldAction()
        }
        assertEquals(Follow(100, 2), gs.follows[id])
        ui.tap("follow:rotate")
        assertEquals(Follow(100, 2, rotate = true), gs.follows[id])
        ui.tap("follow:101:2")
        assertEquals(Follow(101, 2, rotate = true), gs.follows[id])
        ui.tap("follow:none")
        assertNull(gs.follows[id])
        ui.tap("follow:delete:100:2")
        assertFalse(gs.of(100L).nodes.any { it.id == 2 })
    }

    @Test fun oldChoiceCannotChangeANewSession() = afterLoad("follow:101:2")
    @Test fun oldNoneCannotChangeANewSession() = afterLoad("follow:none")
    @Test fun oldToggleCannotChangeANewSession() = afterLoad("follow:scale")

    @Test fun disabledWindowCannotBeSelectedOrDeletedByLateActions() {
        val id = followed()
        val choose = action("follow:101:2")
        val delete = action("follow:delete:101:2")
        val grade = gs.of(101)
        val off = grade.copy(nodes = grade.nodes.map {
            if (it.id == 2) it.copy(win = it.win.copy(shape = 0)) else it
        })
        ui.change {
            gs.set(101, off)
            choose()
            assertEquals(Follow(100, 2), gs.follows[id])
            delete()
        }
        assertEquals(off, gs.of(101))
        assertFalse(ui.has("follow:101:2"))
        ui.change { gs.set(101, grade) }
        ui.tap("follow:101:2")
        assertEquals(Follow(101, 2), gs.follows[id])
    }

    @Test fun lostGradeCannotBeRecreatedByLateOptionOrDelete() {
        val id = followed()
        val choose = action("follow:101:2")
        val delete = action("follow:delete:101:2")
        ui.change {
            gs.grades.remove(101L)
            choose()
            delete()
        }
        assertNull(gs.grades[101L])
        assertEquals(Follow(100, 2), gs.follows[id])
    }

    @Test fun pinCannotUseAnotherTitlesSnapshot() {
        f.openFilm()
        val id = f.makeTitle()
        val other = f.state.clips.single { it.id == id }.copy(id = 900)
        val props = checkNotNull(f.controller.props(id)).copy(id = other.id)
        f.state.commit(f.state.clips + other)
        ui.show { PinSection(f.state, props, gs) }
        ui.change { f.state.playhead = 30f; f.state.playing = true }
        ui.tap("pin:add")
        assertTrue(gs.pins.isEmpty())
        assertNull(f.state.pinEdit)
        assertTrue(f.state.playing)
        assertEquals(30f, f.state.playhead, 0f)
    }

    private fun cancelBetweenRuns(touch: Boolean, cancelAgain: Boolean = false) {
        f.openFilm()
        speech()
        val clips = f.seq.audio.first().clips.take(1)
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val first = Heard(firstGate)
        val second = Heard(secondGate)
        val button = rule.onNodeWithTag("asr:cancel")
        val clock = rule.mainClock
        try {
            rule.runOnIdle { AutoCaptions.captions(f.context, clips, first) }
            until { ui.has("asr:cancel") }
            button.performScrollTo()
            val old = action("asr:cancel")
            clock.autoAdvance = false
            if (touch) button.performTouchInput { down(center) }
            firstGate.complete(Unit)
            until { !AutoCaptions.running }
            assertEquals(1, first.imports)
            rule.runOnUiThread {
                AutoCaptions.captions(f.context, clips, second)
                assertTrue(AutoCaptions.running)
                if (!touch) old()
            }
            if (touch) {
                // Both runs show the same phase. Only the identity of the job changed.
                clock.advanceTimeByFrame()
                rule.waitForIdle()
                button.performTouchInput { up() }
            }
            clock.autoAdvance = true
            ui.settle()
            assertTrue("the old button must leave the new job running", AutoCaptions.running)
            if (cancelAgain) ui.tap("asr:cancel")
            secondGate.complete(Unit)
            until { !AutoCaptions.running }
            assertEquals(if (cancelAgain) 0 else 1, second.imports)
            if (cancelAgain) assertEquals(Str.t(R.string.transcribe_canceled), AutoCaptions.message)
        } finally {
            clock.autoAdvance = true
            firstGate.complete(Unit)
            secondGate.complete(Unit)
        }
    }

    @Test fun previousSpeechCancelCannotStopNextJobBeforeRecomposition() = cancelBetweenRuns(false)
    @Test fun previousSpeechCancelCannotCrossRunsUnderTheFinger() = cancelBetweenRuns(true)
    @Test fun previousSpeechCancelDoesNotPreventFreshCancel() = cancelBetweenRuns(true, cancelAgain = true)

    @Test fun acceptedAutoTrackKeepsTheRequestedAudioAfterDismissal() {
        val desk = K75ControllerDesk(f)
        try {
            readyToGenerate()
            assertTrue(f.seq.audio[0].clips.isNotEmpty())
            assertTrue(f.seq.audio[1].clips.isEmpty())
            desk.after("captions.newTrack") { _, project ->
                // If the wrong source is used, stop before recognition with a distinct error.
                val tracks = project.getJSONObject("sequence").getJSONArray("captionTracks")
                tracks.getJSONObject(tracks.length() - 1).put("locked", true)
            }
            val open = androidx.compose.runtime.mutableStateOf(true)
            ui.show {
                if (open.value) CaptionsPartContent(f.state, f.controller, CaptionsPart.SPEECH, {}, {})
            }
            ui.tap("asr:track1")
            val selectFirst = action("asr:track0")
            ui.tap("asr:start")
            val confirm = action("asr:newTrack")
            rule.runOnIdle {
                confirm()
                assertTrue(f.controller.creatingAutoTrack)
                selectFirst()
                open.value = false
            }
            rule.waitForIdle()
            assertTrue(f.engine.calls("captions.newTrack").isEmpty())
            ui.settle()
            assertEquals(1, f.engine.calls("captions.newTrack").size)
            assertEquals(Str.t(R.string.transcribe_no_audio, 2), AutoCaptions.message)
            assertFalse(AutoCaptions.running)
        } finally {
            desk.close()
        }
    }

    @Test fun staleAutoStartAfterModelSwitchCannotOfferReplacement() {
        readyToGenerate()
        speech()
        val change = action("asr:text1")
        val start = action("asr:start")
        ui.change {
            change()
            assertFalse(SpeechModels.ready(f.context, choice().model))
            start()
            assertFalse(AutoCaptions.running)
        }
        assertTrue(ui.has("asr:download"))
        assertFalse(ui.has("asr:replace"))
        assertTrue(f.engine.calls("captions.newTrack").isEmpty())
        ui.tap("asr:text0")
        ui.tap("asr:start")
        assertTrue(ui.has("asr:replace"))
    }

    @Test fun staleAutoDownloadCannotFetchThePreviousModel() {
        AutoCaptionChoice("sv").save(f.context)
        f.openFilm()
        speech()
        val previous = choice().model
        val change = action("asr:text1")
        val download = action("asr:download")
        ui.change {
            change()
            assertTrue(previous != choice().model)
            try {
                download()
                assertFalse(AutoCaptions.downloading)
            } finally {
                // Even on the unpatched version, cancel before Main dispatches the download.
                AutoCaptions.cancel()
            }
        }
        assertTrue(ui.has("asr:download"))
    }

    @Test fun staleAutoStartCannotStartOnAnEmptyCaptionTrack() {
        readyToGenerate()
        f.state.captions.map { it.id }.forEach { id -> f.run { deleteCaption(id) } }
        assertTrue(f.state.captions.isEmpty())
        assertEquals(0, f.controller.captionTracks.single().count)
        speech()
        ui.tap("asr:track1")
        val change = action("asr:text1")
        val start = action("asr:start")
        ui.change { change(); start() }
        assertTrue(ui.has("asr:download"))
        assertNull(AutoCaptions.message)
        ui.tap("asr:text0")
        ui.tap("asr:start")
        assertEquals(Str.t(R.string.transcribe_no_audio, 2), AutoCaptions.message)
    }
}
