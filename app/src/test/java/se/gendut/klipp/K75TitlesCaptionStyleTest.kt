package se.gendut.klipp

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions

import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CaptionPresets
import se.gendut.klipp.engine.SafeZones

/** The caption style's five parts over the real controller: each choice is one undo step on the track, and nothing else changes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75TitlesCaptionStyleTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val ui by lazy { K75TitlesHost(rule, f) }

    private fun open(part: String) {
        ui.show { CaptionsStylePart(f.state, f.controller) {} }
        ui.tap("capTab:$part")
    }
    private fun rgb(c: Int?) = checkNotNull(c) and 0xFFFFFF

    @Test fun anOwnLookIsKeptBehindAPresetAndComesBack() {
        f.openFilm()
        f.run { setCaptionStyle(40, mapOf("color" to "#ffe07aff", "size" to 70.0)) }
        val own = f.styleOf()
        assertNull(CaptionPresets.of(own))
        open("styles")
        val steps = f.steps
        ui.tap("capPreset:social")
        assertEquals(CaptionPresets.Kind.SOCIAL, CaptionPresets.of(f.styleOf()))
        assertEquals("a wide picture's size", 104f, f.styleOf().size, 0f)
        assertEquals("the name and the look are one step", steps + 1, f.steps)
        ui.tap("capPreset:plate")
        assertEquals(CaptionPresets.Kind.PLATE, CaptionPresets.of(f.styleOf()))
        ui.tap("capPreset:own")
        assertEquals(own, f.styleOf())
        assertEquals("the track's name was never touched", "Captions", f.controller.captionTracks.single().name)
        // the own look is chosen already: nothing to do
        val after = f.steps
        ui.tap("capPreset:own")
        assertEquals(after, f.steps)
    }

    @Test fun aPresetFromAPresetKeepsNoOwnLook() {
        f.openFilm()
        open("styles")
        assertFalse(ui.has("capPreset:own"))
        ui.tap("capPreset:plate")
        assertFalse(ui.has("capPreset:own"))
        ui.tap("capPreset:standard")
        assertEquals(CaptionPresets.Kind.STANDARD, CaptionPresets.of(f.styleOf()))
        assertNull(f.styleOf().savedLook)
    }

    @Test fun theFontAndTheSize() {
        f.openFilm()
        open("text")
        ui.tap("font:all")
        ui.tap("font:Mono")
        assertEquals("Mono", f.styleOf().font)
        ui.tap("font:all")
        assertFalse("folded: Import is behind All", ui.has("font:import"))
        ui.slide("capSize")
        assertEquals(124f, f.styleOf().size, 2f)
        f.run { undo() }
        assertEquals(54f, f.styleOf().size, 0f)
        assertEquals("Mono", f.styleOf().font)
    }

    @Test fun theTextsColorReadyAndOwn() {
        f.openFilm()
        open("color")
        ui.tap("capTextColor:ffe07a")
        assertEquals(0xFFE07A, rgb(f.styleOf().color))
        val steps = f.steps
        ui.tap("capTextColor:own")
        ui.type("capTextColor:picker:hex", "123456")
        assertEquals("nothing is set before Done", 0xFFE07A, rgb(f.styleOf().color))
        ui.press("capTextColor:pick")
        assertEquals(0x123456, rgb(f.styleOf().color))
        assertEquals("opaque", 0xFF, f.styleOf().color ushr 24)
        assertEquals(steps + 1, f.steps)
        assertFalse(ui.has("capTextColor:pick"))
    }

    @Test fun theOutlineAndThePlate() {
        f.openFilm()
        open("color")
        ui.tap("capColor:outline")
        ui.tap("capOutlineColor:ffb77c")
        ui.slide("capOutline")
        assertEquals(0xFFB77C, rgb(f.styleOf().outlineColor))
        assertEquals(9f, f.styleOf().outline, 0.3f)
        ui.tap("capColor:plate")
        ui.tap("capPlate:none")
        assertFalse(f.styleOf().background)
        ui.tap("capPlateColor:4dabf7")
        f.styleOf().let { s ->
            assertTrue("a color turns the plate on", s.background)
            assertEquals(0x4DABF7, rgb(s.backgroundColor))
            assertEquals("as transparent as it was", 0xBF, s.backgroundColor ushr 24)
        }
        ui.tap("capPlate:solid")
        assertEquals(0xFF, f.styleOf().backgroundColor ushr 24)
        ui.tap("capPlate:semi")
        assertEquals(0xBF, f.styleOf().backgroundColor ushr 24)
        ui.tap("capPlateColor:own")
        ui.type("capPlateColor:picker:hex", "00AA11")
        ui.press("capPlateColor:cancel")
        assertEquals("left: nothing changed", 0x4DABF7, rgb(f.styleOf().backgroundColor))
        ui.tap("capPlateColor:own")
        ui.type("capPlateColor:picker:hex", "00AA11")
        ui.press("capPlateColor:pick")
        assertEquals(0x00AA11, rgb(f.styleOf().backgroundColor))
    }

    @Test fun thePlacementAndItsOwnSlider() {
        f.openFilm()
        open("place")
        assertEquals("the caption can be moved in the picture", 40L, f.state.captionPlacing)
        assertFalse("a wide picture has no platform to fit", ui.has("capFit"))
        ui.slide("capMargin")
        assertEquals(0.3375f, f.styleOf().margin, 0.01f)
        rule.onNodeWithTag("capPlace:under").performSemanticsAction(SemanticsActions.OnClick)
        ui.settle()
        assertEquals(0.6f, checkNotNull(f.styleOf().centerY), 1e-4f)
        assertEquals("middle", f.styleOf().anchor)
        assertFalse(ui.has("prop:capMargin"))
        ui.slide("capHeight", 0.9f)
        assertTrue("moved down: ${f.styleOf().centerY}", f.styleOf().centerY!! > 0.7f)
        rule.onNodeWithTag("capPlace:middle").performSemanticsAction(SemanticsActions.OnClick)
        ui.settle()
        assertNull(f.styleOf().centerY)
        assertFalse("the middle has no distance", ui.has("prop:capMargin") || ui.has("prop:capHeight"))
        rule.onNodeWithTag("capPlace:top").performSemanticsAction(SemanticsActions.OnClick)
        ui.settle()
        assertEquals("top", f.styleOf().anchor)
        assertTrue(ui.has("prop:capMargin"))
        ui.tap("capAlign:left")
        assertEquals("left", f.styleOf().align)
        ui.tap("capAlign:right")
        assertEquals("right", f.styleOf().align)
        ui.tap("capTab:text")
        assertNull("another part: no longer moved", f.state.captionPlacing)
    }

    @Test fun theLineWidthBackAtItsWidestIsTheDefault() {
        f.openFilm()
        open("place")
        ui.slide("capWrap", 0.6f)
        assertEquals(0.62f, checkNotNull(f.styleOf().wrapWidth), 0.02f)
        ui.slide("capWrap", 1f)
        assertNull(f.styleOf().wrapWidth)
        assertEquals("Captions", f.controller.captionTracks.single().name)
    }

    @Test fun theWordMarkingWithItsColorCountAndZoom() {
        f.openFilm()
        open("words")
        assertFalse(ui.has("prop:capZoom") || ui.has("cap:noWordTimes"))
        ui.tap("cap:markWord")
        assertEquals(0xFFD400, rgb(f.styleOf().wordColor))
        assertTrue("typed captions have no word times, and it is said", ui.has("cap:noWordTimes"))
        ui.tap("capWordColor:3df58a")
        ui.tap("capWords:3")
        ui.slide("capZoom")
        f.styleOf().let { s ->
            assertEquals(0x3DF58A, rgb(s.wordColor))
            assertEquals(3, s.wordCount)
            assertEquals(1.75f, s.wordZoom, 0.03f)
        }
        ui.tap("cap:markWord")
        assertNull(f.styleOf().wordColor)
        assertEquals("the count is a choice of its own", 3, f.styleOf().wordCount)
        ui.tap("capWords:0")
        assertEquals(0, f.styleOf().wordCount)
    }

    @Test fun aPortraitFilmIsFittedToAPlatform() {
        f.write("hog", "Hög") { it.getJSONObject("sequence").put("width", 720).put("height", 1280) }
        f.run { openProject("hog") }
        val before = f.styleOf()
        val captions = f.state.captions
        val steps = f.steps
        open("place")
        ui.tap("capFit")
        val platform = SafeZones.Platform.entries.first()
        ui.press("capFitFor:${platform.key}")
        assertEquals(platform.key, f.state.captionFitZone)
        assertNotEquals("the placement changed", before, f.styleOf())
        assertEquals(steps + 1, f.steps)
        assertEquals("not the texts or the times", captions, f.state.captions)
        f.run { undo() }
        assertEquals(before, f.styleOf())
    }

    @Test fun fittingSaysWhyItCannot() {
        f.openFilm()
        val steps = f.steps
        val empty = Str.t(R.string.captionfit_empty)
        val key = SafeZones.Platform.entries.first().key
        assertEquals(empty, f.controller.fitCaptionsToSafeArea(99, key))
        assertEquals(empty, f.controller.fitCaptionsToSafeArea(40, "no such platform"))
        f.run { deleteCaptions(listOf(400L, 401L)) }
        assertEquals("a track without lines", empty, f.controller.fitCaptionsToSafeArea(40, key))
        assertEquals("only the delete is a step", steps + 1, f.steps)
    }

    @Test fun aRefusedStyleIsSaidAndChangesNothing() {
        f.openFilm()
        open("place")
        val before = f.styleOf()
        f.engine.refuse("captions.setStyle", "no")
        ui.tap("capAlign:left")
        assertEquals(before, f.styleOf())
        assertEquals(1, f.messages.size)
    }

    @Test fun theStepperGoesThroughTheLinesAndPlaysOne() {
        f.openFilm()
        f.state.playhead = 0f
        ui.show { CaptionLineStepper(f.state, 40) }
        ui.tap("capLine:next")
        assertEquals(2f, f.state.playhead, 1e-4f)
        ui.tap("capLine:next")
        assertEquals("the last one", 2f, f.state.playhead, 1e-4f)
        ui.tap("capLine:prev")
        assertEquals(0f, f.state.playhead, 1e-4f)
        ui.tap("capLine:play")
        assertTrue(f.state.playing)
        ui.change { f.state.playhead = 1f }
        assertFalse("it stops at the line's end", f.state.playing)
        assertEquals("and goes back to its start", 0f, f.state.playhead, 1e-4f)
        ui.tap("capLine:play")
        ui.tap("capLine:play")
        assertFalse(f.state.playing)
    }

    @Test fun withoutTracksTheStyleOffersWaysToMakeThem() {
        f.write("tom", "Tom") { c -> c.getJSONObject("sequence").let { it.remove("captionTracks"); it.remove("captions") } }
        f.run { openProject("tom") }
        assertTrue(f.controller.captionTracks.isEmpty())
        ui.show { CaptionsStylePart(f.state, f.controller) {} }
        assertFalse(ui.has("capTab:styles"))
        f.run { newCaptionTrack("Ny") {} }
        ui.settle()
        assertTrue(ui.has("capTab:styles"))
        assertNotNull(f.controller.captionStyle(f.controller.captionTracks.single().id))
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

    private fun plate() = f.styleOf().let { it.background to it.backgroundColor }

    private fun base() {
        f.openFilm()
        f.run { setCaptionStyle(40, mapOf("background" to true, "backgroundColor" to "#000000bf")) }
        open("color")
        ui.tap("capColor:plate")
        assertEquals(true to 0xBF000000.toInt(), plate())
    }

    private fun twoClicks(first: String, second: String, between: Int) {
        base()
        val start = plate()
        val steps = f.steps
        val middle = true to between
        val end = true to 0xFF4DABF7.toInt()

        burst(first, second)

        assertEquals(end, plate())
        assertEquals(steps + 2, f.steps)
        f.run { undo() }
        assertEquals(middle, plate())
        f.run { undo() }
        assertEquals(start, plate())
        f.run { redo() }
        assertEquals(middle, plate())
        f.run { redo() }
        assertEquals(end, plate())
    }

    @Test fun quickColorThenSolidKeepsBoth() =
        twoClicks("capPlateColor:4dabf7", "capPlate:solid", 0xBF4DABF7.toInt())

    @Test fun quickSolidThenColorKeepsBoth() =
        twoClicks("capPlate:solid", "capPlateColor:4dabf7", 0xFF000000.toInt())

    @Test fun laterChangesToTheCallersMapAreIgnored() {
        f.openFilm()
        val values = mutableMapOf<String, Any>("size" to 70.0)
        f.run {
            setCaptionStyle(40, values)
            values["size"] = 90.0
        }
        assertEquals(70.0, f.styleOf().size.toDouble(), 0.001)
    }

    private val social = mapOf<String, Any>("preset" to CaptionPresets.Kind.SOCIAL.name)
    private val restore = mapOf<String, Any>("restoreOwn" to true)
    private val below = mapOf<String, Any>("placement" to "under")

    private fun styleState() = f.controller.snapshot.sequence!!.captionTracks.single().name to f.styleOf()
    private fun apply(v: Map<String, Any>) { f.run { setCaptionStyle(40, v) } }

    private fun own() {
        f.openFilm()
        apply(mapOf("color" to "#ffe07aff", "size" to 70.0))
    }

    private fun refused(method: String, v: Map<String, Any>) {
        val before = styleState()
        val steps = f.steps
        val messages = f.messages.size
        f.engine.refuse(method, "no")
        apply(v)
        f.engine.accept()
        assertEquals(method, before, styleState())
        assertEquals(method, steps, f.steps)
        assertEquals(method, messages + 1, f.messages.size)
        assertTrue("unintended redo after $method", f.controller.snapshot.redoIds.isEmpty())
        assertEquals(steps, f.steps)
    }

    private fun oneStep(v: Map<String, Any>) {
        val before = styleState()
        val steps = f.steps
        val messages = f.messages.size
        apply(v)
        val after = styleState()
        assertNotEquals(before, after)
        assertEquals(steps + 1, f.steps)
        assertEquals(messages, f.messages.size)
        f.run { undo() }
        assertEquals(before, styleState())
        f.run { redo() }
        assertEquals(after, styleState())
    }

    @Test fun refusedGroupDoesNotWriteStyleOrName() {
        own()
        refused("klipp.beginGroup", social)
        oneStep(social)
    }

    @Test fun refusedSocialChangesNothingAndCanBeRetried() {
        own()
        refused("captions.setTrack", social)
        oneStep(social)
        assertEquals(CaptionPresets.Kind.SOCIAL, CaptionPresets.of(f.styleOf()))
    }

    @Test fun refusedSecondWriteRestoresOwnLook() {
        own()
        refused("captions.setStyle", social)
        oneStep(social)
    }

    @Test fun refusedRestoreChangesNothingAndCanBeRetried() {
        own()
        val mine = styleState()
        apply(social)
        refused("captions.setStyle", restore)
        oneStep(restore)
        assertEquals(mine, styleState())
    }

    @Test fun bothWritesRefusedSayOneError() {
        own()
        val before = styleState()
        val steps = f.steps
        val messages = f.messages.size
        f.engine.refuse("captions.setTrack", "no")
        f.engine.refuse("captions.setStyle", "no")
        apply(social)
        f.engine.accept()
        assertEquals(before, styleState())
        assertEquals(steps, f.steps)
        assertEquals(messages + 1, f.messages.size)
    }

    @Test fun placementBelowIsRefusedCleanlyAndRetried() {
        own()
        apply(social)
        refused("captions.setStyle", below)
        oneStep(below)
    }

    @Test fun unchangedValuesAddNoStepAndKeepRedo() {
        own()
        apply(social)
        val chosen = styleState()
        var steps = f.steps
        apply(social)
        assertEquals(chosen, styleState())
        assertEquals(steps, f.steps)

        apply(below)
        val moved = styleState()
        f.run { undo() }
        steps = f.steps
        apply(social)
        assertEquals(steps, f.steps)
        f.run { redo() }
        assertEquals(moved, styleState())
    }

    private fun track() = f.controller.snapshot.sequence!!.captionTracks.single().id

    @Test fun missedReadKeepsFirstStyleAndWaits() {
        own()
        val id = track()
        val start = f.steps
        var called = false
        f.engine.snapshotError = "läsfel"
        try {
            f.run { editCaptionStyle(id) { CaptionPlate.color(it, 0x4DABF7) } }
            f.run { editCaptionStyle(id) { called = true; emptyMap() } }
            assertFalse(called)
            assertEquals(start, f.steps)
        } finally { f.engine.snapshotError = null }
        f.run { editCaptionStyle(id) { CaptionPlate.solid(it, true) } }
        assertEquals(0xFF4DABF7.toInt(), f.styleOf().backgroundColor)
        assertEquals(start + 2, f.steps)
    }

    @Test fun unreadableHistoryStopsThePreset() {
        own()
        val before = styleState()
        val steps = f.steps
        f.engine.snapshotError = "läsfel"
        try { apply(social) } finally { f.engine.snapshotError = null }
        f.call { refresh() }
        assertEquals(steps, f.steps)
        assertEquals(before, styleState())
        oneStep(social)
    }

    @Test fun earlyReadFailureAndMissingTrackWait() {
        own()
        val id = track()
        val steps = f.steps
        f.engine.snapshotError = "läsfel"
        f.call { refresh() }
        var called = false
        f.run { editCaptionStyle(id) { called = true; emptyMap() } }
        assertFalse(called)
        f.engine.snapshotError = null
        f.run { editCaptionStyle(Long.MAX_VALUE) { called = true; emptyMap() } }
        assertFalse(called)
        assertEquals(steps, f.steps)
    }

    @Test fun styleRecoveryCannotCrossProjects() {
        own()
        val id = track()
        f.write("andra", "Andra")
        f.engine.snapshotError = "läsfel"
        f.call { refresh() }
        f.engine.snapshotError = null
        var called = false
        f.run {
            openProject("andra")
            editCaptionStyle(id) { called = true; emptyMap() }
        }
        assertEquals("andra", f.controller.currentId)
        assertEquals(id, track())
        assertFalse(called)
    }
}
