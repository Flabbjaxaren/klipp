package se.gendut.klipp

import android.graphics.Color
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CaptionSnap
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.CaptionTrackSnap
import se.gendut.klipp.engine.CaptionWordTimes
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.FrameEdges
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.Overlay
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.TimeBase
import se.gendut.klipp.engine.TimedOverlay
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.overlayLanes

/**
 * A caption that starts with a clip is on that clip's first frame, also when the two start between two frames: the clip's
 * edge was moved to its frame for the picture and the caption's wasn't, so the caption before lay over the new picture.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [ProjectCoverageEngineShadow::class, K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class])
class CaptionEdgeTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }

    private val rates = listOf(24000.0 / 1001, 24.0, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0, 120.0)

    private fun caption(id: Long, from: Double, to: Double, text: String) = CaptionSnap(id, from, to - from, text, 9)
    private fun sequence(captions: List<CaptionSnap>, clips: List<ClipSnap> = emptyList(), style: CaptionStyle = CaptionStyle()) =
        SequenceSnap(1280, 720, 20.0, listOf(TrackSnap(1, "V1", false, false, clips)), emptyList(), captions = captions,
            captionTracks = listOf(CaptionTrackSnap(9, "Text", true, captions.size, style = style)))
    private fun plan(q: SequenceSnap, fps: Double) = LayerPlanner.plan(Snapshot(0.0, fps, false, false, emptyList(), q)) { 60.0 }!!

    /** What the export draws on [slot], its time cut and rounded to whole microseconds. */
    private fun exported(q: SequenceSnap, fps: Double, slot: Long): Set<List<String>> {
        val lanes = overlayLanes(plan(q, fps).overlays).map { TimedOverlay(it, true, 64, 36, TimeBase(20.0)) }
        return listOf((slot / fps * 1e6).toLong(), Math.round(slot / fps * 1e6)).mapTo(HashSet()) { us ->
            lanes.mapNotNull { (it.at(us / 1e6)?.overlay as? Overlay.Caption)?.text }
        }
    }

    // ---------------------------------------------------------------- the export

    @Test fun theCaptionChangesOnTheClipsFirstFrame() {
        for (f in rates) for (off in listOf(-0.45, -0.1, -0.02, 0.0, 0.02, 0.1, 0.3, 0.45)) {
            val what = "$f fps, $off frames off"
            val cut = (136 + off) / f
            val clips = listOf(ClipSnap(1, 1, "a", 0.0, 100 / f, 0.0, 1.0, null), ClipSnap(2, 1, "b", cut, 60 / f, 0.0, 1.0, null))
            val q = sequence(listOf(caption(1, 110 / f, cut, "Ett"), caption(2, cut, (160 + off) / f, "Två")), clips)
            assertEquals("$what: the picture", 136 / f, plan(q, f).layers.single().segs.last().start, 2e-6)
            assertEquals("$what: the frame before", setOf(listOf("Ett")), exported(q, f, 135))
            assertEquals("$what: the first frame", setOf(listOf("Två")), exported(q, f, 136))
            assertEquals("$what: its last frame", setOf(listOf("Två")), exported(q, f, 159))
            assertEquals("$what: the frame after", setOf(emptyList<String>()), exported(q, f, 160))
        }
    }

    @Test fun captionsThatMeetNeverLeaveAFrameEmptyNorShareOne() {
        for (f in rates) {
            var t = 1.0
            val lines = (1..30L).map { i -> val d = 0.31 + (i % 11) * 0.0173; caption(i, t, t + d, "$i").also { t += d } }
            val q = sequence(lines)
            for (slot in Math.round(1.0 * f) + 1 until Math.round(t * f) - 1)
                assertTrue("$f fps, frame $slot", exported(q, f, slot).all { it.size == 1 })
        }
    }

    @Test fun aCaptionTooShortForAnotherFrameKeepsItsOwn() {
        val q = sequence(listOf(caption(1, 4.0, 135.7 / 25, "Ett"), caption(2, 135.7 / 25, 136.2 / 25, "Kort"), caption(3, 136.2 / 25, 7.0, "Tre")))
        assertEquals(setOf(listOf("Ett")), exported(q, 25.0, 135))
        assertEquals(setOf(listOf("Kort")), exported(q, 25.0, 136))
        assertEquals(setOf(listOf("Tre")), exported(q, 25.0, 137))
    }

    @Test fun onTheFramesNothingIsTouched() {
        for (f in rates) {
            val q = sequence(listOf(caption(1, 100 / f, 136 / f, "Ett"), caption(2, 136 / f, 160 / f, "Två")))
            assertSame(q, FrameEdges.of(q, f))
        }
    }

    /** The film's length stays between two frames: what lasts to its end is on its last frame too, with the clip there. */
    @Test fun aCaptionToTheFilmsEndIsOnItsLastFrame() {
        for (f in rates) for (off in listOf(0.02, 0.1, 0.4, 0.49, 0.6)) {
            val what = "$f fps, $off frames off"
            val end = (136 + off) / f
            val clips = listOf(ClipSnap(1, 1, "a", 0.0, end, 0.0, 1.0, null))
            val q = sequence(listOf(caption(1, 1 / f, 110.3 / f, "Ett"), caption(2, 110.3 / f, end, "Sist")), clips).copy(duration = end)
            assertEquals("$what: the picture", end, plan(q, f).layers.single().segs.last().end, 1e-9)
            for (slot in 110L..136L) assertEquals("$what: frame $slot", setOf(listOf("Sist")), exported(q, f, slot))
        }
    }

    // ---------------------------------------------------------------- the marked word

    /** The words' own times are found by the caption's length: they are still found, and are spoken when they were. */
    @Test fun theMarkedWordsKeepTheirTimes() {
        for (off in listOf(-0.3, 0.3)) {
            val start = (136 + off) / 25
            val cap = caption(7, start, (175 + off) / 25, "Hej på dig.")
            val said = listOf(SpeechLine(start, start + 0.2, "Hej"), SpeechLine(5.9, 6.0, "på"), SpeechLine(6.3, 6.6, "dig."))
            val base = sequence(listOf(cap), style = CaptionStyle(wordColor = -1))
            // (once by the caption's own times, over a transcript that says otherwise, and once by the transcript)
            for (q in listOf(base.copy(captionWords = CaptionWordTimes.EMPTY.withTrack(9, listOf(cap), said), words = listOf(SpeechLine(5.5, 5.6, "dig."))),
                base.copy(words = said))) {
                val steps = plan(q, 25.0).overlays
                assertEquals(listOf(0, 1, 2), steps.map { (it.overlay as Overlay.Caption).word })
                listOf(5.44, 5.9, 6.3).zip(steps) { at, s -> assertEquals("$off", at, s.start, 2e-3) }
                assertEquals(7.0, steps.last().end, 1e-6)
            }
        }
    }

    // ---------------------------------------------------------------- the monitor

    /** Red to 4 s, nothing, then green from 1.2 ms after frame 136 (00:00:05:11), where the second caption starts too. */
    private fun cutAfterAGap() {
        val cut = 5.4412
        fun line(id: Long, from: Double, to: Double, text: String) =
            JSONObject().put("id", id).put("start", from).put("duration", to - from).put("text", text).put("track", 40L)
        stage.open(mapOf(1L to stage.plain(Color.RED), 2L to stage.plain(Color.GREEN)),
            listOf(stage.clip(100, 1, 0.0, 4.0), stage.clip(101, 2, cut, 3.0)), captions = true) { q ->
            q.put("captions", JSONArray(listOf(line(400, 4.2, cut, "Hej du där"), line(401, cut, 7.0, "Hej och välkommen hit allihop"))))
        }
    }

    // ---------------------------------------------------------------- Write

    /** The Write tab at [at] opens caption [id] – null: the gap –, and the playhead stays. */
    private fun tabOpens(id: Long?, at: Float) {
        closeCaptionWrite(p.state)
        stage.go(at)
        openCaptionWriteHere(p.state, null)
        assertEquals("at $at", id, p.state.selectedCaption)
        assertEquals("at $at", id == null, p.state.captionWrite.empty)
        assertEquals(at, p.state.playhead, 0f)
    }

    @Test fun writeOpensTheCaptionTheMonitorShows() {
        cutAfterAGap()
        tabOpens(400, 5.4f)
        tabOpens(401, 5.44f)
        tabOpens(401, 6.96f)
        tabOpens(null, 7f)
        // the same from a gap, by way of its track
        closeCaptionWrite(p.state)
        stage.go(5.44f)
        showGapInWrite(p.state)
        selectCaptionTrack(p.state, 40)
        assertEquals(401L, p.state.selectedCaption)
        assertEquals(5.44f, p.state.playhead, 0f)
        // the one before, opened there, is shown: the playhead goes to it
        openCaptionWrite(p.state, 400, keyboard = false)
        assertEquals(4.2f, p.state.playhead, 1e-5f)
        // what is edited has its own times
        assertEquals(5.4412f, p.caption(400).end, 1e-5f)
        assertEquals(5.4412f, p.caption(401).start, 1e-5f)
        assertEquals(5.44, p.caption(401).shown!!.start, 1e-9)
        assertEquals(7.0, p.caption(401).shown!!.end, 1e-6)
    }

    /** Shorter than a frame it keeps its own edges, and its neighbours theirs there: no rounding of each by itself finds it. */
    @Test fun writeOpensACaptionShorterThanAFrame() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 9.0)), captions = true) { q ->
            fun line(id: Long, from: Double, to: Double) =
                JSONObject().put("id", id).put("start", from).put("duration", to - from).put("text", "Rad $id").put("track", 40L)
            q.put("captions", JSONArray(listOf(line(400, 4.0, 135.7 / 25), line(401, 135.7 / 25, 136.2 / 25), line(402, 136.2 / 25, 7.0))))
        }
        tabOpens(400, 5.4f)
        tabOpens(401, 5.44f)
        tabOpens(402, 5.48f)
    }

    /** Hidden, the track is edited all the same: by the frames it has when it is shown. */
    @Test fun aHiddenTracksCaptionIsTheOneItWouldShow() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 9.0)), captions = true) { q ->
            q.getJSONArray("captionTracks").getJSONObject(0).put("enabled", false)
            fun line(id: Long, from: Double, to: Double) =
                JSONObject().put("id", id).put("start", from).put("duration", to - from).put("text", "Rad $id").put("track", 40L)
            q.put("captions", JSONArray(listOf(line(400, 4.2, 5.4412), line(401, 5.4412, 7.0))))
        }
        assertTrue(p.caption(401).hidden)
        tabOpens(401, 5.44f)
    }

    private fun letters() =stage.count(K75LayersStage.Companion::white)

    @Test fun theStandingMonitorHasTheClipsOwnCaption() {
        cutAfterAGap()
        stage.go(5.48f)
        stage.show { ProgramTitles(p.controller, p.state, { null }, null) }
        stage.until("the second caption") { letters() > 20 }
        val second = letters()
        stage.go(5.4f)
        stage.until("the first caption") { letters() in 1 until second }
        val first = letters()
        stage.go(5.44f)
        stage.frames(5)
        assertEquals("the clip's first frame", second, letters())
        // the playhead moved while the picture is still the old place's: so is its caption
        stage.go(5.4f)
        p.state.playhead = 5.44f
        assertEquals(5.4f, p.state.pictureAt)
        stage.frames(5)
        assertEquals("the old picture keeps its caption", first, letters())
        p.state.pictureAt = null
        stage.frames(5)
        assertEquals("the new one comes with the picture", second, letters())
    }

    @Test fun theScrubbedPictureHasTheClipsOwnCaption() {
        cutAfterAGap()
        p.state.scrubbing = true
        p.state.playhead = 5.48f
        stage.show { LivePreview(p.controller, p.state) }
        stage.untilColor(Color.GREEN, 0.5f, 0.2f)
        val second = letters()
        assertTrue("$second", second > 20)
        p.state.playhead = 5.4f
        stage.untilColor(Color.BLACK, 0.5f, 0.2f)
        assertTrue("the caption before, over the gap", letters() in 1 until second)
        p.state.playhead = 5.44f
        stage.untilColor(Color.GREEN, 0.5f, 0.2f)
        assertEquals("the clip's first frame", second, letters())
    }
}
