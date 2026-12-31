package se.gendut.klipp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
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
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.TitleAnim
import se.gendut.klipp.engine.TitleLook
import se.gendut.klipp.engine.TitlePlate
import se.gendut.klipp.engine.TitleShadow
import se.gendut.klipp.engine.TitleTemplate

/** Titles from the Add sheet to the timeline and through their panel, over the real controller. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75TitlesTitleFlowTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val ui by lazy { K75TitlesHost(rule, f) }
    private var edits = 0

    private fun sheet() = ui.show { TitlesTab(f.state, f.controller) { edits++ } }

    private var tab by mutableStateOf(0)
    private var open by mutableStateOf(true)
    private fun panel(id: Long, first: Int = 0) {
        tab = first
        ui.show { if (open) f.controller.props(id)?.let { TitleSection(f.state, it, f.controller, tab) } }
    }

    // ---------------------------------------------------------------- a new title

    @Test fun aTypedTitleGoesInAtThePlayheadAsOneStep() {
        f.openFilm()
        f.state.playhead = 1f
        sheet()
        assertFalse("no titles yet, no tabs", ui.has("titleTab:list"))
        ui.type("titleField:0", "Sommar\n2026")
        val steps = f.steps
        ui.tap("title:add")
        val t = f.titles.single()
        assertEquals("Sommar\n2026", t.text!!.text)
        assertEquals(1.0, t.start, 1e-6)
        assertEquals(TitleTemplate.FREE, f.lookOf(t.id).template)
        assertFalse("free text has no shadow", f.lookOf(t.id).shadowOrDefault.on)
        assertEquals(steps + 1, f.steps)
        assertEquals(1, edits)
        assertTrue("the draft is used up", f.state.titleDraft.lines.isEmpty())
        assertEquals(t.id, f.state.selected)
        assertTrue(f.state.inspecting)
        f.run { undo() }
        assertTrue(f.titles.isEmpty())
        assertEquals(steps, f.steps)
    }

    @Test fun theTemplateAndTheEntranceGoAlongAndTheTextStays() {
        f.openFilm()
        sheet()
        ui.type("titleField:0", "Anna")
        ui.tap("mall:namnskylt")
        ui.type("titleField:1", "Klippare")
        ui.tap("anim:studs")
        ui.tap("title:add")
        val t = f.titles.single()
        assertEquals("Anna\nKlippare", t.text!!.text)
        assertEquals(TitleTemplate.LOWER_THIRD, f.lookOf(t.id).template)
        assertEquals(TitleAnim.BOUNCE, f.lookOf(t.id).anim)
        assertNull("the template keeps its own shadow", f.lookOf(t.id).shadow)
    }

    @Test fun aChapterHasTwoFieldsAndARollHasNoEntrance() {
        f.openFilm()
        sheet()
        ui.tap("mall:kapitel")
        ui.type("titleField:1", "Under")
        assertEquals(listOf("", "Under"), f.state.titleDraft.lines)
        ui.type("titleField:0", "Kapitel ett")
        assertEquals(listOf("Kapitel ett", "Under"), f.state.titleDraft.lines)
        assertTrue(ui.has("anim:glid"))
        ui.tap("mall:rulltext")
        assertFalse("a roll has one movement", ui.has("anim:glid"))
        assertFalse(ui.has("titleField:1"))
        ui.tap("title:add")
        val t = f.titles.single()
        assertEquals("Kapitel ett\nUnder", t.text!!.text)
        assertEquals("a roll is twice as long", 2.0 * AppPrefs.titleSeconds(f.context), t.duration, 1e-6)
    }

    @Test fun nothingTypedGivesTheTemplatesExample() {
        f.openFilm()
        sheet()
        ui.tap("mall:kapitel")
        ui.tap("title:add")
        assertEquals(sampleText(TitleTemplate.CHAPTER), f.titles.single().text!!.text)
    }

    @Test fun aRefusedTitleKeepsWhatWasTyped() {
        f.openFilm()
        f.engine.refuse("graphics.newText", "no room")
        sheet()
        ui.type("titleField:0", "Behåll mig")
        ui.tap("title:add")
        assertTrue(f.titles.isEmpty())
        assertEquals(listOf("Behåll mig"), f.state.titleDraft.lines)
        assertEquals(0, edits)
        assertEquals(1, f.messages.size)
        f.engine.accept()
        ui.tap("title:add")
        assertEquals("Behåll mig", f.titles.single().text!!.text)
        assertEquals(1, edits)
    }

    @Test fun aTitleOverAnotherGetsATrackOfItsOwn() {
        f.openFilm()
        val tracks = f.seq.video.size
        val a = f.makeTitle("Ett")
        assertEquals("the free top track is used", tracks, f.seq.video.size)
        val b = f.makeTitle("Två")
        assertEquals(tracks + 1, f.seq.video.size)
        assertTrue(f.seq.video.last().clips.any { it.id == b })
        assertTrue(f.seq.video.last().clips.none { it.id == a })
        f.run { undo() }
        assertEquals("the track goes with the title", tracks, f.seq.video.size)
        assertEquals(listOf(a), f.titles.map { it.id })
    }

    @Test fun theListGoesToATitleAndOpensIt() {
        f.openFilm()
        val late = f.makeTitle("Sen", at = 3f)
        f.state.selected = null
        f.state.inspecting = false
        f.state.playhead = 0f
        f.state.playing = true
        sheet()
        ui.tap("titleTab:list")
        assertFalse(ui.has("title:add"))
        ui.tap("title:row:$late")
        assertEquals(late, f.state.selected)
        assertEquals(3f, f.state.playhead, 1e-4f)
        assertFalse(f.state.playing)
        assertTrue(f.state.inspecting)
        assertEquals(1, edits)
        // the last title gone: the sheet is back on a new one
        f.run { removeMany(listOf(late), false) }
        ui.settle()
        assertTrue(f.titles.isEmpty())
        assertTrue(ui.has("title:add"))
        assertFalse(ui.has("titleTab:list"))
    }

    // ---------------------------------------------------------------- its text

    @Test fun oneTypingSessionIsOneUndoStep() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        val steps = f.steps
        panel(id)
        ui.type("titleField:0", "Hej d")
        assertEquals("live before it is saved", "Hej d", f.state.live?.title)
        assertEquals("Hej", f.clip(id).text!!.text)
        ui.pause()
        assertEquals("Hej d", f.clip(id).text!!.text)
        ui.type("titleField:0", "Hej då\nallihop")
        ui.pause()
        assertEquals("Hej då\nallihop", f.clip(id).text!!.text)
        assertEquals("the clip is named by its first line", "Hej då", f.clip(id).name)
        assertEquals(steps + 1, f.steps)
        f.run { undo() }
        assertEquals("Hej", f.clip(id).text!!.text)
    }

    @Test fun typingBackToTheSavedTextSavesNothing() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        val steps = f.steps
        panel(id)
        ui.type("titleField:0", "Hejsan")
        ui.type("titleField:0", "Hej")
        ui.pause()
        assertEquals(steps, f.steps)
        assertTrue(f.engine.calls("graphics.setText").isEmpty())
    }

    @Test fun closingThePanelSavesWhatWasJustTyped() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        panel(id)
        ui.type("titleField:0", "Sista ordet")
        assertEquals("Hej", f.clip(id).text!!.text)
        ui.change { open = false }
        assertEquals("Sista ordet", f.clip(id).text!!.text)
        assertNull("no live picture is left", f.state.live)
    }

    @Test fun anUndoFromOutsideShowsInTheField() {
        f.openFilm()
        val id = f.makeTitle("Ett")
        f.run { setTitle(id, text = "Två") }
        panel(id)
        f.run { undo() }
        ui.settle()
        ui.type("titleField:0", "Två")
        ui.pause()
        assertEquals("the field had followed to Ett, so Två is a change", "Två", f.clip(id).text!!.text)
    }

    // ---------------------------------------------------------------- its look

    @Test fun everyEntranceIsSavedAndUndone() {
        f.openFilm()
        val id = f.makeTitle(look = TitleLook(TitleTemplate.CHAPTER, TitleAnim.NONE))
        panel(id, 3)
        for (a in listOf(TitleAnim.SLIDE, TitleAnim.BOUNCE, TitleAnim.SCALE, TitleAnim.FADE)) {
            ui.tap("anim:${a.key}")
            assertEquals(a, f.lookOf(id).anim)
            assertEquals("only the entrance changed", TitleTemplate.CHAPTER, f.lookOf(id).template)
        }
        f.run { undo() }
        assertEquals(TitleAnim.SCALE, f.lookOf(id).anim)
        f.run { setTitle(id, look = TitleLook(TitleTemplate.ROLL).encode()) }
        ui.settle()
        assertFalse(ui.has("anim:glid"))
    }

    @Test fun theTextsWeightSpacingAndAlignment() {
        f.openFilm()
        val id = f.makeTitle()
        panel(id, 1)
        ui.tap("title:bold"); ui.tap("title:italic"); ui.tap("title:caps"); ui.tap("title:align:r")
        f.lookOf(id).let { l ->
            assertFalse(l.bold)
            assertTrue(l.italic)
            assertTrue(l.caps)
            assertEquals("r", l.align)
        }
        ui.tap("title:align:l")
        assertEquals("l", f.lookOf(id).align)
        ui.slide("titleTracking"); ui.slide("titleLeading"); ui.slide("titleOpacity", 0.3f)
        f.lookOf(id).let { l ->
            assertEquals(0.425f, l.tracking, 0.02f)
            assertEquals(2.375f, l.leading, 0.05f)
            assertEquals(0.3f, l.opacity, 0.02f)
            assertTrue("what was set before stays", l.italic && l.caps && !l.bold)
        }
    }

    @Test fun theSizeAndTheColorAreTheTextsOwn() {
        f.openFilm()
        val id = f.makeTitle()
        val before = f.clip(id).text!!.size
        panel(id, 1)
        ui.slide("size")
        val size = f.clip(id).text!!.size
        assertNotEquals(before, size, 1.0)
        assertTrue("within the slider: $size", size in 8.0..titleSizeMax(720).toDouble())
        ui.tap("titleColor:sw:FFD43B")
        assertEquals(0xFFD43B, f.controller.props(id)!!.textColor)
        f.run { undo() }
        assertEquals("the color alone was undone", size, f.clip(id).text!!.size, 1e-6)
        assertEquals(0xFFFFFF, f.controller.props(id)!!.textColor)
    }

    @Test fun thePlateWithItsAccent() {
        f.openFilm()
        val id = f.makeTitle(look = TitleLook(TitleTemplate.LOWER_THIRD))
        panel(id, 1)
        ui.slide("plateOpacity"); ui.slide("plateRadius"); ui.slide("platePadding", 0.6f)
        ui.tap("plateColor:sw:4DABF7"); ui.tap("accentColor:sw:51CF66")
        f.lookOf(id).plateOrDefault.let { p ->
            assertEquals(0.75f, p.opacity, 0.02f)
            assertEquals(0.75f, p.radius, 0.02f)
            assertEquals(0.9f, p.padding, 0.03f)
            assertEquals(0x4DABF7, p.color)
            assertEquals(0x51CF66, p.accent)
        }
        ui.tap("title:accent")
        assertFalse(f.lookOf(id).plateOrDefault.accentOn)
        assertFalse(ui.has("accentColor:hex"))
        ui.tap("title:plate")
        assertFalse(f.lookOf(id).plateOrDefault.on)
        assertFalse(ui.has("prop:plateOpacity"))
        assertEquals("its color waits for it", 0x4DABF7, f.lookOf(id).plateOrDefault.color)
    }

    @Test fun aChaptersPlateHasNoCornersAndFreeTextNoAccent() {
        f.openFilm()
        val id = f.makeTitle(look = TitleLook(TitleTemplate.CHAPTER))
        panel(id, 1)
        assertTrue(ui.has("prop:plateOpacity") && ui.has("title:accent"))
        assertFalse(ui.has("prop:plateRadius") || ui.has("title:align:l"))
        f.run { setTitle(id, look = TitleLook(TitleTemplate.FREE).encode()) }
        ui.settle()
        assertFalse(ui.has("title:accent") || ui.has("prop:plateOpacity"))
        ui.tap("title:plate")
        assertTrue(f.lookOf(id).plateOrDefault.on)
        assertTrue(ui.has("prop:plateRadius"))
        f.run { setTitle(id, look = TitleLook(TitleTemplate.ROLL).encode()) }
        ui.settle()
        assertFalse("a roll has no plate", ui.has("title:plate"))
    }

    @Test fun theOutlineOnChangedAndOff() {
        f.openFilm()
        val id = f.makeTitle()
        panel(id, 1)
        assertFalse(ui.has("prop:titleStroke"))
        ui.tap("title:stroke")
        assertEquals(0.04f, f.lookOf(id).stroke, 1e-4f)
        ui.slide("titleStroke")
        assertEquals(0.151f, f.lookOf(id).stroke, 0.01f)
        ui.tap("titleStrokeColor:sw:FF5A5F")
        assertEquals(0xFF5A5F, f.lookOf(id).strokeColor)
        ui.tap("title:stroke")
        assertEquals(0f, f.lookOf(id).stroke, 0f)
    }

    @Test fun theShadowsEveryValue() {
        f.openFilm()
        val id = f.makeTitle(look = newTitleLook(TitleTemplate.FREE, TitleAnim.NONE))
        panel(id, 1)
        assertFalse(ui.has("prop:shAngle"))
        ui.tap("title:shadow")
        assertTrue(f.lookOf(id).shadowOrDefault.on)
        for (s in listOf("shOpacity", "shAngle", "shDistance", "shBlur", "shSpread")) ui.slide(s)
        ui.tap("shadowColor:sw:808080")
        f.lookOf(id).shadowOrDefault.let { s ->
            assertEquals(0.75f, s.opacity, 0.02f)
            assertEquals(90f, s.angle, 5f)
            assertEquals(0.375f, s.distance, 0.02f)
            assertEquals(0.375f, s.blur, 0.02f)
            assertEquals(0.15f, s.spread, 0.01f)
            assertEquals(0x808080, s.color)
        }
        ui.tap("title:shadow")
        assertFalse(f.lookOf(id).shadowOrDefault.on)
    }

    @Test fun simpleModeKeepsTheAdvancedLookOutOfTheWay() {
        f.openFilm()
        val look = TitleLook(TitleTemplate.LOWER_THIRD, italic = true, stroke = 0.1f)
        val id = f.makeTitle(look = look)
        f.state.simple = true
        panel(id, 1)
        assertTrue(ui.has("prop:size") && ui.has("font:all"))
        for (t in listOf("title:bold", "title:plate", "title:stroke", "title:shadow", "prop:titleOpacity")) assertFalse(t, ui.has(t))
        ui.tap("font:all")
        ui.tap("font:Mono")
        assertEquals("the rest stays as advanced mode made it", look.copy(font = "Mono"), f.lookOf(id))
    }

    @Test fun aRefusedLookLeavesTheTitleAsItWas() {
        f.openFilm()
        val id = f.makeTitle()
        val before = f.lookOf(id)
        val steps = f.steps
        panel(id, 1)
        f.engine.refuse("effects.setParam", "no")
        ui.tap("title:italic")
        assertEquals(before, f.lookOf(id))
        assertEquals(steps, f.steps)
        assertTrue("the refusal is said", f.messages.isNotEmpty())
    }

    // ---------------------------------------------------------------- deleting and other projects

    @Test fun aDeletedTitleComesBackWithItsLook() {
        f.openFilm()
        val look = TitleLook(TitleTemplate.CHAPTER, TitleAnim.FADE, italic = true)
        val id = f.makeTitle("Kvar", look)
        panel(id)
        f.run { removeMany(listOf(id), false) }
        ui.settle()
        assertTrue(f.titles.isEmpty())
        assertFalse(ui.has("titleField:0"))
        f.run { undo() }
        ui.settle()
        assertEquals("Kvar", f.clip(id).text!!.text)
        assertEquals(look, f.lookOf(id))
        assertTrue(ui.has("titleField:0"))
    }

    @Test fun aTitleStaysInItsOwnProject() {
        f.openFilm()
        f.write("andra", "Andra")
        val id = f.makeTitle("Bara här", TitleLook(anim = TitleAnim.SLIDE))
        sheet()
        assertTrue(ui.has("titleTab:list"))
        f.run { openProject("andra") }
        ui.settle()
        assertEquals("andra", f.controller.currentId)
        assertTrue(f.titles.isEmpty())
        assertFalse(ui.has("titleTab:list"))
        f.run { openProject("film") }
        ui.settle()
        assertEquals("Bara här", f.clip(id).text!!.text)
        assertEquals(TitleAnim.SLIDE, f.lookOf(id).anim)
    }

    @Test fun theSizesLimitsFollowThePicture() {
        assertEquals("small pictures keep the old top", 400f, titleSizeMax(240), 0f)
        assertEquals(1080f, titleSizeMax(1080), 0f)
        assertEquals("no more than the engine takes", TITLE_SIZE_ENGINE_MAX, titleSizeMax(2160), 0f)
        assertEquals("2", shortSeconds(2.0))
        assertEquals("%.1f".format(1.5), shortSeconds(1.5))
        assertEquals(TitleTemplate.entries.size, TitleTemplate.entries.map { sizeFor(it, 1000) }.toSet().size)
    }

    @Test fun plateFollowsTheShownTitle() = followsShownTitle("plateOpacity") {
        assertEquals(0.75f, it.plateOrDefault.opacity, 0.05f)
    }

    @Test fun shadowFollowsTheShownTitle() = followsShownTitle("shAngle") {
        assertEquals(90f, it.shadowOrDefault.angle, 5f)
    }

    private fun followsShownTitle(slider: String, check: (TitleLook) -> Unit) {
        f.openFilm()
        val look = newTitleLook(TitleTemplate.FREE, TitleAnim.NONE).copy(
            shadow = TitleShadow(angle = -90f),
            plate = TitlePlate.default(TitleTemplate.FREE).copy(on = true, opacity = 0.2f))
        val first = f.makeTitle("Samma", look = look)
        val second = f.makeTitle("Samma", look = look, at = 8f)
        val before = f.lookOf(first)
        assertEquals(before, f.lookOf(second))
        var shown by mutableStateOf(first)
        ui.show { f.controller.props(shown)?.let { TitleSection(f.state, it, f.controller, 1) } }
        ui.change { shown = second }
        val steps = f.steps
        ui.slide(slider)
        ui.pause()
        val changed = f.lookOf(second)
        check(changed)
        assertEquals(before, f.lookOf(first))
        assertEquals(steps + 1, f.steps)
        f.run { undo() }
        ui.settle()
        assertEquals(before, f.lookOf(second))
        assertEquals(before, f.lookOf(first))
        f.run { redo() }
        ui.settle()
        assertEquals(changed, f.lookOf(second))
        assertEquals(before, f.lookOf(first))
    }

    private val twoFieldTemplates = listOf(TitleTemplate.LOWER_THIRD, TitleTemplate.CHAPTER)

    private fun field(i: Int): String {
        val tag = "titleField:$i"
        return rule.onNode(hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag))))
            .fetchSemanticsNode().config[SemanticsProperties.EditableText].text
    }

    private fun template(id: Long, t: TitleTemplate) {
        f.run { setTitle(id, look = f.lookOf(id).copy(template = t).encode()) }
        rule.waitForIdle()
    }

    @Test fun twoFieldsInADraftKeepTheOtherLines() {
        f.openFilm()
        sheet()
        for (mall in listOf("mall:namnskylt", "mall:kapitel")) {
            ui.tap(mall)
            f.state.titleDraft.lines = listOf("A", "B", "", "D", "")
            rule.waitForIdle()
            ui.type("titleField:0", "Ett")
            assertEquals(listOf("Ett", "B", "", "D", ""), f.state.titleDraft.lines)
            ui.type("titleField:1", "Två")
            assertEquals(listOf("Ett", "Två", "", "D", ""), f.state.titleDraft.lines)
            f.state.titleDraft.lines = listOf("A")
            rule.waitForIdle()
            ui.type("titleField:0", "Ett")
            assertEquals(listOf("Ett"), f.state.titleDraft.lines)
            for ((start, expected) in listOf(
                listOf("A", "B", "", "D", "") to listOf("A", "", "", "D", ""),
                listOf("A", "B") to listOf("A"),
                listOf("A") to listOf("A"),
            )) {
                f.state.titleDraft.lines = start
                rule.waitForIdle()
                ui.type("titleField:1", "x")
                ui.type("titleField:1", "")
                assertEquals(expected, f.state.titleDraft.lines)
            }
            f.state.titleDraft.lines = listOf("A", "")
            rule.waitForIdle()
            ui.type("titleField:0", "Ett")
            assertEquals(listOf("Ett", ""), f.state.titleDraft.lines)
        }
    }

    @Test fun aNameKeepsItsOtherLinesThroughUndoAndRedo() = keepsLines(TitleTemplate.LOWER_THIRD)

    @Test fun aChapterKeepsItsOtherLinesThroughUndoAndRedo() = keepsLines(TitleTemplate.CHAPTER)

    private fun keepsLines(t: TitleTemplate) {
        f.openFilm()
        val before = "A\nB\n\nD\n"
        val after = "Ett\nTvå\n\nD\n"
        val id = f.makeTitle(before)
        template(id, t)
        val steps = f.steps
        panel(id)
        ui.type("titleField:0", "Ett")
        ui.type("titleField:1", "Två")
        ui.pause()
        assertEquals(after, f.clip(id).text!!.text)
        assertEquals(steps + 1, f.steps)
        f.run { undo() }
        rule.waitForIdle()
        assertEquals(before, f.clip(id).text!!.text)
        assertEquals("A", field(0))
        assertEquals("B", field(1))
        f.run { redo() }
        rule.waitForIdle()
        assertEquals(after, f.clip(id).text!!.text)
        assertEquals("Ett", field(0))
        assertEquals("Två", field(1))
    }

    @Test fun aSingleLineTakenBackOrChangedGetsNoLineBreak() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        panel(id)
        for (t in twoFieldTemplates) {
            template(id, t)
            val steps = f.steps
            ui.type("titleField:0", "Hej d")
            ui.type("titleField:0", "Hej")
            ui.type("titleField:1", "extra")
            ui.type("titleField:1", "")
            ui.pause()
            assertEquals("Hej", f.clip(id).text!!.text)
            assertEquals("nothing to save", steps, f.steps)
        }
        ui.type("titleField:0", "Hej då")
        ui.pause()
        assertEquals("Hej då", f.clip(id).text!!.text)
    }

    @Test fun aPendingTitleDoesNotFollowToTheSameIdInAnotherProject() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        f.write("andra", "Andra")
        f.run { openProject("andra") }
        assertEquals("reuse the same number in both projects", id, f.makeTitle("Andras titel"))
        f.run { openProject("film") }

        panel(id)
        ui.type("titleField:0", "Sista ordet")
        assertEquals("Hej", f.clip(id).text!!.text)
        f.run { openProject("andra") }
        ui.settle()
        ui.pause()

        assertEquals("andra", f.controller.currentId)
        assertEquals("Andras titel", f.clip(id).text!!.text)
        assertEquals("Andras titel", field(0))
        assertNull(f.state.live)

        f.run { openProject("film") }
        ui.settle()
        assertEquals("Sista ordet", f.clip(id).text!!.text)
    }

    @Test fun aPendingTitleIsSavedWhenTheNextProjectHasNoSuchTitle() {
        f.openFilm()
        f.write("andra", "Andra")
        val id = f.makeTitle("Hej")
        panel(id)
        ui.type("titleField:0", "Sista ordet")
        f.run { openProject("andra") }
        ui.settle()
        ui.pause()

        assertEquals("andra", f.controller.currentId)
        assertTrue(f.titles.isEmpty())
        assertNull(f.state.live)
        assertEquals("written once, before leaving", 1, f.engine.calls("graphics.setText").size)

        f.run { openProject("film") }
        ui.settle()
        assertEquals("Sista ordet", f.clip(id).text!!.text)
    }

    @Test fun newProjectBeforeTheTimeoutKeepsTheTextInTheOldOne() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        panel(id)
        ui.type("titleField:0", "Kvar i film")
        f.run { newProject("Nytt") }
        ui.settle()
        ui.pause()
        assertNull(f.controller.snapshot.sequence)
        f.run { openProject("film") }
        ui.settle()
        assertEquals("Kvar i film", f.clip(id).text!!.text)
    }

    @Test fun deletingBeforeTheTimeoutAddsNoLateStep() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        panel(id)
        ui.type("titleField:0", "Ändrad")
        f.run { removeMany(listOf(id), false) }
        ui.settle()
        val steps = f.steps
        assertTrue(f.engine.calls("graphics.setText").isEmpty())
        ui.pause()
        assertEquals(steps, f.steps)
        assertTrue(f.titles.isEmpty())
        f.run { undo() }
        ui.settle()
        assertEquals("Hej", f.clip(id).text!!.text)
    }

    @Test fun anOldQueuedFlushLeavesANewerDraftWaiting() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        val s = Any()
        val steps = f.steps
        f.run { val e = snapshotEpoch; stageTitle(s, id, e, "Gammal"); flushTitle(s); stageTitle(s, id, e, "Ny") }
        assertEquals("Hej", f.clip(id).text!!.text)
        assertEquals(steps, f.steps)
        f.run { flushTitle(s) }
        assertEquals("Ny", f.clip(id).text!!.text)
    }

    @Test fun withdrawingCancelsAQueuedFlush() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        val s = Any()
        val steps = f.steps
        f.run { val e = snapshotEpoch; stageTitle(s, id, e, "Gammal"); flushTitle(s); stageTitle(s, id, e, null) }
        assertEquals("Hej", f.clip(id).text!!.text)
        assertEquals(steps, f.steps)
    }

    @Test fun aSessionCanBeReusedInAnotherProject() {
        f.openFilm()
        f.write("andra", "Andra")
        val old = f.makeTitle("Hej")
        val s = Any()
        var e = 0L
        f.run { e = snapshotEpoch; stageTitle(s, old, e, "Film"); flushTitle(s); openProject("andra") }
        val id = f.makeTitle("Annan")
        f.run { stageTitle(s, id, snapshotEpoch, "Ny"); stageTitle(s, old, e, "Sen"); flushTitle(s) }
        assertEquals("Ny", f.clip(id).text!!.text)
        f.run { openProject("film") }
        assertEquals("Film", f.clip(old).text!!.text)
    }

    @Test fun refusedFlushStopsSwitchAndNewThenRetries() {
        f.openFilm()
        f.write("andra", "Andra")
        val id = f.makeTitle("Hej")
        panel(id)
        f.engine.refuse("graphics.setText", "locked")
        ui.type("titleField:0", "Ny text")
        f.run { openProject("andra") }
        ui.settle()
        assertEquals("film", f.controller.currentId)
        f.run { newProject("Nytt") }
        ui.settle()
        assertEquals("film", f.controller.currentId)
        assertEquals("Hej", f.clip(id).text!!.text)

        f.engine.accept()
        f.run { openProject("andra") }
        ui.settle()
        assertEquals("andra", f.controller.currentId)
        f.run { openProject("film") }
        ui.settle()
        assertEquals("Ny text", f.clip(id).text!!.text)
    }

    @Test fun refusedSecondTimeoutKeepsFirstEditAndCanBeTypedBack() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        panel(id)
        ui.type("titleField:0", "Ett"); ui.pause()
        val steps = f.steps
        val name = f.clip(id).name
        f.engine.refuse("graphics.setText", "locked")
        ui.type("titleField:0", "Ett två"); ui.pause()
        assertEquals("Ett", f.clip(id).text!!.text)
        assertEquals(name, f.clip(id).name)
        assertEquals(steps, f.steps)

        ui.type("titleField:0", "Ett")
        f.engine.accept(); ui.pause()
        assertEquals("Ett", f.clip(id).text!!.text)
        f.run { undo() }; ui.settle()
        assertEquals("Hej", f.clip(id).text!!.text)
    }

    @Test fun typingAfterBusyRetriesAsOneStep() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        panel(id)
        val steps = f.steps
        ui.type("titleField:0", "Ett"); ui.pause()
        f.engine.refuse("graphics.setText", "locked")
        ui.type("titleField:0", "Ett två"); ui.pause()
        f.engine.accept()
        ui.type("titleField:0", "Ett två tre"); ui.pause()
        assertEquals("Ett två tre", f.clip(id).text!!.text)
        assertEquals(steps + 1, f.steps)
    }

    @Test fun aNewerSessionDiscardsARefusedDraft() {
        f.openFilm()
        f.write("andra", "Andra")
        val id = f.makeTitle("Hej")
        val old = Any()
        val new = Any()
        f.engine.refuse("graphics.setText", "locked")
        f.run { stageTitle(old, id, snapshotEpoch, "Gammal"); flushTitle(old) }
        f.engine.accept()
        f.run { stageTitle(new, id, snapshotEpoch, "Ny"); stageTitle(new, id, snapshotEpoch, null) }
        f.run { openProject("andra") }
        f.run { openProject("film") }
        assertEquals("Hej", f.clip(id).text!!.text)
    }

    @Test fun deleteWithImmediateUndoKeepsThePendingText() {
        f.openFilm()
        val id = f.makeTitle("Hej")
        panel(id)
        ui.type("titleField:0", "Ändrad")
        f.run { removeMany(listOf(id), false); undo() }
        ui.settle(); ui.pause()
        assertEquals("Ändrad", f.clip(id).text!!.text)
    }

    @Test fun retypingSavedTextReleasesSwitchDuringPersistentRefusal() {
        f.openFilm()
        f.write("andra", "Andra")
        val id = f.makeTitle("Hej")
        panel(id)
        ui.type("titleField:0", "Ett"); ui.pause()
        assertEquals("Ett", f.clip(id).text!!.text)
        val steps = f.steps

        f.engine.refuse("graphics.setText", "locked")
        ui.type("titleField:0", "Ett två"); ui.pause()
        f.run { openProject("andra") }; ui.settle()
        assertEquals("film", f.controller.currentId)
        assertTrue(Str.t(R.string.projectcontroller_switch_stopped_title) in f.messages)

        ui.type("titleField:0", "Ett"); ui.pause()
        assertEquals(steps, f.steps)
        f.run { openProject("andra") }; ui.settle()
        assertEquals("andra", f.controller.currentId)

        f.run { openProject("film") }; ui.settle()
        assertEquals("Ett", f.clip(id).text!!.text)
    }

    private fun action(tag: String): () -> Unit {
        val a = checkNotNull(rule.onNodeWithTag(tag).fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action)
        return { check(a()) }
    }

    // All actions are fetched before the first click, so no recomposition comes between them.
    private fun burst(vararg tags: String) {
        val actions = tags.map(::action)
        ui.change { actions.forEach { it() } }
    }

    private fun titlePanel(look: TitleLook? = null): Long {
        f.openFilm()
        val id = if (look == null) f.makeTitle() else f.makeTitle(look = look)
        panel(id, 1)
        return id
    }

    @Test fun boldAndItalicInOneFrame() {
        val id = titlePanel()
        val before = f.lookOf(id)
        burst("title:bold", "title:italic")
        assertEquals(before.copy(bold = !before.bold, italic = !before.italic), f.lookOf(id))
    }

    @Test fun doubleBoldInOneFrame() {
        val id = titlePanel()
        val before = f.lookOf(id)
        burst("title:bold", "title:bold")
        assertEquals(before, f.lookOf(id))
    }

    @Test fun alignmentAndShadowInOneFrame() {
        val id = titlePanel(newTitleLook(TitleTemplate.FREE, TitleAnim.NONE))
        val shadowBefore = f.lookOf(id).shadowOrDefault.on
        burst("title:align:r", "title:shadow")
        assertEquals("r", f.lookOf(id).align)
        assertEquals(!shadowBefore, f.lookOf(id).shadowOrDefault.on)
    }

    @Test fun plateAndAccentTogglesInOneFrame() {
        val id = titlePanel(TitleLook(TitleTemplate.LOWER_THIRD))
        val before = f.lookOf(id).plateOrDefault
        burst("title:accent", "title:plate")
        val after = f.lookOf(id).plateOrDefault
        assertEquals(!before.accentOn, after.accentOn)
        assertEquals(!before.on, after.on)
    }

    @Test fun plateAndAccentColorsInOneFrame() {
        val id = titlePanel(TitleLook(TitleTemplate.LOWER_THIRD))
        burst("plateColor:sw:4DABF7", "accentColor:sw:51CF66")
        val plate = f.lookOf(id).plateOrDefault
        assertEquals(0x4DABF7, plate.color)
        assertEquals(0x51CF66, plate.accent)
    }

    @Test fun sameFrameClicksUndoAndRedoOneAtATime() {
        val id = titlePanel()
        val before = f.lookOf(id)
        val first = before.copy(bold = !before.bold)
        val both = first.copy(italic = !before.italic)
        burst("title:bold", "title:italic")
        assertEquals(both, f.lookOf(id))
        ui.change { f.controller.undo() }
        assertEquals(first, f.lookOf(id))
        ui.change { f.controller.undo() }
        assertEquals(before, f.lookOf(id))
        ui.change { f.controller.redo() }
        assertEquals(first, f.lookOf(id))
        ui.change { f.controller.redo() }
        assertEquals(both, f.lookOf(id))
    }

    @Test fun queuedLookCannotCrossProjectsWithMatchingTitleNumbers() {
        f.openFilm()
        val id = f.makeTitle()
        f.write("andra", "Andra")
        f.run { openProject("andra") }
        assertEquals(id, f.makeTitle("Andras titel"))
        val before = f.lookOf(id)
        f.run { openProject("film") }
        f.run {
            openProject("andra")
            editTitleLook(id) { it.copy(bold = !it.bold) }
        }
        assertEquals("andra", f.controller.currentId)
        assertEquals(before, f.lookOf(id))
    }

    @Test fun lookChangeAfterRemovalDoesNotCreateAnUndoStep() {
        f.openFilm()
        val id = f.makeTitle()
        f.run { remove(id, false) }
        assertNull(f.controller.props(id))
        val before = f.steps
        f.run { editTitleLook(id) { error("deleted title") } }
        assertEquals(before, f.steps)
        assertNull(f.controller.props(id))
    }

    @Test fun missedReadKeepsFirstLookAndWaits() {
        f.openFilm()
        val id = f.makeTitle()
        val before = f.lookOf(id)
        f.engine.snapshotError = "läsfel"
        f.run { editTitleLook(id) { it.copy(bold = !it.bold) } }
        val steps = f.steps
        var called = false
        f.run { editTitleLook(id) { called = true; it } }
        f.engine.snapshotError = null
        assertFalse(called)
        assertEquals(steps, f.steps)
        // Vänder tillbaka bara om första ändringen syns
        f.run { editTitleLook(id) { it.copy(bold = !it.bold) } }
        assertEquals(before, f.lookOf(id))
    }

    @Test fun earlyReadFailureWaitsAndMissingTitleIsIgnored() {
        f.openFilm()
        val id = f.makeTitle()
        f.engine.snapshotError = "läsfel"
        f.call { refresh() }
        var called = false
        f.run { editTitleLook(id) { called = true; it } }
        f.engine.snapshotError = null
        assertFalse(called)
        f.run { remove(id, false) }
        f.run { editTitleLook(id) { called = true; it } }
        assertFalse(called)
    }

    @Test fun recoveredTitleKeepsBothChanges() {
        f.openFilm()
        val id = f.makeTitle()
        val before = f.lookOf(id)
        val steps = f.steps
        f.engine.snapshotError = "läsfel"
        try {
            f.run { editTitleLook(id) { it.copy(bold = !it.bold) } }
            assertEquals(before, f.lookOf(id))
        } finally { f.engine.snapshotError = null }
        f.run { editTitleLook(id) { it.copy(italic = !it.italic) } }
        assertEquals(before.copy(bold = !before.bold, italic = !before.italic), f.lookOf(id))
        assertEquals(steps + 2, f.steps)
    }

    @Test fun recoveryCannotCrossProjects() {
        f.openFilm()
        val id = f.makeTitle()
        f.write("andra", "Andra")
        f.run { openProject("andra") }
        assertEquals(id, f.makeTitle("Andras titel"))
        f.run { openProject("film") }
        f.engine.snapshotError = "läsfel"
        f.call { refresh() }
        f.engine.snapshotError = null
        var called = false
        f.run {
            openProject("andra")
            editTitleLook(id) { called = true; it }
        }
        assertEquals("andra", f.controller.currentId)
        assertFalse(called)
    }

    private fun addAcrossProjects(simple: Boolean) {
        f.openFilm()
        f.write("andra", "Andra")
        ui.show {
            if (simple) SimpleTitleAddButton(f.state, f.controller) { edits++ }
            else TitleAddButton(f.state, f.controller) { edits++ }
        }
        val button = rule.onNodeWithTag("title:add")
        button.performTouchInput { down(center) }
        f.run { openProject("andra") }
        ui.change {
            f.state.titleDraft.lines = listOf("Andra filmen")
        }
        button.performTouchInput { up() }
        ui.settle()
        assertTrue(f.titles.isEmpty())
        assertEquals(0, edits)
        assertEquals(listOf("Andra filmen"), f.state.titleDraft.lines)
        button.performTouchInput { click() }
        ui.settle()
        assertEquals("Andra filmen", f.titles.single().text!!.text)
        assertEquals(1, edits)
        assertTrue(f.state.titleDraft.lines.isEmpty())
    }

    @Test fun delayedAddCannotWriteToTheNextFilm() = addAcrossProjects(false)
    @Test fun delayedSimpleAddCannotWriteToTheNextFilm() = addAcrossProjects(true)

    @Test fun delayedReceiptKeepsTheNextDraftOpen() {
        f.openFilm()
        var receipt: ((Long) -> Unit)? = null
        val delayed = object : PropsBackend by f.controller {
            override fun addTitle(text: String, at: Float, look: String, seconds: Double?, onAdded: (Long) -> Unit) {
                assertEquals("Först", text)
                receipt = onAdded
            }
        }
        f.state.titleDraft.lines = listOf("Först")
        ui.show { TitleAddButton(f.state, delayed) { edits++ } }
        ui.tap("title:add")
        ui.change {
            f.state.titleDraft.lines = listOf("Ny rad")
            checkNotNull(receipt)(99)
        }
        assertEquals(listOf("Ny rad"), f.state.titleDraft.lines)
        assertEquals(0, edits)
    }

    @Test fun delayedListRowCannotOpenAnotherFilmsTitleWithTheSameNumber() {
        f.openFilm()
        val id = f.makeTitle("Första")
        f.write("andra", "Andra")
        f.run { openProject("andra") }
        assertEquals(id, f.makeTitle("Andra", at = 2f))
        f.run { openProject("film") }
        ui.show { TitlesOnTimeline(f.state) { edits++ } }
        val row = rule.onNodeWithTag("title:row:$id")
        row.performTouchInput { down(center) }
        f.run { openProject("andra") }
        ui.change {
            f.state.inspecting = false
            f.state.selected = null
            f.state.playhead = 1f
            f.state.playing = true
        }
        row.performTouchInput { up() }
        ui.settle()
        assertTrue(f.state.playing)
        assertNull(f.state.selected)
        assertFalse(f.state.inspecting)
        assertEquals(1f, f.state.playhead, 0f)
        assertEquals(0, edits)
        row.performTouchInput { click() }
        ui.settle()
        assertEquals(id, f.state.selected)
        assertEquals(2f, f.state.playhead, 0f)
        assertEquals(1, edits)
    }

    @Test fun delayedListRowFindsTheMovedTitleAndIgnoresItsRemoval() {
        f.openFilm()
        val id = f.makeTitle("Flytt")
        ui.show { TitlesOnTimeline(f.state) { edits++ } }
        val old = action("title:row:$id")
        ui.change {
            f.state.commit(f.state.clips.map { if (it.id == id) it.copy(start = 4f) else it })
            old()
        }
        assertEquals(4f, f.state.playhead, 0f)
        assertEquals(1, edits)
        val moved = action("title:row:$id")
        ui.change {
            f.state.commit(f.state.clips.filterNot { it.id == id })
            f.state.selected = null
            moved()
        }
        assertNull(f.state.selected)
        assertEquals(1, edits)
    }

    @Test fun delayedActionsBeforeRecompositionCannotReachTheNextProject() {
        f.openFilm()
        val id = f.makeTitle("Första")
        f.write("andra", "Andra")
        ui.show {
            SimpleTitleAddButton(f.state, f.controller) { edits++ }
            TitlesOnTimeline(f.state) { edits++ }
        }
        val simple = action("title:add")
        val row = action("title:row:$id")
        ui.change {
            f.run { openProject("andra") }
            assertEquals(id, f.makeTitle("Andra"))
            f.state.selected = null
            row()
            simple()
        }
        assertNull(f.state.selected)
        assertEquals(0, edits)
        assertEquals("Andra", f.titles.single().text!!.text)
    }

    @Test fun delayedAdvancedAddBeforeRecompositionCannotReachTheNextProject() {
        f.openFilm()
        f.write("andra", "Andra")
        ui.show { TitleAddButton(f.state, f.controller) { edits++ } }
        val add = action("title:add")
        ui.change {
            f.run { openProject("andra") }
            add()
        }
        assertEquals(0, edits)
        assertTrue(f.titles.isEmpty())
    }

    private fun receiptAfterChange(simple: Boolean, change: () -> Unit) {
        f.openFilm()
        var receipt: ((Long) -> Unit)? = null
        val delayed = object : PropsBackend by f.controller {
            override fun addTitle(text: String, at: Float, look: String, seconds: Double?, onAdded: (Long) -> Unit) {
                assertEquals("Samma text", text)
                receipt = onAdded
            }
        }
        f.state.titleDraft.lines = listOf("Samma text")
        ui.show {
            if (open) {
                if (simple) SimpleTitleAddButton(f.state, delayed) { edits++ }
                else TitleAddButton(f.state, delayed) { edits++ }
            }
        }
        ui.tap("title:add")
        val previous = checkNotNull(receipt)
        change()
        ui.change { previous(91) }
        assertEquals(0, edits)
        assertEquals(listOf("Samma text"), f.state.titleDraft.lines)
        receipt = null
        ui.tap("title:add")
        ui.change { checkNotNull(receipt)(92) }
        assertEquals(1, edits)
        assertTrue(f.state.titleDraft.lines.isEmpty())
    }

    @Test fun delayedReceiptCannotCloseAReopenedPanel() = receiptAfterChange(false) {
        ui.change { open = false }
        assertFalse(ui.has("title:add"))
        ui.change { open = true }
    }

    @Test fun delayedReceiptKeepsNewSimpleStyle() = receiptAfterChange(true) {
        ui.change { f.state.titleDraft.simpleStyle = SimpleTitleStyle.PLAIN }
    }

    @Test fun delayedReceiptKeepsNewLength() = receiptAfterChange(true) {
        ui.change { f.state.titleDraft.simpleLength = SimpleTitleLength.CLIP }
    }

    @Test fun delayedReceiptKeepsNewAnimation() = receiptAfterChange(false) {
        ui.change { f.state.titleDraft.anim = TitleAnim.SLIDE }
    }

    @Test fun delayedReceiptKeepsNewTemplate() = receiptAfterChange(false) {
        ui.change { f.state.titleDraft.template = TitleTemplate.CHAPTER }
    }

    private fun roundTripWithTitleSheet(simple: Boolean) {
        f.openFilm()
        f.write("andra", "Andra")
        f.state.switchMode(simple)
        val before = f.state.clips
        rule.setContent {
            KlippTheme {
                if (open) TitleSheet(f.state) { edits++; open = false }
            }
        }
        ui.settle()
        val add = rule.onNodeWithTag("title:add")
        val clock = rule.mainClock
        clock.autoAdvance = false
        try {
            add.performTouchInput { down(center) }
            rule.runOnUiThread {
                f.run { openProject("andra") }
                assertEquals("andra", f.controller.currentId)
                assertTrue(f.titles.isEmpty())
                f.run { openProject("film") }
                assertEquals("film", f.controller.currentId)
            }
            add.performTouchInput { up() }
        } finally {
            clock.autoAdvance = true
        }
        ui.settle()
        assertTrue(open)
        assertEquals(0, edits)
        assertEquals(before, f.state.clips)
        val steps = f.steps
        ui.type("titleField:0", "Sista scenen")
        add.performTouchInput { click() }
        ui.settle()
        assertFalse(open)
        assertFalse(ui.has("title:add"))
        assertEquals(1, edits)
        assertEquals("Sista scenen", f.titles.single().text!!.text)
        assertTrue(f.state.titleDraft.lines.isEmpty())
        assertEquals(steps + 1, f.steps)
        f.run { undo() }
        assertEquals(before, f.state.clips)
        assertEquals(steps, f.steps)
        f.run { openProject("andra") }
        assertEquals("andra", f.controller.currentId)
        assertTrue(f.titles.isEmpty())
    }

    @Test fun titleSheetRequiresAFreshTapAfterReturningToTheFilm() = roundTripWithTitleSheet(false)
    @Test fun simpleSheetRequiresAFreshTapAfterReturningToTheFilm() = roundTripWithTitleSheet(true)

    @Test fun aRowReusedForAVideoCannotOpenTitleProperties() {
        f.openFilm()
        val id = f.makeTitle("Titel")
        ui.show { TitlesOnTimeline(f.state) { edits++ } }
        val select = action("title:row:$id")
        ui.change {
            f.state.commit(f.state.clips.map { if (it.id == id) it.copy(kind = ClipKind.VIDEO) else it })
            f.state.inspecting = false
            f.state.selected = null
            select()
        }
        assertNull(f.state.selected)
        assertFalse(f.state.inspecting)
        assertEquals(0, edits)
    }

    @Test fun aDetachedControllerCannotReceiveTitleCommands() {
        f.openFilm()
        ui.show { TitleAddButton(f.state, f.controller) { edits++ } }
        val add = action("title:add")
        ui.change {
            f.state.props = FakeProps()
            try { add() } finally { f.state.props = f.controller }
        }
        assertTrue(f.titles.isEmpty())
        assertEquals(0, edits)
        ui.tap("title:add")
        assertEquals(1, f.titles.size)
        assertEquals(1, edits)
    }
}
