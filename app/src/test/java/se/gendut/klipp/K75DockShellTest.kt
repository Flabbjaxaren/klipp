package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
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
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.ClipboardInfo
import se.gendut.klipp.engine.PasteWhat
import se.gendut.klipp.engine.SpeedRamp
import se.gendut.klipp.engine.TransitionLooks
import se.gendut.klipp.engine.TransitionType

/** The dock, the cards over the timeline and the edit page's menus: what each selection offers, and what a press does. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75DockShellTest {
    @get:Rule val rule = createComposeRule()

    /** [FakeProps] that also notes a transition's new type. */
    private class Props(val fake: FakeProps = FakeProps()) : PropsBackend by fake {
        val types = ArrayList<Triple<Long, String, Boolean>>()
        override fun setTransitionType(transition: Long, effect: String, reverse: Boolean) { types += Triple(transition, effect, reverse) }
    }

    private val calls = ArrayList<String>()
    private val notices = ArrayList<String>()

    @Before fun clean() = TransitionLooks.blur.clear()
    @After fun cleanAgain() = TransitionLooks.blur.clear()

    private fun c(id: Long, kind: ClipKind, track: Int, start: Float, len: Float, link: Long? = null, hold: Boolean = false) =
        Clip(id, "klipp$id.mp4", kind, track, start, len, 1f, 40f, 0, link = link, hold = hold)

    private fun film() = listOf(
        c(1, ClipKind.VIDEO, 2, 0f, 8f, 9), c(2, ClipKind.AUDIO, 3, 0f, 8f, 9),
        c(3, ClipKind.VIDEO, 2, 8f, 4f), c(4, ClipKind.VIDEO, 2, 12f, 3f, hold = true),
        c(5, ClipKind.TITLE, 0, 2f, 3f), c(6, ClipKind.ADJUST, 1, 6f, 3f),
        c(7, ClipKind.MUSIC, 4, 0f, 12f), c(8, ClipKind.AUDIO, 3, 8f, 4f),
    )

    private fun state(props: PropsBackend? = Props()) = EditorState(film()).apply {
        this.props = props
        playhead = 3f
        onNotice = { notices += it }
        onCopyClips = { ids -> calls += "copy ${ids.sorted()}" }
        onCopyToSource = { calls += "source $it" }
        onPasteClips = { at, insert -> calls += "paste $at $insert" }
        onPasteAttributes = { ids, what -> calls += "attributes ${ids.sorted()} ${what.motion} ${what.opacity} ${what.color} ${what.picture} ${what.volume} ${what.soundFx}" }
        onBeatMarkers = { calls += "beats $it" }
        onReframe = { calls += "reframe $it" }
        onFollowPerson = { calls += "follow $it" }
        onSpeedRamp = { id, r -> calls += "ramp $id ${r.name}" }
        onAddAction = { calls += "add ${it.name}" }
    }

    private fun dock(st: EditorState, gs: GradeState = GradeState()) {
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalGradeState provides gs) { Box { Dock(st, { 0f }, emptyList()) } } } }
        rule.waitForIdle()
    }

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun tapText(text: String) { rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun ui(f: () -> Unit) { rule.runOnUiThread(f); rule.waitForIdle() }

    /** Every tag on the screen that begins with [prefix], without it. */
    private fun tags(prefix: String): Set<String> = rule.onAllNodes(SemanticsMatcher("tag $prefix…") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }).fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag].removePrefix(prefix) }.toSet()

    // ------------------------------------------------------------------ what each clip offers

    @Test fun everyKindOfClipHasItsOwnRow() {
        val st = state()
        dock(st)
        val picture = setOf("delete", "picture", "copy", "split", "speed", "more")
        val sound = setOf("delete", "split", "volume", "afx", "speed", "more")
        val title = setOf("delete", "editText", "copy", "split", "label", "power")
        for ((id, want) in listOf(1L to picture, 4L to picture, 6L to picture, 2L to sound, 7L to sound, 5L to title)) {
            ui { st.selected = id }
            assertEquals("clip $id on tracks", want, tags("ctx:"))
        }
        // the magnetic timeline has no paste: a title loses Copy and gets the storyline's commands
        ui { st.magnetic = true }
        assertEquals(title - "copy" + "magnetic", tags("ctx:"))
        // simple mode: the everyday actions, the sound only where the clip has any
        ui { st.switchMode(true); st.selected = 1L }
        assertEquals(setOf("split", "speed", "volume", "filter", "picture", "delete"), tags("ctx:"))
        ui { st.selected = 3L }
        assertEquals(setOf("split", "speed", "filter", "picture", "delete"), tags("ctx:"))
        ui { st.selected = 5L }
        assertEquals(setOf("delete", "editText", "split", "power"), tags("ctx:"))
        ui { st.selected = 7L }
        assertEquals(sound, tags("ctx:"))
    }

    @Test fun withoutTheEngineThePropertiesAreNotOffered() {
        val st = state(props = null).apply { onCopyClips = null; onCopyToSource = null; onAddAction = null }
        dock(st)
        assertFalse("nothing selected, nothing to add", has("dock"))
        ui { st.selected = 1L }
        assertEquals(setOf("delete", "split", "speed", "more"), tags("ctx:"))
        ui { st.selected = 7L }
        assertEquals(setOf("delete", "split", "speed", "more"), tags("ctx:"))
        ui { st.selected = 5L }
        assertEquals(setOf("delete", "split", "label", "power"), tags("ctx:"))
        ui { st.switchMode(true) }
        assertEquals(setOf("delete", "split", "power"), tags("ctx:"))
        ui { st.selected = 1L }
        assertEquals(setOf("split", "speed", "delete"), tags("ctx:"))
        ui { st.selected = 7L }
        assertEquals(setOf("delete", "split", "speed", "more"), tags("ctx:"))
    }

    @Test fun moreHoldsTheRestForEachKind() {
        val st = state()
        dock(st)
        fun more(id: Long): Set<String> { ui { st.selected = id }; ui { st.dockRow = DockRow.MORE }; return tags("ctx:") }
        val moving = setOf("reverse", "beats", "reframe", "followPerson")
        assertEquals(moving + setOf("ripple", "freeze", "label", "power"), more(1))
        assertEquals("a freeze frame has no direction to turn and no face to follow", setOf("ripple", "freeze", "beats", "label", "power"), more(4))
        assertEquals(setOf("ripple", "copy", "reverse", "beats", "label", "power"), more(2))
        assertEquals(setOf("ripple", "beats", "label", "power"), more(6))
        ui { st.magnetic = true }
        assertEquals(moving + setOf("freeze", "magnetic", "label", "power"), more(1))
        ui { st.switchMode(true) }
        assertEquals(moving + setOf("freeze", "power"), more(1))
        assertEquals(setOf("freeze", "beats", "power"), more(4))
        assertEquals(setOf("reverse", "beats", "power"), more(7))
        assertEquals(setOf("power"), more(5))
    }

    @Test fun moresActionsReachTheirClip() {
        val st = state()
        dock(st)
        ui { st.selected = 1L }
        tap("ctx:more"); tap("ctx:beats"); tap("ctx:reframe"); tap("ctx:followPerson")
        assertEquals(listOf("beats 1", "reframe 1", "follow 1"), calls)
        tap("ctx:power")
        assertFalse(st.clips.first { it.id == 1L }.enabled)
        assertFalse("its own sound goes with it", st.clips.first { it.id == 2L }.enabled)
        assertTrue(st.clips.first { it.id == 3L }.enabled)
        tap("ctx:power")
        assertTrue(st.clips.first { it.id == 1L }.enabled)
        // ripple delete: the row goes back, the clip is on its way out
        tap("ctx:ripple")
        assertEquals(listOf(1L), st.removing.toList())
        assertNull(st.selected)
        ui { st.finishRemove(1L) }
        assertEquals("what followed closed up", 0f, st.clips.first { it.id == 3L }.start, 1e-4f)
    }

    @Test fun aLockedTrackRefusesTheDocksActions() {
        val st = state()
        st.setTrackFlag(2, "locked", true)
        val before = st.clips
        dock(st)
        ui { st.selected = 1L }
        tap("ctx:delete"); tap("ctx:split"); tap("ctx:speed"); tapText("200%")
        assertEquals(before, st.clips)
        assertTrue(st.removing.isEmpty())
        assertEquals(List(3) { Str.t(R.string.model_track_locked) }, notices)
        assertEquals(0, st.undoCount)
    }

    @Test fun splitNeedsThePlayheadInsideTheClip() {
        val st = state()
        dock(st)
        ui { st.selected = 3L }
        tap("ctx:split")
        ui { st.playhead = 8f }
        tap("ctx:split")
        assertEquals(listOf(Str.t(R.string.model_split_not_over), Str.t(R.string.model_split_at_edge)), notices)
        assertEquals(8, st.clips.size)
        ui { st.playhead = 10f }
        tap("ctx:split")
        assertEquals(9, st.clips.size)
        assertEquals(2f, st.clips.first { it.id == 3L }.length, 1e-4f)
        assertEquals("the later part is selected", 10f, st.clips.first { it.id == st.selected }.start, 1e-4f)
    }

    @Test fun openingThePictureBringsThePlayheadIntoTheClip() {
        val st = state()
        st.playing = true
        dock(st)
        ui { st.selected = 3L }
        tap("ctx:picture")
        assertEquals(8f, st.playhead, 0f)
        assertFalse(st.playing)
        assertTrue(st.inspecting)
        assertEquals(GROUP_PICTURE, st.inspectGroup)
        assertFalse("the dock steps aside for the sheet", has("dock"))
        // a clip the playhead is in: it stays
        ui { st.inspecting = false; st.playhead = 9f }
        tap("ctx:picture")
        assertEquals(9f, st.playhead, 0f)
        ui { st.inspecting = false; st.selected = 7L }
        tap("ctx:afx")
        assertEquals("propTab:afx", st.openTab)
        assertEquals(0, st.inspectGroup)
    }

    // ------------------------------------------------------------------ rows of steps

    @Test fun speedStepsAndRampAndTheWayBack() {
        val st = state()
        dock(st)
        ui { st.selected = 1L }
        tap("ctx:speed")
        tapText("200%")
        val fast = st.clips.first { it.id == 1L }
        assertEquals(2f, fast.speed, 1e-4f)
        assertEquals(4f, fast.length, 1e-4f)
        assertEquals("the next clip follows", 4f, st.clips.first { it.id == 3L }.start, 1e-4f)
        tap("speed:ramp")
        val ramp = SpeedRamp.entries.last()
        tap("ramp:${ramp.name}")
        assertEquals(listOf("ramp 1 ${ramp.name}"), calls)
        assertEquals(DockRow.NONE, st.dockRow)
        tap("ctx:speed")
        rule.onNodeWithContentDescription(Str.t(R.string.app_back)).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertTrue(has("ctx:speed"))
        // simple mode has the steps only
        ui { st.switchMode(true) }
        tap("ctx:speed")
        assertFalse(has("speed:ramp")); assertFalse(has("speed:custom"))
        tapText("50%")
        assertEquals(0.5f, st.clips.first { it.id == 1L }.speed, 1e-4f)
    }

    @Test fun freezeAsksTheEngineAndOnlyForVideo() {
        val st = state()
        val frozen = ArrayList<Triple<Long, Float, Float>>()
        st.backend = object : EditBackend {
            override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) = Unit
            override fun trim(old: Clip, updated: Clip, ripple: Boolean) = Unit
            override fun split(id: Long, at: Float) = Unit
            override fun remove(id: Long, ripple: Boolean) = Unit
            override fun undo() = Unit
            override fun redo() = Unit
            override fun freezeFrame(id: Long, at: Float, seconds: Float) { frozen += Triple(id, at, seconds) }
            override fun setReverse(ids: List<Long>, reverse: Boolean) { calls += "reverse $ids $reverse" }
        }
        dock(st)
        ui { st.selected = 1L }
        tap("ctx:more"); tap("ctx:freeze"); tap("freeze:3")
        assertEquals(listOf(Triple(1L, 3f, 3f)), frozen)
        assertEquals(DockRow.NONE, st.dockRow)
        // past the clip's end: its last frame
        ui { st.selected = 3L; st.playhead = 40f }
        tap("ctx:more"); tap("ctx:freeze"); tap("freeze:1")
        assertEquals(12f - FRAME, frozen.last().second, 1e-4f)
        // an adjustment clip has no frame to hold, a freeze frame no direction
        ui { st.freezeFrame(6L, 7f, 1f); st.toggleReverse(4L); st.toggleReverse(5L) }
        assertEquals(2, frozen.size)
        assertEquals(listOf(R.string.model_freeze_video_only, R.string.model_freeze_no_direction, R.string.model_reverse_av_only).map { Str.t(it) }, notices)
        ui { st.selected = 7L }
        tap("ctx:more"); tap("ctx:reverse")
        assertEquals(listOf("reverse [7] true"), calls)
    }

    @Test fun aLabelIsSetTakenAwayAndUndone() {
        val st = state()
        dock(st)
        ui { st.selected = 1L }
        tap("ctx:more"); tap("ctx:label"); tap("label:GREEN")
        assertEquals(ClipLabel.GREEN, st.clips.first { it.id == 1L }.label)
        assertEquals("the linked sound too", ClipLabel.GREEN, st.clips.first { it.id == 2L }.label)
        assertNull(st.clips.first { it.id == 3L }.label)
        ui { st.undo() }
        assertNull(st.clips.first { it.id == 1L }.label)
        ui { st.redo() }
        tap("ctx:more"); tap("ctx:label"); tap("label:none")
        assertNull(st.clips.first { it.id == 2L }.label)
    }

    @Test fun theVolumeOfAPictureIsItsSoundsAndAKeyedOneIsOffInSimpleMode() {
        val props = Props()
        props.fake.p = ClipProps(2L, "klipp2", true, null, null, levelDb = -6f)
        val st = state(props).apply { switchMode(true); selected = 1L }
        dock(st)
        tap("ctx:volume")
        assertTrue(has("dockVolume"))
        rule.onNodeWithText(Str.t(R.string.app_volume)).assertExists()
        ui { props.fake.p = props.fake.p.copy(kf = mapOf("level" to listOf(UiKf(1f, 1L, "Linear", listOf(-6.0))))) }
        rule.onNodeWithText(Str.t(R.string.simple_reason_volume_curve)).assertExists()
        rule.onNodeWithTag("prop:level").assertIsNotEnabled()
        // advanced mode: the slider sets the keyframe at the playhead, and says so
        ui { st.switchMode(false); st.selected = 2L }
        tap("ctx:volume")
        rule.onNodeWithText(Str.t(R.string.app_clip_volume_keyframe)).assertExists()
        assertTrue("nothing was written by looking", props.fake.log.isEmpty())
    }

    // ------------------------------------------------------------------ copy and paste

    @Test fun pasteAttributesFollowsWhatWasCopied() {
        val st = state()
        dock(st)
        ui { st.selected = 1L; st.clipboard = ClipboardInfo(1, picture = false, title = false, sound = true, soundFx = true) }
        tap("ctx:copy"); tap("copy:attributes")
        assertEquals(setOf("volume", "soundfx", "paste"), tags("attr:"))
        tap("attr:volume"); tap("attr:soundfx")
        rule.onNodeWithTag("attr:paste").assertIsNotEnabled()
        tap("attr:soundfx"); tap("attr:paste")
        assertEquals(listOf("attributes [1, 2] false false false false false true"), calls)
        // a title: its place and opacity, no colour
        ui { st.clipboard = ClipboardInfo(1, picture = false, title = true, sound = false, soundFx = false) }
        tap("ctx:copy"); tap("copy:attributes")
        assertEquals(setOf("motion", "opacity", "paste"), tags("attr:"))
        tap("attr:motion"); tap("attr:paste")
        assertEquals("attributes [1, 2] false true false false false false", calls.last())
    }

    @Test fun attributesAreNotPastedOntoALockedTrack() {
        val st = state()
        st.setTrackFlag(3, "locked", true)
        st.pasteAttributes(listOf(1L, 2L), PasteWhat(motion = true))
        assertEquals(listOf("attributes [1] true false false false false false"), calls)
        assertEquals(listOf(Str.t(R.string.model_locked_left)), notices)
        st.pasteAttributes(listOf(1L), PasteWhat())
        st.pasteAttributes(listOf(2L), PasteWhat(volume = true))
        assertEquals("nothing chosen, or only locked: nothing pasted", 1, calls.size)
        st.pasteClips(true)
        assertEquals("an empty clipboard pastes nothing", 1, calls.size)
    }

    @Test fun theAddRowPastesOnTracksOnlyAndSimpleModeHasItsOwnFive() {
        val st = state().apply { clipboard = ClipboardInfo(1, picture = true, title = false, sound = false, soundFx = false); playing = true }
        dock(st)
        assertEquals(setOf("paste", "media", "sound", "title", "captions", "voice"), tags("add:"))
        tap("add:paste"); tap("paste:over")
        assertEquals(listOf("paste 3.0 false"), calls)
        assertFalse("pasting stops the film", st.playing)
        for (t in listOf("media", "sound", "title", "captions", "voice")) tap("add:$t")
        ui { st.magnetic = true }
        assertFalse(has("add:paste"))
        ui { st.switchMode(true) }
        assertEquals(setOf("media", "sound", "title", "filter", "format"), tags("add:"))
        for (t in listOf("media", "sound", "title", "filter", "format")) tap("add:$t")
        assertEquals(listOf("MEDIA", "SOUND", "TITLE", "CAPTIONS", "VOICE", "MEDIA", "SOUND", "TITLE", "FILTER", "FORMAT").map { "add $it" }, calls.drop(1))
    }

    // ------------------------------------------------------------------ several selected

    @Test fun aGroupsRowFollowsWhatIsInIt() {
        val st = state()
        st.captions = listOf(UiCaption(70, 1f, 2f, "Hej"), UiCaption(71, 3f, 4f, "Hopp"))
        dock(st)
        ui { st.lassoSelect(setOf(1L, 3L)) }
        assertTrue(has("multiBar"))
        assertEquals(setOf("delete", "ripple", "label", "more"), tags("multi:"))
        tap("multi:more"); tap("multi:power")
        assertEquals(setOf(1L, 2L, 3L), st.clips.filter { !it.enabled }.map { it.id }.toSet())
        // without copy and paste the row has the places: on/off and syncing are in it
        ui { st.magnetic = true }
        assertEquals(setOf("delete", "ripple", "label", "power"), tags("multi:"))
        assertTrue(has("syncAudio"))
        tap("multi:label"); tap("label:TEAL")
        assertEquals(setOf(1L, 2L, 3L), st.clips.filter { it.label == ClipLabel.TEAL }.map { it.id }.toSet())
        ui { st.switchMode(true) }
        assertEquals(setOf("delete", "ripple", "power"), tags("multi:"))
        // captions alone: only Delete
        ui { st.clearSelection(); st.multiCaptions = setOf(70L, 71L) }
        assertEquals(setOf("delete"), tags("multi:"))
        tap("multi:delete")
        assertTrue(st.captions.isEmpty())
        assertFalse(st.groupSelected)
    }

    @Test fun groupingAndSyncingNeedTwoSources() {
        val asked = ArrayList<String>()
        val st = state()
        st.backend = object : EditBackend {
            override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) = Unit
            override fun trim(old: Clip, updated: Clip, ripple: Boolean) = Unit
            override fun split(id: Long, at: Float) = Unit
            override fun remove(id: Long, ripple: Boolean) = Unit
            override fun undo() = Unit
            override fun redo() = Unit
            override fun setGrouped(ids: List<Long>, grouped: Boolean) { asked += "group ${ids.sorted()} $grouped" }
            override fun syncByAudio(ids: List<Long>) { asked += "sync ${ids.sorted()}" }
        }
        dock(st)
        ui { st.multi = setOf(1L, 2L) }
        tapText(Str.t(R.string.app_group))
        tap("multi:more"); tap("syncAudio")
        assertTrue("a picture and its own sound are one source", asked.isEmpty())
        assertEquals(List(2) { Str.t(R.string.model_select_two_clips) }, notices)
        ui { st.multi = setOf(1L, 2L, 3L) }
        tapText(Str.t(R.string.app_group))
        tap("multi:more"); tap("syncAudio")
        assertEquals(listOf("group [1, 2, 3] true", "sync [1, 2, 3]"), asked)
        // a whole compound clip can be broken up, a part of it only grouped anew
        ui { st.commit(st.clips.map { if (it.id in setOf(1L, 2L, 3L)) it.copy(group = 5L) else it }) }
        tapText(Str.t(R.string.app_ungroup))
        assertEquals("group [1, 2, 3] false", asked.last())
        ui { st.multi = setOf(1L, 3L) }
        rule.onNodeWithText(Str.t(R.string.app_group)).assertExists()
        ui { st.setTrackFlag(2, "locked", true) }
        ui { st.trackStates = st.trackStates.mapIndexed { i, t -> if (i == 2) t.copy(locked = true) else t } }
        tapText(Str.t(R.string.app_group))
        assertEquals(3, asked.size)
        assertEquals(Str.t(R.string.model_track_locked), notices.last())
    }

    // ------------------------------------------------------------------ simple mode's badges

    @Test fun oneBadgeOpensAtOnceAndSeveralHaveARow() {
        val st = state()
        st.clipExtras = mapOf(7L to ClipExtras(afx = listOf(AfxSnap(2, "parametric_eq", true, emptyMap()))))
        ui { st.switchMode(true) }
        dock(st)
        ui { st.selected = 7L }
        tap("ctx:more"); tap("ctx:badges")
        assertTrue(has("badgeDialog"))
        tap("badge:toggle")
        assertFalse(has("badgeDialog"))
        assertEquals(listOf("togglefx 2"), (st.props as Props).fake.log)
        ui { st.clipExtras = mapOf(7L to ClipExtras(keyed = setOf("level"), afx = listOf(AfxSnap(2, "parametric_eq", false, emptyMap())))) }
        tap("ctx:badges")
        assertTrue(has("badgeBar"))
        assertTrue(has("badge:KEYFRAMES")); assertTrue(has("badge:SOUND_FX"))
        tap("badge:SOUND_FX")
        rule.onNodeWithText(Str.t(R.string.simple_badge_off)).assertExists()
        tap("badge:remove")
        assertEquals("delfx 2", (st.props as Props).fake.log.last())
        assertFalse(has("badgeDialog"))
    }

    // ------------------------------------------------------------------ gaps and transitions

    @Test fun aGapIsClosedOrLetGo() {
        val st = EditorState(listOf(c(1, ClipKind.VIDEO, 2, 0f, 4f), c(2, ClipKind.VIDEO, 2, 7f, 4f))).apply { magnetic = true; onNotice = { notices += it } }
        dock(st)
        ui { st.selectedGap = MGap(4f, 7f) }
        assertTrue(has("gapBar"))
        tap("gap:done")
        assertNull(st.selectedGap)
        assertFalse(has("gapBar"))
        // Position mode closes nothing up, and says so
        ui { st.positionMode = true; st.selectedGap = MGap(4f, 7f) }
        tap("gap:delete")
        assertEquals(listOf(Str.t(R.string.magnetic_gap_position)), notices)
        assertEquals(7f, st.clips.first { it.id == 2L }.start, 0f)
        ui { st.positionMode = false }
        tap("gap:delete")
        assertEquals(4f, st.clips.first { it.id == 2L }.start, 1e-4f)
        assertNull(st.selectedGap)
        assertTrue(st.mag().gaps().isEmpty())
        ui { st.undo() }
        assertEquals(listOf(MGap(4f, 7f)), st.mag().gaps())
        // off the magnetic timeline a gap is nothing to select
        ui { st.selectedGap = MGap(4f, 7f); st.magnetic = false }
        assertFalse(has("gapBar"))
    }

    private fun cards(st: EditorState) {
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize()) {
                    TransitionCard(st, Modifier.align(Alignment.TopCenter))
                    CutBar(st, Modifier.align(Alignment.Center))
                    Dock(st, { 0f }, emptyList(), Modifier.align(Alignment.BottomCenter))
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun anEditPointGetsATransitionOfTheChosenLength() {
        val st = state()
        cards(st)
        ui { st.selectCut(UiCut(2, 8f, 1L, 3L)) }
        assertEquals(TransitionType.entries.map { it.effect }.toSet(), tags("cut:"))
        tap("cutlen:2.0"); tap("cut:push")
        assertEquals(listOf("addcut 3 push 2.0"), (st.props as Props).fake.log)
        assertNull(st.selectedCut)
        assertEquals(42L, st.selectedTransition)
        // between two sounds: a crossfade only
        ui { st.selectCut(UiCut(3, 8f, 2L, 8L)) }
        assertNull(st.selectedTransition)
        assertEquals(setOf("cross_dissolve"), tags("cut:"))
        // clips that no longer meet: the card goes
        ui { st.commit(st.clips.map { if (it.id == 8L) it.copy(start = 9f) else it }) }
        assertFalse(has("cutbar"))
    }

    @Test fun aTransitionsCardFollowsItsKind() {
        val st = state()
        val props = st.props as Props
        st.transitions = listOf(
            UiTransition(20, 2, 7.5f, 8.5f, effect = "whip", from = 1L, to = 3L),
            UiTransition(21, 2, 0f, 1f, anchor = -1, effect = "dip_to_white", to = 1L),
            UiTransition(22, 2, 14f, 15f, anchor = 1, effect = "dip_to_black", from = 4L),
            UiTransition(23, 3, 7.5f, 8.5f, from = 2L, to = 8L),
        )
        cards(st)
        ui { st.selectedTransition = 20L }
        assertTrue(has("transitionCard")); assertTrue(has("prop:transition:blur"))
        rule.onNodeWithText("klipp1.mp4 → klipp3.mp4").assertExists()
        tap("transition:reverse"); tap("transition:cross_zoom")
        assertEquals(listOf(Triple(20L, "whip", true), Triple(20L, "cross_zoom", false)), props.types)
        // a fade: to black, white or as in the cinema, no direction and no blur – and the moves a video clip's edge can have
        ui { st.selectedTransition = 21L }
        rule.onNodeWithText(Str.t(R.string.app_fade_in_from_white)).assertExists()
        assertEquals(TransitionType.entries.map { it.effect }.toSet() + setOf("remove", "done"), tags("transition:"))
        assertFalse(has("prop:transition:blur"))
        ui { st.selectedTransition = 22L }
        rule.onNodeWithText(Str.t(R.string.app_fade_out)).assertExists()
        // a crossfade between sounds has a length only
        ui { st.selectedTransition = 23L }
        rule.onNodeWithText(Str.t(R.string.app_crossfade)).assertExists()
        assertEquals(setOf("remove", "done"), tags("transition:"))
        tap("transition:done")
        assertNull(st.selectedTransition)
        assertFalse(has("transitionCard"))
        ui { st.selectedTransition = 23L }
        tap("transition:remove")
        assertEquals("remove 23", props.fake.log.last())
        assertNull(st.selectedTransition)
    }

    @Test fun aMoveOnAClipsOwnEdgeHasItsDirectionAndBlur() {
        val st = state()
        val props = st.props as Props
        val whip = UiTransition(30, 2, 0f, 1f, anchor = -1, effect = "whip", to = 1L)
        st.transitions = listOf(
            whip, UiTransition(31, 2, 14f, 15f, anchor = 1, effect = "push", from = 4L),
            UiTransition(32, 2, 14f, 15f, anchor = 1, effect = "light_leak", from = 4L),
            // a title's fade is only its opacity
            UiTransition(33, 0, 2f, 3f, anchor = -1, to = 5L),
        )
        cards(st)
        ui { st.selectedTransition = 30L }
        rule.onNodeWithText(Str.t(R.string.properties_fade_in) + " · " + TransitionType.WHIP.label).assertExists()
        assertTrue(has("prop:transition:blur")); assertTrue(has("prop:transition:length"))
        tap("transition:reverse"); tap("transition:radial_blur")
        assertEquals(listOf(Triple(30L, "whip", true), Triple(30L, "radial_blur", false)), props.types)
        // the push has a direction but no blur, the light leak neither
        ui { st.selectedTransition = 31L }
        assertTrue(has("transition:reverse")); assertFalse(has("prop:transition:blur"))
        ui { st.selectedTransition = 32L }
        assertFalse(has("transition:reverse")); assertFalse(has("prop:transition:blur"))
        ui { st.selectedTransition = 33L }
        assertEquals(setOf("cross_dissolve", "dip_to_white", "dip_to_black", "remove", "done"), tags("transition:"))
        // simple mode: the type and the length, and that there is more
        ui { st.switchMode(true); st.selectedTransition = 30L }
        assertFalse(has("transition:reverse")); assertFalse(has("prop:transition:blur")); assertFalse(has("transition:more"))
        ui { TransitionLooks.setBlur(null, 1L, 2f) }
        assertTrue(has("transition:more"))
    }

    @Test fun simpleModeTellsWhatATransitionHasThatItCannotShow() {
        val st = state().apply { switchMode(true) }
        val plain = UiTransition(20, 2, 7.5f, 8.5f, effect = "whip", from = 1L, to = 3L)
        st.transitions = listOf(plain)
        cards(st)
        ui { st.selectedTransition = 20L }
        assertFalse("centred, forward, the usual blur", has("transition:more"))
        assertFalse(has("transition:reverse")); assertFalse(has("prop:transition:blur"))
        ui { st.transitions = listOf(plain.copy(reverse = true)) }
        assertTrue(has("transition:more"))
        ui { st.transitions = listOf(plain.copy(cut = 8.3f)) }
        assertTrue("off the edit point", has("transition:more"))
        ui { st.transitions = listOf(plain.copy(effect = "cross_dissolve", reverse = true)) }
        assertFalse("a dissolve has no direction", has("transition:more"))
        ui { st.transitions = listOf(plain); TransitionLooks.setBlur(1L, 3L, 2f) }
        assertTrue("another blur", has("transition:more"))
        tap("transition:advanced")
        assertFalse(st.simple)
        assertTrue(has("prop:transition:blur"))
        assertFalse(has("transition:more"))
    }

    // ------------------------------------------------------------------ the chip and the pages

    @Test fun theChipNamesWhatIsSelected() {
        val st = state()
        st.captions = listOf(UiCaption(70, 1f, 2f, "Hej\nhopp"))
        var page = androidx.compose.runtime.mutableFloatStateOf(0f)
        rule.setContent { KlippTheme { SelectionChip(st, { page.floatValue }) } }
        rule.waitForIdle()
        assertFalse(has("selectionChip"))
        ui { st.selected = 1L }
        rule.onNodeWithText(Str.t(R.string.design_selection, "klipp1", 8f)).assertExists()
        ui { st.lassoSelectAll(setOf(1L, 3L), setOf(70L), add = false) }
        rule.onNodeWithText(Str.p(R.plurals.app_n_clips, 3, 3) + " · " + Str.p(R.plurals.app_n_captions, 1, 1)).assertExists()
        ui { st.clearSelection(); st.selectedCaption = 70L }
        rule.onNodeWithText("Hej hopp").assertExists()
        ui { page.floatValue = 2f }
        assertFalse("another page", has("selectionChip"))
        ui { page.floatValue = 0f; st.editView = EditView.TRANSCRIPT }
        assertFalse("the transcript", has("selectionChip"))
        ui { st.editView = EditView.TIMELINE; st.clearSelection(); st.magnetic = true; st.selectedGap = MGap(2f, 5f) }
        rule.onNodeWithText(Str.t(R.string.magnetic_gap_selection, 3f)).assertExists()
        tap("selection:clear")
        assertNull(st.selectedGap)
        assertFalse(has("selectionChip"))
    }

    @Test fun theSoundPagesTabsAreTheDock() {
        val st = state()
        val page = androidx.compose.runtime.mutableFloatStateOf(2f)
        val tabs = listOf(ToolTab("Ett", Ic.Sliders, "t:1"), ToolTab("Två", Ic.Bolt, "t:2", marked = true))
        rule.setContent { KlippTheme { Dock(st, { page.floatValue }, tabs) } }
        rule.waitForIdle()
        tap("t:2")
        assertEquals(1, st.audioTab)
        ui { st.selected = 1L }
        assertTrue("a clip selected elsewhere changes nothing here", has("t:1"))
        ui { page.floatValue = 1f }
        assertFalse("the color page without a control has no dock", has("dock"))
        ui { page.floatValue = 0f }
        assertTrue(has("ctx:delete"))
    }

    // ------------------------------------------------------------------ the edit page's row and menu

    @Test fun theEditPagesMenuTurnsEachModeOnAndOff() {
        val st = state().apply { experimental = true; markers = listOf(3f) }
        val tool = androidx.compose.runtime.mutableStateOf(Tool.SELECT)
        val toaster = Toaster()
        var settings = 0
        rule.setContent { KlippTheme { EditPage(st, tool.value, { tool.value = it }, toaster, onSettings = { settings++ }, onAppSettings = { settings += 10 }) } }
        rule.waitForIdle()
        tap("mode:magnet")
        assertFalse(st.magnet)
        assertEquals(Str.t(R.string.app_snapping_off), toaster.message)
        tap("mode:magnet")
        assertEquals(Str.t(R.string.app_snapping_on), toaster.message)
        tap("mode:link")
        assertFalse(st.linkedSelection)
        assertEquals(Str.t(R.string.app_linked_off), toaster.message)
        // the marker under the playhead goes, and comes back
        tap("marker:add")
        assertTrue(st.markers.isEmpty())
        tap("marker:add")
        assertEquals(listOf(3f), st.markers)
        tap("modes:menu"); tap("markers:clear")
        assertTrue(st.markers.isEmpty())
        tap("modes:menu")
        assertFalse("no markers to clear", has("markers:clear"))
        tap("mode:vol"); tap("mode:center")
        assertTrue(st.volLines); assertTrue(st.centerPlayhead)
        tap("mode:center")
        assertFalse(st.centerPlayhead)
        tap("menu:captions")
        assertEquals(listOf("add CAPTIONS"), calls)
        tap("modes:menu"); tap("projectTitle"); tap("appSettings")
        assertEquals(11, settings)
        // the Ripple tool belongs to tracks: the magnetic timeline has Position in its place
        tap("tool:menu"); tap("tool:RIPPLE")
        assertEquals(Tool.RIPPLE, tool.value)
        tap("modes:menu"); tap("mode:magnetic")
        assertTrue(st.magnetic)
        assertEquals(Tool.SELECT, tool.value)
        assertEquals(Str.t(R.string.magnetic_on), toaster.message)
    }

    @Test fun simpleModesRowHasNoToolsAndLinkingOnlyWhenItIsOff() {
        val st = state().apply { experimental = true; markers = listOf(1f) }
        val tool = androidx.compose.runtime.mutableStateOf(Tool.RAZOR)
        val links = ArrayList<Boolean>()
        st.onLinkedSelection = { links += it }
        st.onAddMarker = { calls += "marker $it" }
        st.onRemoveMarker = { calls += "unmark $it" }
        val toaster = Toaster()
        rule.setContent { KlippTheme { EditPage(st, tool.value, { tool.value = it }, toaster) } }
        rule.waitForIdle()
        tap("modes:menu"); tap("mode:simple")
        assertTrue(st.simple)
        assertEquals("simple mode's strip has the ordinary tool", Tool.SELECT, tool.value)
        assertFalse(has("tool:menu")); assertFalse(has("mode:magnet")); assertFalse(has("mode:link"))
        ui { st.linkedSelection = false }
        tap("mode:link")
        assertEquals(listOf(true), links)
        assertFalse(has("mode:link"))
        tap("marker:add")
        ui { st.playhead = 1f }
        tap("marker:add")
        assertEquals(listOf("marker 3.0", "unmark 1.0"), calls)
        assertEquals("the engine keeps the markers", listOf(1f), st.markers)
        tap("modes:menu")
        assertFalse(has("mode:magnetic")); assertFalse(has("mode:vol")); assertFalse(has("markers:clear"))
        tap("mode:simple")
        assertFalse(st.simple)
        assertEquals(Str.t(R.string.simple_mode_off), toaster.message)
    }

    // ------------------------------------------------------------------ the transport

    @Test fun simpleModesTransportStartsAgainAtTheEnd() {
        val st = state().apply { switchMode(true) }
        rule.setContent { KlippTheme { Transport(st) } }
        rule.waitForIdle()
        tap("simple:end")
        assertEquals(st.projectEnd, st.playhead, 0f)
        tap("simple:play")
        assertTrue(st.playing)
        assertEquals("from the start again", 0f, st.playhead, 0f)
        ui { st.playhead = 5f }
        tap("simple:play")
        assertFalse(st.playing)
        assertEquals(5f, st.playhead, 0f)
        tap("simple:start")
        assertEquals(0f, st.playhead, 0f)
    }

    @Test fun undoAndRedoAreOffWithNothingToDo() {
        val st = state()
        val pressed = ArrayList<String>()
        rule.setContent { KlippTheme { UndoRedo(st, { pressed += "undo"; st.undo() }, { pressed += "redo"; st.redo() }) } }
        rule.waitForIdle()
        rule.onNodeWithTag("undo").assertIsNotEnabled()
        rule.onNodeWithTag("redo").assertIsNotEnabled()
        ui { st.setLabel(listOf(3L), ClipLabel.RED) }
        tap("undo")
        rule.onNodeWithTag("undo").assertIsNotEnabled()
        tap("redo")
        assertEquals(listOf("undo", "redo"), pressed)
        assertEquals(ClipLabel.RED, st.clips.first { it.id == 3L }.label)
        // a change that has not become a step yet can be undone too
        ui { st.undo(); st.pendingChange = true }
        tap("undo")
        assertEquals("undo", pressed.last())
    }

    @Test fun anotherWayToSayTheCutIsAudio() {
        // the card's title for a sound's edit point is the transition's, its one choice a crossfade
        val st = state()
        cards(st)
        ui { st.selectCut(UiCut(3, 8f, 2L, 8L)) }
        rule.onNodeWithTag("cut:cross_dissolve").assertTextContains(Str.t(R.string.app_crossfade))
        rule.onNodeWithContentDescription(Str.t(R.string.app_deselect)).performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertNull(st.selectedCut)
        assertFalse(has("cutbar"))
    }
}
