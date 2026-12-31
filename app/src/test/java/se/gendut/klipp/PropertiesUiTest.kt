package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Fake engine: keeps the properties in memory and logs the calls. */
class FakeProps : PropsBackend {
    var p by mutableStateOf(ClipProps(1L, "A003.mp4", false, null, null, seqW = 1920, seqH = 1080))
    val log = mutableListOf<String>()
    override fun props(id: Long) = if (id == p.id) p else null
    override fun setProps(id: Long, x: Float?, y: Float?, scale: Float?, rotation: Float?, opacity: Float?, levelDb: Float?) {
        log += "set x=$x y=$y scale=$scale rot=$rotation op=$opacity db=$levelDb"
        p = p.copy(x = x ?: p.x, y = y ?: p.y, scale = scale ?: p.scale, rotation = rotation ?: p.rotation, opacity = opacity ?: p.opacity, levelDb = levelDb ?: p.levelDb)
    }
    override fun resetMotion(id: Long) { log += "reset"; p = p.copy(x = null, y = null, scale = 100f, rotation = 0f, opacity = 100f) }
    override fun setTransition(id: Long, edgeIn: Boolean, seconds: Float?) {
        log += "fade ${if (edgeIn) "in" else "ut"} $seconds"
        p = if (edgeIn) p.copy(fadeIn = seconds) else p.copy(fadeOut = seconds)
    }
    override fun setFade(id: Long, edgeIn: Boolean, seconds: Float) {
        log += "onesided ${if (edgeIn) "in" else "ut"} $seconds"
        p = if (edgeIn) p.copy(fadeIn = seconds) else p.copy(fadeOut = seconds)
    }
    override fun resizeTransition(transition: Long, seconds: Float) { log += "resize $transition $seconds" }
    override fun removeTransition(transition: Long) { log += "remove $transition" }
    override fun addCutTransition(right: Long, effect: String, seconds: Float, onAdded: (Long) -> Unit) { log += "addcut $right $effect $seconds"; onAdded(42L) }
    /** null: the title is added (onAdded with this id); a text: it can't be placed – that message, nothing added. */
    var titleRefusal: String? = null
    var onTitleMessage: ((String) -> Unit)? = null
    override fun addTitle(text: String, at: Float, look: String, seconds: Double?, onAdded: (Long) -> Unit) {
        log += ("title $text @$at $look".trimEnd() + (seconds?.let { " %.1fs".format(java.util.Locale.ROOT, it) } ?: ""))
        titleRefusal?.let { onTitleMessage?.invoke(it); return }
        onAdded(nextTitle)
    }
    var nextTitle = 500L
    /** The typing session of each title text save. */
    val titleSessions = mutableListOf<Any?>()
    override fun setTitle(id: Long, text: String?, size: Float?, color: Int?, look: String?, session: Any?) {
        log += "settitle $text $size $color $look"
        if (text != null) titleSessions += session
    }
    override fun importCaptions() { log += "captions" }
    /** The editing session of each caption text save (see PropsBackend.setCaptionText). */
    val textSessions = mutableListOf<Any?>()
    override fun setCaptionText(id: Long, text: String, session: Any?) { log += "captiontext $id $text"; textSessions += session }
    override fun deleteCaption(id: Long) { log += "deletecaption $id" }
    /** The id the next added caption gets (a test puts a caption with it in the state, as the engine's refresh would). */
    var nextCaption = 99L
    /** What the engine's refresh does before the added caption's callback (a test puts the caption in the state). */
    var beforeAdded: (() -> Unit)? = null
    override fun addCaption(at: Float, text: String?, track: Long?, seconds: Float?, onAdded: (Long) -> Unit) { log += "addcaption @$at ${text ?: "-"} ${track ?: "-"}" + (seconds?.let { " %.2fs".format(java.util.Locale.ROOT, it) } ?: ""); beforeAdded?.invoke(); onAdded(nextCaption) }
    override fun toggleAnimation(id: Long, key: String, at: Float) { log += "anim $key @$at" }
    override fun toggleKeyframe(id: Long, key: String, at: Float) { log += "kf $key @$at" }
    override fun applyZoomPreset(id: Long, zoomIn: Boolean) { log += "zoom ${if (zoomIn) "in" else "out"}" }
    override fun moveKeyframe(id: Long, key: String, mt: Long, to: Float) { log += "move $key $mt -> $to" }
    override fun setInterpolation(id: Long, key: String, mt: Long, interp: String) { log += "interp $key $mt $interp" }
    override fun setEase(id: Long, key: String, mt: Long, ease: String) { log += "ease $key $mt $ease" }
    override fun deleteKeyframe(id: Long, key: String, mt: Long) { log += "delkf $key $mt" }
    override fun setInfluence(id: Long, key: String, mt: Long, inInf: Double?, outInf: Double?, interp: String?) {
        log += "infl $key $mt $inInf $outInf" + (interp?.let { " $it" } ?: "")
    }
    override fun setKeyframeValue(id: Long, key: String, mt: Long, v: List<Double>) { log += "value $key $mt $v" }
    /** Several keyframes at once: logged as one call, and done to the keyframes as the engine would (their media times kept). */
    override fun editKeyframes(id: Long, key: String, edits: List<KfEdit>) {
        log += "edits $key " + edits.joinToString(" ") { e -> "${e.mt}" + (e.v?.let { v -> "=" + v.joinToString(",") { "%.1f".format(java.util.Locale.ROOT, it) } } ?: "") + (e.t?.let { "->" + "%.2f".format(java.util.Locale.ROOT, it) } ?: "") }
        p = p.copy(kf = p.kf + (key to p.kf[key].orEmpty().map { k -> edits.firstOrNull { it.mt == k.mt }?.let { e -> k.copy(t = e.t ?: k.t, v = e.v ?: k.v) } ?: k }.sortedBy { it.t }))
    }
    override fun deleteKeyframes(id: Long, key: String, mts: List<Long>) {
        log += "delkfs $key ${mts.sorted()}"
        p = p.copy(kf = p.kf + (key to p.kf[key].orEmpty().filter { it.mt !in mts }))
    }
    override fun setEases(id: Long, key: String, mts: List<Long>, ease: String) { log += "eases $key ${mts.sorted()} $ease" }
    override fun setCaptionsVisible(visible: Boolean) { log += "visible $visible" }
    override fun addAudioFx(id: Long, effect: String) {
        log += "addfx $effect"
        p = p.copy(afx = p.afx + se.gendut.klipp.engine.AfxSnap(3 + p.afx.size, effect, true, emptyMap()))
    }
    override fun removeAudioFx(id: Long, index: Int) { log += "delfx $index"; p = p.copy(afx = p.afx.filter { it.index != index }) }
    override fun toggleAudioFx(id: Long, index: Int) { log += "togglefx $index"; p = p.copy(afx = p.afx.map { if (it.index == index) it.copy(on = !it.on) else it }) }
    override fun setAudioFxParam(id: Long, index: Int, param: String, value: Double) {
        log += "fxparam $index $param ${"%.1f".format(java.util.Locale.ROOT, value)}"
        p = p.copy(afx = p.afx.map { if (it.index == index) it.copy(params = it.params + (param to value)) else it })
    }
    override val captionsVisible = true
    override val hasCaptionTrack = true
    /** The caption tracks the overview and the editor name (one by default). */
    var tracks = listOf(se.gendut.klipp.CaptionTrackUi(0, "Undertexter", 1, true))
    override val captionTracks get() = tracks
    /** The caption tracks' styles (the default style when not set). */
    val styles = HashMap<Long, se.gendut.klipp.engine.CaptionStyle>()
    override fun captionStyle(track: Long) = styles[track] ?: se.gendut.klipp.engine.CaptionStyle()
    override fun setCaptionStyle(track: Long, values: Map<String, Any>) { log += "captionstyle $track " + values.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" } }
    override fun setCaptionTrackVisible(track: Long, visible: Boolean) { log += "trackvisible $track $visible" }
    override fun renameCaptionTrack(track: Long, name: String) { log += "renametrack $track $name" }
    var nextTrack = 50L
    override fun newCaptionTrack(name: String, onMade: (Long) -> Unit) { log += "newtrack $name"; onMade(nextTrack) }
    override fun deleteCaptionTracks(ids: List<Long>) { log += "deletetracks ${ids.joinToString(",")}" }
    override fun fitCaptionsToSafeArea(track: Long, platform: String): String { log += "fit $track $platform"; return "ok" }
    /** A portrait sequence (the safe zones offered) unless a test says otherwise. */
    var isPortrait = true
    override val portrait get() = isPortrait
    override fun trimCaption(id: Long, inEdge: Boolean, dt: Float) { log += "trimcaption $id ${if (inEdge) "in" else "out"} ${"%.2f".format(java.util.Locale.ROOT, dt)}" }
    override fun moveCaption(id: Long, dt: Float) { log += "movecaption $id ${"%.2f".format(java.util.Locale.ROOT, dt)}" }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class PropertiesUiTest {
    @get:Rule
    val rule = createComposeRule()
    private val dir = "build/shots"

    private fun state(fake: FakeProps) = EditorState().apply { props = fake; selected = 1L; inspecting = true }

    @Test
    fun sliderDragCommitsOnceOnReleaseAndSnapsToDefault() {
        val fake = FakeProps()
        val st = state(fake)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { st.inspecting = false } } } }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/20_egenskaper.png")
        // scale: drag to ~3/4 of the track (0–400 % → ≈300 %)
        rule.onNodeWithTag("prop:scale").performTouchInput {
            down(Offset(width * 0.25f, height / 2f))
            for (i in 1..10) moveTo(Offset(width * (0.25f + 0.05f * i), height / 2f))
            up()
        }
        rule.waitForIdle()
        assertEquals(1, fake.log.size)
        assertTrue(fake.log[0], fake.p.scale in 290f..310f)
        // drag back near 100 % → stays where the finger is (no snapping: small changes around the default are possible)
        rule.onNodeWithTag("prop:scale").performTouchInput {
            down(Offset(width * 0.75f, height / 2f))
            for (i in 1..10) moveTo(Offset(width * (0.75f - 0.0505f * i), height / 2f))
            up()
        }
        rule.waitForIdle()
        assertTrue("${fake.p.scale}", fake.p.scale in 95f..99.9f)
        // a single tap changes nothing (you can brush it by accident while scrolling)
        rule.onNodeWithTag("propTab:blend").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("prop:opacity").performTouchInput { click(Offset(width * 0.1f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(2, fake.log.size)
        // double tap = exactly back to 100 %
        rule.onNodeWithTag("propTab:motion").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("prop:scale").performTouchInput { doubleClick(Offset(width * 0.6f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(100f, fake.p.scale, 0.001f)
    }

    /** A sound clip and a video clip's Picture sheet have the fades too – a button way beside the corner handle. */
    @Test
    fun soundAndPictureHaveTheFades() {
        val fake = FakeProps().apply { p = p.copy(isAudio = true) }
        val st = state(fake)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.waitForIdle()
        rule.onNodeWithTag("propTab:fade").performScrollTo().performClick(); rule.waitForIdle()
        rule.onNodeWithTag("fadeIn1.0").performClick(); rule.waitForIdle()
        assertEquals("fade in 1.0", fake.log.last())
    }

    @Test
    fun thePictureSheetHasTheFades() {
        val fake = FakeProps()
        val st = state(fake).apply { inspectGroup = GROUP_PICTURE }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.waitForIdle()
        rule.onNodeWithTag("propTab:fade").performScrollTo().performClick(); rule.waitForIdle()
        rule.onNodeWithTag("fadeUt1.0").performClick(); rule.waitForIdle()
        assertEquals("fade ut 1.0", fake.log.last())
    }

    @Test
    fun fadeChipsSetAndRemoveTransitions() {
        val fake = FakeProps()
        val st = state(fake)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propTab:fade").performScrollTo().performClick(); rule.waitForIdle()
        rule.onNodeWithTag("fadeIn1.0").performClick()
        rule.waitForIdle()
        assertEquals(1f, fake.p.fadeIn)
        rule.onRoot().captureRoboImage("$dir/21_overtoning.png")
        assertEquals("fade in 1.0", fake.log.last())
    }

    @Test
    fun audioClipShowsVolumeOnly() {
        val fake = FakeProps().apply { p = p.copy(isAudio = true, levelDb = -6f, name = "A1 ljud") }
        val st = state(fake)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("prop:volume").assertExists()
        assertTrue(runCatching { rule.onNodeWithTag("prop:scale").assertExists() }.isFailure)
    }

    @Test
    fun titleClipShowsTextSizeAndColors() {
        val fake = FakeProps().apply { p = p.copy(title = "Hej", name = "Hej", textSize = 97f) }
        val st = state(fake)
        val title = st.clips.single { it.kind == ClipKind.TITLE }
        fake.p = fake.p.copy(id = title.id)
        st.selected = title.id
        st.playhead = title.start
        // (following an object needs the grades: the app provides them)
        rule.setContent { KlippTheme { androidx.compose.runtime.CompositionLocalProvider(LocalGradeState provides GradeState()) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } } }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/22_titel.png")
        // four groups: content, style, placement, animation
        for (t in listOf("titleTab:0", "titleTab:1", "titleTab:place", "titleTab:anim")) rule.onNodeWithTag(t).assertExists()
        // content: the text – the look is not here
        assertEquals(0, rule.onAllNodesWithTag("prop:size").fetchSemanticsNodes().size)
        // style: size, color, the text's own opacity, font
        rule.onNodeWithTag("titleTab:1").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("prop:size").assertExists()
        rule.onNodeWithTag("prop:titleOpacity").assertExists()
        rule.onNodeWithText("Textens opacitet").assertExists()
        rule.onNodeWithTag("title:bold").assertExists()
        // placement: the motion with the clip's opacity (a name of its own), and following an object
        rule.onNodeWithTag("titleTab:place").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("prop:x").assertExists()
        rule.onNodeWithText("Klippets opacitet").assertExists()
        rule.onNodeWithTag("follow:draw").performScrollTo().assertExists()
        // animation: the entrance and the fades
        rule.onNodeWithTag("titleTab:anim").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("anim:${se.gendut.klipp.engine.TitleAnim.entries.first().key}").assertExists()
        rule.onNodeWithTag("fadeIn1.0").performScrollTo().performClick(); rule.waitForIdle()
        assertEquals("fade in 1.0", fake.log.last())

        // A refresh may replace the clip before the panel's old properties go away.
        rule.onNodeWithTag("titleTab:place").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("follow:draw").assertExists()
        rule.runOnIdle {
            st.commit(st.clips.map { if (it.id == title.id) it.copy(kind = ClipKind.VIDEO) else it })
        }
        rule.waitForIdle()
        rule.onNodeWithTag("prop:x").assertExists()
        assertEquals(0, rule.onAllNodesWithTag("follow:draw").fetchSemanticsNodes().size)
    }

    @Test
    fun aTitleSnapsToTheMiddleOfThePicture() {
        val fake = FakeProps().apply { p = p.copy(title = "Hej", x = 700f, y = 300f) }
        val st = state(fake)
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.DarkGray)) { MotionOverlay(st) }
            }
        }
        rule.waitForIdle()
        // dragged to just short of the middle across (and well away from it up and down): held at the middle across
        rule.onNodeWithTag("motion").performTouchInput {
            val c = center
            down(c)
            for (i in 1..10) moveTo(Offset(c.x + width * (250f / 1920f) * i / 10f, c.y + height * (60f / 1080f) * i / 10f))
            up()
        }
        rule.waitForIdle()
        assertEquals(1, fake.log.size)
        assertEquals("held at the middle across", 960f, fake.p.x!!, 0.001f)
        assertEquals("not up and down (too far)", 360f, fake.p.y!!, 8f)
        // a clip (not a title) is not held: it goes where it is dragged
        fake.p = fake.p.copy(title = null, x = 700f, y = 300f)
        rule.waitForIdle()
        rule.onNodeWithTag("motion").performTouchInput {
            val c = center
            down(c)
            for (i in 1..10) moveTo(Offset(c.x + width * (250f / 1920f) * i / 10f, c.y))
            up()
        }
        rule.waitForIdle()
        assertEquals(950f, fake.p.x!!, 8f)
    }

