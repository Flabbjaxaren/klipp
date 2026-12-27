package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.PasteWhat

/** Editing sessions through the real controller: each edit is one undo step, and a refused one leaves nothing behind. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class])
class K75PropsControllerTest {
    @get:Rule val film = ProjectCoverageFixture()

    private val v1 = ProjectCoverageFilm.V1
    private val v2 = ProjectCoverageFilm.V2
    private val a1 = ProjectCoverageFilm.A1
    private val locked get() = Str.t(R.string.projectcontroller_track_locked)
    private val changed get() = Str.t(R.string.capfind_changed)

    private fun near(expected: Double, actual: Double) = assertEquals(expected, actual, 1e-4)
    private fun starts(vararg ids: Long) = ids.map { Math.round(film.clip(it).start * 1000) / 1000.0 }
    private fun ids(video: Boolean, track: Int) = (if (video) film.seq.video else film.seq.audio)[track].clips.sortedBy { it.start }.map { it.id }

    // ---------------------------------------------------------------- the cut

    @Test fun aRippleTrimTakesTheRestOfTheFilmAndItsCaptionsAlong() {
        film.openFilm()
        val c = film.ui(100)
        film.oneStep { trim(c, c.copy(length = 1.4f), true) }
        assertEquals(listOf(1.4, 1.4), starts(101, 111))
        near(1.4, film.clip(110).duration)
        assertEquals(1.4f, film.caption(401).start, 1e-3f)
        assertEquals("what is said before the cut stays", 0f, film.caption(400).start, 0f)
        film.run { undo() }
        film.engine.refuse("captions.setTimes", "track C1 is locked")
        film.run { clearRedo() }
        film.refused(locked) { film.ui(100).let { trim(it, it.copy(length = 1.4f), true) } }
    }

    @Test fun rollSlipAndMoveKeepPictureAndSoundTogether() {
        film.openFilm()
        film.oneStep { roll(film.ui(100), film.ui(101), 0.4f) }
        for (id in listOf(100L, 110L)) near(2.4, film.clip(id).duration)
        for (id in listOf(101L, 111L)) film.clip(id).let { near(2.4, it.start); near(1.4, it.sourceIn); near(5.0, it.end) }
        film.oneStep { slip(film.ui(100), 0.2f) }
        for (id in listOf(100L, 110L)) film.clip(id).let { near(1.2, it.sourceIn); near(0.0, it.start) }
        film.oneStep { move(film.ui(101), 6.01f, v2, false) }
        assertEquals("on a whole frame, the sound with it", listOf(6.0, 6.0), starts(101, 111))
        assertEquals(listOf(101L), ids(true, 1))
        film.run { setTrackFlag(v1, "locked", true) }
        film.refused(locked) { move(film.ui(100), 9f, v1, false) }
    }

    @Test fun aGroupAndItsCaptionsMoveTogetherOrNotAtAll() {
        film.openFilm()
        fun moves() = listOf(Triple(film.ui(101), 5f, v1), Triple(film.ui(111), 5f, a1))
        film.engine.refuse("captions.move", "captions overlap")
        film.refused("captions overlap") { moveGroup(moves(), false, listOf(401), 3f) }
        film.engine.accept()
        film.oneStep { moveGroup(moves(), false, listOf(401), 3f) }
        assertEquals(listOf(5.0, 5.0), starts(101, 111))
        assertEquals(5f, film.caption(401).start, 1e-3f)
    }

    @Test fun aRazorOverTwoTracksLinksTheNewPiecesAndNamesTheirOrigin() {
        film.openFilm()
        val origin = HashMap<Long, List<Long>>()
        film.controller.onSplit = { old, new -> origin[old] = new }
        film.refused("nothing to cut there") { razorTracks(2f, listOf(v1, a1)) }
        film.oneStep { razorTracks(1f, listOf(v1, a1)) }
        assertEquals(setOf(100L, 110L), origin.keys)
        val picture = film.clip(origin.getValue(100).single())
        val sound = film.clip(origin.getValue(110).single())
        assertEquals(picture.link, sound.link)
        assertNotEquals("no longer the first half's", film.clip(100).link, picture.link)
        assertEquals(film.clip(100).link, film.clip(110).link)
        near(2.0, picture.sourceIn)
        origin.clear()
        film.run { split(101, 3f) }
        assertEquals("a split takes the sound along", 2, origin.getValue(101).size)
    }

    @Test fun deletingWithAndWithoutTheGap() {
        film.openFilm()
        film.engine.refuse("edit.clear", "track V1 is locked")
        film.refused(locked) { removeWithCaptions(listOf(100), listOf(400), false) }
        film.messages.clear()
        film.engine.accept()
        film.engine.refuse("edit.rippleDelete", "a sync-locked track is in the way")
        film.run { removeMany(listOf(100, 110), true) }
        assertFalse(film.has(100) || film.has(110))
        assertEquals("deleted, the gap left and said", listOf(Str.t(R.string.projectcontroller_gap_left_sync)), film.messages.toList())
        assertEquals(listOf(2.0, 2.0), starts(101, 111))
        film.run { undo() }
        film.engine.accept()
        film.messages.clear()
        film.run { removeMany(listOf(100, 110), true) }
        assertEquals(listOf(0.0, 0.0), starts(101, 111))
        assertTrue(film.messages.isEmpty())
    }

    @Test fun speedCarriesWhatFollowsAndIsKeptWithinReason() {
        film.openFilm()
        film.oneStep { setSpeed(100, 200.0) }
        near(1.0, film.clip(110).duration)
        assertEquals(listOf(1.0, 1.0), starts(101, 111))
        assertEquals(1f, film.caption(401).start, 1e-3f)
        film.oneStep { fitLength(100, 4.0) }
        near(0.5, film.clip(100).speed)
        assertEquals(listOf(4.0, 4.0), starts(101, 111))
        assertEquals(4f, film.caption(401).start, 1e-3f)
        film.refused(Str.t(R.string.speed_range, SpeedFit.MIN.toInt(), SpeedFit.MAX.toInt())) { fitLength(100, 1000.0) }
    }

    @Test fun switchedOffLabelledAndGrouped() {
        film.openFilm()
        film.oneStep { toggleEnabled(listOf(100)) }
        assertEquals("exactly the one chosen", listOf(false, true), listOf(film.clip(100).enabled, film.clip(110).enabled))
        film.oneStep { setLabel(listOf(100, 101), ClipLabel.TEAL) }
        assertEquals(listOf("Teal", "Teal", null), listOf(100L, 101L, 110L).map { film.clip(it).label })
        film.oneStep { setGrouped(listOf(100, 101), true) }
        val g = film.clip(100).group
        assertTrue(g != null && listOf(101L, 110L, 111L).all { film.clip(it).group == g })
        film.oneStep { setGrouped(listOf(100, 101), false) }
        assertNull(film.clip(111).group)
        val had = film.steps
        film.run { toggleEnabled(emptyList()); setLabel(emptyList(), null); setGrouped(emptyList(), true); deleteCaptions(emptyList()) }
        assertEquals(had, film.steps)
    }

    // ---------------------------------------------------------------- copy and paste

    @Test fun aPasteLaysItsCopyFromThePlayheadAndNamesTheOriginals() {
        film.openFilm()
        var made = emptyMap<Long, Long>()
        film.controller.onPasted = { made = it }
        film.run { pasteClips(5.0, false) }
        assertEquals("nothing copied yet", 0, film.steps)
        film.run { copyClips(listOf(100)) }
        assertEquals(listOf(Str.p(R.plurals.clipboard_copied, 1, 1)), film.messages.toList())
        film.oneStep { pasteClips(5.01, false) }
        assertEquals(setOf(100L, 110L), made.values.toSet())
        for (id in made.keys) near(5.0, film.clip(id).start)
        assertEquals("a link of their own", 1, made.keys.map { film.clip(it).link }.toSet().size)
        assertFalse(made.keys.any { film.clip(it).link == 500L })
        near(5.0, film.controller.snapshot.playhead)
        film.oneStep { pasteClips(2.0, true) }
        assertEquals("pushed later", listOf(4.0, 4.0), starts(101, 111))
        film.engine.refuse("edit.paste", "track V1 is locked")
        film.refused(locked) { pasteClips(20.0, false) }
    }

    @Test fun aCopyFromATrackThatIsGoneGetsItsTrackBack() {
        film.openFilm()
        film.run { move(film.ui(100), 0f, v2, false) }
        film.run { copyClips(listOf(100)) }
        film.run { move(film.ui(100), 0f, v1, false) }
        film.run { deleteTrack(v1) }
        assertEquals("a track with clips isn't deleted", 2, film.seq.video.size)
        film.run { deleteTrack(v2) }
        assertEquals(1, film.seq.video.size)
        val under = ids(true, 0)
        film.oneStep { pasteClips(2.0, false) }
        assertEquals("not written over the film", under, ids(true, 0))
        near(2.0, film.seq.video[1].clips.single().start)
    }

    @Test fun attributesGoOnInOneStepWithTheGradeOrNotAtAll() {
        film.openFilm()
        val grades = ArrayList<Triple<Long?, List<Long>, Long?>>()
        film.controller.onAttributes = { from, to, _, step -> grades += Triple(from, to, step) }
        film.run { setProps(100, scale = 150f, opacity = 40f) }
        film.run { copyClips(listOf(100)) }
        val what = PasteWhat(motion = true, color = true)
        film.engine.refuse("edit.pasteAttributes", "not here")
        film.refused("not here") { pasteAttributes(listOf(101), what) }
        assertTrue("nor the colours", grades.isEmpty())
        film.engine.accept()
        film.run { pasteAttributes(listOf(101), what) }
        assertEquals(listOf(150.0, 100.0), film.clip(101).let { listOf(it.scale, it.opacity) })
        assertEquals(Triple<Long?, List<Long>, Long?>(100L, listOf(101L), film.controller.snapshot.undoIds.last()), grades.single())
        film.run { pasteAttributes(listOf(101), PasteWhat(picture = true)) }
        assertNull("only the app's part: no step of the engine's", grades.last().third)
        film.run { pasteAttributes(listOf(101), PasteWhat()) }
        assertEquals(2, grades.size)
    }

    // ---------------------------------------------------------------- the media panel

    @Test fun binsHoldMediaAndTakeItsClipsWithThem() {
        film.openFilm()
        film.run { newBin("Resa", null) }
        val outer = film.controller.snapshot.bins.single().id
        film.run { newBin("Dag 1", outer) }
        val inner = film.controller.snapshot.bins.first { it.parent == outer }.id
        film.run { moveToBin(listOf(1), inner) }
        assertEquals(listOf(1L), film.controller.mediaInBin(outer))
        film.run { renameBin(inner, "Dag ett"); renameMedia(1, "Stranden") }
        assertEquals("Dag ett", film.controller.snapshot.bins.first { it.id == inner }.name)
        assertEquals("Stranden", film.controller.snapshot.media.first { it.id == 1L }.name)
        assertEquals("picture and sound", 2, film.controller.usage(1))
        film.oneStep { deleteMedia(emptyList(), listOf(inner)) }
        assertEquals(0, film.controller.usage(1))
        assertEquals(listOf(2L), film.controller.snapshot.media.map { it.id })
        assertEquals(listOf(101L), ids(true, 0))
    }

    @Test fun aMarkedPartIsPutInAndWholeClipsAreAppended() {
        film.openFilm()
        film.call { setMarks(1, 3.0, 4.0) }
        var done = 0
        film.oneStep { editFromSource(1, 2.0, false) { done++ } }
        val c = film.clip(ids(true, 0)[1])
        near(2.0, c.start)
        near(3.0, c.sourceIn)
        assertEquals("the marked second", 1.0, c.duration, 0.05)
        near(c.end, film.clip(101).start)
        assertEquals("ready for the next", c.end.toFloat(), film.state.playhead, 1e-3f)
        assertEquals(1, done)
        film.run { setTrackFlag(v1, "locked", true) }
        film.refused("track V1 is locked") { editFromSource(1, 0.0, true) { done++ } }
        assertEquals(1, done)
        film.run { setTrackFlag(v1, "locked", false) }
        film.messages.clear()
        val end = film.seq.duration
        film.oneStep { appendToTimeline(listOf(2, 1)) }
        assertEquals(listOf(2L, 1L), ids(true, 0).takeLast(2).map { film.clip(it).item })
        assertEquals("on the first of them", end.toFloat(), film.state.playhead, 1e-3f)
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_clips_added, 2, 2)), film.messages.toList())
        film.call { copyToSource(101) }.let { m -> near(1.0, m!!.markIn!!); assertEquals(4.0, m.markOut!!, 0.05) }
        assertNull(film.call { copyToSource(999) })
    }

    // ---------------------------------------------------------------- markers and sound

    @Test fun markersAreTakenAwayWhereTheyStand() {
        film.openFilm()
        film.run { addMarker(1.01f); addMarker(3f) }
        assertEquals(listOf(1.0, 3.0), film.seq.markers.map { it.time })
        film.run { removeMarker(1.5f) }
        assertEquals("none there", 2, film.seq.markers.size)
        film.run { removeMarker(1.01f) }
        assertEquals(listOf(3.0), film.seq.markers.map { it.time })
        film.run { addMarker(4f) }
        film.oneStep { clearMarkers() }
        assertTrue(film.seq.markers.isEmpty())
    }

    @Test fun aTracksVolumeCurveAndEffects() {
        film.openFilm()
        val a = { film.seq.audio[0] }
        film.run { toggleTrackKeyframe(0, 1.0, -12.0); setTrackKeyframe(0, 2.0, 40.0) }
        near(0.0, a().volumeAt(1.5))
        near(12.0, a().volumeAt(9.0))
        film.run { toggleTrackKeyframe(0, 1.01, -30.0) }
        assertEquals("the one there goes", listOf(2.0), a().volKf.map { it.first })
        film.oneStep { clearTrackKeyframes(0) }
        assertFalse(a().hasAutomation)
        film.run { setAudioTrack(0, volumeDb = -3.0, muted = true) }
        assertEquals(-3.0 to true, a().volumeDb to a().muted)

        film.run { addTrackFx(0, "reverb"); toggleTrackFx(0, 0) }
        film.run { toggleTrackFx(0, 5) }
        val said = ArrayList<Long>()
        film.run { setTrackFxParams(0, 0, mapOf("mix" to 0.25)) { said += it } }
        film.run { setTrackFxParams(0, 0, emptyMap()) { said += it } }
        assertEquals(listOf(film.controller.snapshot.editSerial, -1L), said)
        assertEquals(0.25, a().afx.single().params["mix"]!!, 0.0)
        film.run { removeTrackFx(0, 0) }
        assertTrue(a().afx.isEmpty())
    }

    @Test fun theSoundEndsWithTheFilm() {
        film.openFilm()
        assertEquals(1, film.call { fadeSoundsAtEnd(listOf(111, 999), 4.0, true) }.getOrThrow())
        near(4.0, film.clip(111).end)
        near(5.0, film.clip(101).end)
        val x = film.seq.audio[0].transitions.single()
        assertEquals(111L to null, x.from to x.to)
        assertEquals("at most half the clip", 3.0, x.start, 1e-4)
        assertEquals(1, film.call { fadeSoundsAtEnd(listOf(110, 111), 4.0, false) }.getOrThrow())
        assertTrue(film.seq.audio[0].transitions.isEmpty())
        near(4.0, film.clip(111).end)
        film.run { setTrackFlag(a1, "locked", true) }
        val e = film.call { fadeSoundsAtEnd(listOf(111), 5.0, true) }.exceptionOrNull()
        assertEquals(Str.t(R.string.projectcontroller_fade_failed, locked), e?.message)
        assertEquals(Str.t(R.string.projectcontroller_no_music, 2), film.call { autoDuck(1, -12.0) }.exceptionOrNull()?.message)
        assertEquals(Str.t(R.string.projectcontroller_no_speech), film.call { autoDuck(0, -12.0) }.exceptionOrNull()?.message)
    }

    // ---------------------------------------------------------------- captions

    @Test fun aLineIsWrittenSplitJoinedAndSwapped() {
        film.openFilm()
        val typing = Any()
        film.run { setCaptionText(400, "Hello there f", typing) }
        film.run { setCaptionText(400, "Hello there friend!", typing) }
        assertEquals("a typing session", 1, film.steps)
        film.run { undo() }
        assertEquals("Hello there friend", film.caption(400).text)

        film.run { clearRedo() }
        assertEquals("Hello there" to "friend", film.controller.captionSplitTexts(film.caption(400), 0.52f))
        film.oneStep { splitCaption(400, 0.52f) }
        val right = film.state.captions.first { it.id != 400L && it.id != 401L }
        assertEquals(listOf("Hello there", "friend"), listOf(film.caption(400).text, right.text))
        assertEquals(listOf(0.52f, 0.52f, 1f), listOf(film.caption(400).end, right.start, right.end))
        film.refused(Str.t(R.string.capgesture_split_word)) { splitCaption(right.id, 0.8f) }
        film.refused(changed) { mergeCaptions(400, 401) }
        film.oneStep { mergeCaptions(400, right.id) }
        assertEquals("Hello there\nfriend", film.caption(400).text)
        assertEquals(1f, film.caption(400).end, 1e-4f)

        var ok: Boolean? = null
        film.oneStep { swapCaptionTexts(film.caption(400), film.caption(401)) { ok = it } }
        assertEquals(true to "Second line", ok to film.caption(400).text)
        film.refused(changed) { replaceCaptionTexts(listOf(CaptionTextEdit(400, "an old text", "x"))) { ok = it } }
        assertEquals(false, ok)
        film.engine.refuse("captions.setText", "caption 401 not found") { it.getLong("caption") == 401L }
        film.refused("caption 401 not found") {
            replaceCaptionTexts(listOf(CaptionTextEdit(400, film.caption(400).text, "ett"), CaptionTextEdit(401, film.caption(401).text, "två"))) { ok = it }
        }
    }

    @Test fun linesGoInWhereThereIsRoom() {
        film.openFilm()
        film.refused(Str.t(R.string.projectcontroller_caption_exists)) { addCaption(0.5f, "Krock", null, 1f) {} }
        var id = -1L
        film.oneStep { addCaption(1f, " ", null, 0.6f) { id = it } }
        assertEquals(Str.t(R.string.projectcontroller_new_caption), film.caption(id).text)
        assertEquals(1.6f, film.caption(id).end, 1e-3f)
        film.run { moveCaption(id, 0.2f); trimCaption(id, true, 0.1f); trimCaption(id, false, -0.12f) }
        assertEquals(listOf(1.32f, 1.68f), film.caption(id).let { listOf(it.start, it.end) }.map { Math.round(it * 100) / 100f })
        val had = film.steps
        film.run { moveCaption(id, 0.001f); trimCaption(id, true, 0f) }
        assertEquals("less than a frame", had, film.steps)
        film.run { clearRedo() }
        film.refused("captions overlap") { moveCaption(id, 1f) }
        film.oneStep { duplicateCaption(401) }
        val copy = film.state.captions.first { it.text == "Second line" && it.id != 401L }
        assertEquals(listOf(3f, 4f), listOf(copy.start, copy.end))
        film.refused(changed) { duplicateCaption(401) }
        film.run { deleteCaption(copy.id); deleteCaptions(listOf(id, 400)) }
        assertEquals(listOf(401L), film.state.captions.map { it.id })
    }

    @Test fun aWrittenLineAndItsNewTrackAreOneStepOrNothing() {
        film.openFilm()
        val said = ArrayList<Pair<Long?, Long?>>()
        val slot = CaptionSlot(3.2f, 1f, null)
        film.engine.refuse("captions.add", "a caption already covers that time")
        film.refused(Str.t(R.string.projectcontroller_caption_exists)) { saveWrittenCaption(slot, "Ny rad", null, "Svenska") { c, t -> said += c to t } }
        film.engine.accept()
        film.refused(changed) { saveWrittenCaption(slot, "Ny rad", 77, "Svenska") { c, t -> said += c to t } }
        film.refused(changed) { saveWrittenCaption(slot.copy(problem = CaptionSlotProblem.NO_ROOM), "Ny rad", null, "Svenska") { c, t -> said += c to t } }
        assertEquals(List(3) { null to null }, said)
        said.clear()
        film.oneStep { saveWrittenCaption(slot, "Ny rad", null, "Svenska") { c, t -> said += c to t } }
        val (c, t) = said.single()
        assertEquals("Ny rad" to t, film.caption(c!!).let { it.text to it.track })
        assertEquals("Svenska", film.seq.captionTracks.first { it.id == t }.name)
    }

    @Test fun aCaptionTracksLookNameAndRemoval() {
        film.openFilm()
        film.oneStep { setCaptionStyle(40, mapOf("wordColor" to "#ff0000", "size" to 60)) }
        film.run { renameCaptionTrack(40, "  Svenska ") }
        val t = film.seq.captionTracks.single()
        assertEquals("Svenska", CaptionStyle.shownName(t.name))
        assertEquals("the word's colour survives the new name", 0xFFFF0000.toInt() to 60f, t.style.wordColor to t.style.size)
        val had = film.steps
        film.run { renameCaptionTrack(40, "  "); setCaptionStyle(99, mapOf("size" to 10)) }
        assertEquals(had, film.steps)
        film.run { setCaptionTrackVisible(40, false) }
        assertTrue(film.seq.captions.isEmpty())
        assertEquals(2, film.seq.hiddenCaptions.size)
        film.refused(changed) { deleteCaptionTracks(listOf(40)) }
        val shown = film.controller.captionTracks.single()
        film.refused(changed) { deleteCaptionTrack(40, shown.name, shown.count + 1) }
        film.oneStep { deleteCaptionTrack(40, shown.name, shown.count) }
        assertTrue(film.seq.captionTracks.isEmpty() && film.seq.hiddenCaptions.isEmpty())
        assertEquals(Str.t(R.string.captionfit_empty), film.controller.fitCaptionsToSafeArea(40, "tiktok"))
        var made = -1L
        film.run { newCaptionTrack("Engelska") { made = it } }
        assertEquals(listOf(made), film.seq.captionTracks.map { it.id })
    }

    // ---------------------------------------------------------------- the projects page

    private fun names() = film.controller.listProjects().associate { it.id to it.name }

    @Test fun aNewProjectLeavesTheOldOneSaved() {
        film.openFilm()
        film.run { move(film.ui(101), 6f, v1, false) }
        film.run { newProject("Ny", 1080, 1920, 30.0) }
        assertEquals(6.0, film.savedStart("film", 101)!!, 1e-6)
        assertEquals(listOf(1080, 1920), listOf(film.seq.width, film.seq.height))
        assertEquals(30.0, film.controller.snapshot.fps, 0.0)
        assertTrue(film.state.clips.isEmpty())
        assertEquals(Str.t(R.string.projectcontroller_new_project, "Ny"), film.messages.last())
        film.run { openProject("film") }
        near(6.0, film.clip(101).start)
        assertEquals("Ny", names().filterKeys { it != "film" }.values.single())
    }

    @Test fun projectsAreCopiedRenamedAndDeleted() {
        film.openFilm()
        film.run { duplicateProject("film") }
        val (copy, name) = names().entries.single { it.key != "film" }
        assertEquals(Str.t(R.string.projectcontroller_copy_name, "Filmen"), name)
        near(2.0, film.savedStart(copy, 101)!!)
        film.run { renameProject(copy, "Reservfilmen") }
        assertEquals("Reservfilmen", names()[copy])
        film.run { deleteProject("film") }
        assertEquals("the open one stays", listOf(Str.t(R.string.projectcontroller_open_another_first)), film.messages.toList())
        film.run { deleteProject(copy) }
        assertEquals(setOf("film"), names().keys)
        film.messages.clear()
        film.run { openProject(copy) }
        film.run { renameProject(copy, "Spöke") }
        val missing = Str.t(R.string.projectcontroller_project_missing)
        assertEquals(listOf(missing, Str.t(R.string.projectcontroller_rename_failed_reason, missing)), film.messages.toList())
        assertEquals("nor written back by its name", setOf("film"), names().keys)
        assertEquals("film", film.controller.currentId)
    }

    @Test fun anEarlierVersionComesBackBesideTheProject() {
        film.openFilm()
        film.run { move(film.ui(101), 6f, v1, false) }
        film.call { save() }
        val version = film.controller.versions("film").first()
        film.run { restoreVersion("film", version.stamp) }
        val back = names().keys.single { it != "film" }
        assertEquals(listOf(Str.t(R.string.projectcontroller_version_restored, names().getValue(back))), film.messages.toList())
        film.run { openProject(back) }
        assertTrue(film.has(100) && film.has(101))
        film.messages.clear()
        film.run { restoreVersion("film", 1L) }
        assertEquals("one that isn't there makes no project", 2, names().size)
        assertEquals(1, film.messages.size)
    }

    @Test fun theFramesFormatChangesOnlyWhenTheEngineTakesIt() {
        film.openFilm()
        film.engine.refuse("sequence.settings", "too large")
        film.refused(Str.t(R.string.projectcontroller_change_failed, "too large")) { setSequenceSettings(720, 1280, 25.0, null) }
        film.engine.accept()
        film.messages.clear()
        film.oneStep { setSequenceSettings(720, 1280, 25.0, 44100) }
        assertEquals(listOf(720, 1280, 44100), listOf(film.seq.width, film.seq.height, film.seq.sampleRate))
        assertFalse("still in the middle", film.clip(100).hasMotion(720, 1280))
        assertEquals(Str.t(R.string.projectcontroller_sequence_now, 720, 1280, "25"), film.messages.first())
    }
}
