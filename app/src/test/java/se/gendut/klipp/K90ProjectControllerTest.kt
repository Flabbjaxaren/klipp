package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CaptionReplace
import se.gendut.klipp.engine.KfEase
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.Reframe
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechSource
import se.gendut.klipp.engine.secToTicks
import java.io.File
import java.io.IOException

/** Results that come back late, refused edits and a project without a timeline: what the controller keeps, and says. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K90ProjectControllerTest {
    @get:Rule val fx = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk

    @Before fun setUp() { desk = K75ControllerDesk(fx) }
    @After fun tearDown() = desk.close()

    private fun said() = fx.messages.toList().also { fx.messages.clear() }
    private fun ticks(id: Long, key: String) = fx.clip(id).kf[key].orEmpty().map { it.mt }

    @Test fun refusedSecondScaleRollsBackTheFirstAndAllowsAFreshRefit() {
        desk.openFilm()
        org.robolectric.util.ReflectionHelpers.setField(fx.controller, "pictureSizes",
            se.gendut.klipp.engine.PictureSizes { 720 to 720 })
        val fit = se.gendut.klipp.engine.ProjectFit
        fit.fill = true
        fx.engine.refuse("effects.setParam", "bad scale") {
            it.optString("param") == "scale" && it.getLong("clip") == 101L
        }
        fx.refused(Str.t(R.string.projectcontroller_change_failed, "bad scale")) {
            refitToFrame(true, false)
        }
        assertFalse(fit.fill)
        assertEquals(listOf(100L, 101L), fx.engine.calls("effects.setParam")
            .filter { it.optString("param") == "scale" }.map { it.getLong("clip") })
        fx.engine.accept()
        fit.fill = true
        fx.oneStep { refitToFrame(true, false) }
        assertTrue(fit.fill)
        for (id in listOf(100L, 101L)) assertEquals(100.0 * 1280 / 720, fx.clip(id).scale, 1e-6)
    }

    // ---------------------------------------------------------------- transcripts

    @Test fun aTranscriptIsStoredOnlyForTheFileItWasHeardIn() {
        desk.openFilm()
        fx.engine.answer("transcript.set") { JSONObject() }
        fx.engine.answer("transcript.delete") { JSONObject() }
        val words = listOf(SpeechLine(1.0, 0.5, "Hej"), SpeechLine(1.0, 1.5, "då"))
        val old = fx.controller.projectEpoch - 1
        assertFalse(fx.call { setTranscript(1, "sv", words, epoch = old) })
        assertFalse(fx.call { setTranscript(1, "sv", words, file = desk.uri("forest.mp4")) })
        assertFalse(fx.call { deleteTranscript(1, epoch = old) })
        assertEquals(0, fx.engine.calls("transcript.set").size + fx.engine.calls("transcript.delete").size)
        assertEquals(0, fx.controller.transcriptRevision)
        assertTrue(fx.call { setTranscript(1, "sv", words, epoch = projectEpoch, file = desk.uri("beach.mp4"), sound = SpeechSource(1, 2, listOf(1))) })
        val p = fx.engine.calls("transcript.set").single()
        assertEquals(listOf<Any>(1L, 2, "[1]"), listOf(p.getLong("item"), p.getInt("stream"), p.getJSONArray("channels").toString()))
        val sent = K75ControllerDesk.objs(p.getJSONObject("transcript").getJSONArray("words"))
        assertEquals("a word never ends before it starts", listOf(secToTicks(1.0), secToTicks(1.5)), sent.map { it.getLong("end") })
        assertEquals(1, fx.controller.transcriptRevision)
        fx.call { deleteTranscript(1) }
        assertEquals(2, fx.controller.transcriptRevision)
        fx.engine.refuse("transcript.delete", "busy"); fx.engine.refuse("transcript.set", "disk full")
        fx.call { deleteTranscript(1) }
        assertEquals("nothing went, nothing is read again", 2, fx.controller.transcriptRevision)
        fx.call { setTranscript(1, "sv", words) }
        assertEquals(listOf("disk full"), said())
    }

    @Test fun wordsAreReadWithWhereTheyAreHeard() {
        desk.openFilm()
        val w = JSONObject().put("text", "Hej").put("start", secToTicks(0.5)).put("end", secToTicks(1.0))
        for (id in listOf("transcript.inspect", "klipp.transcriptOf")) fx.engine.answer(id) { JSONObject().put("words", JSONArray().put(JSONObject(w.toString())
            .put("clip", 110).put("index", 4).put("item", 1).put("trackId", 20).put("channels", JSONArray().put(1)).put("reversed", true))) }
        val word = fx.call { transcriptWords() }.single()
        assertEquals(110L to 4, word.key)
        assertEquals(ProjectController.SourceKey(20, 1, 0, listOf(1)), word.source)
        assertEquals(0.75, word.mid, 1e-9)
        assertTrue(word.reversed)
        assertEquals(listOf(SpeechLine(0.5, 1.0, "Hej")), fx.call { mediaWords(1) })
        for (id in listOf("transcript.inspect", "klipp.transcriptOf")) fx.engine.answer(id) { JSONObject() }
        assertTrue(fx.call { transcriptWords() }.isEmpty() && fx.call { mediaWords(1) }.isEmpty())
        for (id in listOf("transcript.inspect", "klipp.transcriptOf")) fx.engine.refuse(id, "none")
        assertTrue(fx.call { transcriptWords() }.isEmpty() && fx.call { mediaWords(1) }.isEmpty())
        // which tracks the view leaves out is this opening's choice
        fx.run { showTranscriptTrack(20, false); showTranscriptTrack(21, false); showTranscriptTrack(21, true) }
        assertEquals(setOf(20L), fx.controller.hiddenTranscriptTracks)
        fx.write("two", "Andra")
        fx.run { openProject("two") }
        assertEquals(emptySet<Long>(), fx.controller.hiddenTranscriptTracks)
    }

    private fun openShortVideo(linked: Boolean) {
        desk.openFilm { c ->
            val video = K75ControllerDesk.clips(c, "video", 0).getJSONObject(0)
            video.put("duration", 0.01)
            if (!linked) video.put("link", JSONObject.NULL)
        }
    }

    @Test fun openingKeepsAShortVideoLinkedToLongAudioWithoutUndo() {
        openShortVideo(linked = true)
        assertTrue(fx.clip(100).duration < 0.02)
        assertTrue(fx.clip(110).duration > 0.02)
        assertTrue(fx.clip(100).link != null)
        assertEquals(fx.clip(110).link, fx.clip(100).link)
        assertEquals(0, fx.engine.calls("edit.clear").size)
        assertEquals(0, fx.steps)
    }

    @Test fun openingCleansAnUnlinkedShortVideoWithOneUndoStep() {
        openShortVideo(linked = false)
        assertFalse(fx.has(100))
        assertTrue(fx.has(110))
        assertEquals(1, fx.engine.calls("edit.clear").size)
        assertEquals(1, fx.steps)
    }

    private fun openWithOldSliver() {
        fx.engine.answer("transcript.inspect") { JSONObject() }
        desk.openFilm()
        // Opening a project already cleans old slivers. Simulate an earlier edit on the open project.
        desk.answer("test.trim") { _, c ->
            K75ControllerDesk.clips(c, "audio", 0).getJSONObject(1).put("duration", 0.01)
            JSONObject()
        }
        fx.engine.execute("test.trim", "{}")
        fx.call { refresh() }
        assertTrue("fixture has a short clip", fx.has(111) && fx.clip(111).duration < 0.02)
        said()
    }

    @Test fun aRefusedTextCutLeavesEverythingAlone() {
        openWithOldSliver()
        val word = ProjectController.TxWord(0, "Hej", 2.0, 5.0, clip = 111, index = 4)
        val cuts = listOf<Pair<String, ProjectController.() -> Unit>>(
            "transcript.extract" to { extractWords(listOf(word)) },
            "transcript.removeFillers" to { removeFillers() },
            "klipp.removePauses" to { removePauses(0.5, 0.1) },
        )
        for ((cmd, cut) in cuts) {
            fx.state.playhead = 3.5f
            val revision = fx.controller.transcriptRevision
            fx.engine.refuse(cmd, "refused")
            fx.refused("refused", cut)
            assertTrue(cmd, fx.has(111))
            assertEquals(cmd, revision, fx.controller.transcriptRevision)
            assertEquals(cmd, 3.5f, fx.state.playhead, 0f)
            fx.engine.accept()
        }
        assertEquals(0, fx.engine.calls("edit.clear").size)
    }

    @Test fun aBulkCutThatRemovesNothingKeepsOldSlivers() {
        openWithOldSliver()
        for (cmd in listOf("transcript.removeFillers", "klipp.removePauses"))
            fx.engine.answer(cmd) { JSONObject().put("removed", 0) }
        fx.run { removeFillers() }
        fx.run { removePauses(0.5, 0.1) }
        assertTrue(fx.has(111))
        assertEquals(0, fx.engine.calls("edit.clear").size)
        val nothing = Str.t(R.string.projectcontroller_nothing_removed)
        assertEquals(listOf(nothing, nothing), said())
    }

    private fun cutShortens(cmd: String, kind: String, index: Int, unlink: Boolean = false) {
        fx.engine.answer("transcript.inspect") { JSONObject() }
        desk.answer(cmd) { _, c ->
            val clip = K75ControllerDesk.clips(c, kind, 0).getJSONObject(index).put("duration", 0.01)
            if (unlink) clip.put("link", JSONObject.NULL)
            fx.engine.snapshotError = null
            JSONObject().put("removed", 1).put("seconds", 1.0)
        }
    }

    @Test fun aSliverLinkedToALongClipStays() {
        desk.openFilm()
        cutShortens("transcript.removeFillers", "video", 0)
        fx.run { removeFillers() }
        assertEquals(0, fx.engine.calls("edit.clear").size)
        assertTrue(fx.has(100))
        assertTrue(fx.has(110))
    }

    @Test fun anUnlinkedSliverGoesAlone() {
        openWithOldSliver()
        cutShortens("klipp.removePauses", "video", 0, unlink = true)
        fx.oneStep { removePauses(0.5, 0.1) }
        assertFalse(fx.has(100))
        assertTrue(fx.has(110))
        assertTrue(fx.has(111))
    }

    @Test fun anOldSliverProtectsItsLinkedPartner() {
        openWithOldSliver()
        cutShortens("transcript.extract", "video", 1)
        fx.run { extractWords(listOf(ProjectController.TxWord(0, "Hej", 2.0, 5.0, clip = 111, index = 4))) }
        assertEquals(0, fx.engine.calls("edit.clear").size)
        assertTrue(fx.has(101))
        assertTrue(fx.has(111))
    }

    @Test fun aFailedReadBeforeTheCutSkipsTheSweep() {
        desk.openFilm()
        cutShortens("transcript.removeFillers", "video", 0, unlink = true)
        fx.engine.snapshotError = "fail"
        fx.run { removeFillers() }
        assertEquals(0, fx.engine.calls("edit.clear").size)
        assertTrue(fx.has(100))
    }

    @Test fun withLinkedSelectionOffOnlyTheShortClipGoes() {
        desk.openFilm { it.put("linkedSelection", false) }
        cutShortens("transcript.removeFillers", "video", 0)
        fx.oneStep { removeFillers() }
        assertEquals("[100]", fx.engine.calls("edit.clear").single().getJSONArray("clips").toString())
        assertFalse(fx.has(100))
        assertTrue(fx.has(110))
    }

    @Test fun aTextCutTakesItsSliversWithIt() {
        desk.openFilm()
        // the engine leaves a hundredth of a second of the second clip and its sound
        fun cut(answer: JSONObject) = { _: JSONObject, c: JSONObject ->
            for (kind in listOf("video", "audio")) K75ControllerDesk.clips(c, kind, 0).getJSONObject(1).put("duration", 0.01)
            answer
        }
        val word = ProjectController.TxWord(0, "Hej", 2.0, 5.0, clip = 111, index = 4)
        desk.answer("transcript.extract", cut(JSONObject()))
        fx.engine.refuse("transcript.extract", "the word is gone")
        fx.refused("the word is gone") { extractWords(listOf(word)) }
        fx.engine.accept()
        fx.run { extractWords(emptyList()) }
        assertEquals(1, fx.engine.calls("transcript.extract").size)
        fx.oneStep { extractWords(listOf(word)) }
        assertFalse(fx.has(101) || fx.has(111))
        assertEquals("""[{"clip":111,"index":4}]""", fx.engine.calls("transcript.extract").last().getJSONArray("words").toString())
        fx.run { undo(); clearRedo() }
        said()
        desk.answer("klipp.removePauses", cut(JSONObject().put("removed", 2).put("seconds", 1.5)))
        fx.run { removePauses(0.5, 0.1, listOf(20)) }
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_parts_removed, 2, 2, 1.5)), said())
        assertFalse(fx.has(101) || fx.has(111))
        assertEquals("[20]", fx.engine.calls("klipp.removePauses").single().getJSONArray("tracks").toString())
        fx.engine.answer("klipp.removePauses") { JSONObject() }
        fx.run { removePauses(0.5, 0.1) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_nothing_removed)), said())
        assertFalse("every track", fx.engine.calls("klipp.removePauses").last().has("tracks"))
    }

    // ---------------------------------------------------------------- captions made meanwhile

    /** One line, "New line", on the track asked for or on a new one (900). */
    private fun importsOneLine() = desk.answer("captions.import") { p, c ->
        val q = c.getJSONObject("sequence")
        val track = if (p.has("target")) p.getLong("target") else 900L.also { q.getJSONArray("captionTracks").put(JSONObject().put("id", it).put("name", p.getString("name")).put("enabled", true)) }
        val left = K75ControllerDesk.objs(q.getJSONArray("captions")).filter { it.getLong("track") != track }
        q.put("captions", JSONArray(left).put(JSONObject().put("id", 901).put("start", 0.0).put("duration", 1.0).put("text", "New line").put("track", track)))
        JSONObject().put("track", track).put("captions", 1)
    }

    @Test fun autoCaptionsReplaceOnlyWhatWasConfirmed() {
        desk.openFilm()
        importsOneLine()
        val f = File(fx.context.cacheDir, "auto.srt")
        val stale = CaptionReplace.asConfirmed(fx.seq, 40)!!
        fx.run { setCaptionText(401, "Edited meanwhile") }
        val target = CaptionReplace.asConfirmed(fx.seq, 40)!!
        val before = fx.seq
        assertNull(fx.call { importCaptionFile(f, "Auto", expectedRevision = revision - 1) })
        assertNull(fx.call { importCaptionFile(f, "Auto", epoch = projectEpoch - 1) })
        assertNull("a line was edited since", fx.call { importCaptionFile(f, "Auto", target = stale) })
        fx.state.selectedCaption = 400L; fx.state.editingCaption = true
        assertThrows(CaptionReplace.BeingEdited::class.java) { fx.call { importCaptionFile(f, "Auto", target = target) } }
        assertEquals(0, fx.engine.calls("captions.import").size)
        fx.state.editingCaption = false
        fx.engine.answer("captions.import") { JSONObject().put("track", 41) }
        assertThrows(IllegalStateException::class.java) { fx.call { importCaptionFile(f, "Auto", target = target) } }
        assertNull("the track is free again", fx.state.captionWrite.importing)
        assertEquals(before, fx.seq)
        importsOneLine()
        val had = fx.steps
        val words = listOf(SpeechLine(0.1, 0.4, "New"), SpeechLine(0.5, 0.9, "line"))
        assertEquals(40L, fx.call { importCaptionFile(f, "Auto", projectEpoch, target, words, revision) })
        assertEquals(had + 1, fx.steps)
        val line = fx.seq.captions.single()
        assertEquals("New line", line.text)
        assertEquals("marked by its own words", listOf(0.1, 0.5), fx.seq.wordsFor(line).map { it.start })
        assertNull(fx.state.captionWrite.importing)
    }

    @Test fun aTemporaryReadFailureDoesNotReimportOrLoseSpokenWordStarts() {
        desk.openFilm()
        importsOneLine()
        val words = listOf(SpeechLine(0.1, 0.4, "New"), SpeechLine(0.5, 0.9, "line"))
        fx.engine.snapshotFailures = 1
        val f = File(fx.context.cacheDir, "auto.srt")
        assertEquals(900L, fx.call { importCaptionFile(f, "Auto", captionWords = words) })
        assertEquals(1, fx.engine.calls("captions.import").size)
        val line = fx.seq.captions.single { it.track == 900L }
        assertEquals(listOf(0.1, 0.5), fx.seq.captionWords.starts(line))
    }

    @Test fun cancellationDuringWordReadPropagatesAndReleasesTheTrack() {
        desk.openFilm()
        importsOneLine()
        val target = CaptionReplace.asConfirmed(fx.seq, 40)!!
        val f = File(fx.context.cacheDir, "auto.srt")
        val words = listOf(SpeechLine(0.1, 0.4, "New"), SpeechLine(0.5, 0.9, "line"))
        var reads = 0
        fx.engine.beforeSnapshot = {
            if (++reads == 1) throw kotlinx.coroutines.CancellationException("cancelled")
        }
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            fx.call { importCaptionFile(f, "Auto", target = target, captionWords = words) }
        }
        fx.engine.beforeSnapshot = null
        assertEquals("cancelled read and finally refresh", 2, reads)
        assertEquals(1, fx.engine.calls("captions.import").size)
        assertNull(fx.state.captionWrite.importing)
        assertEquals("New line", fx.seq.captions.single().text)
    }

    @Test fun repeatedWordReadFailureDoesNotImportTwice() {
        desk.openFilm()
        importsOneLine()
        val words = listOf(SpeechLine(0.1, 0.4, "New"), SpeechLine(0.5, 0.9, "line"))
        fx.engine.snapshotFailures = 2
        val f = File(fx.context.cacheDir, "auto.srt")
        assertEquals(900L, fx.call { importCaptionFile(f, "Auto", captionWords = words) })
        assertEquals(1, fx.engine.calls("captions.import").size)
        val line = fx.seq.captions.single { it.track == 900L }
        assertEquals("New line", line.text)
        assertNull(fx.seq.captionWords.starts(line))
    }

    @Test fun captionsWaitForATimelineThatCanBeRead() {
        desk.openFilm()
        importsOneLine()
        fx.engine.snapshotError = "busy"
        fx.call { refresh() }
        assertEquals(listOf(Str.t(R.string.projectcontroller_read_project_failed, "busy")), said())
        val f = File(fx.context.cacheDir, "auto.srt")
        assertThrows(IOException::class.java) { fx.call { importCaptionFile(f, "Auto") } }
        assertEquals(0, fx.engine.calls("captions.import").size)
        fx.engine.snapshotError = null
        assertEquals(900L, fx.call { importCaptionFile(f, "Auto") })
        assertEquals(3, fx.state.captions.size)
    }

    @Test fun aPickedCaptionFileKeepsItsNameAndKind() {
        desk.openFilm()
        importsOneLine()
        val made = ArrayList<Long>()
        fx.controller.onCaptionsImported = { made += it }
        fx.run { importCaptionsFrom(desk.uri("gone.srt")) }
        assertTrue(said().single().startsWith(Str.t(R.string.projectcontroller_captions_read_failed, "")))
        assertEquals(0, fx.steps)
        fx.run { importCaptionsFrom(desk.put("Lines.VTT")) }
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_captions_imported, 1, 1)), said())
        assertEquals(listOf(900L), made)
        val p = fx.engine.calls("captions.import").single()
        assertEquals("Lines", p.getString("name"))
        assertTrue(p.getString("path").endsWith(".vtt"))
    }

    // ---------------------------------------------------------------- picture and transitions

    @Test fun aReframeLandsOnlyOnTheClipItWasMadeFor() {
        desk.openFilm()
        fun plan(x: Double) = Reframe.Plan(150.0, listOf(Triple(0.0, x, 360.0), Triple(1.0, x + 100, 360.0)))
        val was = fx.clip(100)
        assertFalse(fx.call { applyReframe(100, plan(600.0), epoch = projectEpoch - 1) })
        assertFalse(fx.call { applyReframe(999, plan(600.0)) })
        assertFalse("moved", fx.call { applyReframe(100, plan(600.0), expect = was.copy(start = 1.0)) })
        assertFalse("another file", fx.call { applyReframe(100, plan(600.0), expect = was, file = sourceFileOf(2)) })
        assertEquals(was, fx.clip(100))
        fx.run { applyZoomPreset(100, true) }
        assertTrue(fx.call { applyReframe(100, plan(600.0), epoch = projectEpoch, expect = fx.clip(100), file = sourceFileOf(1)) })
        fun path() = fx.clip(100).kf.getValue(KfKeys.POSITION).map { it.v[0] }
        assertEquals(150.0, fx.clip(100).scale, 0.0)
        assertFalse("the zoom is gone", KfKeys.SCALE in fx.clip(100).kf)
        assertEquals(listOf(600.0, 700.0), path())
        assertTrue(fx.call { applyReframe(100, plan(300.0)) })
        assertEquals("none of the first path stays", listOf(300.0, 400.0), path())
        assertEquals(3, fx.steps)
        fx.run { undo() }
        assertEquals(listOf(600.0, 700.0), path())
        fx.run { undo() }
        assertEquals(2, ticks(100, KfKeys.SCALE).size)
    }

    @Test fun aSliverIsClosedUnderATransition() {
        val gap = 1.0 / 64 // (less than half a frame, exact in ticks and in a double)
        desk.openFilm { c -> for (kind in listOf("video", "audio")) K75ControllerDesk.clips(c, kind, 0).getJSONObject(1).put("start", 2 + gap) }
        // the left clip plays on over it, or the right one starts earlier, or it moves up with its sound
        for ((refused, want) in listOf(emptySet<String>() to listOf(2 + gap, 2 + gap, 2 + gap), setOf("out") to listOf(2.0, 2.0, 2 + gap), setOf("out", "in") to listOf(2.0, 2.0, 2.0))) {
            fx.engine.refuse("timeline.trim", "no footage") { it.getString("edge") in refused }
            fx.oneStep { setTransition(101, true, 0.4f) }
            val x = fx.seq.video[0].transitions.single()
            assertEquals("between the clips, not from black", 100L to 101L, x.from to x.to)
            assertEquals("$refused", want, listOf(fx.clip(100).duration, fx.clip(101).start, fx.clip(111).start))
            fx.engine.accept()
            fx.run { undo(); clearRedo() }
        }
        assertEquals(emptyList<String>(), said())
        fx.engine.refuse("klipp.fadeAtCut", "too short")
        fx.refused(Str.t(R.string.projectcontroller_fade_failed, "too short")) { setTransition(101, true, 0.4f) }
        fx.engine.refuse("sequence.applyVideoTransition", "too short")
        fx.refused(Str.t(R.string.projectcontroller_transition_failed, "too short")) { addCutTransition(101, "cross_dissolve", 0.4f) }
        fx.engine.accept()
        val added = ArrayList<Long>()
        fx.oneStep { addCutTransition(101, "cross_dissolve", 0.4f) { added += it } }
        assertEquals(added.single(), fx.seq.video[0].transitions.single().id)
        assertEquals(2 + gap, fx.clip(100).duration, 0.0)
    }

    @Test fun aRefusedEditIsSaidAndChangesNothing() {
        desk.openFilm()
        fx.run { applyZoomPreset(100, true); clearRedo() }
        val scale = KfKeys.SCALE
        val (a, b) = ticks(100, scale)
        fun no(command: String, edit: ProjectController.() -> Unit) {
            fx.engine.refuse(command, "no: $command")
            fx.refused("no: $command", edit)
            fx.engine.accept()
        }
        no("effects.setInterpolation") { setInterpolation(100, scale, a, "hold") }
        no("effects.setInterpolation") { setEase(100, scale, a, KfEase.HOLD) }
        no("effects.setInterpolation") { setEases(100, scale, listOf(b, b), KfEase.LINEAR) }
        no("effects.setKeyframe") { setInfluence(100, scale, a, 0.5, null, null) }
        no("effects.setKeyframe") { setKeyframeValue(100, scale, a, listOf(50.0)) }
        no("effects.setKeyframe") { editKeyframes(100, scale, listOf(KfEdit(a, listOf(50.0)))) }
        no("effects.moveKeyframe") { editKeyframes(100, scale, listOf(KfEdit(a, null, 1f))) }
        no("effects.moveKeyframe") { moveKeyframe(100, scale, a, 1f) }
        no("effects.moveKeyframe") { moveLevelKey(110, a, 1f, -3.0) }
        no("effects.deleteKeyframe") { deleteKeyframe(100, scale, a) }
        no("effects.deleteKeyframe") { deleteKeyframes(100, scale, listOf(a, a)) }
        no("effects.deleteKeyframe") { toggleKeyframe(100, scale, 0f) }
        no("effects.deleteKeyframe") { deleteLevelKey(110, a) }
        no("effects.toggleAnimation") { toggleAnimation(100, scale, 0f) }
        no("effects.setParam") { toggleAnimation(100, KfKeys.ROTATION, 0f) }
        no("effects.setParam") { toggleKeyframe(100, KfKeys.POSITION, 0f) }
        no("effects.setParam") { addLevelKey(110, 0.5f) }
        no("sequence.linkedSelection") { setLinkedSelection(false) }
        no("sequence.removeTransition") { removeTransition(5) }
        no("markers.add") { addMarker(1f) }
        no("mixer.setKeyframe") { toggleTrackKeyframe(0, 1.0, -3.0) }
        no("mixer.setKeyframe") { setTrackKeyframe(0, 1.0, -3.0) }
        no("timeline.setTrack") { setAudioTrack(0, muted = true) }
        no("timeline.setTargeting") { setTarget(ProjectCoverageFilm.V1) }
        no("captions.setTrack") { setCaptionTrackVisible(40, false) }
        no("captions.setTrack") { renameCaptionTrack(40, "Ny") }
        no("captions.newTrack") { newCaptionTrack("Ny") { error("no track was made") } }
        no("captions.merge") { mergeCaptions(400, 401) }
        no("captions.trim") { trimCaption(401, true, 0.4f) }
        no("captions.add") { addCaption(4f, "Ny", 40, 1f) { error("no caption was made") } }
    }

    @Test fun aProjectWithoutATimelineAnswersEverything() {
        fx.write("bare", "Tom") { it.remove("sequence") }
        fx.run { openProject("bare") }
        said()
        val c = fx.controller
        assertFalse(c.portrait || c.captionsVisible || c.hasCaptionTrack)
        assertTrue(c.captionTracks.isEmpty() && c.speechSounds().isEmpty())
        assertNull(c.find(100)); assertNull(c.props(100))
        assertNull(fx.call { largestSource() }); assertNull(fx.call { clipPictureSize(100) })
        assertEquals(Str.t(R.string.projectcontroller_timeline_empty), fx.call { autoDuck(0, -12.0) }.exceptionOrNull()?.message)
        assertEquals(Str.t(R.string.projectcontroller_no_audio), fx.call { measureLoudness() }.exceptionOrNull()?.message)
        assertEquals(listOf(0, 0), listOf(fx.call { removeDucking(0) }.getOrThrow(), fx.call { fadeSoundsAtEnd(listOf(110), 5.0, true) }.getOrThrow()))
        assertEquals(Str.t(R.string.captionfit_empty), c.fitCaptionsToSafeArea(40, "tiktok"))
        assertEquals(emptyList<String>(), said())
        fx.run { exportCaptionsSrt(40); deleteCaptionTracks(listOf(40)) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_captions_srt_none), Str.t(R.string.capfind_changed)), said())
        assertEquals("nothing was made by asking", 0, fx.steps)
        assertNull(c.snapshot.sequence)
    }

    // ---------------------------------------------------------------- a RAW clip's develop

    @Test fun aNewDevelopIsNoStepOfTheUsers() {
        desk.openFilm()
        val beach = desk.uri("beach.mp4"); val full = desk.put("full.mp4")
        val relinks = { fx.engine.calls("media.relink").count { it.getBoolean("force") } }
        val opened = relinks()
        fx.run { McrawStore.relink!!(beach, desk.uri("none.mp4")); McrawStore.relink!!(desk.uri("other.mp4"), full) }
        assertEquals(opened, relinks())
        fx.engine.refuse("media.relink", "not a film")
        fx.run { McrawStore.relink!!(beach, full) }
        assertEquals("refused: the old one stays", beach, fx.controller.originalUriOf(1))
        fx.engine.accept()
        fx.run { renameMedia(1, "Stranden"); McrawStore.relink!!(beach, full) }
        assertEquals(full, fx.controller.originalUriOf(1))
        assertTrue("saved at once", full.toString() in fx.side("film").readText().replace("\\/", "/"))
        fun name() = fx.controller.snapshot.media.first { it.id == 1L }.name
        fx.run { undo() }
        assertEquals("one press goes through it to the user's own step", "beach.mp4", name())
        assertEquals(full, fx.controller.originalUriOf(1))
        fx.run { redo() }
        assertEquals("Stranden", name())
        assertFalse("and back", fx.controller.snapshot.canRedo)
        said()
        fx.run { McrawStore.remove!!(beach, "not in the project"); McrawStore.remove!!(full, "can't be developed") }
        assertEquals(listOf("can't be developed"), said())
        assertFalse(fx.has(100) || fx.has(110))
        assertEquals(listOf(2L), fx.controller.snapshot.media.map { it.id })
        assertNull("gone from the file too", fx.savedStart("film", 100))
    }

    private fun giveUp(u: android.net.Uri) = fx.run { McrawStore.remove!!(u, "kan inte") }

    @Test fun aRefusedClearStopsThePlaceholderRemoval() {
        desk.openFilm()
        val beach = desk.uri("beach.mp4")
        said()
        val deletes = fx.engine.calls("project.delete").size
        fx.engine.refuse("edit.clear", "nej")
        giveUp(beach)
        assertEquals(listOf("nej"), said())
        assertEquals(deletes, fx.engine.calls("project.delete").size)
        assertTrue(fx.has(100) && fx.has(110))
        assertEquals(beach, fx.controller.originalUriOf(1))
    }

    @Test fun aRefusedDeleteBringsThePlaceholderClipsBack() {
        desk.openFilm()
        val beach = desk.uri("beach.mp4")
        said()
        fx.engine.refuse("project.delete", "nej")
        giveUp(beach)
        assertEquals(listOf("nej"), said())
        assertTrue(fx.has(100) && fx.has(110))
        assertTrue(fx.controller.snapshot.media.any { it.id == 1L })
        assertEquals(beach, fx.controller.originalUriOf(1))
        assertFalse(fx.controller.snapshot.canUndo)
        assertFalse(fx.controller.snapshot.canRedo)
    }

    @Test fun placeholderRemovalNeedsAReadableSnapshot() {
        desk.openFilm()
        val beach = desk.uri("beach.mp4")
        val clears = fx.engine.calls("edit.clear").size
        val deletes = fx.engine.calls("project.delete").size
        fx.engine.snapshotError = "busy"
        try {
            fx.call { refresh() }
            said()
            giveUp(beach)
            assertEquals(listOf(Str.t(R.string.projectcontroller_read_project_failed, "busy")), said())
            assertEquals(clears, fx.engine.calls("edit.clear").size)
            assertEquals(deletes, fx.engine.calls("project.delete").size)
            assertEquals(beach, fx.controller.originalUriOf(1))
        } finally {
            fx.engine.snapshotError = null
        }
        giveUp(beach)
        assertEquals(listOf("kan inte"), said())
        assertFalse(fx.has(100) || fx.has(110))
    }

    @Test fun aRemovedPlaceholderLeavesNoUndoStep() {
        desk.openFilm()
        said()
        giveUp(desk.uri("beach.mp4"))
        assertEquals(listOf("kan inte"), said())
        assertEquals(listOf(2L), fx.controller.snapshot.media.map { it.id })
        assertFalse(fx.controller.snapshot.canUndo)
        assertNull(fx.savedStart("film", 100))
    }

    @Test fun aSecondGiveUpDoesNothing() {
        desk.openFilm()
        val beach = desk.uri("beach.mp4")
        giveUp(beach)
        said()
        val deletes = fx.engine.calls("project.delete").size
        giveUp(beach)
        assertEquals(emptyList<String>(), said())
        assertEquals(deletes, fx.engine.calls("project.delete").size)
    }

    @Test fun aRefusedRemovalKeepsTheEarlierUndo() {
        desk.openFilm()
        fx.run { renameMedia(1, "Stranden") }
        fx.engine.refuse("project.delete", "nej")
        giveUp(desk.uri("beach.mp4"))
        fx.engine.accept()
        fx.run { undo() }
        assertEquals("beach.mp4", fx.controller.snapshot.media.first { it.id == 1L }.name)
        assertTrue(fx.has(100) && fx.has(110))
    }

    private fun mediaName(id: Long) = fx.controller.snapshot.media.first { it.id == id }.name

    @Test fun oneFailedReadKeepsTheEarlierRename() {
        desk.openFilm()
        val old = mediaName(2)
        fx.run { renameMedia(2, "Skogen") }
        val clears = fx.engine.calls("history.clear").size
        fx.engine.snapshotFailures = 1
        giveUp(desk.uri("beach.mp4"))
        assertEquals(0, fx.engine.snapshotFailures)
        assertEquals(listOf(2L), fx.controller.snapshot.media.map { it.id })
        assertFalse(fx.has(100) || fx.has(110))
        assertEquals(clears, fx.engine.calls("history.clear").size)
        assertTrue(fx.state.canUndo)
        fx.run { undo() }
        assertEquals(old, mediaName(2))
        assertEquals(desk.uri("beach.mp4"), fx.controller.originalUriOf(1))
    }

    @Test fun twoFailedReadsLeaveTheRemovalVisible() {
        desk.openFilm()
        val old = mediaName(2)
        fx.run { renameMedia(2, "Skogen") }
        val clears = fx.engine.calls("history.clear").size
        fx.engine.snapshotFailures = 2
        giveUp(desk.uri("beach.mp4"))
        assertEquals(0, fx.engine.snapshotFailures)
        assertEquals(listOf(2L), fx.controller.snapshot.media.map { it.id })
        assertEquals(clears, fx.engine.calls("history.clear").size)
        fx.run { undo() }
        assertTrue(fx.has(100) && fx.has(110))
        assertEquals(desk.uri("beach.mp4"), fx.controller.originalUriOf(1))
        assertEquals("Skogen", mediaName(2))
        fx.run { undo() }
        assertEquals(old, mediaName(2))
    }

    @Test fun aRefusedHistoryClearKeepsTheStepsSilent() {
        desk.openFilm()
        val old = mediaName(2)
        said()
        fx.engine.refuse("history.clear", "nej")
        giveUp(desk.uri("beach.mp4"))
        assertEquals(listOf("kan inte"), said())
        assertTrue(fx.engine.labels.isNotEmpty())
        assertFalse(fx.state.canUndo)
        fx.engine.accept()
        fx.run { renameMedia(2, "Skogen") }
        fx.run { undo() }
        assertEquals(old, mediaName(2))
        assertEquals(listOf(2L), fx.controller.snapshot.media.map { it.id })
        assertFalse(fx.state.canUndo)
    }

    @Test fun aSecondGiveUpIsQuietWhenTheSnapshotIsLost() {
        desk.openFilm()
        val beach = desk.uri("beach.mp4")
        giveUp(beach)
        fx.engine.snapshotError = "busy"
        try {
            fx.call { refresh() }
            said()
            giveUp(beach)
            assertEquals(emptyList<String>(), said())
        } finally {
            fx.engine.snapshotError = null
        }
    }

    @Test fun aFailedReadAfterDevelopDoesNotExposeTheRelink() {
        desk.openFilm()
        val full = desk.put("full.mp4")
        desk.onLink = { fx.engine.snapshotFailures = 1 }
        fx.run { McrawStore.relink!!(desk.uri("beach.mp4"), full) }
        assertEquals(0, fx.engine.snapshotFailures)
        assertEquals(full, fx.controller.originalUriOf(1))
        assertTrue(fx.controller.snapshot.undoIds.isEmpty())
        assertFalse(fx.state.canUndo)
        assertTrue(fx.has(100) && fx.has(110))
    }

    @Test fun aFailedReadAfterDevelopKeepsThePreviousEditReachableInOnePress() {
        desk.openFilm()
        val full = desk.put("full.mp4")
        val old = mediaName(2)
        fx.run { renameMedia(2, "Skogen") }
        desk.onLink = { fx.engine.snapshotFailures = 1 }
        fx.run { McrawStore.relink!!(desk.uri("beach.mp4"), full) }
        assertEquals(full, fx.controller.originalUriOf(1))
        assertEquals("Skogen", mediaName(2))
        assertTrue(fx.state.canUndo)
        fx.run { undo() }
        assertEquals(old, mediaName(2))
        fx.run { redo() }
        assertEquals("Skogen", mediaName(2))
        assertEquals(full, fx.controller.originalUriOf(1))
    }

    // ---------------------------------------------------------------- slivers
    private val sliverGap = 1.0 / 64
    private val moves get() = fx.engine.calls("timeline.move").size

    private fun openSliver(edit: (JSONObject) -> Unit = {}) {
        desk.openFilm { c ->
            for (kind in listOf("video", "audio")) K75ControllerDesk.clips(c, kind, 0).getJSONObject(1).put("start", 2 + sliverGap)
            edit(c)
        }
        fx.engine.refuse("timeline.trim", "no footage")
    }

    private fun starts() = listOf(fx.clip(101).start, fx.clip(111).start)
    private fun incoming() = fx.seq.video[0].transitions.single { it.to == 101L }

    private fun assertFadeWithoutMove() {
        fx.oneStep { setTransition(101, true, 0.4f) }
        assertEquals(0, moves)
        assertEquals(listOf(2 + sliverGap, 2 + sliverGap), starts())
        assertEquals(null to 101L, incoming().from to incoming().to)
        assertEquals(emptyList<String>(), said())
    }

    private fun assertMovedAndCrossed(id: Long, edgeIn: Boolean, audioStart: Double = 2.0) {
        fx.oneStep { setTransition(id, edgeIn, 0.4f) }
        assertEquals(1, moves)
        assertEquals(listOf(2.0, audioStart), starts())
        assertEquals(100L to 101L, incoming().from to incoming().to)
        assertEquals(emptyList<String>(), said())
    }

    @Test fun aLockedSoundTrackKeepsTheSliver() {
        openSliver { K75ControllerDesk.track(it, "audio", 0).put("locked", true) }
        assertFadeWithoutMove()
    }

    @Test fun anOutgoingSoundTransitionKeepsTheSliver() {
        openSliver { c ->
            val a = K75ControllerDesk.clips(c, "audio", 0).getJSONObject(1)
            val end = a.getDouble("start") + a.getDouble("duration")
            val x = K75ControllerDesk.transition(900, "constant_power", 111, 0, end - 0.4, 0.4).put("to", JSONObject.NULL)
            K75ControllerDesk.track(c, "audio", 0).put("transitions", JSONArray().put(x))
        }
        assertFadeWithoutMove()
    }

    @Test fun earlierSoundTooCloseKeepsTheSliver() {
        openSliver { K75ControllerDesk.clips(it, "audio", 0).getJSONObject(0).put("duration", 2 + sliverGap / 2) }
        assertFadeWithoutMove()
    }

    @Test fun anOutgoingPictureTransitionKeepsTheSliver() {
        openSliver { c ->
            val v = K75ControllerDesk.clips(c, "video", 0).getJSONObject(1)
            val end = v.getDouble("start") + v.getDouble("duration")
            val x = K75ControllerDesk.transition(900, "cross_dissolve", 101, 0, end - 0.4, 0.4).put("to", JSONObject.NULL)
            K75ControllerDesk.track(c, "video", 0).put("transitions", JSONArray().put(x))
        }
        assertFadeWithoutMove()
    }

    @Test fun exactlyEnoughRoomForTheSoundLetsItMove() {
        openSliver { K75ControllerDesk.clips(it, "audio", 0).getJSONObject(0).put("start", 0.0).put("duration", 2.0) }
        assertMovedAndCrossed(101, true)
    }

    @Test fun anUnlinkedRightClipMovesAlone() {
        openSliver { c ->
            for (kind in listOf("video", "audio")) K75ControllerDesk.clips(c, kind, 0).getJSONObject(1).put("link", JSONObject.NULL)
        }
        assertMovedAndCrossed(101, true, audioStart = 2 + sliverGap)
    }

    @Test fun aTransitionFromTheLeftClipsOutEdgeClosesTheSliver() {
        openSliver()
        assertMovedAndCrossed(100, false)
    }

    @Test fun aRefusedFadeRollsTheMoveBack() {
        openSliver()
        fx.engine.refuse("klipp.fadeAtCut", "too short")
        fx.refused(Str.t(R.string.projectcontroller_fade_failed, "too short")) { setTransition(101, true, 0.4f) }
        assertEquals(1, moves)
        assertEquals(listOf(2 + sliverGap, 2 + sliverGap), starts())
        assertEquals(0, fx.seq.video[0].transitions.size)
    }

    private val clipDelete = "edit.rippleDelete"

    private fun keepsRename(failures: Int, after: Boolean) {
        desk.openFilm()
        fx.run { renameMedia(2, "Skogen") }
        fx.engine.refuse("captions.delete", "nej") {
            if (after) fx.engine.snapshotFailures = failures
            true
        }
        if (!after) fx.engine.snapshotFailures = failures
        fx.run { removeWithCaptions(listOf(100, 110), listOf(400), true) }
        assertEquals(0, fx.engine.snapshotFailures)
        assertEquals(if (!after && failures == 2) 0 else 1, fx.engine.calls("captions.delete").size)
        assertTrue(fx.state.captions.any { it.id == 400L })
        assertEquals(0, fx.engine.calls("edit.undo").size)
        assertEquals("Skogen", mediaName(2))
        assertTrue(fx.has(100) && fx.has(110))
    }

    @Test fun oneFailedReadBeforeKeepsRename() = keepsRename(1, after = false)

    @Test fun twoFailedReadsBeforeKeepRename() = keepsRename(2, after = false)

    @Test fun oneFailedReadAfterKeepsRename() = keepsRename(1, after = true)

    @Test fun twoFailedReadsAfterKeepRename() = keepsRename(2, after = true)

    private fun partialRefusal(failures: Int, refuseUndo: Boolean = false) {
        desk.openFilm()
        fx.run { renameMedia(2, "Skogen") }
        if (refuseUndo) fx.engine.refuse("edit.undo", "nej")
        fx.engine.refuse(clipDelete, "nej") {
            fx.engine.snapshotFailures = failures
            true
        }
        fx.run { removeWithCaptions(listOf(100, 110), listOf(400), true) }
        assertEquals(0, fx.engine.snapshotFailures)
        assertEquals("Skogen", mediaName(2))
        assertTrue(fx.has(100) && fx.has(110))
    }

    @Test fun partialRefusalRollsBackAfterOneFailedRead() {
        partialRefusal(1)
        assertTrue(fx.state.captions.any { it.id == 400L })
        assertEquals(1, fx.engine.calls("edit.undo").size)
        assertEquals(1, fx.engine.calls("klipp.clearRedo").size)
    }

    @Test fun partialRefusalWithUnknownTopDoesNotUndo() {
        partialRefusal(2)
        assertEquals(0, fx.engine.calls("edit.undo").size)
        assertEquals(0, fx.engine.calls("klipp.clearRedo").size)
    }

    @Test fun refusedUndoKeepsRedo() {
        partialRefusal(0, refuseUndo = true)
        assertEquals(1, fx.engine.calls("edit.undo").size)
        assertEquals(0, fx.engine.calls("klipp.clearRedo").size)
    }

    @Test fun aReadableEmptyStackAllowsARealRollback() {
        desk.openFilm()
        assertTrue(fx.controller.snapshot.undoIds.isEmpty())
        fx.engine.refuse("edit.rippleDelete", "nej")
        fx.run { removeWithCaptions(listOf(100, 110), listOf(400), true) }
        assertTrue(fx.state.captions.any { it.id == 400L })
        assertEquals(1, fx.engine.calls("edit.undo").size)
        assertTrue(fx.controller.snapshot.undoIds.isEmpty())
        assertFalse(fx.controller.snapshot.canRedo)
    }
}
