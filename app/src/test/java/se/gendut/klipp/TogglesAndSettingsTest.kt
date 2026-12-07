package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.playable

/** Disabled clips, the track buttons (eye/speaker, captions), dropdown menus and the settings. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class TogglesAndSettingsTest {
    // (export compositions built here without the export's wait for each file's audio check: their files count as
    // checked and in time – AudioStreams.await is AudioTimingPlaybackTest's)
    @org.junit.Before fun checkedInTime() { se.gendut.klipp.engine.AudioStreams.timingForTest = { se.gendut.klipp.engine.AudioStreams.Timing.REGULAR } }
    @org.junit.After fun noTimingHook() { se.gendut.klipp.engine.AudioStreams.timingForTest = null }

    @get:Rule val rule = createComposeRule()

    private fun snapJson() = JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText())

    // ------------------------------------------------------------------ disabled clips

    @Test fun disabledClipsAreLeftOutOfPlaybackAndExport() {
        val plain = Snapshot.parse(snapJson())
        // no disabled clips: the same object (no copy on every build)
        assertSame(plain, plain.playable())
        val v1 = plain.sequence!!.video[0]
        val off = v1.clips.first()
        val j = snapJson()
        j.getJSONObject("sequence").getJSONArray("video").getJSONObject(0).getJSONArray("clips").getJSONObject(0).put("enabled", false)
        val s = Snapshot.parse(j)
        assertFalse(s.sequence!!.video[0].clips.first().enabled)
        val p = s.playable()
        val pv1 = p.sequence!!.video[0]
        assertEquals(v1.clips.size - 1, pv1.clips.size)
        assertTrue(pv1.clips.none { it.id == off.id })
        assertTrue("transitions to/from the clip are removed", pv1.transitions.none { it.from == off.id || it.to == off.id })
        // the timeline is just as long (the clip becomes a gap)
        assertEquals(s.sequence!!.duration, p.sequence!!.duration, 1e-9)
        // the composition and the layer plan are built without it
        val uriOf: (Long) -> Uri? = { Uri.parse("file:///media/$it.mp4") }
        assertNotNull(CompositionBuilder.build(s, uriOf, output = ExportSettings()))
        val plan = LayerPlanner.plan(s) { 60.0 }
        assertTrue(plan == null || plan.layers.flatMap { it.segs }.none { seg -> seg.clip?.id == off.id })
    }

    @Test fun contextBarTurnsAClipOffAndOnAndTheTimelineGraysIt() {
        val st = EditorState().apply { playhead = 30f }
        val id = st.clips.first { it.kind == ClipKind.VIDEO }.id
        st.selected = id
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Stäng av").performClick()
        rule.waitForIdle()
        assertFalse(st.clips.first { it.id == id }.enabled)
        rule.onNodeWithTag("clipOff:$id", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("Slå på").performClick()
        rule.waitForIdle()
        assertTrue(st.clips.first { it.id == id }.enabled)
    }

    @Test fun contextBarLabelsAClipAndTheTimelineFramesIt() {
        val st = EditorState().apply { playhead = 30f }
        val id = st.clips.first { it.kind == ClipKind.VIDEO }.id
        st.selected = id
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:more").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:label").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("label:YELLOW").performClick()
        rule.waitForIdle()
        assertEquals(ClipLabel.YELLOW, st.clips.first { it.id == id }.label)
        rule.onNodeWithTag("clipLabel:$id:YELLOW", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("ctx:more").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:label").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("label:none").performClick()
        rule.waitForIdle()
        assertEquals(null, st.clips.first { it.id == id }.label)
    }

    @Test fun labelFollowsLinkedPartnerAndEngineNames() {
        // a video clip and its sound, linked
        val demo = EditorState().clips
        val v0 = demo.first { it.kind == ClipKind.VIDEO }
        val a0 = demo.first { it.kind == ClipKind.AUDIO }
        val st = EditorState(demo.map { if (it.id == v0.id || it.id == a0.id) it.copy(link = 99L) else it })
        st.setLabel(listOf(v0.id), ClipLabel.GREEN)
        assertEquals(ClipLabel.GREEN, st.clips.first { it.id == a0.id }.label)
        assertTrue("other clips unlabeled", st.clips.filter { it.id != v0.id && it.id != a0.id }.all { it.label == null })
        // the engine's names: only the app's own map to a label (new clips get Iris, Violet …: no label)
        assertEquals(ClipLabel.RED, ClipLabel.of("Magenta"))
        for (n in listOf("Iris", "Violet", "Caribbean", "Lavender", "Forest", "Rose", "Mango", null)) assertEquals(n, null, ClipLabel.of(n))
    }

    /** On/off sends exactly the clips to flip: the linked partners along – but not one on a locked track. */
    @Test fun onOffTakesTheLinkedSoundButNotALockedOne() {
        val sent = mutableListOf<List<Long>>()
        val st = EditorState(listOf(
            Clip(1, "shot", ClipKind.VIDEO, 2, 0f, 4f, 0f, 10f, 0, link = 50),
            Clip(2, "shot", ClipKind.AUDIO, 3, 0f, 4f, 0f, 10f, 0, link = 50),
        )).apply {
            backend = object : EditBackend {
                override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) {}
                override fun trim(old: Clip, updated: Clip, ripple: Boolean) {}
                override fun split(id: Long, at: Float) {}
                override fun remove(id: Long, ripple: Boolean) {}
                override fun undo() {}
                override fun redo() {}
                override fun toggleEnabled(ids: List<Long>) { sent += ids.sorted() }
            }
        }
        val v = st.clips.first { it.id == 1L }
        val a = st.clips.first { it.id == 2L }
        st.toggleEnabled(listOf(v.id))
        assertEquals(listOf(v.id, a.id).sorted(), sent.last())
        // the sound's track locked: the picture alone, with a word
        var notice: String? = null
        st.onNotice = { notice = it }
        // (as the engine reports a lock: the track's state)
        st.trackStates = st.trackStates.mapIndexed { i, t -> if (i == a.track) t.copy(locked = true) else t }
        st.toggleEnabled(listOf(v.id))
        assertEquals(listOf(v.id), sent.last())
        assertTrue(notice != null)
    }

    @Test fun lockedClipsStayOn() {
        val st = EditorState()
        val c = st.clips.first()
        st.setTrackFlag(c.track, "locked", true)
        st.toggleEnabled(listOf(c.id))
        assertTrue(st.clips.first { it.id == c.id }.enabled)
    }

    // ------------------------------------------------------------------ track buttons

    @Test fun headerButtonsHideVideoMuteAudioAndHideCaptions() {
        val st = EditorState().apply { playhead = 30f; hasCaptionLane = true; captions = listOf(UiCaption(101, 2f, 4f, "ett", 1)) }
        st.onCaptionsVisible = { st.captionsOn = it }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        rule.onNodeWithTag("trackToggle:V1").performClick()
        rule.onNodeWithTag("trackToggle:A2").performClick()
        rule.waitForIdle()
        assertFalse("V1 hidden", st.trackStates[2].enabled)
        assertTrue("A2 muted", st.trackStates[4].muted)
        rule.onNodeWithTag("capToggle").performClick()
        rule.waitForIdle()
        assertFalse(st.captionsOn)
        // back
        rule.onNodeWithTag("trackToggle:V1").performClick()
        rule.onNodeWithTag("capToggle").performClick()
        rule.waitForIdle()
        assertTrue(st.trackStates[2].enabled)
        assertTrue(st.captionsOn)
    }

    // ------------------------------------------------------------------ dropdown menus

    @Test fun exportOptionsAreDropdowns() {
        var s by mutableStateOf(ExportSettings())
        rule.setContent {
            KlippTheme {
                Column(Modifier.fillMaxSize().background(K.Bg).verticalScroll(rememberScrollState())) {
                    ExportOptions(s, 1920, 1080, 30.0, hdrPossible = false, hdrBlocked = null) { s = it }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("exp:fps").performScrollTo().performClick()
        rule.onNodeWithTag("exp:fps:fps24.0").performClick()
        rule.waitForIdle()
        assertEquals(24.0, s.fps, 1e-9)
        rule.onNodeWithTag("expTab:1").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("exp:q").performScrollTo().performClick()
        rule.onNodeWithTag("exp:q:custom").performClick()
        rule.waitForIdle()
        assertTrue("custom bitrate", s.bitrateMbps > 0f)
        rule.onNodeWithTag("prop:expBitrate").assertExists()
        rule.onNodeWithTag("exp:key").performScrollTo().performClick()
        rule.onNodeWithTag("exp:key:k2.0").performClick()
        rule.waitForIdle()
        assertEquals(2f, s.keyframeSec)
        rule.onNodeWithTag("expTab:3").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("exp:sr").performScrollTo().performClick()
        rule.onNodeWithTag("exp:sr:sr44100").performClick()
        rule.waitForIdle()
        assertEquals(44_100, s.sampleRate)
    }

    // ------------------------------------------------------------------ settings

    @Test fun settingsChangeThemeAndDefaults() {
        val ctx = RuntimeEnvironment.getApplication()
        var center: Boolean? = null
        rule.setContent { KlippTheme { SettingsScreen(onClose = {}, onCenterDefault = { center = it }) } }
        rule.waitForIdle()
        try {
            rule.onNodeWithTag("set:cat:appearance").performClick(); rule.waitForIdle()
            rule.onNodeWithTag("accent:BLUE").performScrollTo().performClick()
            rule.waitForIdle()
            assertEquals(Accent.BLUE, K.accent)
            assertEquals(Accent.BLUE, AppPrefs.accent(ctx))
            assertEquals(androidx.compose.ui.graphics.Color(Accent.BLUE.primary), K.Primary)
            rule.onNodeWithTag("base").performScrollTo().performClick()
            rule.onNodeWithTag("base:BLACK").performClick()
            rule.waitForIdle()
            assertEquals(Base.BLACK, K.base)
            rule.onNodeWithContentDescription("Tillbaka").performClick(); rule.waitForIdle()
            rule.onNodeWithTag("set:cat:timeline").performClick(); rule.waitForIdle()
            rule.onNodeWithTag("set:center").performScrollTo().performClick()
            rule.waitForIdle()
            assertEquals(true, center)
            assertTrue(AppPrefs.centerDefault(ctx))
            rule.onNodeWithTag("set:haptics").performScrollTo().performClick()
            rule.waitForIdle()
            assertFalse(Haptics.enabled)
            rule.onNodeWithTag("set:titleSec").performScrollTo().performClick()
            rule.onNodeWithTag("set:titleSec:t8.0").performClick()
            rule.waitForIdle()
            assertEquals(8f, AppPrefs.titleSeconds(ctx))
        } finally {
            AppPrefs.setAccent(ctx, Accent.ORANGE)
            AppPrefs.setBase(ctx, Base.DARK)
            AppPrefs.setCenterDefault(ctx, false)
            AppPrefs.setHaptics(ctx, true)
            AppPrefs.setTitleSeconds(ctx, 5f)
        }
    }
}
