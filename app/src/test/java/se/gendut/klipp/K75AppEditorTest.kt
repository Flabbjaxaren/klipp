package se.gendut.klipp

import android.app.Activity
import android.content.Intent
import android.net.Uri
import java.io.File
import org.json.JSONObject
import org.robolectric.Shadows.shadowOf
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.ProRes

/** The editor's screen over the real controller: what a press asks for is in the project, and its answer on the screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class K75AppEditorTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val film = ProjectCoverageFixture()
    @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }

    private fun open() {
        film.openFilm()
        app.show(film.state)
        assertEquals("Filmen", film.controller.currentName)
    }

    private fun pickCaptions(): Int {
        rule.runOnUiThread { film.controller.importCaptions() }
        return shadowOf(rule.activity).nextStartedActivityForResult.requestCode
    }

    private fun pickerAnswer(code: Int, ok: Boolean = true) {
        val file = File.createTempFile("test", ".srt", rule.activity.cacheDir)
        file.writeText("1\n00:00:00,000 --> 00:00:01,000\nHej\n")
        rule.runOnUiThread {
            rule.activity.activityResultRegistry.dispatchResult(
                code,
                if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                if (ok) Intent().setData(Uri.fromFile(file)) else null,
            )
        }
        app.settle()
    }

    private fun setupPicker() {
        open()
        film.engine.answer("captions.import") { JSONObject().put("captions", 1) }
    }

    private fun imports() = film.engine.calls("captions.import").size

    @Test fun captionPicker_cancelThenReopenImports() {
        setupPicker()
        pickerAnswer(pickCaptions(), ok = false)
        assertFalse(Str.t(R.string.projectcontroller_import_elsewhere) in app.said)
        assertEquals(0, imports())
        pickerAnswer(pickCaptions())
        assertEquals(1, imports())
    }

    @Test fun captionPicker_duplicateStartIsIgnored() {
        setupPicker()
        val code = pickCaptions()
        rule.runOnUiThread { film.controller.importCaptions() }
        assertNull(shadowOf(rule.activity).nextStartedActivityForResult)
        pickerAnswer(code)
        assertEquals(1, imports())
    }

    @Test fun captionPicker_resultAfterRestoreIsDropped() {
        setupPicker()
        val code = pickCaptions()
        val visit = film.controller.projectEpoch
        film.run { restore() }
        assertTrue(visit != film.controller.projectEpoch)
        app.settle()
        pickerAnswer(code)
        assertEquals(0, imports())
        assertTrue(Str.t(R.string.projectcontroller_import_elsewhere) in app.said)
        pickerAnswer(pickCaptions())
        assertEquals(1, imports())
    }

    @Test fun captionPicker_resultAfterProjectChangeIsDropped() {
        setupPicker()
        val code = pickCaptions()
        film.k75Open("second", film.k75Files())
        assertEquals("second", film.controller.currentId)
        app.settle()
        pickerAnswer(code)
        assertEquals(0, imports())
        assertTrue(Str.t(R.string.projectcontroller_import_elsewhere) in app.said)
    }

    private fun await(done: () -> Boolean) =
        rule.waitUntil(10000) { app.settle(); done() }

    private fun media() = film.controller.snapshot.media.size
    private fun clips() = film.controller.snapshot.sequence?.video?.sumOf { it.clips.size } ?: 0

    private fun answer(code: Int, uris: List<Uri>) {
        val data = if (uris.isEmpty()) null else Intent().apply {
            clipData = android.content.ClipData.newRawUri(null, uris[0]).also { clip ->
                uris.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it)) }
            }
        }
        rule.runOnUiThread {
            assertTrue(rule.activity.activityResultRegistry.dispatchResult(
                code, if (data == null) Activity.RESULT_CANCELED else Activity.RESULT_OK, data))
        }
        app.settle()
    }

    private fun picking(auto: Boolean = false, block: (Int, List<Uri>) -> Unit) {
        val desk = K75ControllerDesk(film)
        val old = AppPrefs.addOnImport(film.context)
        try {
            AppPrefs.setAddOnImport(rule.activity, auto)
            val uris = listOf(desk.own("clip.mp4"), desk.own("clip2.mp4"))
            app.show(film.state)
            assertEquals(0, media())
            app.click("add:media")
            app.click("videoPicker:files")
            app.settle()
            val request = shadowOf(rule.activity).nextStartedActivityForResult
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
            assertTrue(request.intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
            block(request.requestCode, uris)
        } finally {
            AppPrefs.setAddOnImport(film.context, old)
            desk.close()
        }
    }

    @Test fun videoPicker_oneFileOpensSource() = picking { code, uris ->
        val m = media()
        val c = clips()
        answer(code, uris.take(1))
        await { media() == m + 1 && app.shown("source:picture") }
        assertEquals(c, clips())
    }

    @Test fun videoPicker_multipleFilesOpenMedia() = picking { code, uris ->
        val m = media()
        val c = clips()
        val selected = uris.reversed()
        answer(code, selected)
        val add = Str.p(R.plurals.medialibrary_add_selected, 2, 2)
        await {
            media() == m + 2 && app.shown("mediaSheet") &&
                rule.onAllNodes(hasText(add)).fetchSemanticsNodes().isNotEmpty()
        }
        assertFalse(app.shown("source:picture"))
        assertEquals(c, clips())
        rule.onNodeWithTag("mediaAdd", useUnmergedTree = true).performClick()
        await { clips() == c + 2 && !app.shown("mediaSheet") }
        val added = film.seq.video[0].clips.sortedBy { it.start }.drop(c)
        assertEquals(selected, added.map { film.controller.originalUriOf(it.item) })
    }

    @Test fun videoPicker_automaticPlacementAddsClip() = picking(auto = true) { code, uris ->
        val m = media()
        val c = clips()
        answer(code, uris.take(1))
        await { media() == m + 1 && clips() == c + 1 }
        assertFalse(app.shown("source:picture"))
    }

    @Test fun videoPicker_cancelChangesNothing() = picking { code, _ ->
        val m = media()
        val c = clips()
        answer(code, emptyList())
        assertEquals(m, media())
        assertEquals(c, clips())
        assertFalse(Str.t(R.string.projectcontroller_import_elsewhere) in app.said)
    }

    @Test fun videoPicker_staleProjectResultIsRejected() = picking { code, uris ->
        val controller = film.controller
        val epoch = controller.projectEpoch
        film.openFilm()
        app.settle()
        org.junit.Assert.assertSame(controller, film.controller)
        org.junit.Assert.assertNotEquals(epoch, controller.projectEpoch)
        val m = media()
        val c = clips()
        answer(code, uris.take(1))
        assertTrue(Str.t(R.string.projectcontroller_import_elsewhere) in app.said)
        assertTrue(film.engine.calls("file.import").isEmpty())
        assertEquals(m, media())
        assertEquals(c, clips())
    }

    private val masterTag = "fader:Mix"

    private fun openMixer() {
        app.click("modeTab:2")
        settleMixer()
    }

    private fun settleMixer() {
        rule.mainClock.advanceTimeBy(1000)
        app.settle()
    }

    private fun setFader(tag: String, value: Float) {
        val node = rule.onNodeWithTag(tag).fetchSemanticsNode()
        rule.runOnUiThread {
            node.config[androidx.compose.ui.semantics.SemanticsActions.SetProgress].action!!.invoke(value)
        }
        settleMixer()
    }

    private fun progress(tag: String): Float =
        rule.onNodeWithTag(tag).fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo].current

    private fun press(tag: String) {
        app.click(tag)
        settleMixer()
    }

    @Test fun trackFaderAndMuteReachTheProject() {
        open()
        openMixer()
        setFader("fader:A1", 0.375f)
        assertEquals(-6.02, film.seq.audio[0].volumeDb, 0.01)
        app.back()
        settleMixer()
        openMixer()
        assertEquals(0.375f, progress("fader:A1"), 0.002f)

        rule.runOnUiThread { film.controller.setAudioTrack(0, 9.0, false, false) }
        settleMixer()
        for (muted in listOf(true, false)) {
            rule.onAllNodes(hasText("M") and hasAnyAncestor(hasTestTag("mixer:room")))[0].performClick()
            settleMixer()
            assertEquals(muted, film.seq.audio[0].muted)
            assertEquals(9.0, film.seq.audio[0].volumeDb, 1e-6)
        }
    }

    @Test fun automatedFaderWritesOnlyAChangedKeyframe() {
        open()
        film.run { setTrackKeyframe(0, 0.0, 0.0) }
        rule.runOnUiThread { film.state.playhead = 1f }
        settleMixer()
        openMixer()
        val volume = film.seq.audio[0].volumeDb

        setFader("fader:A1", 0.75f)
        assertEquals(1, film.seq.audio[0].volKf.size)

        setFader("fader:A1", 0.375f)
        val track = film.seq.audio[0]
        assertEquals(2, track.volKf.size)
        assertEquals(1.0, track.volKf.last().first, 1e-6)
        assertEquals(-6.02, track.volKf.last().second, 0.01)
        assertEquals(volume, track.volumeDb, 1e-6)
    }

    @Test fun masterCommitsAreSeparateUndoSteps() {
        open()
        rule.runOnUiThread { film.state.playhead = 1f }
        settleMixer()
        press("marker:add")
        openMixer()
        val initial = progress(masterTag)
        assertEquals(0.75f, initial, 0.002f)
        setFader(masterTag, 0.375f)
        setFader(masterTag, 0.5f)
        setFader(masterTag, 0.5f) // A repeated value must not create another step.

        fun check(button: String, fader: Float, markers: Int) {
            app.back()
            settleMixer()
            press(button)
            openMixer()
            assertEquals(fader, progress(masterTag), 0.002f)
            assertEquals(markers, film.seq.markers.size)
        }
        check("undo", 0.375f, 1)
        check("undo", initial, 1)
        check("undo", initial, 0)
        check("redo", initial, 1)
        check("redo", 0.375f, 1)
        check("redo", 0.5f, 1)
    }

    @Test fun theMarkerButtonAddsAndRemovesInTheProject() {
        open()
        rule.runOnUiThread { film.state.playhead = 1f }
        app.settle()
        app.click("marker:add")
        assertEquals(1.0, film.seq.markers.single().time, 1e-6)
        assertEquals(Str.t(R.string.app_marker_at, formatTc(1f)), app.said.last())
        // on the marker the same button takes it away
        app.click("marker:add")
        assertTrue(film.seq.markers.isEmpty())
        assertEquals(Str.t(R.string.app_marker_removed), app.said.last())
    }

    @Test fun allMarkersGoInOneStepThatUndoBringsBack() {
        open()
        film.run { addMarker(1f) }
        film.run { addMarker(3f) }
        app.settle()
        app.click("modes:menu")
        app.click("markers:clear")
        assertTrue(film.seq.markers.isEmpty())
        assertEquals(Str.t(R.string.app_markers_removed), app.said.last())
        rule.onNodeWithTag("redo").assertIsNotEnabled()
        app.click("undo")
        assertEquals(listOf(1.0, 3.0), film.seq.markers.map { it.time }.sorted())
        assertEquals(Str.t(R.string.app_undone), app.said.last())
        rule.onNodeWithTag("redo").assertIsEnabled()
        app.click("redo")
        assertTrue(film.seq.markers.isEmpty())
        assertEquals(Str.t(R.string.app_redone), app.said.last())
    }

    @Test fun aProjectWithoutMarkersOffersNoRemoval() {
        open()
        app.click("modes:menu")
        assertFalse(app.shown("markers:clear"))
        assertTrue(app.shown("projectTitle"))
        rule.onNodeWithTag("undo").assertIsNotEnabled()
    }

    @Test fun linkedSelectionIsTheProjectsOwn() {
        open()
        rule.onNodeWithTag("mode:link").assertIsSelected()
        app.click("mode:link")
        assertFalse(film.engine.calls("sequence.linkedSelection").last().getBoolean("on"))
        assertFalse(film.state.linkedSelection)
        rule.onNodeWithTag("mode:link").assertIsNotSelected()
        assertEquals(Str.t(R.string.app_linked_off), app.said.last())
        app.click("mode:link")
        assertTrue(film.state.linkedSelection)
        assertEquals(Str.t(R.string.app_linked_on), app.said.last())
    }

    @Test fun theMenusOwnModesChangeTheTimelineOnly() {
        open()
        app.click("modes:menu")
        app.click("mode:center")
        app.click("mode:vol")
        assertTrue(film.state.centerPlayhead)
        assertTrue(film.state.volLines)
        app.click("mode:vol")
        assertFalse(film.state.volLines)
        assertEquals("no edit was made", 0, film.steps)
    }

    @Test fun theToolMenuShowsTheToolPicked() {
        open()
        app.click("tool:menu")
        app.click("tool:RAZOR")
        assertFalse("the menu closed", app.shown("tool:RAZOR"))
        rule.runOnUiThread { film.state.magnetic = true }
        app.settle()
        app.click("tool:menu")
        // the magnetic timeline has Position in Ripple's place
        assertTrue(app.shown("tool:POSITION"))
        assertFalse(app.shown("tool:RIPPLE"))
        app.click("tool:POSITION")
        assertTrue(film.state.positionMode)
        rule.runOnUiThread { film.state.magnetic = false }
        app.settle()
        assertFalse(film.state.positionMode)
    }

    @Test fun theWorkspacesOpenAndBackComesHome() {
        open()
        for (page in listOf(1, 2)) {
            app.click("modeTab:$page")
            rule.mainClock.advanceTimeBy(1000)
            app.settle()
            assertEquals(page.toFloat(), app.ui.page.targetValue, 0f)
            rule.onNodeWithTag("modeTab:$page").assertIsSelected()
            app.back()
            rule.mainClock.advanceTimeBy(1000)
            app.settle()
            assertEquals(0f, app.ui.page.targetValue, 0f)
            assertFalse(rule.activity.isFinishing)
        }
        assertEquals("looking at the pages changed nothing", 0, film.steps)
    }

    @Test fun missingMediaIsNamedInsteadOfOpened() {
        open()
        app.click("add:media")
        assertTrue(app.shown("mediaSheet"))
        rule.onNode(hasText("beach.mp4") and hasAnyAncestor(hasTestTag("mediaGrid")), useUnmergedTree = true).performClick()
        app.settle()
        assertEquals(Str.t(R.string.app_source_still_converting, "beach.mp4"), app.said.last())
        assertTrue("the panel stays", app.shown("mediaSheet"))
        app.back()
        assertFalse(app.shown("mediaSheet"))
        assertFalse(rule.activity.isFinishing)
    }

    @Test fun aProjectWithoutMediaGoesStraightToThePicker() {
        app.show(film.state)
        assertNull(film.controller.snapshot.sequence)
        app.click("add:media")
        assertTrue(app.shown("videoPicker"))
        assertFalse(app.shown("mediaSheet"))
        app.back()
        rule.mainClock.advanceTimeBy(1000)
        app.settle()
        assertFalse(app.shown("videoPicker"))
        assertFalse(rule.activity.isFinishing)
    }

    @Test fun aClipOpenedInItsPanelClosesTheAddSheet() {
        open()
        app.click("add:title")
        assertTrue(app.shown("titleSheet"))
        rule.runOnUiThread { film.state.selected = 100L; film.state.inspecting = true }
        app.settle()
        rule.mainClock.advanceTimeBy(1000)
        app.settle()
        assertFalse(app.shown("titleSheet"))
        // back closes the panel and leaves the clip selected, then lets go of it
        app.back()
        assertFalse(film.state.inspecting)
        assertEquals(100L, film.state.selected)
        app.back()
        assertNull(film.state.selected)
        assertFalse(rule.activity.isFinishing)
    }

    @Test fun selectingAClipLetsGoOfTheCaption() {
        open()
        rule.runOnUiThread { film.state.selectedCaption = 400L }
        app.settle()
        assertEquals(400L, film.state.selectedCaption)
        rule.runOnUiThread { film.state.selected = 101L }
        app.settle()
        assertNull(film.state.selectedCaption)
        rule.runOnUiThread { film.state.inspecting = true }
        app.settle()
        rule.runOnUiThread { film.state.selected = null }
        app.settle()
        assertFalse("nothing selected: no panel", film.state.inspecting)
    }

    @Test fun aFailedSaveIsSaidUntilTryAgainWorks() {
        open()
        film.engine.refuse("file.save", "No space left on device")
        film.run { addMarker(1f) }
        film.advance(60_000)
        app.settle()
        assertTrue(film.controller.saveProblem != null)
        assertTrue(app.shown("saveProblem"))
        // still full: the banner stays
        app.click("saveProblem:retry")
        assertTrue(app.shown("saveProblem"))
        film.engine.accept()
        app.click("saveProblem:retry")
        assertNull(film.controller.saveProblem)
        assertFalse(app.shown("saveProblem"))
        assertTrue("the marker is on disk", film.project("film").readText().contains("\"markers\":[{"))
    }

    @Test fun anApvFileIsAskedAboutAndCanBeSkipped() {
        open()
        val uri = android.net.Uri.parse("file:///nowhere/camera.apv")
        rule.runOnUiThread { ProRes.askApv(listOf(uri)) { "camera.apv" } }
        app.settle()
        try {
            assertTrue(app.shown("apvCopy"))
            app.click("apvSkip")
            assertTrue(ProRes.apvAsk.isEmpty())
            assertFalse(app.shown("apvCopy"))
        } finally {
            ProRes.apvAsk.clear()
        }
    }

    @Test fun simpleModeShowsTheProjectsNameAndKeepsTheFilm() {
        AppPrefs.setExperimental(film.context, true)
        open()
        val before = film.seq
        app.click("modes:menu")
        app.click("mode:simple")
        assertTrue(film.state.simple)
        assertTrue(AppPrefs.simpleMode(film.context))
        assertEquals(Str.t(R.string.simple_mode_on), app.said.last())
        assertTrue(app.shown("simpleTop"))
        assertFalse(app.shown("modeTab:1"))
        app.click("simple:end")
        assertEquals(film.state.projectEnd, film.state.playhead, 1e-3f)
        app.click("simple:start")
        assertEquals(0f, film.state.playhead, 0f)
        app.click("add:filter")
        assertTrue(app.shown("simpleFilter"))
        assertEquals(before, film.seq)
    }

    private fun onTrack(track: Int = 0, block: AfxRackOps.() -> Unit) {
        rule.runOnUiThread { film.state.trackFxOps!!.invoke(track).block() }
        app.settle()
    }

    private fun trackFx() = film.seq.audio[0].afx

    private fun openWithTrackFx(id: String) {
        open()
        assertTrue(trackFx().isEmpty())
        onTrack { add(id) }
    }

    /** Runs a setter with a listening save callback, and checks what was asked and answered. */
    private fun assertSaved(expected: Map<String, Double>, block: AfxRackOps.() -> Unit) {
        val key = se.gendut.klipp.engine.FxRegistry.trackKey(film.seq.audio[0].id)
        val calls = mutableListOf<Triple<Long, Int, Map<String, Double>>>()
        val receipts = mutableListOf<Long>()
        val written: (Long) -> Unit = { receipts += it }
        onTrack {
            val before = film.state.onFxSaving
            try {
                film.state.onFxSaving = { k, slot, values ->
                    calls += Triple(k, slot, values)
                    written
                }
                block()
            } finally {
                film.state.onFxSaving = before
            }
        }
        assertEquals(listOf(Triple(key, 0, expected)), calls)
        assertTrue(receipts.single() > 0)
    }

    @Test fun aTrackEffectIsAddedInTheProject() {
        openWithTrackFx("hard_limiter")
        assertEquals("hard_limiter", trackFx().single().id)
        assertTrue(trackFx().single().on)
    }

    @Test fun aTrackEffectIsToggledOffAndOn() {
        openWithTrackFx("hard_limiter")
        onTrack { toggle(0) }
        assertFalse(trackFx().single().on)
        onTrack { toggle(0) }
        assertTrue(trackFx().single().on)
    }

    @Test fun aTrackEffectIsRemoved() {
        openWithTrackFx("hard_limiter")
        onTrack { remove(0) }
        assertTrue(trackFx().isEmpty())
    }

    @Test fun aTrackParameterIsSavedUnderTheTrackKey() {
        openWithTrackFx("hard_limiter")
        assertSaved(mapOf("boost" to 3.0)) { setParam(0, "boost", 3.0) }
        assertEquals(3.0, trackFx().single().params.getValue("boost"), 0.0)
    }

    @Test fun severalTrackParametersAreSavedTogether() {
        openWithTrackFx("delay")
        val values = mapOf("delay" to 0.5, "mix" to 30.0)
        assertSaved(values) { setParams(0, values) }
        assertEquals(values, trackFx().single().params)
    }

    @Test fun aTrackParameterIsWrittenWithoutASaveCallback() {
        openWithTrackFx("hard_limiter")
        onTrack {
            val before = film.state.onFxSaving
            try {
                film.state.onFxSaving = null
                setParam(0, "boost", 4.0)
            } finally {
                film.state.onFxSaving = before
            }
        }
        assertEquals(4.0, trackFx().single().params.getValue("boost"), 0.0)
    }

    @Test fun liveAndCancelAreHeardOnlyForARealTrackAndSaveNothing() {
        openWithTrackFx("hard_limiter")
        onTrack { setParam(0, "boost", 2.0) }
        val key = se.gendut.klipp.engine.FxRegistry.trackKey(film.seq.audio[0].id)
        val live = mutableListOf<List<Any>>()
        val cancelled = mutableListOf<List<Any>>()
        rule.runOnUiThread {
            val beforeLive = film.state.onFxLive
            val beforeCancel = film.state.onFxCancel
            try {
                film.state.onFxLive = { k, slot, name, v -> live += listOf<Any>(k, slot, name, v) }
                film.state.onFxCancel = { k, slot, name, v -> cancelled += listOf<Any>(k, slot, name, v) }
                val real = film.state.trackFxOps!!.invoke(0)
                real.live(0, "boost", 6.0)
                real.cancel(0, "boost", 2.0)
                val invalid = film.state.trackFxOps!!.invoke(-1)
                invalid.live(0, "boost", 7.0)
                invalid.cancel(0, "boost", 2.0)
            } finally {
                film.state.onFxLive = beforeLive
                film.state.onFxCancel = beforeCancel
            }
        }
        app.settle()
        assertEquals(listOf(listOf<Any>(key, 0, "boost", 6.0)), live)
        assertEquals(listOf(listOf<Any>(key, 0, "boost", 2.0)), cancelled)
        assertEquals(2.0, trackFx().single().params.getValue("boost"), 0.0)
    }

    @Test fun thereIsNoRenderStatusWithoutARender() {
        open()
        val id = "denoise"
        rule.runOnUiThread {
            val real = film.state.trackFxOps!!.invoke(0)
            assertNull(real.status(AfxSnap(0, "hard_limiter", true, emptyMap())))
            assertNull(real.status(AfxSnap(0, id, true, emptyMap())))
            assertNull(real.status(AfxSnap(0, id, false, emptyMap())))
            assertNull(film.state.trackFxOps!!.invoke(-1).status(AfxSnap(0, id, true, emptyMap())))
        }
    }

    @Test fun aDamagedSafeZoneAlphaGetsTheDefault() {
        open()
        for (bad in listOf<Any>("NaN", "Infinity", "-Infinity", 1e100, -1e100)) {
            for ((given, expected) in listOf<Pair<Any, Float>>(0.7 to 0.7f, bad to 0.45f)) {
                val o = film.controller.extraSave()
                    .put("safeZone", org.json.JSONObject().put("platform", "tiktok").put("alpha", given))
                rule.runOnUiThread { film.controller.onExtraRestore(o) }
                app.settle()
                val zone = film.controller.extraSave().getJSONObject("safeZone")
                assertEquals("tiktok", zone.getString("platform"))
                assertEquals("$given", expected, zone.getDouble("alpha").toFloat(), 0f)
            }
        }
    }

    @Test fun aValidSafeZoneAlphaIsKeptOrClamped() {
        open()
        for ((given, expected) in listOf(0.7 to 0.7f, 0.0 to 0.1f, 5.0 to 0.9f)) {
            val o = film.controller.extraSave()
                .put("safeZone", org.json.JSONObject().put("platform", "tiktok").put("alpha", given))
            rule.runOnUiThread { film.controller.onExtraRestore(o) }
            app.settle()
            val zone = film.controller.extraSave().getJSONObject("safeZone")
            assertEquals("$given", expected, zone.getDouble("alpha").toFloat(), 0f)
        }
    }

    private enum class CopyResult { OPENED, REFUSED, STALE }

    // Test whether the source is mounted, including when a parent merges its semantics.
    private fun sourcePicture() = rule.onNodeWithTag("source:picture", useUnmergedTree = true)

    private fun invokeCopy(cb: ((Long) -> Unit)?, expected: CopyResult) {
        rule.runOnUiThread { cb!!.invoke(100L) }
        if (expected != CopyResult.STALE) await {
            film.engine.calls("project.setMarks").size == 1 &&
                (expected == CopyResult.REFUSED ||
                    rule.onAllNodes(hasTestTag("source:picture"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        }
        app.settle()
        rule.mainClock.advanceTimeBy(1000)
        app.settle()
    }

    @Test fun oldCopyCallbackAfterProjectSwitchDoesNothing() {
        film.k75Open("first", film.k75Files())
        app.show(film.state)
        val old = film.state.onCopyToSource
        invokeCopy(old, CopyResult.OPENED)
        sourcePicture().assertExists()
        film.k75Open("second", film.k75Files())
        app.settle()

        invokeCopy(old, CopyResult.STALE)

        assertEquals(1, film.engine.calls("project.setMarks").size)
        sourcePicture().assertDoesNotExist()
        assertEquals("second", film.controller.currentId)
    }

    @Test fun refusedCopyLeavesNoSuccess() {
        film.k75Open("first", film.k75Files())
        app.show(film.state)
        film.engine.refuse("project.setMarks", "no")

        invokeCopy(film.state.onCopyToSource, CopyResult.REFUSED)

        assertEquals(1, film.engine.calls("project.setMarks").size)
        sourcePicture().assertDoesNotExist()
        assertFalse(Str.t(R.string.app_copied_to_source) in app.said)
    }

    @Test fun oldCallbackAfterReopenOfSameIdIsDeadAndNewOneWorks() {
        film.k75Open("first", film.k75Files())
        app.show(film.state)
        val old = film.state.onCopyToSource

        film.run { restore() }
        app.settle()
        val fresh = film.state.onCopyToSource
        assertTrue("a new callback must be registered", fresh != null && fresh !== old)

        invokeCopy(old, CopyResult.STALE)
        assertEquals(0, film.engine.calls("project.setMarks").size)
        sourcePicture().assertDoesNotExist()

        invokeCopy(fresh, CopyResult.OPENED)
        assertEquals(1, film.engine.calls("project.setMarks").size)
        sourcePicture().assertExists()
    }
}
