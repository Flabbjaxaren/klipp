package se.gendut.klipp

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter
import se.gendut.klipp.engine.FolderIndex
import se.gendut.klipp.engine.Stills

/** Media in and out of the project: import, folders, marks, the source onto tracks, and missing files found again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K75ControllerMediaTest {
    @get:Rule val fx = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk

    @Before fun setUp() { desk = K75ControllerDesk(fx) }
    @After fun tearDown() = desk.close()

    private val media get() = fx.controller.snapshot.media
    private fun item(id: Long) = media.first { it.id == id }
    private fun said() = fx.messages.toList().also { fx.messages.clear() }
    private fun starts(track: Int = 0) = fx.seq.video[track].clips.sortedBy { it.start }.map { it.start }

    private fun import(vararg files: Uri, bin: Long? = null): List<Long> {
        var made: List<Long>? = null
        fx.run { import(files.toList(), bin = bin) { made = it } }
        assertFalse(fx.controller.busy)
        return checkNotNull(made) { "the import never ended" }
    }

    // ---------------------------------------------------------------- import

    @Test fun importedFilesAreOneStep() {
        desk.openFilm()
        val a = desk.own("a.mp4"); val b = desk.own("b.wav")
        val ids = import(a, b)
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_clips_imported, 2, 2)), said())
        assertEquals(listOf("a.mp4", "b.wav"), ids.map { item(it).name })
        assertEquals(listOf(a, b), ids.map { fx.controller.originalUriOf(it) })
        assertEquals(1, fx.steps)
        assertEquals(Str.t(R.string.projectcontroller_undo_import), fx.engine.labels.last())
        assertEquals(ids.map { 0 }, ids.map { fx.controller.usage(it) })
        assertEquals("the frame stays the film's", 1280 to 720, fx.seq.width to fx.seq.height)
        fx.run { undo() }
        assertEquals(setOf(1L, 2L), media.map { it.id }.toSet())
        fx.run { redo() }
        assertEquals(a, fx.controller.originalUriOf(ids[0]))
        fx.call { save() }
        fx.restart()
        desk.install()
        fx.run { restore() }
        assertEquals("linked again after a restart", a, fx.controller.originalUriOf(ids[0]))
    }

    @Test fun theFirstVideoDecidesTheFormat() {
        fx.run { newProject("Ny") }
        said()
        import(desk.own("music.wav"))
        assertEquals("a sound has none", 1920 to 1080, fx.seq.width to fx.seq.height)
        desk.shape = { it.put("width", 1080).put("height", 1920) }
        import(desk.own("tall.mp4"))
        assertEquals(1080 to 1920, fx.seq.width to fx.seq.height)
        assertEquals(30.0, fx.controller.snapshot.fps, 0.0)
        desk.shape = { it.put("width", 640).put("height", 360).put("fps", 50.0) }
        import(desk.own("small.mp4"))
        assertEquals("the second changes nothing", 1080 to 1920, fx.seq.width to fx.seq.height)
        assertEquals(30.0, fx.controller.snapshot.fps, 0.0)
    }

    @Test fun aNewProjectsChoicesHoldUntilItsFirstClip() {
        fx.run { newProject("Ny", fps = 24.0, sampleRate = 44_100, mono = true) }
        val id = fx.controller.currentId
        fx.restart()
        desk.install()
        fx.run { restore() }
        assertEquals(id, fx.controller.currentId)
        import(desk.own("a.mp4"))
        assertEquals(listOf<Any>(1920, 1080, 44_100, "Mono"), listOf(fx.seq.width, fx.seq.height, fx.seq.sampleRate, fx.seq.mix))
        assertEquals("the chosen rate, not the clip's 30", 24.0, fx.controller.snapshot.fps, 0.0)
    }

    @Test fun aVideoWithoutARateGetsOne() {
        fx.run { newProject("Ny") }
        desk.shape = { it.put("fps", 0.0) }
        import(desk.own("a.mp4"))
        assertEquals(30.0, fx.controller.snapshot.fps, 0.0)
        assertEquals(1920, fx.seq.width)
    }

    @Test fun importedClipsGoToTheEndInNameOrder() {
        desk.openFilm()
        AppPrefs.setAddOnImport(fx.context, true)
        val (b, a) = import(desk.own("B2.mp4"), desk.own("a1.mp4"))
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_clips_added, 2, 2)), said())
        assertEquals(listOf(0.0, 2.0, 5.0, 9.0), starts())
        assertEquals(listOf(a, b), fx.seq.video[0].clips.sortedBy { it.start }.drop(2).map { it.item })
        assertEquals("on the first of them", 5f, fx.state.playhead, 1e-3f)
        assertEquals("files and clips in one step", 1, fx.steps)
    }

    @Test fun importedClipsGoToTheEndOfTheStoryline() {
        desk.openFilm()
        AppPrefs.setAddOnImport(fx.context, true)
        fx.state.magnetic = true
        val (v, s) = import(desk.own("a.mp4"), desk.own("b.wav"))
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_clips_added, 2, 2)), said())
        assertEquals(v, fx.seq.video[0].clips.maxBy { it.start }.item)
        assertEquals(5.0, fx.seq.video[0].clips.maxBy { it.start }.start, 1e-6)
        assertEquals("the sound is connected at the playhead", listOf(s to 0.0), fx.seq.audio[1].clips.map { it.item to it.start })
        assertEquals(1, fx.steps)
    }

    @Test fun aStreamThePhoneCantTimeIsRefusedByName() {
        desk.openFilm()
        val stream = ByteArray(600).also { it[0] = 0x47; it[188] = 0x47; it[376] = 0x47 }
        assertEquals(emptyList<Long>(), import(desk.put("one.ts", stream)))
        val why = Str.t(R.string.import_mpeg_stream, "one.ts")
        assertEquals(listOf(why), said())
        import(desk.put("one.ts", stream), desk.put("two.mts", stream))
        assertEquals(listOf(Str.p(R.plurals.import_more_refused, 1, why, 1)), said())
        assertEquals("the engine never saw them", 0, fx.engine.calls("file.import").size)
        val ids = import(desk.put("one.ts", stream), desk.own("good.mp4"))
        assertEquals("the good one comes in all the same", listOf("good.mp4"), ids.map { item(it).name })
        assertEquals(listOf(why), said())
    }

    @Test fun aFileThatCantBeOpenedIsSaid() {
        desk.openFilm()
        assertEquals(emptyList<Long>(), import(desk.uri("gone.mp4")))
        assertTrue(said().single().startsWith(Str.t(R.string.projectcontroller_import_failed, "gone.mp4: ")))
        val ids = import(desk.own("a.bad"), desk.own("b.mp4"))
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_files_import_failed, 1, 1)), said())
        assertEquals("matched by file, not by place in the list", desk.own("b.mp4"), fx.controller.originalUriOf(ids.single()))
        assertEquals("b.mp4", item(ids.single()).name)
    }

    @Test fun anImportTheEngineRefusesLeavesNothing() {
        desk.openFilm()
        val before = media
        fx.engine.refuse("file.import", "out of handles")
        fx.refused(Str.t(R.string.projectcontroller_import_failed, "out of handles")) { import(listOf(desk.own("a.mp4"))) }
        assertEquals(before, media)
        assertFalse(fx.controller.busy)
    }

    @Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, HeldStillsShadow::class])
    @Test fun anImportBelongsToTheProjectItWasPickedIn() {
        desk.openFilm()
        fx.write("two", "Andra")
        assertEquals("nothing picked", emptyList<Long>(), import())
        assertEquals(emptyList<String>(), said())
        var made: List<Long>? = null
        fx.run { import(listOf(desk.own("a.mp4")), epoch = projectEpoch - 1) { made = it } }
        assertEquals(emptyList<Long>(), made)
        assertEquals(listOf(Str.t(R.string.projectcontroller_import_elsewhere)), said())
        made = null
        val gate = CountDownLatch(1)
        HeldStillsShadow.passed = false
        HeldStillsShadow.testThread = Thread.currentThread()
        HeldStillsShadow.gate = gate
        try {
            fx.run {
                import(listOf(desk.own("a.mp4"))) { made = it }
                openProject("two").invokeOnCompletion { gate.countDown() }
            }
            assertTrue("file check held until the project switch", HeldStillsShadow.passed)
        } finally {
            gate.countDown()
            HeldStillsShadow.gate = null
            HeldStillsShadow.testThread = null
        }
        assertEquals(emptyList<Long>(), made)
        assertTrue(Str.t(R.string.projectcontroller_import_elsewhere) in said())
        assertEquals("two", fx.controller.currentId)
        assertEquals(2, media.size)
        assertEquals(0, fx.engine.calls("file.import").size)
    }

    // ---------------------------------------------------------------- folders, names, deletes

    @Test fun filesAreImportedIntoTheirFolder() {
        desk.openFilm()
        fx.run { newBin("Dag 1", null) }
        val bin = fx.controller.snapshot.bins.single().id
        val a = import(desk.own("a.mp4"), bin = bin).single()
        assertEquals(bin, item(a).bin)
        assertEquals("a folder deleted meanwhile", null, item(import(desk.own("b.mp4"), bin = 999).single()).bin)
        said()
        fx.engine.refuse("project.moveToBin", "no")
        val c = import(desk.own("c.mp4"), bin = bin).single()
        assertNull(item(c).bin)
        assertEquals(listOf(Str.t(R.string.projectcontroller_move_failed)), said())
    }

    @Test fun foldersHoldFoldersAndCanBeRenamed() {
        desk.openFilm()
        fx.run { newBin("Dag 1", null) }
        val day = fx.controller.snapshot.bins.single().id
        fx.run { newBin("Morgon", day) }
        val morning = fx.controller.snapshot.bins.first { it.parent == day }.id
        fx.run { moveToBin(listOf(1), day); moveToBin(listOf(2), morning) }
        assertEquals(listOf(1L, 2L), fx.controller.mediaInBin(day))
        assertEquals(listOf(2L), fx.controller.mediaInBin(morning))
        fx.run { renameBin(morning, "Kväll"); renameMedia(1, "Stranden") }
        assertEquals("Kväll", fx.controller.snapshot.bins.first { it.id == morning }.name)
        assertEquals("Stranden", item(1).name)
        fx.run { moveToBin(listOf(2), null) }
        assertNull(item(2).bin)
        for ((command, edit) in listOf<Pair<String, () -> Unit>>(
            "file.newBin" to { fx.run { newBin("X", null) } }, "project.moveToBin" to { fx.run { moveToBin(listOf(1), null) } },
            "clip.rename" to { fx.run { renameMedia(1, "X") } }, "klipp.renameBin" to { fx.run { renameBin(day, "X") } },
        )) {
            val before = fx.controller.snapshot
            said()
            fx.engine.refuse(command, "no: $command")
            edit()
            assertEquals(listOf("no: $command"), said())
            assertEquals(before, fx.controller.snapshot)
        }
    }

    @Test fun deletedMediaTakeTheirClipsWithThem() {
        desk.openFilm()
        assertEquals("picture and sound", 2, fx.controller.usage(1))
        fx.oneStep { deleteMedia(listOf(1), emptyList()) }
        assertFalse(fx.has(100)); assertFalse(fx.has(110))
        assertTrue("the other's stay", fx.has(101))
        assertEquals(listOf(2L), media.map { it.id })
        fx.run { undo() }
        assertEquals("Undo finds the file again", desk.uri("beach.mp4"), fx.controller.originalUriOf(1))
        assertEquals(2, fx.controller.usage(1))
        fx.run { newBin("Dag 1", null) }
        val bin = fx.controller.snapshot.bins.single().id
        fx.run { moveToBin(listOf(2), bin) }
        fx.run { deleteMedia(emptyList(), listOf(bin)) }
        assertFalse("a folder with what is in it", fx.has(101))
        assertEquals(listOf(1L), media.map { it.id })
        assertTrue(fx.controller.snapshot.bins.isEmpty())
    }

    // ---------------------------------------------------------------- the source

    @Test fun marksAreWholeFrames() {
        desk.openFilm()
        fx.call { setMarks(1, 1.01, 2.0) }
        assertEquals(1.0, item(1).markIn!!, 1e-9)
        assertEquals(2.0, item(1).markOut!!, 1e-9)
        fx.call { setMarks(1, null, 3.0) }
        assertNull(item(1).markIn)
        fx.engine.refuse("project.setMarks", "no")
        fx.call { setMarks(1, 0.0, 1.0) }
        assertEquals(listOf("no"), said())
        assertEquals(3.0, item(1).markOut!!, 1e-9)
    }

    @Test fun aClipIsCopiedToTheSourceWithItsMarks() {
        desk.openFilm()
        val m = fx.call { copyToSource(101) }!!
        assertEquals(2L, m.id)
        assertEquals(1.0, m.markIn!!, 1e-9)
        assertEquals("the start of its last frame", 3.96, m.markOut!!, 1e-9)
        assertNull(fx.call { copyToSource(999) })
    }

    @Test fun theSourceIsInsertedAtThePlayhead() {
        desk.openFilm()
        fx.call { setMarks(1, 1.0, 1.96) }
        var done = 0
        fx.oneStep { editFromSource(1, 2.0, false) { done++ } }
        assertEquals(listOf(0.0, 2.0, 3.0), starts())
        assertEquals("the sound with it", listOf(0.0, 2.0, 3.0), fx.seq.audio[0].clips.map { it.start }.sorted())
        assertEquals(1, done)
        fx.run { undo() }
        fx.run { editFromSource(1, 2.0, false) }
        assertEquals("after what was put in", 3f, fx.state.playhead, 1e-3f)
        fx.engine.refuse("source.insert", "no room")
        fx.run { clearRedo() }
        fx.refused("no room") { editFromSource(1, 2.0, false) { done++ } }
        assertEquals("not done", 1, done)
    }

    @Test fun theSourceIsLaidOverWhatIsThere() {
        desk.openFilm()
        fx.call { setMarks(2, 0.0, 1.96) }
        fx.oneStep { editFromSource(2, 0.0, true) }
        assertFalse(fx.has(100)); assertFalse(fx.has(110))
        assertEquals("nothing moves", listOf(0.0, 2.0), starts())
        assertEquals(Str.t(R.string.projectcontroller_undo_overwrite), fx.engine.labels.last())
    }

    @Test fun mediaAreAppendedInTheOrderChosen() {
        desk.openFilm()
        fx.run { appendToTimeline(listOf(2, 999, 1)) }
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_clips_added, 2, 2)), said())
        assertEquals(listOf(0.0, 2.0, 5.0, 13.0), starts())
        assertEquals(5f, fx.state.playhead, 1e-3f)
        assertEquals(1, fx.steps)
    }

    @Test fun theFirstEditMakesTheSequence() {
        for ((i, edit) in listOf<ProjectControllerEdit>({ editFromSource(1, 0.0, false) }, { appendToTimeline(listOf(1)) }).withIndex()) {
            fx.write("bare$i", change = { it.remove("sequence") })
            fx.run { openProject("bare$i") }
            assertNull(fx.controller.snapshot.sequence)
            fx.run(edit)
            assertEquals(listOf(0.0), starts())
            assertEquals(1, fx.steps)
        }
    }

    // ---------------------------------------------------------------- missing files

    @Test fun aMissingFileIsToldFromAnUnusedOne() {
        desk.openFilm(missing = setOf(2))
        assertEquals(Str.p(R.plurals.projectcontroller_restored_missing, 1, 1), said().last())
        assertEquals(1, fx.controller.missingCount)
        assertNull(fx.controller.originalUriOf(2))
        assertEquals("[2]", fx.engine.calls("media.makeOffline").single().getJSONArray("items").toString())
        assertEquals(listOf("forest.mp4"), fx.controller.missingInUse())
        assertEquals("an export without sound", listOf("forest.mp4"), fx.controller.missingInUse(audio = false))
        fx.run { setTrackFlag(ProjectCoverageFilm.V1, "enabled", false) }
        assertEquals("its sound is still heard", listOf("forest.mp4"), fx.controller.missingInUse())
        assertEquals(emptyList<String>(), fx.controller.missingInUse(audio = false))
        fx.run { setTrackFlag(ProjectCoverageFilm.A1, "muted", true) }
        assertEquals(emptyList<String>(), fx.controller.missingInUse())
        fx.call { save() }
        val links = K75ControllerDesk.objs(JSONObject(fx.side("film").readText()).getJSONArray("media")).associate { it.getLong("item") to it.getString("uri") }
        assertEquals("its address is saved all the same", desk.uri("forest.mp4").toString(), links[2L])
    }

    @Test fun aLinkTheEngineRefusesIsMissingToo() {
        fx.engine.refuse("media.relink", "not a film") { it.getLong("item") == 1L }
        desk.put("beach.mp4"); desk.put("forest.mp4")
        fx.write("film", "Filmen", desk.links(1L to desk.uri("beach.mp4"), 2L to desk.uri("forest.mp4")))
        fx.run { openProject("film") }
        assertEquals(1, fx.controller.missingCount)
        assertEquals(listOf("beach.mp4"), fx.controller.missingInUse())
        // a file without any address in the side file: the engine's old handle is another file by now
        fx.engine.accept()
        fx.write("bare", "Utan länk") { K75ControllerDesk.media(it, 2).put("path", "/proc/self/fd/17.mp4") }
        fx.run { openProject("bare") }
        assertEquals(listOf("forest.mp4"), fx.controller.missingInUse())
    }

    @Test fun aMissingFileIsFoundInAFolder() {
        desk.openFilm(missing = setOf(2))
        desk.put("disk/Dag 2/FOREST.MP4"); desk.put("disk/other.mp4")
        said()
        fx.run { relinkFromFolder(desk.tree("disk")) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_relinked, 1, 1)), said())
        val doc = desk.document("disk", "disk/Dag 2/FOREST.MP4")
        assertEquals(doc, fx.controller.originalUriOf(2))
        assertEquals(0, fx.controller.missingCount)
        assertFalse(fx.controller.busy)
        val asked = fx.engine.calls("media.relink").last()
        assertFalse("the engine checks it", asked.getBoolean("force"))
        assertTrue(asked.getString("path").endsWith(".mp4"))
        assertEquals("saved at once", true, doc.toString() in fx.side("film").readText().replace("\\/", "/"))
        fx.run { undo() }
        assertNull("undone, it is missing again", fx.controller.originalUriOf(2))
        assertEquals(1, fx.controller.missingCount)
        fx.run { redo() }
        assertEquals(doc, fx.controller.originalUriOf(2))
        said()
        fx.run { relinkFromFolder(desk.tree("disk")) }
        assertEquals("nothing is missing", emptyList<String>(), said())
    }

    @Test fun anotherFileOfTheSameNameIsAskedAbout() {
        desk.openFilm(missing = setOf(2))
        desk.put("disk/A/forest.mp4"); desk.put("disk/B/forest.mp4")
        said()
        fx.engine.refuse("media.relink", "another recording") { !it.getBoolean("force") }
        fx.run { relinkFromFolder(desk.tree("disk")) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_relinked, 0, 1)), said())
        val doubt = fx.controller.relinkDoubts.single()
        assertEquals(2L, doubt.item)
        assertEquals(listOf("A/forest.mp4", "B/forest.mp4"), doubt.files.map { it.first.path }.sorted())
        fx.run { dropRelinkDoubt(1) }
        assertEquals(1, fx.controller.relinkDoubts.size)
        // linked as it is; a longer file is another recording, and what was made of the old one goes
        val changed = ArrayList<Set<Long>>()
        fx.controller.onSourcesChanged = { changed += it }
        desk.onLink = { it.put("duration", 20.0) }
        val doc = doubt.files.last().second
        fx.run { relinkAnyway(2, doc) }
        assertEquals(doc, fx.controller.originalUriOf(2))
        assertTrue(fx.controller.relinkDoubts.isEmpty())
        assertTrue(Str.t(R.string.source_changed, "forest.mp4") in said())
        assertEquals("only this item", setOf(setOf(2L)), changed.toSet())
        assertEquals("[2]", fx.engine.calls("transcript.forget").first().getJSONArray("items").toString())
        // an answer to a question no longer asked does nothing
        fx.run { relinkAnyway(2, doubt.files.first().second) }
        assertEquals(doc, fx.controller.originalUriOf(2))
    }

    @Test fun aConvertedCopyOfTheSameLengthKeepsWhatWasMade() {
        desk.openFilm(missing = setOf(2))
        val doc = desk.put("copy.mp4")
        said()
        fx.run { linkForTest(2, doc) }
        assertEquals(doc, fx.controller.originalUriOf(2))
        assertEquals(emptyList<String>(), said())
        assertEquals(0, fx.engine.calls("transcript.forget").size)
        fx.run { linkForTest(2, desk.put("late.mp4")) }
        assertEquals("not missing any more", doc, fx.controller.originalUriOf(2))
    }

    @Test fun aDoubtAnsweredWithAFileThatIsGone() {
        desk.openFilm(missing = setOf(2))
        said()
        fx.run { linkForTest(2, desk.uri("none.mp4")) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_relink_failed, "none.mp4")), said())
        assertEquals(1, fx.controller.missingCount)
        fx.run { linkForTest(2, desk.put("x.mp4")); dropRelinkDoubt(2) }
        assertTrue(fx.controller.relinkDoubts.isEmpty())
    }

    @Test fun theSearchSaysWhereItDidntLook() {
        desk.openFilm(missing = setOf(2))
        desk.put("deep/a/b/c/d/e/forest.mp4")
        desk.file("shut/closed").mkdirs()
        desk.file("empty").mkdirs()
        K75ControllerFiles.closed += "closed"
        said()
        val none = Str.t(R.string.projectcontroller_relinked, 0, 1)
        fun partial(why: String) = none + " – " + Str.t(R.string.projectcontroller_search_partial, why)
        fx.run { relinkFromFolder(desk.tree("empty")) }
        assertEquals(listOf(none), said())
        fx.run { relinkFromFolder(desk.tree("deep")) }
        assertEquals(listOf(partial(Str.t(R.string.projectcontroller_search_too_deep, FolderIndex.DEPTH))), said())
        fx.run { relinkFromFolder(desk.tree("shut")) }
        assertEquals(listOf(partial(Str.p(R.plurals.projectcontroller_search_unreadable, 1, 1))), said())
        assertTrue("no question about a file that wasn't there", fx.controller.relinkDoubts.isEmpty())
    }

    @Test fun aSearchEndsWithTheProjectItWasFor() {
        desk.openFilm(missing = setOf(2))
        desk.put("disk/forest.mp4")
        fx.write("two", "Andra")
        fx.run { relinkFromFolder(desk.tree("disk")); openProject("two") }
        assertTrue(Str.t(R.string.projectcontroller_relink_elsewhere) in said())
        assertNull(fx.controller.originalUriOf(2))
        assertEquals(0, fx.engine.calls("media.relink").count { !it.getBoolean("force") })
        assertFalse(fx.controller.busy)
    }

    @Test fun libraryFilesAreOpenedOnceTheyMayBeRead() {
        val address = Uri.parse("content://media/external/video/media/5")
        fx.write("film", "Filmen", desk.links(2L to address))
        fx.run { openProject("film") }
        assertEquals(1, fx.controller.missingCount)
        said()
        fx.run { reopenFromLibrary() }
        assertEquals("still not", emptyList<String>(), said())
        File(K75ControllerFiles.dir, "external/video/media").apply { mkdirs() }.let { File(it, "5").writeText("film") }
        fx.run { reopenFromLibrary() }
        assertEquals(listOf(Str.t(R.string.projectcontroller_relinked, 1, 1)), said())
        assertEquals(address, fx.controller.originalUriOf(2))
        assertTrue(fx.controller.missingLibraryKinds.isEmpty())
        fx.run { reopenFromLibrary() }
        assertEquals("nothing left to open", emptyList<String>(), said())
    }

    @Test fun onlyRawFilesNeedDeveloping() {
        assertTrue(fx.call { hasCraw(listOf(desk.uri("a.mp4"), desk.uri("b.CRAW"))) })
        assertFalse(fx.call { hasCraw(listOf(desk.uri("a.mp4"))) })
        assertNull(fx.controller.crawSettings(1))
    }

    @Test fun aSilentSoundtrackIsNotWaitedFor() {
        desk.openFilm()
        assertTrue(fx.controller.proResWaiting().isEmpty())
        assertNull(fx.controller.proResFailure())
        assertTrue(fx.controller.apvUndecided().isEmpty())
        assertTrue(fx.controller.lengthlessInUse().isEmpty())
        val frozen = fx.controller.frozenUris()
        fx.write("two", "Andra")
        fx.run { openProject("two") }
        assertEquals("as it was when it was taken", desk.uri("beach.mp4"), frozen(1))
        assertNull(fx.controller.uriOf(1))
        assertEquals(-1, fx.controller.sourceGenOf(1))
        assertNull(fx.controller.sourceFileOf(1))
        assertEquals(JSONArray().length(), fx.engine.gaps.size)
    }
}

private typealias ProjectControllerEdit = se.gendut.klipp.engine.ProjectController.() -> Unit

@Implements(value = Stills::class, isInAndroidSdk = false)
class HeldStillsShadow {
    @Implementation
    fun isImage(context: Context, uri: Uri?, name: String?): Boolean {
        val held = gate
        if (held != null && name == "a.mp4") {
            val opened = held.await(10, TimeUnit.SECONDS)
            passed = opened && Thread.currentThread() !== testThread
        }
        return Shadow.directlyOn<Boolean, Stills>(
            Stills, Stills::class.java, "isImage",
            ClassParameter.from(Context::class.java, context),
            ClassParameter.from(Uri::class.java, uri),
            ClassParameter.from(String::class.java, name),
        )
    }

    companion object {
        @Volatile var gate: CountDownLatch? = null
        @Volatile var testThread: Thread? = null
        @Volatile var passed = false
    }
}
