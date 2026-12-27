package se.gendut.klipp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
}
