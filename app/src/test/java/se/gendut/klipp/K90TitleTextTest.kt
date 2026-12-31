package se.gendut.klipp

import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.HeardWords
import se.gendut.klipp.engine.Placement
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechSource
import se.gendut.klipp.engine.TitleLook
import se.gendut.klipp.engine.TitlePlate
import se.gendut.klipp.engine.TitleShadow
import se.gendut.klipp.engine.TitleTemplate
import java.io.File

/** Titles as drawn, typed and coloured, simple mode's text, and the captions sheet's edges – without an engine. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90TitleTextTest {
    @org.junit.Before fun setLanguage() { Str.init(ApplicationProvider.getApplicationContext()) }
    @get:Rule val rule = createComposeRule()
    private val fake = FakeProps()
    private val st = EditorState(emptyList()).apply { props = fake }

    private fun show(content: @Composable () -> Unit) {
        rule.setContent { KlippTheme { Column(Modifier.verticalScroll(rememberScrollState())) { content() } } }
        rule.waitForIdle()
    }
    private fun change(block: () -> Unit) { rule.runOnIdle(block); rule.waitForIdle() }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    // ---------------------------------------------------------------- drawn in the frame

    /** What [block] paints in a 200×100 view of a 100×50 frame. */
    private fun paint(block: DrawScope.() -> Unit): (Int, Int) -> Int {
        val out = ImageBitmap(200, 100)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(out), Size(200f, 100f), block)
        return { x, y -> out.asAndroidBitmap().getPixel(x, y) }
    }
    private val red = 0xFFFF0000.toInt()
    private val blue = 0xFF0000FF.toInt()
    private fun picture(w: Int, h: Int, color: (Int) -> Int): android.graphics.Bitmap =
        android.graphics.Bitmap.createBitmap(IntArray(w * h) { color(it % w) }, w, h, android.graphics.Bitmap.Config.ARGB_8888)

    @Test fun aPlacedTitleLandsTurnsAndFadesAsInTheExport() {
        val img = picture(100, 50) { if (it < 50) red else blue }.asImageBitmap()
        fun placed(p: Placement) = paint { drawPlaced(img, p, 100, 50) }
        val right = placed(Placement(0f, 0f, 0.5f, 0f, 0.5f, 0f, 1f))
        assertEquals("half size, its middle three quarters across", listOf(0, red, blue, 0), listOf(right(95, 50), right(105, 50), right(195, 50), right(150, 20)))
        val corner = placed(Placement(-1f, 1f, -1f, 1f, 0.5f, 0f, 1f))
        assertEquals("by its corner", listOf(red, blue, 0, 0), listOf(corner(5, 5), corner(95, 45), corner(105, 5), corner(5, 55)))
        val turned = placed(Placement(0f, 0f, 0f, 0f, 0.5f, 90f, 1f))
        assertEquals("a quarter turn counterclockwise: its right end up", listOf(blue, red, 0), listOf(turned(100, 10), turned(100, 90), turned(60, 50)))
        assertEquals(127.5f, (placed(Placement(0f, 0f, 0f, 0f, 1f, 0f, 0.5f))(20, 50) ushr 24).toFloat(), 2f)
        assertEquals("faded out", 0, placed(Placement(0f, 0f, 0f, 0f, 1f, 0f, 0.002f))(20, 50))
    }

    @Test fun aPinnedTitleIsDrawnThroughItsPerspective() {
        val bmp = picture(10, 10) { blue }
        val m = android.graphics.Matrix().apply { setScale(2f, 2f); postTranslate(20f, 10f) }
        val at = paint { drawPinned(bmp, m, 100, 1f) }
        assertEquals("the frame's 20–40, 10–30 in a view twice as large", listOf(blue, 0, 0, 0), listOf(at(60, 40), at(35, 40), at(85, 40), at(60, 65)))
        assertEquals(127f, (paint { drawPinned(bmp, m, 100, 0.5f) }(60, 40) ushr 24).toFloat(), 2f)
        assertEquals(0, paint { drawPinned(bmp, m, 100, 0.001f) }(60, 40))
    }

    // ---------------------------------------------------------------- the panel

    private val saved = ArrayList<Pair<Long, String?>>()
    private val noting = object : PropsBackend by fake {
        override fun setTitle(id: Long, text: String?, size: Float?, color: Int?, look: String?, session: Any?) {
            saved += id to text
            fake.setTitle(id, text, size, color, look, session)
        }
    }
    private fun props(id: Long, text: String, look: TitleLook = TitleLook()) = ClipProps(id, text, false, null, null, title = text, titleLook = look.encode())

    @Test fun textJustTypedIsSavedOnItsOwnTitleWhenAnotherIsChosen() {
        var p by mutableStateOf(props(1, "Hej"))
        show { TitleSection(st, p, noting, 0) }
        rule.onNode(hasSetTextAction()).performTextReplacement("Hej då")
        rule.waitForIdle()
        assertEquals("Hej då", st.live?.title)
        assertTrue("not saved yet", saved.isEmpty())
        change { p = props(2, "Andra") }
        assertEquals(listOf<Pair<Long, String?>>(1L to "Hej då"), saved)
        assertNull("the first's live picture goes with it", st.live)
        rule.onNode(hasSetTextAction()).assertTextEquals("Andra")
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertEquals("once", 1, saved.size)
    }

    @Test fun anotherClipsLiveValuesAreNeitherUsedNorDropped() {
        var open by mutableStateOf(true)
        val other = ClipProps(99, "film", false, 10f, 20f, scale = 250f)
        show { if (open) TitleSection(st, props(1, "Hej"), noting, 0) }
        change { st.live = other }
        rule.onNode(hasSetTextAction()).performTextReplacement("Hej då")
        rule.waitForIdle()
        assertEquals("from the title's own values", props(1, "Hej").copy(title = "Hej då"), st.live)
        change { st.live = other; open = false }
        assertEquals("closed: the other clip's drag goes on", other, st.live)
        assertEquals(listOf<Pair<Long, String?>>(1L to "Hej då"), saved)
    }

    /** Each colour of the title's look follows the finger, is saved once when it lifts, and not at all when the system takes the touch. */
    @Test fun everyColourFollowsTheFingerAndIsSavedOnce() {
        val look = TitleLook(TitleTemplate.LOWER_THIRD, stroke = 0.1f, strokeColor = 0xCC3333, shadow = TitleShadow(color = 0x33CC33),
            plate = TitlePlate(on = true, color = 0x3333CC, accentOn = true, accent = 0xCC33CC))
        val p = props(1, "Hej", look).copy(textColor = 0xCCCC33)
        show { TitleSection(st, p, fake, 1) }
        fun inLook(of: (TitleLook) -> Int): Pair<(ClipProps) -> Int, (String) -> Int> =
            { q: ClipProps -> of(TitleLook.parse(q.titleLook)) } to { l: String -> of(TitleLook.parse(l.removePrefix("settitle null null null "))) }
        val colours = listOf<Pair<String, Pair<(ClipProps) -> Int, (String) -> Int>>>(
            "titleColor" to ({ q: ClipProps -> q.textColor } to { l: String -> l.split(" ")[3].toInt() }),
            "plateColor" to inLook { it.plateOrDefault.color }, "accentColor" to inLook { it.plateOrDefault.accent },
            "titleStrokeColor" to inLook { it.strokeColor }, "shadowColor" to inLook { it.shadowOrDefault.color },
        )
        for ((tag, read) in colours) {
            val (live, committed) = read
            val before = live(p)
            fake.log.clear()
            change { st.live = null }
            val field = rule.onNodeWithTag("$tag:sv").performScrollTo()
            field.performTouchInput { down(center); moveTo(Offset(width * 0.9f, height * 0.4f)) }
            rule.waitForIdle()
            val dragged = live(st.live!!)
            assertTrue("$tag moved", dragged != before)
            assertTrue("$tag: nothing saved yet", fake.log.isEmpty())
            field.performTouchInput { cancel() }
            rule.waitForIdle()
            assertEquals("$tag: taken back", before, live(st.live!!))
            assertTrue("$tag: nor when it was taken", fake.log.isEmpty())
            field.performTouchInput { down(center); moveTo(Offset(width * 0.9f, height * 0.4f)); up() }
            rule.waitForIdle()
            assertEquals("$tag: saved once", 1, fake.log.size)
            assertEquals("$tag: what was shown", dragged, committed(fake.log.single()))
        }
    }

    // ---------------------------------------------------------------- the captions sheet

    private fun until(done: () -> Boolean) = rule.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); done() }

    @Test fun newCaptionsFromTheSpeechAreShown() {
        AutoCaptions.leave()
        val parts = ArrayList<CaptionsPart>()
        var opened by mutableStateOf(0)
        val a = UiCaption(1, 0f, 1f, "a"); val b = UiCaption(2, 2f, 3f, "b")
        st.captions = listOf(a, b)
        show { androidx.compose.runtime.key(opened) { CaptionsPartContent(st, fake, CaptionsPart.SPEECH, { parts += it }) {} } }
        change { st.captions = listOf(a) }
        assertTrue("one deleted is not news", parts.isEmpty())
        change { st.captions = listOf(a, b) }
        assertEquals(listOf(CaptionsPart.EXISTING), parts)
        try {
            // a run that replaces them with as many: told by its report
            AutoCaptions.captions(ApplicationProvider.getApplicationContext(), listOf(ClipSnap(110, 1, "a", 0.0, 2.0, 1.0, 1.0, null)), object : AutoCaptions.CaptionProject {
                override fun sameLoad() = true
                override fun importedTrack() = 40L
                override fun alignmentUnavailable() = true
                override suspend fun heard(sound: SpeechSource) = HeardWords(listOf(SpeechLine(1.5, 1.9, "hej"), SpeechLine(2.0, 2.4, "allihop")))
                override suspend fun import(srt: File) = true
                override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("all of it is heard")
            })
            until { !AutoCaptions.running }
            assertTrue("a report was made", AutoCaptions.report != null)
            rule.waitForIdle()
            assertEquals(listOf(CaptionsPart.EXISTING, CaptionsPart.EXISTING), parts)
            change { opened++ }
            assertEquals("opened again, the old report is not news", 2, parts.size)
        } finally {
            AutoCaptions.leave()
        }
    }

    @Test fun aLineWithNoRoomIsOfferedAPlaceAfterTheNext() {
        val next = UiCaption(1, 2.2f, 3f, "nästa")
        st.captions = listOf(next)
        st.playhead = 2f
        show { CaptionWriteButton(st, fake) }
        rule.onNodeWithTag("captionWriteSlot").assertTextEquals(Str.t(R.string.titleui_caps_write_no_room))
        assertFalse("nothing to place yet", has("captionPlaceAfter"))
        change { st.captionDraft = "Raden" }
        fake.beforeAdded = { st.captions = listOf(next, UiCaption(99, 3f, 5f, "Raden")) }
        tap("captionPlaceAfter")
        assertTrue("${fake.log}", fake.log.single().startsWith("addcaption @3.0 Raden 0"))
        assertEquals("the next line follows on", 5f, st.playhead, 0f)
        assertEquals("", st.captionDraft)
        rule.onNodeWithTag("captionWriteSlot").assertTextEquals(Str.t(R.string.titleui_caps_write_slot, formatTc(5f), formatTc(5f + AppPrefs.captionSeconds(ApplicationProvider.getApplicationContext()))))
    }

    // ---------------------------------------------------------------- simple mode's text

    @Test fun aTextOverTheWholeClipFindsItsClip() {
        val v1 = st.tracks.videoRow(0)
        fun video(id: Long, row: Int, start: Float, length: Float) = Clip(id, "v$id", ClipKind.VIDEO, row, start, length, 0f, 10f, 0)
        val film = EditorState(listOf(video(2, v1, 5f, 3f), video(1, v1, 1f, 2f), video(3, v1 - 1, 3.5f, 1f)))
        fun at(t: Float) = SimpleTitleLength.CLIP.span(film, t)
        assertEquals(1f to 2.0, at(2f))
        assertEquals("a cut belongs to the clip that starts", 5f to 3.0, at(5f))
        assertEquals("in a gap: the clip before it, not the one on another track", 1f to 2.0, at(4f))
        assertEquals("after the film: the last", 5f to 3.0, at(9f))
        assertEquals("before the film: a few seconds from there", 0.5f to 3.0, at(0.5f))
        assertEquals("no film", 4f to 3.0, SimpleTitleLength.CLIP.span(st, 4f))
        assertEquals("a set length starts at the playhead", 2f to 5.0, SimpleTitleLength.FIVE.span(film, 2f))
    }

    @Test fun whileTimingThePreviewGivesItsPlaceToTheText() {
        var timing by mutableStateOf(false)
        var simple by mutableStateOf(true)
        show { if (simple) SimpleTitleNew(st, timing) else TitleNew(st, timing) }
        fun top() = rule.onNodeWithTag("titleField:0").getUnclippedBoundsInRoot().top.value
        for (s in listOf(true, false)) {
            change { simple = s; timing = false }
            val under = top()
            change { timing = true }
            assertTrue("simple $s: $under → ${top()}", under - top() > 100f)
        }
    }

    @Test fun aSimpleTextIsTrimmedNamedAndKeptWhenRefused() {
        var done = 0
        st.playhead = 2f
        val look = SimpleTitleStyle.PLAIN.look.encode()
        show { SimpleTitleNew(st); SimpleTitleAddButton(st, fake) { done++ } }
        tap("simple:textStyle:PLAIN")
        fake.titleRefusal = "ingen plats"
        change { st.titleDraft.lines = listOf("Hamnen", "", "") }
        tap("title:add")
        assertEquals("title Hamnen @2.0 $look 3.0s", fake.log.last())
        assertEquals("nothing typed is lost", listOf("Hamnen", "", ""), st.titleDraft.lines)
        assertEquals(0, done)
        fake.titleRefusal = null
        tap("title:add")
        assertTrue(st.titleDraft.lines.isEmpty())
        assertEquals(1, done)
        change { st.titleDraft.lines = listOf(" ", "") }
        tap("title:add")
        assertEquals("only blanks: the example", "title ${Str.t(R.string.titleui_title)} @2.0 $look 3.0s", fake.log.last())
        assertEquals(2, done)
    }

    @Test fun shadowAndPlateSlidersChangeOnlyTheirOwnValueAndSaveOnce() {
        val base = TitleLook(
            TitleTemplate.LOWER_THIRD,
            shadow = TitleShadow(opacity = 0.2f, angle = -90f, distance = 0.1f, blur = 0.1f, spread = 0.02f),
            plate = TitlePlate(on = true, opacity = 0.2f, radius = 0.2f, padding = 0.2f),
        )
        val p = props(1, "Hej", base)
        val foreign = props(2, "Annan", TitleLook(TitleTemplate.CHAPTER))
        show { TitleSection(st, p, noting, 1) }

        fun shadow(f: (TitleShadow, TitleShadow) -> TitleShadow): (TitleLook) -> TitleLook =
            { got -> base.copy(shadow = f(base.shadowOrDefault, got.shadowOrDefault)) }
        fun plate(f: (TitlePlate, TitlePlate) -> TitlePlate): (TitleLook) -> TitleLook =
            { got -> base.copy(plate = f(base.plateOrDefault, got.plateOrDefault)) }

        // Each entry: base with only the dragged value taken from what was shown
        val sliders = listOf(
            "shOpacity" to shadow { b, g -> b.copy(opacity = g.opacity) },
            "shAngle" to shadow { b, g -> b.copy(angle = g.angle) },
            "shDistance" to shadow { b, g -> b.copy(distance = g.distance) },
            "shBlur" to shadow { b, g -> b.copy(blur = g.blur) },
            "shSpread" to shadow { b, g -> b.copy(spread = g.spread) },
            "plateOpacity" to plate { b, g -> b.copy(opacity = g.opacity) },
            "plateRadius" to plate { b, g -> b.copy(radius = g.radius) },
            "platePadding" to plate { b, g -> b.copy(padding = g.padding) },
        )
        val start = TitleLook.parse(p.titleLook)

        for ((tag, only) in sliders) {
            change { st.live = foreign }
            saved.clear()
            fake.log.clear()
            val slider = rule.onNodeWithTag("prop:$tag").performScrollTo()
            assertEquals("$tag: foreign live in place", foreign, st.live)

            fun check(): TitleLook {
                val live = st.live!!
                assertEquals("$tag: own title, nothing else changed", p, live.copy(titleLook = p.titleLook))
                val got = TitleLook.parse(live.titleLook)
                assertEquals("$tag: only this value", TitleLook.parse(only(got).encode()), got)
                assertTrue("$tag: moved", got != start)
                assertTrue("$tag: nothing saved yet", saved.isEmpty() && fake.log.isEmpty())
                return got
            }

            slider.performTouchInput {
                down(Offset(width * 0.5f, height / 2f))
                moveTo(Offset(width * 0.75f, height / 2f))
            }
            rule.waitForIdle()
            val first = check()

            slider.performTouchInput { moveTo(Offset(width * 0.9f, height / 2f)) }
            rule.waitForIdle()
            val last = check()
            assertTrue("$tag: follows the finger", first != last)

            slider.performTouchInput { up() }
            rule.waitForIdle()
            assertEquals("$tag: saved once, on its title", listOf<Pair<Long, String?>>(1L to null), saved)
            assertEquals("$tag: one write", 1, fake.log.size)
            val committed = TitleLook.parse(fake.log.single().removePrefix("settitle null null null "))
            assertEquals("$tag: what was shown", last, committed)
        }
    }

    @Test fun openSlidersFollowOutsideChanges() {
        val base = TitleLook(
            TitleTemplate.LOWER_THIRD,
            shadow = TitleShadow(opacity = 0.2f, angle = -90f, distance = 0.1f, blur = 0.1f, spread = 0.02f),
            plate = TitlePlate(on = true, opacity = 0.2f, radius = 0.2f, padding = 0.2f),
        )
        var p by mutableStateOf(props(1, "Hej", base))
        var state by mutableStateOf(st)
        var backend by mutableStateOf<PropsBackend>(noting)
        var secondSaves = 0
        val second = object : PropsBackend by noting {
            override fun setTitle(id: Long, text: String?, size: Float?, color: Int?, look: String?, session: Any?) {
                secondSaves++
                noting.setTitle(id, text, size, color, look, session)
            }
        }
        show { TitleSection(state, p, backend, 1) }

        fun drag(step: String, tag: String, only: (TitleLook, TitleLook) -> TitleLook) {
            change { st.live = null; state.live = null; saved.clear(); fake.log.clear() }
            val before = TitleLook.parse(p.titleLook)
            val secondBefore = secondSaves
            rule.onNodeWithTag("prop:$tag").performScrollTo().performTouchInput {
                down(Offset(width * 0.5f, height / 2f))
                moveTo(Offset(width * 0.8f, height / 2f))
            }
            rule.waitForIdle()
            val live = state.live!!
            val got = TitleLook.parse(live.titleLook)
            assertEquals("$step $tag: rätt klipp", p, live.copy(titleLook = p.titleLook))
            assertEquals("$step $tag: rätt bas", TitleLook.parse(only(before, got).encode()), got)
            assertTrue("$step $tag: rörd", got != before)
            assertTrue("$step $tag: inget sparat än", saved.isEmpty() && fake.log.isEmpty())
            if (state !== st) assertEquals("$step $tag: gammal state orörd", null, st.live)

            rule.onNodeWithTag("prop:$tag").performTouchInput { up() }
            rule.waitForIdle()
            assertEquals("$step $tag: sparad en gång", listOf<Pair<Long, String?>>(p.id to null), saved)
            assertEquals("$step $tag: en skrivning", 1, fake.log.size)
            assertEquals("$step $tag: sparat = visat", got,
                TitleLook.parse(fake.log.single().removePrefix("settitle null null null ")))
            assertEquals("$step $tag: rätt backend", if (backend === second) 1 else 0, secondSaves - secondBefore)
        }

        fun both(step: String) {
            drag(step, "shOpacity") { old, new ->
                old.copy(shadow = old.shadowOrDefault.copy(opacity = new.shadowOrDefault.opacity))
            }
            drag(step, "plateOpacity") { old, new ->
                old.copy(plate = old.plateOrDefault.copy(opacity = new.plateOrDefault.opacity))
            }
        }

        fun restyle(f: (TitleLook) -> TitleLook) = change {
            p = p.copy(titleLook = f(TitleLook.parse(p.titleLook)).encode())
        }

        both("start")
        restyle { it.copy(plate = it.plateOrDefault.copy(radius = 0.6f)) }
        both("platta")
        restyle { it.copy(shadow = it.shadowOrDefault.copy(angle = 45f)) }
        both("skugga")
        restyle { it.copy(bold = !it.bold) }
        both("bold")
        change { p = p.copy(id = 2) }
        both("klipp, samma stil")
        change {
            p = p.copy(id = 3, titleLook = base.copy(shadow = base.shadowOrDefault.copy(distance = 0.3f)).encode())
        }
        both("klipp, ny stil")
        change { backend = second }
        both("backend")
        change { state = EditorState(emptyList()).apply { props = fake } }
        both("state")
    }

    @Test fun replacedStateAndOrderUseLatestClickTarget() {
        fun title(id: Long, start: Float) =
            Clip(id, "T$id", ClipKind.TITLE, st.tracks.videoRow(0), start, 2f, 0f, 10f, 0)
        fun film(first: Float, second: Float) =
            EditorState(listOf(title(1, first), title(2, second))).apply { playing = true }
        val a = film(1f, 4f)
        val b = film(1f, 4f)
        val c = film(6f, 3f)
        var state by mutableStateOf(a)
        var old = 0
        var new = 0
        var onEdit by mutableStateOf<() -> Unit>({ old++ })
        show { TitlesOnTimeline(state, onEdit) }

        change { state = b; onEdit = { new++ } }
        tap("title:row:2")
        assertEquals(2L, b.selected)
        assertEquals(4f, b.playhead, 1e-4f)
        assertFalse(b.playing)
        assertTrue(b.inspecting)
        assertTrue(a.playing)
        assertNull(a.selected)

        change { state = c }
        fun top(id: Long) = rule.onNodeWithTag("title:row:$id").fetchSemanticsNode().boundsInRoot.top
        assertTrue(top(2) < top(1))
        tap("title:row:1")
        assertEquals(1L, c.selected)
        assertEquals(6f, c.playhead, 1e-4f)
        assertFalse(c.playing)
        assertEquals(0, old)
        assertEquals(2, new)
    }

    @Test fun nullTitleShowsEmptyWithoutSaving() {
        show { TitleSection(st, props(1, "x").copy(title = null), noting, 0) }
        rule.onNode(hasSetTextAction()).assert(
            androidx.compose.ui.test.SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.EditableText,
                androidx.compose.ui.text.AnnotatedString("")
            )
        )
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertTrue(saved.isEmpty())
        assertNull(st.live)
    }

    @Test fun pendingTextWinsOverExternalChange() {
        var p by mutableStateOf(props(1, "Gammal"))
        show { TitleSection(st, p, noting, 0) }
        rule.onNode(hasSetTextAction()).performTextReplacement("Lokal")
        rule.waitForIdle()
        change { p = p.copy(title = "Extern") }
        rule.onNode(hasSetTextAction()).assertTextEquals("Lokal")
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertEquals(listOf<Pair<Long, String?>>(1L to "Lokal"), saved)
    }
}
