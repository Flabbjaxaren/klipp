package se.gendut.klipp

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.AudioFxCatalog
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.ChromaKey
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.Follow
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.MotionBlur
import se.gendut.klipp.engine.Wheel
import se.gendut.klipp.engine.WindowTrack

/** Simple mode: what it can show of a grade, the badges for the rest and what their choices do, and the mode's own switches. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75DockSimpleTest {
    @get:Rule val rule = createComposeRule()

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun grade(vararg n: GradeNode) = ClipGrade(nodes = n.toList())
    private val drt = GradeNode(5, "OpenDRT", drt = Drt())
    private val warm = GradeNode(1, temp = 0.3f)

    // ------------------------------------------------------------------ the grade

    @Test fun simpleModeKnowsWhichGradesItCanShow() {
        assertTrue(SimpleGrade.fits(null))
        assertTrue(SimpleGrade.fits(ClipGrade()))
        assertFalse(SimpleGrade.fits(ClipGrade(nodes = emptyList())))
        assertTrue(SimpleGrade.fits(grade(warm.copy(gain = Wheel(master = 0.2f), contrast = 1.2f, sat = 0.5f, lut = "Film", lutMix = 0.4f))))
        assertFalse("a tinted wheel", SimpleGrade.fits(grade(warm.copy(gain = Wheel(x = 0.1f)))))
        assertFalse(SimpleGrade.fits(grade(warm.copy(gain = Wheel(y = 0.1f)))))
        assertFalse("a hue", SimpleGrade.fits(grade(warm.copy(hue = 0.2f))))
        assertFalse("a node turned off", SimpleGrade.fits(grade(warm.copy(enabled = false))))
        // log footage: OpenDRT, then the look
        assertTrue(SimpleGrade.fits(grade(warm, drt, GradeNode(6, "Look", lut = "Film"))))
        assertTrue(SimpleGrade.fits(grade(warm, drt, GradeNode(6))))
        assertFalse("two looks after it", SimpleGrade.fits(grade(warm, drt, GradeNode(6, lut = "a"), GradeNode(7, lut = "b"))))
        assertFalse("a look before it in a node of its own", SimpleGrade.fits(grade(warm, GradeNode(2, lut = "a"), drt)))
        assertFalse("converted twice", SimpleGrade.fits(grade(warm, drt, drt.copy(id = 7))))
        assertFalse("another node that does something", SimpleGrade.fits(grade(warm, GradeNode(2, sat = 0f))))
    }

    @Test fun aLookGoesAfterTheLogConversionAndKeepsItsStrength() {
        // no log: in the adjust node
        val plain = SimpleGrade.withLook(grade(warm), "Film", 0.5f)
        assertEquals("Film" to 0.5f, plain.nodes.single().let { it.lut to it.lutMix })
        val next = SimpleGrade.withLook(plain, "Natt")
        assertEquals("a new look keeps the strength", "Natt" to 0.5f, next.nodes.single().let { it.lut to it.lutMix })
        assertNull(SimpleGrade.withLook(plain, null).nodes.single().lut)
        // log: a node of its own after OpenDRT, the one in the adjust node moves there
        val log = SimpleGrade.withLook(grade(warm.copy(lut = "Film", lutMix = 0.7f), drt), "Natt")
        assertEquals(listOf(1, 5, 6), log.nodes.map { it.id })
        assertNull(log.nodes[0].lut)
        assertEquals("Natt" to 0.7f, log.nodes[2].let { it.lut to it.lutMix })
        assertEquals("the same node is used again", 3, SimpleGrade.withLook(log, "Film", 0.2f).nodes.size)
        val none = SimpleGrade.withLook(log, null)
        assertEquals(3, none.nodes.size)
        assertTrue(SimpleGrade.empty(none.nodes[2]))
        assertEquals(6, SimpleGrade.lookNode(log)!!.id)
        assertNull("no place for one yet", SimpleGrade.lookNode(grade(warm, drt)))
        assertEquals("one left in the adjust node is still the look", 1, SimpleGrade.lookNode(grade(warm.copy(lut = "a"), drt))!!.id)
    }

    @Test fun logFootageIsTurnedOnAndOffWithoutLosingTheLook() {
        val on = SimpleGrade.withLog(grade(warm.copy(lut = "Film", lutMix = 0.4f)), true, null)
        assertEquals(3, on.nodes.size)
        assertNull(on.nodes[0].lut)
        assertNotNull(on.nodes[1].drt)
        assertEquals("Film" to 0.4f, on.nodes[2].let { it.lut to it.lutMix })
        assertSame("already on", on, SimpleGrade.withLog(on, true, null))
        val off = SimpleGrade.withLog(on, false, null)
        assertEquals(listOf(warm.copy(lut = "Film", lutMix = 0.4f)), off.nodes)
        assertSame("already off", off, SimpleGrade.withLog(off, false, null))
        // OpenDRT in a node that holds more: only the conversion goes
        val mixed = SimpleGrade.withLog(grade(warm.copy(drt = Drt())), false, null)
        assertEquals(listOf(warm), mixed.nodes)
        // the chosen input, everywhere there is a conversion and nowhere else
        val input = SimpleGrade.withInput(on, "x")
        assertEquals(listOf(null, "x", null), input.nodes.map { it.drt?.input })
        assertEquals("x", SimpleGrade.drtFor("x").input)
        assertTrue(SimpleGrade.plainDrt(SimpleGrade.drtFor("x")))
        assertFalse(SimpleGrade.plainDrt(null))
    }

    @Test fun aFilterForAllClipsLeavesEachItsOwnConversion() {
        val from = grade(warm.copy(contrast = 1.3f, gain = Wheel(master = 0.2f), lut = "Film", lutMix = 0.6f))
        val to = grade(GradeNode(1, hue = 0.4f, gain = Wheel(x = 0.1f)), drt)
        val out = SimpleGrade.carry(from, to)
        val a = out.nodes[0]
        assertEquals(1.3f, a.contrast, 0f); assertEquals(0.3f, a.temp, 0f); assertEquals(0.2f, a.gain.master, 0f)
        assertEquals("its own stays", 0.4f, a.hue, 0f)
        assertEquals(0.1f, a.gain.x, 0f)
        assertNotNull(out.nodes[1].drt)
        assertEquals("Film" to 0.6f, out.nodes[2].let { it.lut to it.lutMix })
        assertSame(to, SimpleGrade.carry(ClipGrade(nodes = emptyList()), to))
        assertTrue(SimpleGrade.adjust(ClipGrade(nodes = emptyList())) { it.copy(sat = 0f) }.nodes.isEmpty())
    }

    @Test fun onAndOffAreOfferedOnlyWhenTheNodesAgree() {
        val g = grade(warm, GradeNode(2, sat = 0f))
        assertEquals(true, SimpleGrade.allOn(g))
        val off = SimpleGrade.setEnabled(g, false)
        assertEquals(false, SimpleGrade.allOn(off))
        assertNull(SimpleGrade.allOn(off.copy(nodes = off.nodes.mapIndexed { i, n -> n.copy(enabled = i == 0) })))
        assertEquals(g, SimpleGrade.setEnabled(off, true))
    }

    // ------------------------------------------------------------------ which badges

    private fun c(id: Long, kind: ClipKind, track: Int = 2, start: Float = 0f) = Clip(id, "c$id", kind, track, start, 4f, 0f, 9f, 0)
    private fun fx(index: Int, id: String, on: Boolean) = AfxSnap(index, id, on, emptyMap())
    private fun kinds(b: List<Badge>) = b.map { it.kind }

    @Test fun badgesTellWhatSimpleModeCannotShow() {
        val video = c(1, ClipKind.VIDEO)
        assertTrue(clipBadges(video, null, null).isEmpty())
        assertTrue("what simple mode has itself is no badge", clipBadges(video, ClipExtras(keyed = setOf("crop"), afx = listOf(fx(1, "denoise", true))), grade(warm)).isEmpty())
        val own = grade(warm.copy(hue = 1f))
        assertEquals(listOf(Badge(BadgeKind.COLOR, on = true, canToggle = true)), clipBadges(video, null, own))
        val some = own.copy(nodes = own.nodes + GradeNode(2, sat = 0f, enabled = false))
        assertEquals(listOf(Badge(BadgeKind.COLOR)), clipBadges(video, null, some))
        assertTrue("a sound has no color", clipBadges(c(1, ClipKind.AUDIO), null, own).isEmpty())
        val full = ClipGrade(layer = LayerFx(ChromaKey(), LayerMask(), BlendMode.SCREEN), mblur = MotionBlur(WindowTrack.EMPTY))
        assertEquals(listOf(BadgeKind.MASK, BadgeKind.KEY, BadgeKind.BLEND, BadgeKind.MOTION_BLUR), kinds(clipBadges(video, null, full)))
        assertEquals(listOf(BadgeKind.BLEND), kinds(clipBadges(video, ClipExtras(opacity = 50f), null)))
        assertEquals("an animated opacity is keyframes, not a blend", listOf(Badge(BadgeKind.KEYFRAMES, 2)), clipBadges(video, ClipExtras(keyed = setOf("opacity", "scale"), opacity = 50f), null))
        assertTrue(clipBadges(c(1, ClipKind.TITLE), ClipExtras(opacity = 50f), null).isEmpty())
        assertEquals(listOf(BadgeKind.FOLLOW, BadgeKind.PIN), kinds(clipBadges(c(1, ClipKind.TITLE), null, null, follows = true, pinned = true)))
        val rack = clipBadges(c(1, ClipKind.MUSIC), ClipExtras(afx = listOf(fx(1, "reverb", true), fx(2, "delay", false), fx(3, "denoise", true))), null)
        assertEquals(listOf(Badge(BadgeKind.SOUND_FX, 2, null, false)), rack)
        assertNull(trackBadge(TrackState()))
        assertEquals(Badge(BadgeKind.TRACK_FX, 1, false, true), trackBadge(TrackState(afx = listOf(fx(1, "reverb", false)))))
    }

    // ------------------------------------------------------------------ what a badge does

    private val props = FakeProps()
    private val pages = ArrayList<Int>()
    private val gs = GradeState()
    private fun state() = EditorState(listOf(
        c(1, ClipKind.VIDEO), c(2, ClipKind.TITLE, 0, 5f), c(3, ClipKind.AUDIO, 3, 5f),
    )).apply { props = this@K75DockSimpleTest.props; switchMode(true); onShowPage = { pages += it } }

    @Test fun removingABadgeRemovesOnlyThat() {
        val st = state()
        val act = BadgeActions(st, gs)
        gs.set(1, ClipGrade(nodes = listOf(warm.copy(hue = 1f)), layer = LayerFx(ChromaKey(), LayerMask(), BlendMode.SCREEN), mblur = MotionBlur(WindowTrack.EMPTY)))
        act.remove(1, Badge(BadgeKind.MASK))
        assertNull(gs.of(1).layer!!.mask); assertNotNull(gs.of(1).layer!!.key)
        act.remove(1, Badge(BadgeKind.KEY))
        assertEquals(LayerFx(blend = BlendMode.SCREEN), gs.of(1).layer)
        act.remove(1, Badge(BadgeKind.BLEND))
        assertNull("a layer with nothing in it is none", gs.of(1).layer)
        assertTrue("full opacity already", props.log.isEmpty())
        act.remove(1, Badge(BadgeKind.MOTION_BLUR))
        assertNull(gs.of(1).mblur)
        assertEquals(1f, gs.of(1).nodes.single().hue, 0f)
        act.remove(1, Badge(BadgeKind.COLOR))
        assertEquals(0f, gs.of(1).nodes.first().hue, 0f)
        st.clipExtras = mapOf(1L to ClipExtras(opacity = 40f))
        act.remove(1, Badge(BadgeKind.BLEND))
        assertEquals("set x=null y=null scale=null rot=null op=100.0 db=null", props.log.single())
        gs.setFollow(2, Follow(1, 1)); gs.setPin(2, null)
        act.remove(2, Badge(BadgeKind.FOLLOW)); act.remove(2, Badge(BadgeKind.PIN))
        assertTrue(gs.follows.isEmpty()); assertTrue(gs.pins.isEmpty())
    }

    @Test fun soundEffectsAreSwitchedAndRemovedFromTheLast() {
        val st = state()
        val act = BadgeActions(st, gs)
        st.clipExtras = mapOf(3L to ClipExtras(afx = listOf(fx(1, "reverb", true), fx(2, "denoise", true), fx(3, "delay", true))))
        val b = st.badgesOf(st.clips[2], gs).single()
        act.toggle(3, b)
        assertEquals("simple mode's own stays", listOf("togglefx 1", "togglefx 3"), props.log)
        act.toggle(3, b.copy(on = null))
        assertEquals("a mixed rack is left alone", 2, props.log.size)
        act.remove(3, b)
        assertEquals(listOf("delfx 3", "delfx 1"), props.log.drop(2))
        gs.set(1, grade(warm.copy(hue = 1f)))
        act.toggle(1, st.badgesOf(st.clips[0], gs).single())
        assertFalse(gs.of(1).nodes.single().enabled)
        act.toggle(1, st.badgesOf(st.clips[0], gs).single())
        assertTrue(gs.of(1).nodes.single().enabled)
        act.toggle(1, Badge(BadgeKind.MASK, on = true))
        assertEquals("a mask has no switch", 4, props.log.size)
    }

    @Test fun eachBadgeOpensItsOwnTool() {
        fun open(clip: Long, kind: BadgeKind, keyed: Set<String> = emptySet()): Pair<Int, String?> {
            val st = state()
            st.clipExtras = mapOf(clip to ClipExtras(keyed = keyed))
            st.playhead = 20f
            BadgeActions(st, gs).open(clip, Badge(kind))
            assertFalse("in advanced mode", st.simple)
            assertEquals(clip, st.selected)
            assertEquals("the playhead comes to the clip", st.clips.first { it.id == clip }.start, st.playhead, 0f)
            assertTrue(st.inspecting)
            return st.inspectGroup to st.openTab
        }
        assertEquals(GROUP_PICTURE to "propTab:mask", open(1, BadgeKind.MASK))
        assertEquals(GROUP_PICTURE to "propTab:key", open(1, BadgeKind.KEY))
        assertEquals(GROUP_PICTURE to "propTab:blend", open(1, BadgeKind.BLEND))
        assertEquals(GROUP_PICTURE to "propTab:mblur", open(1, BadgeKind.MOTION_BLUR))
        assertEquals(GROUP_PICTURE to "propTab:motion", open(1, BadgeKind.KEYFRAMES, setOf("rotation")))
        assertEquals(GROUP_PICTURE to "propTab:blend", open(1, BadgeKind.KEYFRAMES, setOf("opacity")))
        assertEquals(0 to "titleTab:place", open(2, BadgeKind.PIN))
        assertEquals(0 to "propTab:afx", open(3, BadgeKind.SOUND_FX))
        assertEquals(0 to "propTab:volume", open(3, BadgeKind.KEYFRAMES, setOf("level")))
        assertEquals(List(9) { 0 }, pages)
        // the grade has a page of its own
        val st = state().apply { playhead = 2f }
        gs.grid = true
        BadgeActions(st, gs).open(1, Badge(BadgeKind.COLOR))
        assertEquals(1, pages.last())
        assertFalse(gs.grid); assertFalse(st.inspecting)
        assertEquals("already in the clip", 2f, st.playhead, 0f)
        // a clip that is gone opens nothing
        val gone = state()
        BadgeActions(gone, gs).open(99, Badge(BadgeKind.MASK))
        assertTrue(gone.simple)
    }

    @Test fun aTracksEffectsAreItsOwn() {
        val log = ArrayList<String>()
        val st = state()
        val act = BadgeActions(st, null)
        val t = TrackState(afx = listOf(fx(0, "reverb", true), fx(1, "delay", true)))
        act.toggleTrack(0, t); act.removeTrack(0, t)
        assertTrue("no rack to change", log.isEmpty())
        st.trackFxOps = { i -> AfxRackOps({}, { log += "toggle $i $it" }, { log += "remove $i $it" }, { _, _, _ -> }, { _, _ -> }, { _, _, _ -> }) }
        act.toggleTrack(1, t); act.removeTrack(1, t)
        assertEquals(listOf("toggle 1 0", "toggle 1 1", "remove 1 1", "remove 1 0"), log)
        act.toggleTrack(1, t.copy(afx = listOf(fx(0, "reverb", true), fx(1, "delay", false))))
        assertEquals("some on, some off: left to advanced mode", 4, log.size)
        act.openTrack(1)
        assertFalse(st.simple)
        assertEquals("audioTab:effects", st.openTab)
        assertEquals(1, st.audioFxTrack)
        assertEquals(listOf(2), pages)
    }

    // ------------------------------------------------------------------ the dialogs and switches

    @Test fun theBadgeDialogOffersOnlyWhatThereIs() {
        val badge = mutableStateOf(Badge(BadgeKind.SOUND_FX, 2, on = false, canToggle = true))
        val pressed = ArrayList<String>()
        rule.setContent {
            KlippTheme {
                val b = badge.value
                BadgeDialog(b, if (b.canToggle) ({ pressed += "toggle" }) else null, { pressed += "remove" }, { pressed += "open" }, { pressed += "close" })
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText(Str.t(R.string.simple_badge_count, Str.t(R.string.simple_badge_sound_fx), 2)).assertExists()
        rule.onNodeWithText(Str.t(R.string.simple_badge_turn_on)).assertExists()
        rule.onNodeWithText(Str.t(R.string.simple_badge_off)).assertExists()
        for (t in listOf("toggle", "remove", "open", "close")) tap("badge:$t")
        assertEquals(listOf("toggle", "remove", "open", "close"), pressed)
        rule.runOnUiThread { badge.value = Badge(BadgeKind.SOUND_FX, 2) }
        rule.waitForIdle()
        assertFalse(has("badge:toggle"))
        rule.onNodeWithText(Str.t(R.string.simple_badge_mixed)).assertExists()
        rule.runOnUiThread { badge.value = Badge(BadgeKind.MASK) }
        rule.waitForIdle()
        rule.onNodeWithText(Str.t(R.string.simple_badge_mixed)).assertDoesNotExist()
        rule.onNodeWithText(Str.t(R.string.simple_badge_mask)).assertExists()
    }

    @Test fun theFirstStartAsksForTheModeAndThenTheTimeline() {
        val picks = ArrayList<Pair<Boolean, Boolean?>>()
        var skipped = 0
        rule.setContent { KlippTheme { ModeChooser({ s, m -> picks += s to m }, { skipped++ }) } }
        rule.waitForIdle()
        tap("modeAsk:simple"); tap("modeAsk:skip")
        assertEquals(1, skipped)
        tap("modeAsk:advanced")
        assertFalse(has("modeAsk:simple"))
        tap("modeAsk:back")
        assertTrue(has("modeAsk:simple"))
        tap("modeAsk:advanced"); tap("modeAsk:tracks"); tap("modeAsk:magnetic")
        assertEquals(listOf(true to null, false to false, false to true), picks)
    }

    @Test fun theModeRowAndASwitchThatIsOff() {
        val picked = ArrayList<Boolean>()
        var changed = 0
        rule.setContent {
            KlippTheme {
                Column {
                    ModeRow(true) { picked += it }
                    SwitchLine("Av", null, false, "off", enabled = false) { changed++ }
                    SwitchLine("På", "hjälp", true, "on") { if (!it) changed += 10 }
                }
            }
        }
        rule.waitForIdle()
        tap("mode:advanced"); tap("on")
        assertEquals(listOf(false), picked)
        assertEquals(10, changed)
        rule.onNodeWithTag("off").assertIsNotEnabled()
        rule.onNodeWithText("hjälp", useUnmergedTree = true).assertExists()
    }

    @Test fun theSoundSwitchesKeepWhatWasTunedInAdvancedMode() {
        val fx = AudioFxCatalog.all.first { it.id == "denoise" }
        val param = fx.params.first()
        rule.setContent { KlippTheme { Column { SimpleSoundFx(props.p, props) } } }
        rule.waitForIdle()
        tap("sfx:denoise")
        assertEquals(listOf("addfx denoise"), props.log)
        assertTrue(simpleFxOn(props.p.afx, "denoise"))
        assertFalse(simpleFxOn(props.p.afx, "speech_enhance"))
        tap("sfx:denoise")
        assertTrue("with its default settings it goes", props.p.afx.isEmpty())
        // changed in advanced mode: only turned off, and the same one on again
        rule.runOnUiThread { props.p = props.p.copy(afx = listOf(AfxSnap(4, "denoise", true, mapOf(param.id to param.default + 1.0)))) }
        rule.waitForIdle()
        tap("sfx:denoise")
        assertEquals("togglefx 4", props.log.last())
        assertFalse(props.p.afx.single().on)
        tap("sfx:denoise")
        assertTrue(props.p.afx.single().on)
        val before = props.log.size
        setSimpleFx(props, 1, props.p.afx, "denoise", true)
        setSimpleFx(props, 1, props.p.afx, "speech_enhance", false)
        assertEquals("already so", before, props.log.size)
    }
}