    @Test
    fun monitorGesturesMoveScaleAndRotateWithSnapping() {
        val fake = FakeProps()
        val st = state(fake)
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.DarkGray)) { MotionOverlay(st) }
            }
        }
        rule.waitForIdle()
        // one finger: move a quarter of the width to the right
        rule.onNodeWithTag("motion").performTouchInput {
            val c = center
            down(c)
            for (i in 1..10) moveTo(Offset(c.x + width * 0.025f * i, c.y))
            up()
        }
        rule.waitForIdle()
        assertEquals(1, fake.log.size)
        assertEquals(1920f * 0.75f, fake.p.x!!, 8f)
        assertEquals("y snapped to the center", 540f, fake.p.y!!, 0.001f)
        // two fingers: pinch out (×2) and rotate ~30°
        rule.onNodeWithTag("motion").performTouchInput {
            val c = center
            val r0 = width * 0.1f
            down(0, Offset(c.x - r0, c.y)); down(1, Offset(c.x + r0, c.y))
            for (i in 1..20) {
                val f = i / 20f
                val r = r0 * (1f + f)
                val a = Math.toRadians(30.0 * f)
                moveTo(0, Offset(c.x - r * kotlin.math.cos(a).toFloat(), c.y - r * kotlin.math.sin(a).toFloat()))
                moveTo(1, Offset(c.x + r * kotlin.math.cos(a).toFloat(), c.y + r * kotlin.math.sin(a).toFloat()))
            }
            up(0); up(1)
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/23_rorelse.png")
        assertEquals(2, fake.log.size)
        assertEquals(200f, fake.p.scale, 6f)
        assertEquals(30f, fake.p.rotation, 2f)
    }

    @Test
    fun theTitleAndCaptionsSheetsAddATitleAndImportCaptions() {
        val fake = FakeProps()
        val st = EditorState().apply { props = fake; playhead = 3f; captions = listOf(UiCaption(1, 0.5f, 2f, "Första raden")) }
        var edited = false
        var captionsSheet by androidx.compose.runtime.mutableStateOf(false)
        // Add › Title and Add › Captions (the sheets' contents): a title and captions are made in their own flows
        rule.setContent {
            KlippTheme {
                androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().background(K.Bg).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    if (!captionsSheet) TitlesTab(st, fake) { edited = true } else CaptionsTab(st, fake) { edited = true }
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/24_text.png")
        rule.onNodeWithText("Lägg till vid", substring = true).performScrollTo().performClick()
        rule.runOnUiThread { captionsSheet = true }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/24b_undertexter.png")
        // the captions sheet in parts: importing a file is under File, the captions themselves under In the project
        rule.onNodeWithTag("capsPart:file").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Importera fil").performScrollTo().performClick()
        rule.onNodeWithTag("capsPart:existing").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Första raden").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(edited)
        assertEquals(listOf("title Titel @3.0 klipp:mall=fri;in=ingen;sh=0", "captions"), fake.log)
        assertEquals(0.5f, st.playhead, 0.001f)
        // the line opens the caption editor (the same one as tapping the caption in the timeline)
        assertEquals(1L, st.selectedCaption)
        assertTrue(st.editingCaption)
        assertNotNull(st)
    }

    @Test
    fun titleTemplatesPreviewAndAddWithChosenLook() {
        val fake = FakeProps()
        val st = EditorState().apply { props = fake; playhead = 1f }
        rule.mainClock.autoAdvance = false
        rule.setContent { KlippTheme { androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().background(K.Bg).verticalScroll(androidx.compose.foundation.rememberScrollState())) { TitlesTab(st, fake) { } } } }
        rule.mainClock.advanceTimeBy(700)
        rule.onRoot().captureRoboImage("$dir/28_mallar.png")
        // the text first, then the look: a typed name stays when the template changes
        rule.onNodeWithTag("mall:kapitel").performScrollTo().performClick()
        rule.mainClock.advanceTimeBy(300)
        // (scrolling animates: the clock runs again)
        rule.mainClock.autoAdvance = true
        rule.onNodeWithTag("anim:skala").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/29_kapitel_skala.png")
        rule.onNodeWithText("Lägg till vid", substring = true).performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("title Kapitel 2\nHavet @1.0 klipp:mall=kapitel;in=skala", fake.log.last())
    }

    @Test
    fun keyframesStopwatchLaneAndNavigation() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(UiKf(1f, 100L, "Linear"), UiKf(4f, 400L, "AutoBezier"), UiKf(6f, 600L, "Hold"))))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/31_nyckelrutor.png")
        // stopwatch on opacity = turn on animation at the playhead
        rule.onNodeWithTag("propTab:blend").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("stopwatch:opacity").performClick()
        assertEquals("anim opacity @2.0", fake.log.last())
        // ◀ ▶ jump between keyframes
        rule.onNodeWithTag("propTab:motion").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfnext:scale").performClick()
        assertEquals(4f, st.playhead, 0.001f)
        rule.onNodeWithTag("kfprev:scale").performClick()
        assertEquals(1f, st.playhead, 0.001f)
        // ◆ on a keyframe = remove/add at the playhead
        rule.onNodeWithTag("kf:scale").performClick()
        assertEquals("kf scale @1.0", fake.log.last())
        // Values has the lane under the slider too; the graph has it again, with the same ◀ ◆ ▶
        rule.onNodeWithTag("lane:scale").assertExists()
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/31a_graf.png")
        rule.onNodeWithTag("kfnext:scale").performClick()
        assertEquals(4f, st.playhead, 0.001f)
        // the keyframe here (4 s, smooth): its ease in the menu at the bottom, ticked; another ease is set from there
        rule.onNodeWithTag("graph:ease").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("graphEase:easy").assertIsSelected()
        rule.onNodeWithTag("graphEase:out").performClick()
        assertEquals("ease scale 400 out", fake.log.last())
        rule.onNodeWithTag("kfprev:scale").performClick()
        // scale's curve is open (its keyframes in it, not on its row): its name closes it, and the row's diamonds are back
        rule.onNodeWithTag("kfgraph:scale").performClick(); rule.waitForIdle()
        // drag the keyframe at 4 s to ~5 s
        rule.onNodeWithTag("lane:scale").performTouchInput {
            val x4 = width * 4f / 8f
            down(Offset(x4, height / 2f))
            for (i in 1..10) moveTo(Offset(x4 + width / 8f * i / 10, height / 2f))
            up()
        }
        rule.waitForIdle()
        val mv = fake.log.last()
        assertTrue(mv, mv.startsWith("move scale 400 -> "))
        assertEquals(5f, mv.substringAfter("-> ").toFloat(), 0.1f)
        // long press = the interpolation menu; easy ease
        rule.onNodeWithTag("lane:scale").performTouchInput { longClick(Offset(width * 4f / 8f, height / 2f)) }
        rule.waitForIdle()
        rule.onNodeWithTag("kfmenu:scale").assertExists()
        rule.onNodeWithTag("kfease:easy").performClick()
        rule.waitForIdle()
        assertEquals("ease scale 400 easy", fake.log.last())
        rule.onNodeWithTag("kfmenu:scale").assertDoesNotExist()
        // the same menu removes the keyframe
        rule.onNodeWithTag("lane:scale").performTouchInput { longClick(Offset(width * 4f / 8f, height / 2f)) }
        rule.waitForIdle()
        rule.onNodeWithTag("kfdelete").performClick()
        rule.waitForIdle()
        assertEquals("delkf scale 400", fake.log.last())
        // tap the lane = move the playhead there
        rule.onNodeWithTag("lane:scale").performTouchInput { click(Offset(width * 7f / 8f, height / 2f)) }
        assertEquals(7f, st.playhead, 0.1f)
    }

    @Test
    fun valueGraphHandlesAndPoints() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(
                UiKf(1f, 100L, "Bezier", listOf(50.0)), UiKf(4f, 400L, "AutoBezier", listOf(100.0)), UiKf(6f, 600L, "Hold", listOf(100.0)),
            )))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        // (the chosen property's graph opens with Graph: a tap on its name would close it)
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:scale").performScrollTo()
        rule.onRoot().captureRoboImage("$dir/31b_vardegraf.png")
        // the geometry the graph uses: values 50..100 with 15 % air, 10 px padding
        val (lo, hi) = graphRange(fake.p.kf.getValue("scale"))
        fun yOf(v: Double, h: Float) = (10f + (1 - (v - lo) / (hi - lo)) * (h - 20f)).toFloat()
        // the out handle of the keyframe at 1 s sits a third of the way to 4 s (x = 2/8); drag it to 3/8 = influence 2/3
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val y = yOf(50.0, height.toFloat())
            down(Offset(width * 2f / 8f, y))
            for (i in 1..10) moveTo(Offset(width * (2f + i / 10f) / 8f, y))
            up()
        }
        rule.waitForIdle()
        val infl = fake.log.last()
        assertTrue(infl, infl.startsWith("infl scale 100 null "))
        assertEquals(2.0 / 3.0, infl.substringAfterLast(' ').toDouble(), 0.02)
        // the point at 4 s dragged to the top = the top of the range
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val x = width * 4f / 8f
            val y0 = yOf(100.0, height.toFloat())
            down(Offset(x, y0))
            for (i in 1..10) moveTo(Offset(x, y0 + (y0 - 10f) * -i / 10f))
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/31c_graf_drag.png")
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput { up() }
        rule.waitForIdle()
        val v = fake.log.last()
        assertTrue(v, v.startsWith("value scale 400 ["))
        assertEquals(hi, v.substringAfter('[').substringBefore(']').toDouble(), 0.5)
        // the curve between the keyframes is the engine's
        val ks = fake.p.kf.getValue("scale")
        val mid = ks.graphValueAt(2.5f, 0)!!
        assertEquals(50.0 + 50.0 * se.gendut.klipp.engine.ease("Bezier", 1.0 / 3, "AutoBezier", 1.0 / 3, 0.5), mid, 1e-9)
    }

    /**
     * In the graph: a point catches on another keyframe's value, the playhead dragged along its line on a keyframe's
     * time, and one finger on the black beside them moves the view (other values come into sight; no scroll, no jump).
     */
    /** The picture follows a point dragged in the graph (the value at the playhead), not only after release. */
    @Test
    fun thePictureFollowsAPointDraggedInTheGraph() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(
                UiKf(0f, 0L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0)),
            )))
        }
        // the playhead half way between the keyframes
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:scale").performScrollTo()
        val (lo, hi) = graphRange(fake.p.kf.getValue("scale"))
        var y1 = 0f; var h = 0f
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            h = height.toFloat()
            val x = width * 4f / 8f
            val y0 = (10f + (1 - (100.0 - lo) / (hi - lo)) * (h - 20f)).toFloat()
            y1 = y0 + (h - 20f) / 4f
            down(Offset(x, y0)); for (i in 1..10) moveTo(Offset(x, y0 + (y1 - y0) * i / 10f))
        }
        rule.waitForIdle()
        // still held: nothing saved, the picture already has it (50 → the dragged value, half way)
        assertTrue(fake.log.none { it.startsWith("value ") })
        val dragged = hi - (y1 - 10f) / (h - 20f) * (hi - lo)
        val live = st.live
        assertTrue("live while dragging", live != null && live.id == fake.p.id)
        assertEquals((50.0 + dragged) / 2, live!!.scale.toDouble(), (hi - lo) * 0.02)
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput { up() }
        rule.waitForIdle()
        val v = fake.log.last()
        assertTrue(v, v.startsWith("value scale 400 ["))
        assertEquals(dragged, v.substringAfter('[').substringBefore(']').toDouble(), (hi - lo) * 0.02)
    }

    @Test
    fun theGraphCatchesOnKeyframesAndMovesUnderOneFinger() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(
                UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0)),
            )))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        // (the chosen property's graph opens with Graph: a tap on its name would close it)
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:scale").performScrollTo()
        val (lo, hi) = graphRange(fake.p.kf.getValue("scale"))
        fun yOf(v: Double, h: Float, a: Double, b: Double) = (10f + (1 - (v - a) / (b - a)) * (h - 20f)).toFloat()
        // the point at 4 s (100) dragged down to 5 px over the other keyframe's value (50): it is 50 exactly
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val x = width * 4f / 8f
            val y0 = yOf(100.0, height.toFloat(), lo, hi); val y1 = yOf(50.0, height.toFloat(), lo, hi) - 5f
            down(Offset(x, y0)); for (i in 1..10) moveTo(Offset(x, y0 + (y1 - y0) * i / 10f)); up()
        }
        rule.waitForIdle()
        assertEquals("value scale 400 [50.0]", fake.log.last())
        // (as the engine: the keyframe gets the value)
        fake.p = fake.p.copy(kf = mapOf("scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(50.0)))))
        rule.waitForIdle()
        // the playhead (2 s) dragged along its line to 6 px past 4 s: it stops on the keyframe's time
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            // (half way up: the handle of the keyframe at 1 s is at 2 s too, down by its value)
            val y = height * 0.5f
            val x0 = width * 2f / 8f; val x1 = width * 4f / 8f + 6f
            down(Offset(x0, y)); for (i in 1..10) moveTo(Offset(x0 + (x1 - x0) * i / 10f, y)); up()
        }
        rule.waitForIdle()
        assertEquals(4f, st.playhead, 1e-4f)
        // one finger on the black (6/8: no point, no playhead) dragged up by a third: lower values come into sight
        var h = 0f; var d = 0f
        val top = rule.onNodeWithTag("kfgraphview:scale").fetchSemanticsNode().boundsInRoot.top
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            h = height.toFloat(); d = -(height - 20f) / 3f
            val x = width * 6f / 8f
            down(Offset(x, height * 0.75f)); for (i in 1..20) moveTo(Offset(x, height * 0.75f + d * i / 20f)); up()
        }
        rule.waitForIdle()
        assertEquals("the playhead stays", 4f, st.playhead, 1e-4f)
        assertEquals("the panel stays", top, rule.onNodeWithTag("kfgraphview:scale").fetchSemanticsNode().boundsInRoot.top, 0.5f)
        val shift = d * (hi - lo) / (h - 20f)
        // the point at 4 s (50 now) higher by the move; taken to the top it is the new top
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val x = width * 4f / 8f
            val y0 = yOf(50.0, h, lo + shift, hi + shift)
            down(Offset(x, y0)); for (i in 1..10) moveTo(Offset(x, y0 + (10f - y0) * i / 10f)); up()
        }
        rule.waitForIdle()
        val v = fake.log.last()
        assertTrue(v, v.startsWith("value scale 400 ["))
        assertEquals(hi + shift, v.substringAfter('[').substringBefore(']').toDouble(), (hi - lo) * 0.03)
    }

    /**
     * Values keeps each animated property's lane under its slider, with the zoom bar under the lowest one (as before the
     * sheet had Graph); the lane's graph button goes to Graph with that property chosen – not the tool's first one.
     */
    @Test
    fun valuesShowTheLanesAndTheirGraphButtonOpensGraph() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf(
                "position" to listOf(UiKf(1f, 100L, "Linear", listOf(100.0, 100.0)), UiKf(3f, 300L, "Linear", listOf(500.0, 300.0))),
                "scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0))),
            ))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.waitForIdle()
        rule.onNodeWithTag("lane:position").assertExists()
        rule.onNodeWithTag("lane:scale").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("kfzoom:scale").performScrollTo().assertIsDisplayed()
        val slider = rule.onNodeWithTag("prop:scale").fetchSemanticsNode().boundsInRoot
        val lane = rule.onNodeWithTag("lane:scale").fetchSemanticsNode().boundsInRoot
        val zoom = rule.onNodeWithTag("kfzoom:scale").fetchSemanticsNode().boundsInRoot
        assertTrue("the lane under its slider: $slider $lane", lane.top >= slider.bottom)
        // the lane and the zoom bar start and end where the slider does; the slider is the tallest of them (40 dp row)
        assertEquals(slider.left, lane.left, 1f); assertEquals(slider.right, lane.right, 1f)
        assertEquals(slider.left, zoom.left, 1f); assertEquals(slider.right, zoom.right, 1f)
        val d = rule.density.density
        assertEquals(40f * d, slider.height, 1f)
        assertTrue("the zoom bar lower than the slider: $zoom", zoom.height < slider.height / 2)
        // the next value (Rotation) starts under the whole Scale block – its zoom bar included
        assertTrue(rule.onNodeWithTag("prop:rotation").fetchSemanticsNode().boundsInRoot.top > zoom.bottom)
        rule.onRoot().captureRoboImage("$dir/79b_bild_varden_spar.png")
        // (no curve opens in Values)
        rule.onNodeWithTag("kfgraph:scale").performClick()
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        rule.onNodeWithTag("propMode:graph").assertIsSelected()
        rule.onNodeWithTag("kfgraphview:scale").assertExists()
        rule.onNodeWithTag("kfgraphview:position").assertDoesNotExist()
        rule.onNode(androidx.compose.ui.test.hasTestTag("graph:value") and androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasText("Skala"))).assertExists()
        // back in Values: the lanes again, no curve there
        rule.onNodeWithTag("propMode:values").performClick(); rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        rule.onNodeWithTag("lane:scale").assertExists()
        rule.onNodeWithTag("kfgraphview:scale").assertDoesNotExist()
    }

    /** A drag in the graph that the system takes away is undone: nothing saved, the live picture gone, the playhead back. */
    @Test
    fun aCancelledDragInTheGraphIsUndone() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(
                UiKf(0f, 0L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0)),
            )))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:scale").performScrollTo()
        val (lo, hi) = graphRange(fake.p.kf.getValue("scale"))
        val n = fake.log.size
        // the point at 4 s dragged down, then the gesture called off
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val x = width * 4f / 8f
            val y0 = (10f + (1 - (100.0 - lo) / (hi - lo)) * (height - 20f)).toFloat()
            down(Offset(x, y0)); for (i in 1..10) moveTo(Offset(x, y0 + height * 0.3f * i / 10f))
        }
        rule.waitForIdle()
        assertTrue("live while dragging", st.live != null)
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput { cancel() }
        rule.waitForIdle()
        assertEquals("nothing saved: ${fake.log.drop(n)}", n, fake.log.size)
        assertEquals("the live picture gone", null, st.live)
        // (the value in the corner is gone too: the point is back)
        rule.onNodeWithTag("kfgraphvalue").assertTextEquals("")
        // the playhead dragged along its line and called off: back where it was
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val y = height * 0.5f; val x0 = width * 2f / 8f
            down(Offset(x0, y)); for (i in 1..10) moveTo(Offset(x0 + width * 0.3f * i / 10f, y))
        }
        rule.waitForIdle()
        assertTrue("moved while dragging: ${st.playhead}", st.playhead > 2.5f)
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput { cancel() }
        rule.waitForIdle()
        assertEquals(2f, st.playhead, 1e-4f)
        assertEquals(n, fake.log.size)
    }

    /**
     * Graph shows every property of the sheet that has a curve – animated or not, each tool's, in order, under no menu
     * or headings (Blend's opacity by its own name); Fit sits in the ruler's corner. In Values, X and Y each have a row.
     */
    @Test
    fun theGraphShowsEveryPropertyAtOnce() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf(
                "scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0))),
                "opacity" to listOf(UiKf(2f, 200L, "Linear", listOf(100.0)), UiKf(6f, 600L, "Linear", listOf(0.0))),
            ))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.waitForIdle()
        val x = rule.onNodeWithTag("prop:x").fetchSemanticsNode().boundsInRoot
        val y = rule.onNodeWithTag("prop:y").fetchSemanticsNode().boundsInRoot
        assertTrue("Y under X: $x $y", y.top >= x.bottom)
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        // no menu, no zoom buttons, no headings
        for (t in listOf("graph:filter", "graph:zoomIn", "graph:zoomOut", "graphGroup:propTab:blend")) rule.onNodeWithTag(t).assertDoesNotExist()
        // every property, keyed or not, top to bottom
        val tops = listOf("position", "scale", "rotation", "opacity").map { rule.onNodeWithTag("lane:$it").fetchSemanticsNode().boundsInRoot.top }
        assertEquals("in order: $tops", tops.sorted(), tops)
        // Fit and the curve over the whole sheet: icons at the end of the open property's row (scale's), side by side
        val tile = rule.onNodeWithTag("graphTile:scale").fetchSemanticsNode().boundsInRoot
        val name = rule.onNodeWithTag("kfgraph:scale").fetchSemanticsNode().boundsInRoot
        val fit = rule.onNodeWithTag("graph:fit").fetchSemanticsNode().boundsInRoot
        val fill = rule.onNodeWithTag("graph:fill").fetchSemanticsNode().boundsInRoot
        assertTrue("on the name's row: $fit $name", kotlin.math.abs(fit.center.y - name.center.y) < 2f && kotlin.math.abs(fill.center.y - name.center.y) < 2f)
        assertTrue("at the row's end, Fit first: $fit $fill $tile", fit.right <= fill.left + 1f && tile.right - fill.right < 40f * rule.density.density)
        assertTrue("48 dp to touch: $fit", fit.height >= 48f * rule.density.density - 1f)
        // the open row draws no diamonds (the curve has them); no Fit beside the ruler
        val ruler = rule.onNodeWithTag("graph:ruler").fetchSemanticsNode().boundsInRoot
        assertTrue("no Fit by the ruler: $fit $ruler", fit.top >= ruler.bottom)
        rule.onRoot().captureRoboImage("$dir/31g_graf_alla.png")
        // opacity's lane tapped: it is chosen (its curve opens, the bar at the bottom says it) and the playhead goes there
        rule.onNodeWithTag("lane:opacity").performScrollTo().performTouchInput { click(Offset(width * 0.75f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(6f, st.playhead, 0.05f)
        rule.onNodeWithTag("kfgraphview:opacity").assertExists()
        rule.onNodeWithTag("kfgraphview:scale").assertDoesNotExist()
        rule.onNode(androidx.compose.ui.test.hasTestTag("graph:value") and androidx.compose.ui.test.hasAnyDescendant(androidx.compose.ui.test.hasText("Opacitet"))).assertExists()
    }

    /**
     * Fit is always there: on the open curve's row, else (every curve closed) in the ruler's corner. A pull down on the
     * ruler leaves the playhead (it is the sheet's); the playhead's time is readable there.
     */
    @Test
    fun fitStaysWhenTheCurveClosesAndThePullDownPassesTheRuler() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf(
                "scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0))),
            ))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfgraph:scale").performClick(); rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:scale").assertDoesNotExist()
        val ruler = rule.onNodeWithTag("graph:ruler").fetchSemanticsNode().boundsInRoot
        val fit = rule.onNodeWithTag("graph:fit").fetchSemanticsNode().boundsInRoot
        assertTrue("in the ruler's corner: $fit $ruler", fit.right <= ruler.left + 1f && kotlin.math.abs(fit.center.y - ruler.center.y) < 2f)
        assertTrue("48 dp to touch: $fit", fit.width >= 48f * rule.density.density - 1f && fit.height >= 48f * rule.density.density - 1f)
        rule.onNodeWithTag("graph:fill").assertDoesNotExist()
        // the lanes pinched in, then Fit in the corner: the whole clip again (a tap at three quarters of a lane is 6 s)
        rule.onNodeWithTag("lane:scale").performTouchInput {
            pinch(Offset(width * 0.45f, height / 2f), Offset(width * 0.2f, height / 2f), Offset(width * 0.55f, height / 2f), Offset(width * 0.8f, height / 2f))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("lane:rotation").performTouchInput { click(Offset(width * 0.75f, height / 2f)) }; rule.waitForIdle()
        assertTrue("zoomed: ${st.playhead}", kotlin.math.abs(st.playhead - 6f) > 0.3f)
        rule.onNodeWithTag("graph:fit").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("lane:rotation").performTouchInput { click(Offset(width * 0.75f, height / 2f)) }; rule.waitForIdle()
        assertEquals(6f, st.playhead, 0.05f)
        st.playhead = 2f; rule.waitForIdle()
        // a pull down on the ruler: the playhead stays
        rule.onNodeWithTag("graph:ruler").performTouchInput {
            down(Offset(width * 0.8f, 4f)); for (i in 1..10) moveTo(Offset(width * 0.8f, 4f + i * 12f)); up()
        }
        rule.waitForIdle()
        assertEquals(2f, st.playhead, 1e-4f)
        // its time, readable (the pill is drawn)
        rule.onNodeWithTag("props:tc", useUnmergedTree = true).assertTextEquals("00:02:00")
        // the Values | Graph faces 48 dp to touch, the ease split one button
        for (t in listOf("propMode:values", "propMode:graph")) {
            val b = rule.onNodeWithTag(t).fetchSemanticsNode().boundsInRoot
            assertTrue("$t 48 dp: $b", b.width >= 48f * rule.density.density - 1f)
        }
        rule.onNodeWithTag("graph:easeMenu", useUnmergedTree = true).assert(androidx.compose.ui.test.SemanticsMatcher.keyNotDefined(androidx.compose.ui.semantics.SemanticsActions.OnClick))
    }

    /**
     * A crop's keyframes in the graph (while there is a crop): its edges in pairs, as their sliders pair them – a value
     * dragged, the ease (only linear, smooth and hold – a crop has no others), a point moved in time, a keyframe added
     * with the diamond; the mask's rows come with a mask.
     */
    @Test
    fun aCropsAndAMasksKeyframesAreInTheGraph() {
        val fake = FakeProps().apply { p = p.copy(clipStart = 0f, clipEnd = 8f) }
        val st = state(fake).apply { playhead = 6f }
        val gs = GradeState()
        gs.clipInfo = { id -> if (id == 1L) ColorClip(1L, "c", 0f, 8f, null, 0.0, 0) else null }
        val k0 = se.gendut.klipp.engine.MaskKey(1.0, 0.5f, 0.5f, 0.8f, 1f)
        val k1 = se.gendut.klipp.engine.MaskKey(4.0, 0.5f, 0.5f, 0.6f, 1f, se.gendut.klipp.engine.MaskKey.SMOOTH)
        gs.set(1L, se.gendut.klipp.engine.ClipGrade(layer = se.gendut.klipp.engine.LayerFx(crop = se.gendut.klipp.engine.LayerMask(cx = 0.5f, cy = 0.5f, w = 0.8f, h = 1f, keys = listOf(k0, k1)))))
        fun crop() = gs.of(1L).layer!!.crop!!
        rule.setContent { KlippTheme { androidx.compose.runtime.CompositionLocalProvider(LocalGradeState provides gs) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        // the crop's two rows, after the motion's; no mask, no mask rows
        for (k in listOf("crop.lr", "crop.tb")) rule.onNodeWithTag("lane:$k").assertExists()
        rule.onNodeWithTag("lane:mask.xy").assertDoesNotExist()
        val rot = rule.onNodeWithTag("lane:rotation").fetchSemanticsNode().boundsInRoot
        assertTrue("after rotation", rule.onNodeWithTag("lane:crop.lr").fetchSemanticsNode().boundsInRoot.top > rot.top)
        rule.onNodeWithTag("kfgraph:crop.lr").performScrollTo().performClick(); rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:crop.lr").assertExists()
        rule.onRoot().captureRoboImage("$dir/31j_graf_beskar.png")
        // the 4 s point's left edge (20 %) dragged up to 15 %: the right edge stays at 20 %
        rule.onNodeWithTag("kfgraphview:crop.lr").performTouchInput {
            val ks = listOf(10.0, 10.0, 20.0, 20.0).map { v -> UiKf(0f, 0L, "Linear", listOf(v)) }
            val (lo, hi) = graphRange(ks)
            fun y(v: Double) = (10f + (1 - (v - lo) / (hi - lo)) * (height - 20f)).toFloat()
            down(Offset(width * 4f / 8f, y(20.0))); for (i in 1..12) moveTo(Offset(width * 4f / 8f, y(20.0 - 5.0 * i / 12))); up()
        }
        rule.waitForIdle()
        val m1 = crop().keys[1]
        assertEquals("left 15 %", 0.15f, m1.cx - m1.w / 2f, 0.01f)
        assertEquals("right kept", 0.2f, 1f - m1.cx - m1.w / 2f, 1e-3f)
        assertEquals("top kept", 0f, m1.cy - m1.h / 2f, 1e-3f)
        // the ease at the 1 s keyframe: three to choose from; hold chosen
        st.playhead = 1f; rule.waitForIdle()
        rule.onNodeWithTag("graph:ease").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("graphEase:${se.gendut.klipp.engine.KfEase.IN}").assertDoesNotExist()
        rule.onNodeWithTag("graphEase:${se.gendut.klipp.engine.KfEase.EASY}").assertExists()
        rule.onNodeWithTag("graphEase:${se.gendut.klipp.engine.KfEase.HOLD}").performClick(); rule.waitForIdle()
        assertEquals(se.gendut.klipp.engine.MaskKey.HOLD, crop().keys[0].interp)
        // the 1 s point dragged sideways to 2 s: its keyframe moves there
        rule.onNodeWithTag("kfgraphview:crop.lr").performTouchInput {
            val ks = crop().keys.flatMap { BoxPair.CROP_LR.read(it.cx, it.cy, it.w, it.h) }.map { v -> UiKf(0f, 0L, "Linear", listOf(v)) }
            val (lo, hi) = graphRange(ks)
            val y = (10f + (1 - (10.0 - lo) / (hi - lo)) * (height - 20f)).toFloat()
            down(Offset(width * 1f / 8f, y)); for (i in 1..12) moveTo(Offset(width * (1f + 1f * i / 12) / 8f, y)); up()
        }
        rule.waitForIdle()
        assertEquals(2.0, crop().keys[0].t, 0.03)
        // the diamond at 6 s: a third keyframe
        st.playhead = 6f; rule.waitForIdle()
        rule.onNodeWithTag("kf:crop.lr").performClick(); rule.waitForIdle()
        assertEquals(3, crop().keys.size)
        // a mask: its rows come
        gs.set(1L, gs.of(1L).copy(layer = gs.of(1L).layer!!.copy(mask = se.gendut.klipp.engine.LayerMask())))
        rule.waitForIdle()
        for (k in listOf("mask.xy", "mask.wh")) rule.onNodeWithTag("lane:$k").assertExists()
    }

    /**
     * Keyframes chosen together in the curve: a long press chooses a point, a tap adds another; dragged sideways they
     * move together (the choice with them), up or down their values move by as much – each change one call; their ease,
     * all of them chosen, and removed together; a tap beside the points lets them go.
     */
    /**
     * Points on top of each other (X and Y the same at a keyframe): the first tap marks one, the next tap the other, and so
     * on; a drag there takes the marked one – Y could not be reached under X before.
     */
    @Test
    fun tapsOnPointsOnTopOfEachOtherMarkEachInTurn() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("position" to listOf(
                UiKf(2f, 200L, "Linear", listOf(500.0, 500.0)), UiKf(6f, 600L, "Linear", listOf(100.0, 900.0)),
            )))
        }
        val st = state(fake).apply { playhead = 4f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        val graph = rule.onNodeWithTag("kfgraphview:position").performScrollTo()
        val (lo, hi) = graphRange(fake.p.kf.getValue("position"))
        fun yOf(v: Double, h: Float) = (10f + (1 - (v - lo) / (hi - lo)) * (h - 20f)).toFloat()
        fun drag(to: Double) {
            graph.performTouchInput {
                val x = width * 2f / 8f
                down(Offset(x, yOf(500.0, height.toFloat()))); for (i in 1..10) moveTo(Offset(x, yOf(500.0 + (to - 500.0) * i / 10, height.toFloat()))); up()
            }
            rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        }
        fun tap() { graph.performTouchInput { click(Offset(width * 2f / 8f, yOf(500.0, height.toFloat()))) }; rule.mainClock.advanceTimeBy(100); rule.waitForIdle() }
        // the first tap: X (and the playhead to the keyframe); the second: Y; the third X again, the fourth Y – quick
        // taps, none of them a double tap (that makes the graph big)
        tap()
        assertEquals(2f, st.playhead, 1e-4f)
        tap(); tap(); tap()
        assertEquals(1, rule.onAllNodesWithTag("kfgraphview:position").fetchSemanticsNodes().size)
        rule.onRoot().captureRoboImage("$dir/31m_graf_markerad_y.png")
        // a drag there moves the marked one: Y
        fake.log.clear()
        drag(700.0)
        assertEquals(1, fake.log.size)
        assertTrue(fake.log[0], fake.log[0].startsWith("value position 200 [500.0, "))
        assertTrue(fake.log[0], fake.log[0].substringAfter("[500.0, ").removeSuffix("]").toDouble() > 600.0)
    }

    /** Without a tap the first one (X) is taken where they lie on top of each other, as before. */
    @Test
    fun withoutATapTheFirstOfPointsOnTopIsTaken() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("position" to listOf(
                UiKf(2f, 200L, "Linear", listOf(500.0, 500.0)), UiKf(6f, 600L, "Linear", listOf(100.0, 900.0)),
            )))
        }
        val st = state(fake).apply { playhead = 4f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        val graph = rule.onNodeWithTag("kfgraphview:position").performScrollTo()
        val (lo, hi) = graphRange(fake.p.kf.getValue("position"))
        fun yOf(v: Double, h: Float) = (10f + (1 - (v - lo) / (hi - lo)) * (h - 20f)).toFloat()
        graph.performTouchInput {
            val x = width * 2f / 8f
            down(Offset(x, yOf(500.0, height.toFloat()))); for (i in 1..10) moveTo(Offset(x, yOf(500.0 - 200.0 * i / 10, height.toFloat()))); up()
        }
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        assertEquals(1, fake.log.size)
        assertTrue(fake.log[0], fake.log[0].startsWith("value position 200 [") && fake.log[0].endsWith(", 500.0]"))
    }

    @Test
    fun severalKeyframesAreChosenAndChangedTogether() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(
                UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0)), UiKf(6f, 600L, "Linear", listOf(80.0)),
            )))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:scale").performScrollTo()
        val (lo, hi) = graphRange(fake.p.kf.getValue("scale"))
        fun yOf(v: Double, h: Float) = (10f + (1 - (v - lo) / (hi - lo)) * (h - 20f)).toFloat()
        val graph = rule.onNodeWithTag("kfgraphview:scale")
        // a long press on the 1 s point: chosen (the bar says so, and has its own buttons)
        graph.performTouchInput { longClick(Offset(width / 8f, yOf(50.0, height.toFloat()))) }
        rule.waitForIdle()
        rule.onNodeWithText("1 markerad", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("graph:unchoose").assertExists()
        rule.onNodeWithTag("kf:scale").assertDoesNotExist()
        assertEquals("the playhead stays", 2f, st.playhead, 1e-4f)
        // a tap on the 4 s point: chosen too
        graph.performTouchInput { click(Offset(width * 4f / 8f, yOf(100.0, height.toFloat()))) }
        rule.waitForIdle()
        rule.onNodeWithText("2 markerade", useUnmergedTree = true).assertExists()
        rule.onRoot().captureRoboImage("$dir/31k_graf_markerade.png")
        // the 4 s point dragged a second later: both move, in one call, and stay chosen
        fake.log.clear()
        graph.performTouchInput {
            val y = yOf(100.0, height.toFloat())
            down(Offset(width * 4f / 8f, y)); for (i in 1..12) moveTo(Offset(width * (4f + i / 12f) / 8f, y)); up()
        }
        rule.waitForIdle()
        assertEquals(listOf("edits scale 100->2.00 400->5.00"), fake.log.filter { it.startsWith("edits") || it.startsWith("move") })
        rule.onNodeWithText("2 markerade", useUnmergedTree = true).assertExists()
        // the 5 s point dragged down 10: both values 10 lower (the 6 s one kept)
        fake.log.clear()
        graph.performTouchInput {
            down(Offset(width * 5f / 8f, yOf(100.0, height.toFloat()))); for (i in 1..12) moveTo(Offset(width * 5f / 8f, yOf(100.0 - 10.0 * i / 12, height.toFloat()))); up()
        }
        rule.waitForIdle()
        assertEquals(1, fake.log.count { it.startsWith("edits") })
        val vs = fake.p.kf.getValue("scale").associate { it.mt to it.v[0] }
        assertEquals(40.0, vs.getValue(100L), 0.8); assertEquals(90.0, vs.getValue(400L), 0.8); assertEquals(80.0, vs.getValue(600L), 1e-9)
        // their ease, both at once
        rule.onNodeWithTag("graph:ease").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("graphEase:${se.gendut.klipp.engine.KfEase.HOLD}").performClick(); rule.waitForIdle()
        assertTrue(fake.log.toString(), "eases scale [100, 400] ${se.gendut.klipp.engine.KfEase.HOLD}" in fake.log)
        // all of them, then removed together
        rule.onNodeWithTag("graph:chooseAll").performClick(); rule.waitForIdle()
        rule.onNodeWithText("3 markerade", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("graph:deleteChosen").performClick(); rule.waitForIdle()
        assertTrue(fake.log.toString(), "delkfs scale [100, 400, 600]" in fake.log)
        rule.onNodeWithTag("graph:unchoose").assertDoesNotExist()
    }

    /** A long press beside the points draws a box: the points in it are chosen; a tap beside them lets them go. */
    @Test
    fun aBoxDrawnChoosesThePointsInIt() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(
                UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0)), UiKf(6f, 600L, "Linear", listOf(80.0)),
            )))
        }
        val st = state(fake).apply { playhead = 7f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        val graph = rule.onNodeWithTag("kfgraphview:scale").performScrollTo()
        // from left of the 1 s point, held, to between the 4 s and the 6 s: those two chosen
        graph.performTouchInput {
            down(Offset(width * 0.3f / 8f, 4f))
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            for (i in 1..12) moveTo(Offset(width * (0.3f + 4.7f * i / 12f) / 8f, 4f + (height - 8f) * i / 12f))
            up()
        }
        rule.waitForIdle()
        rule.onNodeWithText("2 markerade", useUnmergedTree = true).assertExists()
        assertEquals("no scrub, no pan: the playhead stays", 7f, st.playhead, 1e-4f)
        assertTrue("nothing changed: ${fake.log}", fake.log.none { it.startsWith("edits") || it.startsWith("move") })
        // a tap beside the points (and their handles): let go (and the playhead goes there, as before)
        graph.performTouchInput { click(Offset(width * 2.5f / 8f, height * 0.5f)) }
        rule.waitForIdle()
        rule.onNodeWithTag("graph:unchoose").assertDoesNotExist()
        assertEquals(2.5f, st.playhead, 0.05f)
    }

    /**
     * A tap on the value in the bar types it: the keyframe here gets the typed value (a decimal comma, the unit after
     * it) and time, in one call; position types X and Y; a value past what the property can be stops at its limit.
     */
    @Test
    fun aKeyframesValueAndTimeAreTyped() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf(
                "scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0))),
                "position" to listOf(UiKf(1f, 110L, "Linear", listOf(960.0, 540.0)), UiKf(4f, 410L, "Linear", listOf(100.0, 200.0))),
                "opacity" to listOf(UiKf(4f, 420L, "Linear", listOf(50.0))),
            ))
        }
        val st = state(fake).apply { playhead = 2f }
        // (the dialog drawn in place: see LocalInlineDialogs)
        rule.setContent { KlippTheme { androidx.compose.runtime.CompositionLocalProvider(LocalInlineDialogs provides true) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        // no keyframe here: nothing to type
        rule.onNodeWithTag("graph:type").assert(androidx.compose.ui.test.SemanticsMatcher.keyNotDefined(androidx.compose.ui.semantics.SemanticsActions.OnClick))
        // position (the motion's first animated property): X and Y, a decimal comma and a minus; the time moved by + frames
        st.playhead = 4f; rule.waitForIdle()
        rule.onNodeWithTag("graph:type").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfType:0").assertTextEquals("100")
        rule.onNodeWithTag("kfType:1").assertTextEquals("200")
        rule.onNodeWithTag("kfType:time").assertTextEquals("00:00:04:00")
        rule.onRoot().captureRoboImage("$dir/31l_graf_skriv_varde.png")
        rule.onNodeWithTag("kfType:0").performTextReplacement("\u221212,25")
        rule.onNodeWithTag("kfType:time").performTextReplacement("+12")
        fake.log.clear()
        rule.onNodeWithTag("kfType:ok").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick); rule.waitForIdle()
        val t12 = snapFrame(parseTimecode("+12", 4f)!!)
        assertEquals(listOf("edits position 410=-12.3,200.0->" + "%.2f".format(java.util.Locale.ROOT, t12)), fake.log)
        assertEquals(t12, st.playhead, 1e-3f)
        rule.onNodeWithTag("kfType").assertDoesNotExist()
        // scale: a value with its unit typed after it, and a timecode
        rule.onNodeWithTag("kfgraph:scale").performScrollTo().performClick(); rule.waitForIdle()
        st.playhead = 4f; rule.waitForIdle()
        rule.onNodeWithTag("graph:type").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfType:0").assertTextEquals("100")
        rule.onNodeWithTag("kfType:1").assertDoesNotExist()
        rule.onNodeWithTag("kfType:0").performTextReplacement("120,5 %")
        rule.onNodeWithTag("kfType:time").performTextReplacement("00:00:05:00")
        fake.log.clear()
        rule.onNodeWithTag("kfType:ok").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick); rule.waitForIdle()
        assertEquals(listOf("edits scale 400=120.5->5.00"), fake.log)
        assertEquals(5f, st.playhead, 1e-3f)
        // something not a number: OK can't be pressed
        rule.onNodeWithTag("graph:type").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfType:0").performTextReplacement("1x")
        rule.onNodeWithTag("kfType:ok").assert(androidx.compose.ui.test.isNotEnabled())
        rule.onNodeWithTag("kfType:cancel").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick); rule.waitForIdle()
        rule.onNodeWithTag("kfType").assertDoesNotExist()
        // opacity past 100 %: 100 %
        st.playhead = 4f; rule.waitForIdle()
        rule.onNodeWithTag("propTab:blend").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("graph:type").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfType:0").performTextReplacement("150")
        fake.log.clear()
        rule.onNodeWithTag("kfType:ok").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick); rule.waitForIdle()
        assertEquals(listOf("edits opacity 420=100.0"), fake.log)
    }

    /** A crop's chosen keyframes moved together: one change to the crop, their spacing kept; and removed together. */
    /**
     * A crop's two edges across from each other meet at most (the whole picture cropped away – it was 98 %, and 50 % +
     * 50 % became 50 % + 48 %): the edge dragged stops at the other one, and its slider shows what is kept (it showed
     * where it was let go until the panel was opened again).
     */
    @Test
    fun aCropsEdgesMeetAndTheSliderShowsWhatIsKept() {
        val fake = FakeProps().apply { p = p.copy(clipStart = 0f, clipEnd = 8f) }
        val st = state(fake).apply { playhead = 2f }
        val gs = GradeState()
        gs.clipInfo = { id -> if (id == 1L) ColorClip(1L, "c", 0f, 8f, null, 0.0, 0) else null }
        // top 50 %
        gs.set(1L, se.gendut.klipp.engine.ClipGrade(layer = se.gendut.klipp.engine.LayerFx(crop = se.gendut.klipp.engine.LayerMask(cx = 0.5f, cy = 0.75f, w = 1f, h = 0.5f, feather = 0f))))
        fun crop() = gs.of(1L).layer!!.crop!!
        rule.setContent { KlippTheme { androidx.compose.runtime.CompositionLocalProvider(LocalGradeState provides gs) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } } }
        rule.onNodeWithTag("propTab:crop").performClick(); rule.waitForIdle()
        // the bottom dragged to 80 % of its track: it stops at 50 %
        rule.onNodeWithTag("prop:cropB").performScrollTo().performTouchInput {
            down(Offset(width * 0.1f, height / 2f))
            for (i in 1..14) moveTo(Offset(width * (0.1f + 0.05f * i), height / 2f))
            up()
        }
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        assertEquals("bottom", 0.5f, 1f - crop().cy - crop().h / 2f, 1e-4f)
        assertEquals("top kept", 0.5f, crop().cy - crop().h / 2f, 1e-4f)
        assertEquals("nothing left", 0f, crop().h, 1e-4f)
        assertEquals("both sliders say 50 %", 2, rule.onAllNodesWithText("50 %").fetchSemanticsNodes().size)
        rule.onAllNodesWithText("80 %").assertCountEquals(0)
        // in the graph and back: still 50 %
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("propMode:values").performClick(); rule.waitForIdle()
        assertEquals(0.5f, 1f - crop().cy - crop().h / 2f, 1e-4f)
        assertEquals(2, rule.onAllNodesWithText("50 %").fetchSemanticsNodes().size)
        // the top dragged down from 50 % now: the bottom isn't pushed
        rule.onNodeWithTag("prop:cropT").performScrollTo().performTouchInput {
            down(Offset(width * 0.5f, height / 2f))
            for (i in 1..8) moveTo(Offset(width * (0.5f - 0.025f * i), height / 2f))
            up()
        }
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        assertEquals("bottom stays", 0.5f, 1f - crop().cy - crop().h / 2f, 1e-4f)
        assertTrue("top up", crop().cy - crop().h / 2f < 0.45f)
    }

    /**
     * A crop's edge dragged in the graph stops at the one across from it, as the crop keeps it (it was drawn where it was
     * let go – 100 % – while 0 % was kept, until the graph was opened big).
     */
    @Test
    fun aCropsEdgeInTheGraphStopsWhereItIsKept() {
        val fake = FakeProps().apply { p = p.copy(clipStart = 0f, clipEnd = 8f) }
        val st = state(fake).apply { playhead = 7f }
        val gs = GradeState()
        gs.clipInfo = { id -> if (id == 1L) ColorClip(1L, "c", 0f, 8f, null, 0.0, 0) else null }
        // at 4 s: left 60 %, right 0 %
        val k0 = se.gendut.klipp.engine.MaskKey(1.0, 0.5f, 0.5f, 1f, 1f)
        val k1 = se.gendut.klipp.engine.MaskKey(4.0, 0.8f, 0.5f, 0.4f, 1f)
        gs.set(1L, se.gendut.klipp.engine.ClipGrade(layer = se.gendut.klipp.engine.LayerFx(crop = se.gendut.klipp.engine.LayerMask(cx = 0.5f, cy = 0.5f, w = 1f, h = 1f, keys = listOf(k0, k1)))))
        fun crop() = gs.of(1L).layer!!.crop!!
        rule.setContent { KlippTheme { androidx.compose.runtime.CompositionLocalProvider(LocalGradeState provides gs) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } } }
        rule.onNodeWithTag("propTab:crop").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        val graph = rule.onNodeWithTag("kfgraphview:crop.lr").performScrollTo()
        val ks = listOf(0.0, 60.0).map { v -> UiKf(0f, 0L, "Linear", listOf(v)) }
        val (lo, hi) = graphRange(ks)
        fun yOf(v: Double, h: Float) = (10f + (1 - (v - lo) / (hi - lo)) * (h - 20f)).toFloat()
        // the right edge (0 %) dragged to the top: it stops at 40 % while dragged, and 40 % is kept
        graph.performTouchInput {
            val x = width * 4f / 8f
            down(Offset(x, yOf(0.0, height.toFloat()))); for (i in 1..12) moveTo(Offset(x, yOf(0.0 + 75.0 * i / 12, height.toFloat())))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("kfgraphvalue").assertTextEquals("40 %")
        graph.performTouchInput { up() }
        rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        val m = crop().keys[1]
        assertEquals("left kept", 0.6f, m.cx - m.w / 2f, 1e-4f)
        assertEquals("right stops", 0.4f, 1f - m.cx - m.w / 2f, 1e-4f)
    }

    /**
     * A tap in the graph (or along a lane) puts the playhead on a whole frame, as the timeline does: a keyframe added
     * there lay between two frames, and the frame shown (taken at its slot) was a part of a frame before it.
     */
    @Test
    fun aTapInTheGraphPutsThePlayheadOnAWholeFrame() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(6f, 600L, "Linear", listOf(100.0)))))
        }
        val st = state(fake).apply { playhead = 7f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        for (f in listOf(2.517f, 3.333f, 4.71f)) {
            rule.onNodeWithTag("kfgraphview:scale").performScrollTo().performTouchInput { click(Offset(width * f / 8f, height * 0.5f)) }
            rule.mainClock.advanceTimeBy(600); rule.waitForIdle()
            val frames = st.playhead * projectFps
            assertEquals("$f → ${st.playhead}", Math.round(frames).toDouble(), frames, 1e-3)
            assertEquals(f, st.playhead, 0.1f)
        }
    }

    /** A value let go that nothing keeps (the keyframes never change): what the drag showed goes a moment later. */
    @Test
    fun aValueNotKeptGoesAMomentLater() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0)))))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        val graph = rule.onNodeWithTag("kfgraphview:scale").performScrollTo()
        val (lo, hi) = graphRange(fake.p.kf.getValue("scale"))
        fun yOf(v: Double, h: Float) = (10f + (1 - (v - lo) / (hi - lo)) * (h - 20f)).toFloat()
        graph.performTouchInput {
            val x = width * 4f / 8f
            down(Offset(x, yOf(100.0, height.toFloat()))); for (i in 1..10) moveTo(Offset(x, yOf(100.0 - 30.0 * i / 10, height.toFloat()))); up()
        }
        rule.mainClock.advanceTimeBy(200); rule.waitForIdle()
        // (the fake backend logs it and keeps nothing)
        assertTrue(fake.log.toString(), fake.log.any { it.startsWith("value scale 400") })
        assertTrue("shown while waiting", rule.onNodeWithTag("kfgraphvalue").fetchSemanticsNode().config.toString().contains("%"))
        rule.mainClock.advanceTimeBy(2000); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphvalue").assertTextEquals("")
    }

    @Test
    fun aCropsChosenKeyframesMoveTogether() {
        val fake = FakeProps().apply { p = p.copy(clipStart = 0f, clipEnd = 8f) }
        val st = state(fake).apply { playhead = 7f }
        val gs = GradeState()
        gs.clipInfo = { id -> if (id == 1L) ColorClip(1L, "c", 0f, 8f, null, 0.0, 0) else null }
        val k0 = se.gendut.klipp.engine.MaskKey(1.0, 0.5f, 0.5f, 0.8f, 1f)
        val k1 = se.gendut.klipp.engine.MaskKey(4.0, 0.5f, 0.5f, 0.6f, 1f)
        gs.set(1L, se.gendut.klipp.engine.ClipGrade(layer = se.gendut.klipp.engine.LayerFx(crop = se.gendut.klipp.engine.LayerMask(cx = 0.5f, cy = 0.5f, w = 0.8f, h = 1f, keys = listOf(k0, k1)))))
        fun crop() = gs.of(1L).layer!!.crop!!
        rule.setContent { KlippTheme { androidx.compose.runtime.CompositionLocalProvider(LocalGradeState provides gs) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } } }
        rule.onNodeWithTag("propTab:crop").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        val graph = rule.onNodeWithTag("kfgraphview:crop.lr").performScrollTo()
        val ks = listOf(10.0, 20.0).map { v -> UiKf(0f, 0L, "Linear", listOf(v)) }
        val (lo, hi) = graphRange(ks)
        fun y(v: Double, h: Float) = (10f + (1 - (v - lo) / (hi - lo)) * (h - 20f)).toFloat()
        graph.performTouchInput { longClick(Offset(width / 8f, y(10.0, height.toFloat()))) }
        rule.waitForIdle()
        rule.onNodeWithTag("graph:chooseAll").performClick(); rule.waitForIdle()
        rule.onNodeWithText("2 markerade", useUnmergedTree = true).assertExists()
        var steps = 0
        gs.history = { _, _, _ -> steps++ }
        graph.performTouchInput {
            down(Offset(width * 4f / 8f, y(20.0, height.toFloat()))); for (i in 1..12) moveTo(Offset(width * (4f + 2f * i / 12f) / 8f, y(20.0, height.toFloat()))); up()
        }
        rule.waitForIdle()
        assertEquals(listOf(3.0, 6.0), crop().keys.map { Math.round(it.t * 100) / 100.0 })
        assertEquals("one step", 1, steps)
        rule.onNodeWithText("2 markerade", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("graph:deleteChosen").performClick(); rule.waitForIdle()
        assertTrue("no keyframes left", !crop().animated)
    }

    /** Chosen keyframes moved or lifted together stop where the first of them meets the clip's edge or a limit. */
    @Test
    fun chosenKeyframesStopTogetherAtEdgesAndLimits() {
        assertEquals(1f, groupShift(listOf(1f, 4f), 1f, 0f, 7.96f), 1e-6f)
        assertEquals(-1f, groupShift(listOf(1f, 4f), -3f, 0f, 7.96f), 1e-6f)
        assertEquals(3.96f, groupShift(listOf(1f, 4f), 9f, 0f, 7.96f), 1e-5f)
        // one already past the end doesn't stop the others going back
        assertEquals(-1f, groupShift(listOf(2f, 8f), -1f, 0f, 7.96f), 1e-6f)
        assertEquals(0f, groupShift(listOf(2f, 8f), 1f, 0f, 7.96f), 1e-6f)
        assertEquals(-20.0, groupLift(listOf(20.0, 60.0), -50.0, 0.0..100.0), 1e-9)
        assertEquals(40.0, groupLift(listOf(20.0, 60.0), 70.0, 0.0..100.0), 1e-9)
        assertEquals(-50.0, groupLift(listOf(20.0, 60.0), -50.0, null), 1e-9)
        assertEquals(12.5, parseKfNumber("12,5")!!, 1e-9)
        assertEquals(-3.0, parseKfNumber("\u22123")!!, 1e-9)
        assertEquals(40.0, parseKfNumber("40 %", " %")!!, 1e-9)
        assertEquals(15.0, parseKfNumber("15°", "°")!!, 1e-9)
        assertEquals(null, parseKfNumber("1x"))
        assertEquals(null, parseKfNumber("-"))
        assertEquals(null, parseKfNumber(""))
        // a crop's keyframes moved together onto each other's places: both kept; one that stays where one lands goes
        val m = se.gendut.klipp.engine.LayerMask(keys = listOf(
            se.gendut.klipp.engine.MaskKey(1.0, 0.5f, 0.5f, 0.8f, 1f), se.gendut.klipp.engine.MaskKey(2.0, 0.5f, 0.5f, 0.6f, 1f),
            se.gendut.klipp.engine.MaskKey(3.0, 0.5f, 0.5f, 0.4f, 1f)))
        val moved = m.edited(listOf(KfEdit(1_000_000L, t = 2f), KfEdit(2_000_000L, t = 3f)), 0.02, { it.toDouble() }, BoxPair.CROP_LR)
        assertEquals(listOf(2.0 to 0.8f, 3.0 to 0.6f), moved.keys.map { it.t to it.w })
    }

    /** A crop's or mask's segment blends as the mask does: smooth = smoothstep, hold keeps the media-earlier value. */
    @Test
    fun aBoxSegmentBlendsAsTheMask() {
        assertEquals(15.0, boxSegment(10.0, 20.0, 0.5, "Bezier", false), 1e-9)
        assertEquals(10.0 + 10.0 * 0.25 * 0.25 * (3 - 0.5), boxSegment(10.0, 20.0, 0.25, "Bezier", false), 1e-9)
        assertEquals(10.0, boxSegment(10.0, 20.0, 0.7, "Hold", false), 1e-9)
        assertEquals(20.0, boxSegment(10.0, 20.0, 0.7, "Hold", true), 1e-9)
        assertEquals(17.0, boxSegment(10.0, 20.0, 0.7, "Linear", false), 1e-9)
        // the same values the mask itself gives between two keyframes
        val m = se.gendut.klipp.engine.LayerMask(keys = listOf(
            se.gendut.klipp.engine.MaskKey(1.0, 0.2f, 0.5f, 0.4f, 0.4f, se.gendut.klipp.engine.MaskKey.SMOOTH),
            se.gendut.klipp.engine.MaskKey(3.0, 0.6f, 0.5f, 0.4f, 0.4f)))
        assertEquals(m.at(1.5).cx * 100.0, boxSegment(20.0, 60.0, 0.25, "Bezier", false), 1e-3)
        // a pair written and read back: the crop's other edges kept
        val k = se.gendut.klipp.engine.MaskKey(0.0, 0.5f, 0.45f, 0.6f, 0.7f)
        val w = BoxPair.CROP_LR.write(k, listOf(5.0, 30.0))
        assertEquals(listOf(5.0, 30.0), BoxPair.CROP_LR.read(w.cx, w.cy, w.w, w.h))
        assertEquals(BoxPair.CROP_TB.read(k.cx, k.cy, k.w, k.h), BoxPair.CROP_TB.read(w.cx, w.cy, w.w, w.h))
    }

    @Test
    fun theGraphsScaleShowsOtherValuesAndFitsAgain() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(
                UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0)),
            )))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        // (the chosen property's graph opens with Graph: a tap on its name would close it)
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:scale").performScrollTo()
        val (lo, hi) = graphRange(fake.p.kf.getValue("scale"))
        fun yOf(v: Double, h: Float, a: Double, b: Double) = (10f + (1 - (v - a) / (b - a)) * (h - 20f)).toFloat()
        // the point at 4 s (drawn at [y]) taken to the very top: the value there
        fun pointToTop(y: Float): Double {
            rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
                val x = width * 4f / 8f
                down(Offset(x, y))
                for (i in 1..10) moveTo(Offset(x, y + (10f - y) * i / 10f))
                up()
            }
            rule.waitForIdle()
            val v = fake.log.last()
            assertTrue(v, v.startsWith("value scale 400 ["))
            val nv = v.substringAfter('[').substringBefore(']').toDouble()
            // (as the engine: the keyframe gets the value)
            fake.p = fake.p.copy(kf = mapOf("scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(nv)))))
            rule.waitForIdle()
            return nv
        }
        // two fingers in the graph dragged down by a third of it: the values follow them, higher ones come into sight
        var moved = 0f
        var h = 0f
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            h = height.toFloat()
            moved = (height - 20f) / 3f
            val y0 = height / 4f
            down(0, Offset(width * 0.2f, y0)); down(1, Offset(width * 0.3f, y0))
            for (i in 1..20) {
                updatePointerTo(0, Offset(width * 0.2f, y0 + moved * i / 20f)); updatePointerTo(1, Offset(width * 0.3f, y0 + moved * i / 20f))
                move()
            }
            up(1); up(0)
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/31e_graf_skala.png")
        val shift = moved * (hi - lo) / (h - 20f)
        val top = pointToTop(yOf(100.0, h, lo, hi) + moved)
        assertEquals(hi + shift, top, (hi - lo) * 0.03)
        // a double tap on the scale fits it to the keyframes again (the point's new value included)
        rule.onNodeWithTag("kfgraphscale:scale").performTouchInput { doubleClick(center) }
        rule.waitForIdle()
        val (lo2, hi2) = graphRange(fake.p.kf.getValue("scale"))
        assertEquals(hi2, pointToTop(yOf(top, h, lo2, hi2)), (hi2 - lo2) * 0.03)
        // two fingers one above the other pinched together (beside the points): the values zoom out around the middle,
        // by how far apart the fingers were over how far they are – the point taken to the top goes to the wider scale's top
        var far = 0f; var near = 0f
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val x = width * 0.75f; val c = height / 2f
            far = height * 0.9f; near = height * 0.5f
            down(0, Offset(x, c - far / 2)); down(1, Offset(x, c + far / 2))
            for (i in 1..20) {
                val sp = far + (near - far) * i / 20f
                updatePointerTo(0, Offset(x, c - sp / 2)); updatePointerTo(1, Offset(x, c + sp / 2))
                move()
            }
            up(1); up(0)
        }
        rule.waitForIdle()
        val (lo3, hi3) = zoomRange(lo2 to hi2, (far / near).toDouble())
        val wider = pointToTop(yOf(hi2, h, lo3, hi3))
        assertEquals(hi3, wider, (hi3 - lo3) * 0.03)
        assertTrue("$wider > $hi2", wider > hi2 + (hi2 - lo2) * 0.1)
        // no zoom strip beside the graph and no zoom bar under it: fingers in the graph and Fit do it
        rule.onNodeWithTag("kfgraphzoom:scale").assertDoesNotExist()
        rule.onNodeWithTag("kfzoom:scale").assertDoesNotExist()
        // two fingers side by side spread to twice as far apart (around 3/4 of the graph, 6 s): the time zooms in
        // twice around 6 s – 3 to 7 s in view, so the keyframe at 4 s is at a quarter of the lane; a tap there goes to it
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val yy = height * 0.5f
            down(0, Offset(width * 0.65f, yy)); down(1, Offset(width * 0.85f, yy))
            for (i in 1..20) {
                val half = width * (0.1f + 0.1f * i / 20f)
                updatePointerTo(0, Offset(width * 0.75f - half, yy)); updatePointerTo(1, Offset(width * 0.75f + half, yy))
                move()
            }
            up(1); up(0)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("lane:scale").performTouchInput { click(Offset(width * 0.25f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(4f, st.playhead, 1e-3f)
        // Fit: the whole clip again (a tap at a quarter is 2 s, no keyframe there), and the values fitted to the keyframes
        rule.onNodeWithTag("graph:fit").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("lane:scale").performTouchInput { click(Offset(width * 0.25f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(2f, st.playhead, 0.02f)
        val (lo4, hi4) = graphRange(fake.p.kf.getValue("scale"))
        assertEquals(hi4, pointToTop(yOf(wider, h, lo4, hi4)), (hi4 - lo4) * 0.03)
        rule.onRoot().captureRoboImage("$dir/31f_graf_anpassa.png")
        // a thumb dragged down the scale beside the graph: the values zoom out around the middle (exp(drag / 90 dp), from
        // where the drag got past the slop) – nothing is changed, and the point at the top goes to the wider scale's top
        val n = fake.log.size
        var factor = 1.0
        rule.onNodeWithTag("kfgraphscale:scale").performTouchInput {
            // (on the numbers, by the track: the black left of them is the panel's)
            val x = width - 20f * density; val y0 = height * 0.2f; val step = height * 0.5f / 20f
            val k0 = (1..20).first { it * step > viewConfiguration.touchSlop }
            factor = kotlin.math.exp(((20 - k0) * step / (90f * density)).toDouble())
            down(Offset(x, y0)); for (i in 1..20) moveTo(Offset(x, y0 + step * i)); up()
        }
        rule.waitForIdle()
        assertEquals("nothing changed: ${fake.log.drop(n)}", n, fake.log.size)
        val (lo5, hi5) = zoomRange(lo4 to hi4, factor)
        assertTrue("wider: $lo5..$hi5", hi5 - lo5 > (hi4 - lo4) * 1.3)
        assertEquals(hi5, pointToTop(yOf(hi4, h, lo5, hi5)), (hi5 - lo5) * 0.03)
    }

    /**
     * A point in the graph stops at what the property can be: opacity at 100 % and 0 %, a scale at 0 – dragged past the
     * top or bottom it stays there (in the corner, the picture and what is saved).
     */
    @Test
    fun aGraphPointStopsAtThePropertysLimits() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf(
                "opacity" to listOf(UiKf(1f, 100L, "Linear", listOf(80.0)), UiKf(4f, 400L, "Linear", listOf(20.0))),
                "scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(10.0))),
            ))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        fun drag(key: String, at: Double, up: Boolean): String {
            rule.onNodeWithTag("kfgraphview:$key").performScrollTo()
            val (lo, hi) = graphRange(fake.p.kf.getValue(key))
            rule.onNodeWithTag("kfgraphview:$key").performTouchInput {
                val x = width * 4f / 8f
                val y0 = (10f + (1 - (at - lo) / (hi - lo)) * (height - 20f)).toFloat()
                val to = if (up) -height * 3f else height * 3f
                down(Offset(x, y0)); for (i in 1..30) moveTo(Offset(x, y0 + to * i / 30f)); up()
            }
            rule.waitForIdle()
            return fake.log.last()
        }
        // opacity's point at 4 s dragged far up: 100 %, not more
        rule.onNodeWithTag("kfgraph:opacity").performScrollTo().performClick(); rule.waitForIdle()
        assertEquals("value opacity 400 [100.0]", drag("opacity", 20.0, up = true))
        fake.p = fake.p.copy(kf = fake.p.kf + ("opacity" to listOf(UiKf(1f, 100L, "Linear", listOf(80.0)), UiKf(4f, 400L, "Linear", listOf(100.0)))))
        rule.waitForIdle()
        // and far down: 0 %
        assertEquals("value opacity 400 [0.0]", drag("opacity", 100.0, up = false))
        // a scale's point far down stops at 0
        rule.onNodeWithTag("kfgraph:scale").performScrollTo().performClick(); rule.waitForIdle()
        assertEquals("value scale 400 [0.0]", drag("scale", 10.0, up = false))
        // opacity's point at 100 % dragged up again: nothing to save, and nothing left in the graph's corner
        rule.onNodeWithTag("kfgraph:opacity").performScrollTo().performClick(); rule.waitForIdle()
        val n = fake.log.size
        drag("opacity", 100.0, up = true)
        assertEquals("nothing saved: ${fake.log.drop(n)}", n, fake.log.size)
        rule.onNodeWithTag("kfgraphvalue").assertTextEquals("")
    }

    /** The grid's lines and the scale's labels: round values, about as many as asked for. */
    @Test
    fun theGraphsGridIsAtRoundValues() {
        assertEquals(listOf(500.0, 1000.0, 1500.0), valueTicks(257.0 to 1950.0, 3.5f))
        assertEquals(listOf(-50.0, 0.0, 50.0, 100.0), valueTicks(-60.0 to 110.0, 4f))
        assertEquals(listOf(97.5, 100.0, 102.5), valueTicks(96.0 to 104.0, 3f))
        assertTrue(valueTicks(5.0 to 5.0, 4f).isEmpty())
    }

    /**
     * A keyframe dragged along its lane catches on another property's keyframe near the finger (its exact time, with a
     * line across the lanes while it holds); away from them it goes by frames as before.
     */
    @Test
    fun aDraggedKeyframeCatchesOnOtherPropertiesKeyframes() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf(
                "position" to listOf(UiKf(1f, 100L, "Linear", listOf(100.0, 100.0)), UiKf(3.02f, 302L, "Linear", listOf(500.0, 300.0))),
                "scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(5f, 500L, "Linear", listOf(100.0))),
            ))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        val n = fake.log.size
        // scale's keyframe at 5 s dragged to just past 3 s (within the catch of position's at 3.02 s), held there
        rule.onNodeWithTag("lane:scale").performTouchInput {
            val y = height / 2f
            down(Offset(width * 5f / 8f, y))
            for (i in 1..20) moveTo(Offset(width * (5f - 1.95f * i / 20f) / 8f, y))
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/31h_graf_snap.png")
        rule.onNodeWithTag("lane:scale").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals("move scale 500 -> 3.02", fake.log.drop(n).first { it.startsWith("move") })
        // a drag on another property's lane doesn't choose it: position's curve stays open, scale's closed
        rule.onNodeWithTag("kfgraphview:position").assertExists()
        rule.onNodeWithTag("kfgraphview:scale").assertDoesNotExist()
        // scale chosen by its name: its curve open, its keyframes there – a point dragged sideways moves its keyframe in
        // time, far from any other keyframe by frames, where the finger is (no value saved)
        rule.onNodeWithTag("kfgraph:scale").performClick(); rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:scale").assertExists()
        val m = fake.log.size
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val (lo, hi) = graphRange(fake.p.kf.getValue("scale"))
            val y = (10f + (1 - (50.0 - lo) / (hi - lo)) * (height - 20f)).toFloat()
            down(Offset(width * 1f / 8f, y)); for (i in 1..20) moveTo(Offset(width * (1f + 5f * i / 20f) / 8f, y)); up()
        }
        rule.waitForIdle()
        assertEquals("move scale 100 -> 6.0", fake.log.drop(m).first { it.startsWith("move") })
        assertTrue("no value: ${fake.log.drop(m)}", fake.log.drop(m).none { it.startsWith("value") })
        // the playhead dragged along the ruler catches on a keyframe's time (position's at 3.02 s), and goes on past it
        rule.onNodeWithTag("graph:ruler").performTouchInput {
            down(Offset(width * 0.5f, height / 2f))
            for (i in 1..10) moveTo(Offset(width * (0.5f - 0.115f * i / 10f), height / 2f))
        }
        rule.waitForIdle()
        assertEquals(3.02f, st.playhead, 1e-4f)
        rule.onNodeWithTag("graph:ruler").performTouchInput { moveTo(Offset(width * 0.25f, height / 2f)); up() }
        rule.waitForIdle()
        assertEquals(2f, st.playhead, 0.02f)
    }

    /**
     * A double tap in a curve puts it over the whole sheet (no tools or modes over it, its keyframes' bar kept); back –
     * the button with its name, or another double tap – shows the lanes again.
     */
    @Test
    fun aDoubleTapPutsTheCurveOverTheWholeSheet() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf(
                "scale" to listOf(UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0))),
            ))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        val small = rule.onNodeWithTag("kfgraphview:scale").fetchSemanticsNode().boundsInRoot
        val n = fake.log.size
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput { doubleClick(Offset(width * 0.8f, height * 0.9f)) }
        rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        rule.onNodeWithTag("graph:big").assertExists()
        rule.onNodeWithTag("propTab:motion").assertDoesNotExist()
        rule.onNodeWithTag("propMode:graph").assertDoesNotExist()
        rule.onNodeWithTag("graph:keyBar").assertExists()
        rule.onNodeWithTag("graph:back").assertTextContains("Skala", substring = true)
        val big = rule.onNodeWithTag("kfgraphview:scale").fetchSemanticsNode().boundsInRoot
        assertTrue("taller: $small → $big", big.height > small.height * 2)
        assertEquals("nothing changed: ${fake.log.drop(n)}", n, fake.log.size)
        rule.onRoot().captureRoboImage("$dir/31i_graf_stor.png")
        // back by the button
        rule.onNodeWithTag("graph:back").performClick(); rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        rule.onNodeWithTag("graph:big").assertDoesNotExist()
        rule.onNodeWithTag("propTab:motion").assertExists()
        rule.onNodeWithTag("lane:scale").assertExists()
        // and by another double tap
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput { doubleClick(Offset(width * 0.8f, height * 0.9f)) }
        rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        rule.onNodeWithTag("graph:big").assertExists()
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput { doubleClick(Offset(width * 0.8f, height * 0.9f)) }
        rule.mainClock.advanceTimeBy(500); rule.waitForIdle()
        rule.onNodeWithTag("graph:big").assertDoesNotExist()
        rule.onNodeWithTag("propMode:graph").assertIsSelected()
    }

    @Test
    fun linearKeyframesHaveHandlesThatEase() {
        val fake = FakeProps().apply {
            p = p.copy(clipStart = 0f, clipEnd = 8f, kf = mapOf("scale" to listOf(
                UiKf(1f, 100L, "Linear", listOf(50.0)), UiKf(4f, 400L, "Linear", listOf(100.0)), UiKf(6f, 600L, "Hold", listOf(100.0)),
            )))
        }
        val st = state(fake).apply { playhead = 2f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        // (the chosen property's graph opens with Graph: a tap on its name would close it)
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:scale").performScrollTo()
        rule.onRoot().captureRoboImage("$dir/31d_linjara_handtag.png")
        val (lo, hi) = graphRange(fake.p.kf.getValue("scale"))
        fun yOf(v: Double, h: Float) = (10f + (1 - (v - lo) / (hi - lo)) * (h - 20f)).toFloat()
        // the linear keyframe at 1 s: its (hollow) out handle a third of the way to 4 s; dragging it = ease out
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val y = yOf(50.0, height.toFloat())
            down(Offset(width * 2f / 8f, y))
            for (i in 1..10) moveTo(Offset(width * (2f + i / 10f) / 8f, y))
            up()
        }
        rule.waitForIdle()
        val out = fake.log.last()
        assertTrue(out, out.startsWith("infl scale 100 null ") && out.endsWith(" EaseOut"))
        // the keyframe at 4 s: its in handle a third back toward 1 s (x = 3/8) → ease in
        rule.onNodeWithTag("kfgraphview:scale").performTouchInput {
            val y = yOf(100.0, height.toFloat())
            down(Offset(width * 3f / 8f, y))
            for (i in 1..10) moveTo(Offset(width * (3f - 0.5f * i / 10f) / 8f, y))
            up()
        }
        rule.waitForIdle()
        val inn = fake.log.last()
        assertTrue(inn, inn.startsWith("infl scale 400 ") && inn.endsWith(" null EaseIn"))
        // the hold keyframe at 6 s has no outgoing handle (a step has no curve) – nothing beyond it to drag
        assertEquals(2, fake.log.count { it.startsWith("infl") })
    }

    @Test
    fun zoomPresetsSitUnderThePositionAndAskForOneMove() {
        val fake = FakeProps()
        val st = state(fake)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { st.inspecting = false } } } }
        rule.waitForIdle()
        rule.onNodeWithTag("preset:zoomIn").performScrollTo().performClick(); rule.waitForIdle()
        rule.onNodeWithTag("preset:zoomOut").performScrollTo().performClick(); rule.waitForIdle()
        assertEquals(listOf("zoom in", "zoom out"), fake.log.filter { it.startsWith("zoom") })
    }

    /**
     * F45: a volume drag cut short by the panel closing under the finger leaves no live level behind – the panel's own
     * coroutine that was to drop it was gone with it, and the old drag stayed live for good (after an Undo it was heard as
     * an offset on the clip). Since the open-bug list's group 3 the drag is also undone, not saved: Compose ends it with
     * the same synthetic release as a system cancel (GestureCancel.kt), which used to be taken as letting go.
     */
    @Test fun aVolumeDragCalledOffLeavesNoLiveLevel() {
        val be = FakeProps().apply { p = p.copy(isAudio = true, name = "A003.wav") }
        val st = EditorState().apply { props = be; selected = 1L; inspecting = true }
        var shown by mutableStateOf(true)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { if (shown) PropertiesPanel(st) {} } } }
        rule.waitForIdle()
        rule.onNodeWithTag("propTab:volume").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("prop:volume").performScrollTo().performTouchInput {
            down(center)
            for (i in 1..8) moveTo(Offset(center.x + width * 0.03f * i, center.y))
        }
        rule.waitForIdle()
        assertTrue("dragged: a live level", st.live?.let { it.levelDb != 0f } == true)
        // the panel closes under the finger: Compose ends the drag with a synthetic release – undone: nothing saved, and
        // the live value goes although the panel (and its coroutines) are gone
        shown = false
        rule.waitForIdle()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1000))
        rule.waitForIdle()
        assertEquals("no live level left", null, st.live)
        assertEquals("undone, not saved", 0, be.log.count { it.startsWith("set ") })
    }
}
