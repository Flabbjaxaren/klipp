package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CaptionStyle

/**
 * The caption style in its low sheet, on a 360 dp phone: the sheet is as high as the style only and stays there, the
 * picture fits itself above it, and every control the style had before the sheet was made low is still there and does
 * what it did – the presets, the font and its size, the colors, the outline, the plate, the placement with its height,
 * margin, alignment, line width and fit to a safe area, the word marking with its color, word count and zoom, the
 * track (choose, new, rename).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
class CaptionStyleSheetTest {
    @get:Rule val rule = createComposeRule()

    private val fake = FakeProps().apply { tracks = listOf(CaptionTrackUi(10, "Undertexter 1", 3, true), CaptionTrackUi(11, "Engelska", 0, true)) }
    private fun state() = EditorState().apply {
        props = fake
        captions = listOf(UiCaption(1, 0.5f, 2f, "Första raden", track = 10), UiCaption(2, 2f, 4f, "Andra raden", track = 10), UiCaption(3, 6f, 8f, "Tredje raden", track = 10))
        playhead = 1f
    }
    private var dismissed = 0

    private fun open(st: EditorState = state()): EditorState {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg).testTag("root")) { CaptionsSheet(st) { dismissed++ } } } }
        rule.waitForIdle()
        // (with large text the row of parts is wider than the sheet: it is scrolled to Style, as a finger does)
        rule.onNodeWithTag("capsPart:style").performScrollTo()
        rule.waitForIdle()
        wholeInView("capsPart:style")
        tap("capsPart:style")
        rule.onNodeWithTag("capsPart:style").assertIsSelected()
        rule.onNodeWithTag("capStylePart").assertIsDisplayed()
        return st
    }
    /** Seen from side to side: nothing of it is cut by the row it scrolls in. */
    private fun wholeInView(tag: String) {
        rule.onNodeWithTag(tag).assertIsDisplayed()
        val n = rule.onNodeWithTag(tag).fetchSemanticsNode()
        assertEquals("$tag is whole", n.size.width.toFloat(), n.boundsInRoot.width, 1f)
    }
    private fun tab(key: String) { rule.onNodeWithTag("capTab:$key").performScrollTo().performClick(); rule.waitForIdle() }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    private fun styleLog() = fake.log.filter { it.startsWith("captionstyle") }.map { it.removePrefix("captionstyle 10 ") }
    private fun dp(px: Float) = px / rule.density.density
    private fun height(tag: String) = dp(rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.height)
    /** A drag along a slider, from its middle to three quarters: it commits a value. */
    private fun slide(tag: String) {
        rule.onNodeWithTag(tag).performTouchInput { down(centerLeft + Offset(width * 0.5f, 0f)); moveTo(centerLeft + Offset(width * 0.62f, 0f)); moveTo(centerLeft + Offset(width * 0.75f, 0f)); up() }
        rule.waitForIdle()
    }
    /** In view as it is – nothing scrolled first – and inside the sheet. */
    private fun inView(tag: String) {
        val n = rule.onNodeWithTag(tag)
        n.assertIsDisplayed()
        val b = n.fetchSemanticsNode().boundsInRoot
        val sheet = rule.onNodeWithTag("captionsSheet").fetchSemanticsNode().boundsInRoot
        assertTrue("$tag inside the sheet: $b in $sheet", b.top >= sheet.top - 1f && b.bottom <= sheet.bottom + 1f && b.left >= -1f && b.right <= sheet.right + 1f)
    }

    @Test fun theSheetIsAsHighAsTheStyleAndStaysThere() {
        open()
        val root = height("root")
        assertEquals("as high as the style's controls", 300f, height("captionsSheet"), 1.5f)
        // its handle doesn't raise it over the picture
        rule.onNodeWithTag("dockHandle").performClick()
        rule.waitForIdle()
        assertEquals(300f, height("captionsSheet"), 1.5f)
        // the other parts are the tall sheet they were, under the same row of tabs
        tap("capsPart:existing")
        assertEquals("the overview is expanded", DOCK_HIGH, height("captionsSheet") / root, 0.02f)
        rule.onNodeWithTag("caption:row:1").assertExists()
        tap("capStyle")
        assertEquals("and the style is low again", 300f, height("captionsSheet"), 1.5f)
        rule.onNodeWithTag("captionsSheet").captureRoboImage("build/shots/99_stil_stilar.png")
    }

    @Test fun theHeadHasTheSheetsPartsAndDone() {
        open()
        val order = listOf("existing", "write", "speech", "style").map { rule.onNodeWithTag("capsPart:$it").fetchSemanticsNode().boundsInRoot.left }
        assertEquals(order.sorted(), order)
        for (t in listOf("capsPart:existing", "capsPart:write", "capsPart:speech", "capsPart:style", "sheet:done")) inView(t)
        tap("capsPart:write")
        rule.onNodeWithTag("captionWriteText").assertExists()
        tap("capsPart:style")
        tap("sheet:done")
        assertEquals("Done closes the sheet", 1, dismissed)
    }

    @Test fun everyPartsMainControlsAreInViewWithoutScrolling() {
        open()
        for (t in listOf("capTrackPicker", "capLine:prev", "capLine:play", "capLine:count", "capLine:next", "capTab:styles", "capTab:text", "capTab:color", "capTab:place", "capTab:words")) inView(t)
        for (t in listOf("capPreset:standard", "capPreset:social", "capPreset:plate")) inView(t)
        tab("text")
        for (t in listOf("font:all", "font:Inter", "prop:capSize")) inView(t)
        rule.onNodeWithTag("captionsSheet").captureRoboImage("build/shots/99_stil_text.png")
        tab("color")
        for (t in listOf("capColor:text", "capColor:outline", "capColor:plate", "capTextColor:ffffff", "capTextColor:111318", "capTextColor:own")) inView(t)
        tap("capColor:outline")
        for (t in listOf("capOutlineColor:ffffff", "capOutlineColor:000000", "capOutlineColor:own", "prop:capOutline")) inView(t)
        // (the black an outline has from the start is the ready black, not a color of the user's own)
        rule.onNodeWithTag("capOutlineColor:000000").assertIsSelected()
        rule.onNodeWithTag("capOutlineColor:own").assertIsNotSelected()
        rule.onNodeWithTag("captionsSheet").captureRoboImage("build/shots/99_stil_farg.png")
        tap("capColor:plate")
        for (t in listOf("capPlate:none", "capPlate:semi", "capPlate:solid")) inView(t)
        tab("place")
        for (t in listOf("capPlace:top", "capPlace:middle", "capPlace:under", "capPlace:bottom", "capAlign:left", "capAlign:center", "capAlign:right", "capFit", "prop:capWrap")) inView(t)
        rule.onNodeWithTag("captionsSheet").captureRoboImage("build/shots/99_stil_placering.png")
        tab("words")
        for (t in listOf("cap:markWord", "capWords:0", "capWords:1", "capWords:4")) inView(t)
        rule.onNodeWithTag("captionsSheet").captureRoboImage("build/shots/99_stil_ord.png")
    }

    @Test fun thePresetsAndTheOwnLook() {
        // a look of the track's own kept beside a preset: Own brings it back
        fake.styles[10] = CaptionStyle(savedLook = "eyJmb250IjoiTG9yYSJ9")
        open()
        rule.onNodeWithTag("capPresetsHint").assertExists()
        tap("capPreset:social"); tap("capPreset:plate"); tap("capPreset:standard"); tap("capPreset:own")
        assertEquals(listOf("preset=SOCIAL", "preset=PLATE", "preset=STANDARD", "restoreOwn=true"), styleLog())
    }

    @Test fun theFontAndItsSize() {
        open()
        tab("text")
        tap("font:Serif")
        assertEquals(listOf("font=Serif"), styleLog())
        // every font, and Import, behind All
        rule.onNodeWithTag("font:import").assertDoesNotExist()
        tap("font:all")
        rule.onNodeWithTag("font:import").performScrollTo().assertHasClickAction()
        rule.onNodeWithTag("font:Mono").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("font=Mono", styleLog().last())
        tap("font:all")
        rule.onNodeWithTag("font:import").assertDoesNotExist()
        slide("prop:capSize")
        assertTrue(styleLog().toString(), styleLog().last().startsWith("size="))
    }

    @Test fun theColorsTheOutlineAndThePlate() {
        open()
        tab("color")
        tap("capTextColor:ffe07a")
        tap("capColor:outline")
        tap("capOutlineColor:9fe7d2")
        slide("prop:capOutline")
        tap("capColor:plate")
        tap("capPlate:none"); tap("capPlate:semi"); tap("capPlate:solid")
        val log = styleLog()
        assertEquals(listOf("color=#ffe07aff", "outlineColor=#9fe7d2ff"), log.take(2))
        assertTrue(log.toString(), log[2].startsWith("outline="))
        assertEquals(listOf("background=false", "background=true,backgroundColor=#000000bf", "background=true,backgroundColor=#000000ff"), log.drop(3))
    }

    @Test fun thePlacementWithMarginAlignmentLineWidthAndFit() {
        val st = open()
        tab("place")
        for (k in listOf("top", "middle", "under", "bottom")) tap("capPlace:$k")
        for (k in listOf("left", "right", "center")) tap("capAlign:$k")
        slide("prop:capWrap")
        // a block at the bottom (or the top): its distance from the edge
        rule.onNodeWithTag("prop:capMargin").performScrollTo()
        slide("prop:capMargin")
        rule.onNodeWithTag("prop:capHeight").assertDoesNotExist()
        val log = styleLog()
        assertEquals(listOf("placement=top", "placement=middle", "placement=under", "placement=bottom", "align=left", "align=right", "align=center"), log.take(7))
        assertTrue(log.toString(), log[7].startsWith("wrapWidth=") && log[8].startsWith("margin="))
        // fit to a safe area: the platform is chosen as it is done
        rule.onNodeWithTag("capFit").performScrollTo().performClick()
        rule.waitForIdle()
        for (p in listOf("tiktok", "reels", "stories", "shorts")) rule.onNodeWithTag("capFitFor:$p").assertExists()
        tap("capFitFor:reels")
        assertEquals(listOf("fit 10 reels"), fake.log.filter { it.startsWith("fit") })
        rule.onNodeWithTag("capFitFor:reels").assertDoesNotExist()
        // the platform fitted to is remembered: its area is the one outlined in the picture, and it is marked in the menu
        assertEquals("reels", st.captionFitZone)
        rule.onNodeWithTag("capFit").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("capFitFor:reels").assertIsSelected()
        rule.onNodeWithTag("capFitFor:tiktok").assertIsNotSelected()
    }

    @Test fun aBlockBelowTheMiddleHasItsHeight() {
        fake.styles[10] = CaptionStyle(anchor = "middle", centerY = 0.6f)
        open()
        tab("place")
        rule.onNodeWithTag("prop:capMargin").assertDoesNotExist()
        rule.onNodeWithTag("prop:capHeight").performScrollTo()
        slide("prop:capHeight")
        assertTrue(styleLog().toString(), styleLog().last().startsWith("centerY="))
    }

    /** A landscape sequence: no safe zones offered (they are for portrait video). */
    @Test fun noSafeAreaFitInLandscape() {
        fake.isPortrait = false
        open()
        tab("place")
        rule.onNodeWithTag("capPlace:under").assertExists()
        rule.onNodeWithTag("capFit").assertDoesNotExist()
    }

    @Test fun theWordMarkingOff() {
        open()
        tab("words")
        // off: no color and no zoom to set; how many words show can still be chosen
        rule.onNodeWithTag("capWordColor:3df58a").assertDoesNotExist()
        rule.onNodeWithTag("prop:capZoom").assertDoesNotExist()
        rule.onNodeWithTag("capTab:words:on", useUnmergedTree = true).assertDoesNotExist()
        tap("cap:markWord")
        tap("capWords:2")
        assertEquals(listOf("wordColor=#ffd400ff", "wordCount=2"), styleLog())
    }

    @Test fun theWordMarkingOnWithItsColorCountAndZoom() {
        fake.styles[10] = CaptionStyle(wordColor = 0xFFFFD400.toInt(), wordCount = 3)
        open()
        rule.onNodeWithTag("capTab:words:on", useUnmergedTree = true).assertExists()
        tab("words")
        tap("capWordColor:3df58a")
        // one to ten words at a time, or the whole caption
        for (n in 0..10) rule.onNodeWithTag("capWords:$n").assertExists()
        rule.onNodeWithTag("capWords:10").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("capWords:0").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("prop:capZoom").performScrollTo()
        slide("prop:capZoom")
        rule.onNodeWithTag("cap:markWord").performScrollTo().performClick()
        rule.waitForIdle()
        val log = styleLog()
        assertEquals(listOf("wordColor=#3df58aff", "wordCount=10", "wordCount=0"), log.take(3))
        assertTrue(log.toString(), log[3].startsWith("wordZoom="))
        assertEquals("wordColor=", log[4])
    }

    /**
     * The chosen word count is kept in view by its own row: the part itself stays at its top. (Asked to come into view,
     * it took the part with it – on the phone the part opened with its switch half out of sight.)
     */
    @Test fun theChosenWordCountMovesItsRowOnly() {
        // (text large enough for the row of counts to start under the part's lower edge, as it does on the phone when
        // the note about word times shows)
        org.robolectric.RuntimeEnvironment.setFontScale(3f)
        fake.styles[10] = CaptionStyle(wordColor = 0xFFFFD400.toInt(), wordCount = 10)
        open()
        rule.onNodeWithTag("capTab:words").performScrollTo()
        rule.waitForIdle()
        wholeInView("capTab:words")
        tab("words")
        rule.onNodeWithTag("capTab:words").assertIsSelected()
        val range = rule.onNodeWithTag("capStylePart").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange]
        assertTrue("there is more than fits (else this shows nothing): ${range.maxValue()}", range.maxValue() > 0f)
        assertEquals("the part isn't scrolled", 0f, range.value(), 0f)
        val chip = rule.onNodeWithTag("capWords:10").fetchSemanticsNode()
        val width = rule.onNodeWithTag("captionsSheet").fetchSemanticsNode().boundsInRoot.right
        assertTrue("the chosen count is inside the sheet's width: ${chip.positionInRoot.x} + ${chip.size.width} in $width", chip.positionInRoot.x + chip.size.width <= width + 1f)
    }

    @Test fun theTrackIsChosenMadeAndRenamedFromItsChip() {
        val st = open()
        rule.onNodeWithTag("capTrackPicker").performClick()
        rule.waitForIdle()
        for (t in listOf("capTrack:10", "capTrack:11", "capTrackNew", "capTrackRename")) rule.onNodeWithTag(t).assertHasClickAction()
        tap("capTrack:11")
        assertEquals(11L, st.captionTrack)
        rule.onNodeWithTag("capTrackPicker").performClick()
        rule.waitForIdle()
        tap("capTrackNew")
        assertEquals(listOf("newtrack Undertexter 3"), fake.log.filter { it.startsWith("newtrack") })
        assertEquals(50L, st.captionTrack)
        assertTrue("choosing shows or hides nothing", fake.log.none { it.startsWith("trackvisible") || it.startsWith("visible") })
    }

    @Test fun theStepperGoesThroughTheLinesAndPlaysOne() {
        val st = open()
        rule.onNodeWithTag("capLine:count").assertTextEquals("1 av 3")
        rule.onNodeWithTag("capLine:prev").assertIsNotEnabled()
        tap("capLine:next")
        assertEquals(2f, st.playhead, 0f)
        rule.onNodeWithTag("capLine:count").assertTextEquals("2 av 3")
        tap("capLine:next")
        assertEquals(6f, st.playhead, 0f)
        rule.onNodeWithTag("capLine:next").assertIsNotEnabled()
        tap("capLine:prev")
        assertEquals(2f, st.playhead, 0f)
        // between two lines: none is shown – the next one is the one after the playhead, the previous the one before it
        rule.runOnUiThread { st.playhead = 5f }
        rule.waitForIdle()
        rule.onNodeWithTag("capLine:count").assertTextEquals("– av 3")
        tap("capLine:prev")
        assertEquals(2f, st.playhead, 0f)
        // play the line: from its start, and at its end the playhead is back on it, standing still
        rule.runOnUiThread { st.playhead = 3f }
        rule.waitForIdle()
        tap("capLine:play")
        assertTrue(st.playing)
        assertEquals(2f, st.playhead, 0f)
        rule.runOnUiThread { st.playhead = 3.99f }
        rule.waitForIdle()
        assertFalse("stopped at the line's end", st.playing)
        assertEquals(2f, st.playhead, 0f)
        // stopped by hand in the middle of the line: the playhead stays there
        tap("capLine:play")
        rule.runOnUiThread { st.playhead = 3f }
        rule.waitForIdle()
        tap("capLine:play")
        assertFalse(st.playing)
        assertEquals(3f, st.playhead, 0f)
    }

    @Test fun simpleModeHasNoTrackChip() {
        open(state().apply { simple = true })
        rule.onNodeWithTag("capTrackPicker").assertDoesNotExist()
        rule.onNodeWithTag("capLine:play").assertIsDisplayed()
        rule.onNodeWithTag("capPreset:social").assertIsDisplayed()
    }

    /** Placement shows: the editor knows which track's caption is moved in the picture – and no longer when it doesn't. */
    @Test fun thePlacementPartTellsThePictureWhichTrack() {
        val st = open()
        assertEquals(null, st.captionPlacing)
        tab("place")
        assertEquals(10L, st.captionPlacing)
        tab("words")
        assertEquals(null, st.captionPlacing)
        tab("place")
        tap("capsPart:existing")
        assertEquals(null, st.captionPlacing)
    }

    /**
     * In the editor: a picture set taller than the room above the low sheet becomes as high as that room while the
     * style shows – its bottom, where the captions are, is above the sheet – and gets its height back when the sheet goes.
     */
    @Test @Config(sdk = [35], qualifiers = "sv-w360dp-h700dp-xxhdpi")
    fun thePictureFitsItselfAboveTheSheet() {
        AppPrefs.setMonitorHeightFor(ApplicationProvider.getApplicationContext(), "1.778", 380f)
        val st = EditorState().apply { props = fake }
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        fun monitor() = rule.onNodeWithTag("monitorArea").fetchSemanticsNode().boundsInRoot
        val before = dp(monitor().height)
        assertEquals("the height set by hand", 376f, before, 2f)
        tap("add:captions")
        tap("capsPart:style")
        val sheet = rule.onNodeWithTag("captionsSheet").fetchSemanticsNode().boundsInRoot
        assertEquals(300f, dp(sheet.height), 1.5f)
        assertEquals("the picture ends 8 dp above the sheet", 8f, dp(sheet.top - monitor().bottom), 1.5f)
        assertTrue("smaller than it was: ${dp(monitor().height)}", dp(monitor().height) < before - 20f)
        rule.onRoot2().captureRoboImage("build/shots/99_stil_i_appen.png")
        // another part: the tall sheet, and the picture as it was set
        tap("capsPart:existing")
        assertEquals(before, dp(monitor().height), 1f)
        tap("capStyle")
        assertTrue(dp(monitor().height) < before - 20f)
        tap("sheet:done")
        rule.onNodeWithTag("captionsSheet").assertDoesNotExist()
        assertEquals("back when the sheet has gone", before, dp(monitor().height), 1f)
        assertEquals(null, st.pinnedSheet)
    }
    /**
     * A phone held sideways: the style lies over the timeline on the right, from where its column starts – the picture,
     * on the left, is in view while it is changed. The sheet's other parts lie on the left, as every sheet does.
     */
    @Test @Config(sdk = [35], qualifiers = "sv-w800dp-h360dp-land-xxhdpi")
    fun sidewaysTheStyleLiesOverTheTimeline() {
        val st = EditorState().apply { props = fake }
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        fun b(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val picture = b("monitorArea")
        val width = rule.onRoot().fetchSemanticsNode().boundsInRoot.right
        tap("add:captions")
        assertEquals("the overview: on the left", 0f, b("captionsSheet").left, 1f)
        assertTrue("over the picture", b("captionsSheet").right > picture.left + 100f)
        tap("capsPart:style")
        val sheet = b("captionsSheet")
        assertTrue("the picture is clear of the sheet: ${picture.right} then ${sheet.left}", sheet.left >= picture.right - 1f)
        assertEquals("from where the timeline's column starts", st.timelineLeftPx!!, sheet.left, 2f)
        assertEquals("to the right edge", width, sheet.right, 1f)
        assertEquals("the picture is as it was", picture, b("monitorArea"))
        // its controls are there, inside it
        for (t in listOf("capsPart:existing", "capsPart:style", "sheet:done", "capTrackPicker", "capLine:prev", "capLine:play", "capLine:next", "capTab:styles", "capTab:words", "capPreset:standard", "capPreset:plate")) inView(t)
        rule.onRoot().captureRoboImage("build/shots/99_stil_liggande_i_appen.png")
        tab("place")
        for (t in listOf("capPlace:top", "capPlace:bottom", "capAlign:center", "prop:capWrap")) inView(t)
        assertEquals(10L, st.captionPlacing)
        // another part: on the left again; and back
        tap("capsPart:existing")
        assertEquals(0f, b("captionsSheet").left, 1f)
        assertFalse(st.sheetOverTimeline)
        tap("capStyle")
        assertEquals(st.timelineLeftPx!!, b("captionsSheet").left, 2f)
        tap("sheet:done")
        rule.onNodeWithTag("captionsSheet").assertDoesNotExist()
        assertFalse(st.sheetOverTimeline)
    }

    /**
     * Sideways with the picture's column set wide: the timeline's column would be too narrow for the style's rows, so
     * the picture's column gives way while the style shows – still clear of the sheet – and comes back after it.
     */
    @Test @Config(sdk = [35], qualifiers = "sv-w800dp-h360dp-land-xxhdpi")
    fun sidewaysAWidePictureColumnGivesWayToTheStyle() {
        AppPrefs.setLandscapeSplit(ApplicationProvider.getApplicationContext(), 0.72f)
        val st = EditorState().apply { props = fake }
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        fun b(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val before = b("monitorArea")
        assertTrue("the picture's column is wide: ${dp(before.right)}", dp(before.right) > 540f)
        tap("add:captions")
        assertEquals("the overview changes nothing in the editor", before, b("monitorArea"))
        tap("capsPart:style")
        val sheet = b("captionsSheet")
        assertTrue("wide enough for its rows: ${dp(sheet.width)}", dp(sheet.width) >= 335f)
        assertTrue("the picture is clear of the sheet: ${b("monitorArea").right} then ${sheet.left}", sheet.left >= b("monitorArea").right - 1f)
        assertTrue("the picture's column gave way", b("monitorArea").right < before.right - 30f)
        tap("sheet:done")
        assertEquals("and is back", before, b("monitorArea"))
        assertEquals("the width set is kept", 0.72f, AppPrefs.landscapeSplit(ApplicationProvider.getApplicationContext()), 0f)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onRoot2() = this.onNode(androidx.compose.ui.test.isRoot().and(androidx.compose.ui.test.hasAnyDescendant(hasTestTag("captionsSheet"))))
}
