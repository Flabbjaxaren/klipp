package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.transformer.Composition
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CaptionSnap
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TrackSnap

/**
 * F52: titles and captions are drawn over the picture's chain, and that chain existed only when a picture clip played.
 * A timeline with text but no playable picture (titles only, the picture track hidden or its clips disabled, captions
 * with a title) exported nothing ("the timeline is empty") without sound, and a sound-only file with it – the text never
 * drawn. The export now gets a black base of the project's size and length under the text. Built through the real
 * builder on snapshot_audio.json (V1: two picture clips 0–6 s, A1: their sound; 1280×720, 25 fps, 6 s).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TextOnlyCompositionTest {
    // (export compositions built here without the export's wait for each file's audio check: their files count as
    // checked and in time – AudioStreams.await is AudioTimingPlaybackTest's)
    @org.junit.Before fun checkedInTime() { se.gendut.klipp.engine.AudioStreams.timingForTest = { se.gendut.klipp.engine.AudioStreams.Timing.REGULAR } }
    @org.junit.After fun noTimingHook() { se.gendut.klipp.engine.AudioStreams.timingForTest = null }

    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }

    private fun base(): Snapshot = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))

    private val title = ClipSnap(100, 0, "Titel", 1.0, 3.0, 0.0, 1.0, null, text = TextSnap("Hej", 0.08, null, null))

    /**
     * The fixture changed: V1's picture clips [picture] (kept, kept but disabled, or none), V1 hidden or not, a title on
     * V2, captions, and the sound kept or not. The length stays the fixture's 6 s.
     */
    private fun snap(
        picture: String = "none", v1Hidden: Boolean = false, withTitle: Boolean = true,
        captions: List<CaptionSnap> = emptyList(), withAudio: Boolean = false,
    ): Snapshot {
        val s = base()
        val q = s.sequence!!
        val v1 = q.video[0].let { t ->
            when (picture) {
                "kept" -> t
                "disabled" -> t.copy(clips = t.clips.map { it.copy(enabled = false) })
                else -> t.copy(clips = emptyList())
            }.copy(enabled = !v1Hidden)
        }
        val v2 = q.video[1].copy(clips = if (withTitle) listOf(title) else emptyList())
        val audio = if (withAudio) q.audio else q.audio.map { it.copy(clips = emptyList(), transitions = emptyList()) }
        return s.copy(sequence = q.copy(video = listOf(v1, v2) + q.video.drop(2), audio = audio, captions = captions, duration = 6.0))
    }

    private fun export(s: Snapshot, settings: ExportSettings = ExportSettings()) =
        CompositionBuilder.buildFull(s, uriOf, output = settings)?.composition

    private fun videoSeqs(c: Composition) = c.sequences.filter { C.TRACK_TYPE_VIDEO in it.trackTypes }
    private fun hasOverlay(c: Composition) = c.effects.videoEffects.any { it is androidx.media3.effect.OverlayEffect }

    /** One picture sequence over the whole timeline (a gap here: no blank image under Robolectric) and the text drawn on it. */
    private fun assertTextOnBase(what: String, c: Composition?) {
        assertNotNull("$what: a composition is built", c)
        val v = videoSeqs(c!!)
        assertEquals("$what: one picture sequence", 1, v.size)
        assertEquals("$what: it covers the timeline", 6_000_000.0, v[0].editedMediaItems.sumOf { it.durationUs }.toDouble(), 1_000.0)
        assertTrue("$what: the titles and captions are drawn", hasOverlay(c))
    }

    @Test fun titleOnlyWithoutSound() = assertTextOnBase("title only", export(snap()))

    @Test fun titleOnlyExportedWithoutSound() =
        assertTextOnBase("title only, export without sound", export(snap(withAudio = true), ExportSettings(audio = false)))

    @Test fun titleWithSound() {
        val c = export(snap(withAudio = true))
        assertTextOnBase("title + sound", c)
        assertTrue("the sound is still there", c!!.sequences.any { C.TRACK_TYPE_AUDIO in it.trackTypes && C.TRACK_TYPE_VIDEO !in it.trackTypes })
    }

    @Test fun titleOverAHiddenPictureTrack() =
        assertTextOnBase("picture track hidden", export(snap(picture = "kept", v1Hidden = true, withAudio = true)))

    @Test fun titleOverDisabledPictureClips() =
        assertTextOnBase("picture clips disabled", export(snap(picture = "disabled", withAudio = true)))

    @Test fun captionsWithATitle() =
        assertTextOnBase("captions + title", export(snap(captions = listOf(CaptionSnap(200, 0.5, 2.0, "Hej då")))))

    @Test fun captionsOnly() =
        assertTextOnBase("captions only", export(snap(withTitle = false, captions = listOf(CaptionSnap(200, 0.5, 2.0, "Hej då")))))

    /** No text and no picture: the sound alone, as before (no black picture is made up). */
    @Test fun soundOnlyStaysSoundOnly() {
        val c = export(snap(withTitle = false, withAudio = true))
        assertNotNull(c)
        assertTrue("no picture sequence", videoSeqs(c!!).isEmpty())
        assertFalse(hasOverlay(c))
    }

    /** Picture and a title: the picture layer is the base, as before (no second one under it). */
    @Test fun pictureWithTitleUnchanged() {
        val c = export(snap(picture = "kept"))!!
        assertEquals(1, videoSeqs(c).size)
        assertTrue(videoSeqs(c)[0].editedMediaItems.any { it.mediaItem.localConfiguration?.uri.toString().startsWith("file:///m/") })
        assertTrue(hasOverlay(c))
    }

    /** The export button's check: captions alone are something to export (they were refused); sound alone still isn't. */
    @Test fun exportHasContent() {
        assertTrue("captions only", CompositionBuilder.exportHasContent(snap(withTitle = false, captions = listOf(CaptionSnap(200, 0.5, 2.0, "Hej då")))))
        assertTrue("title only", CompositionBuilder.exportHasContent(snap()))
        assertTrue("picture", CompositionBuilder.exportHasContent(snap(picture = "kept", withTitle = false)))
        assertFalse("sound only", CompositionBuilder.exportHasContent(snap(withTitle = false, withAudio = true)))
        assertFalse("nothing", CompositionBuilder.exportHasContent(snap(withTitle = false)))
    }

    /** The base only for the whole timeline's export, with text and no picture sequence. */
    @Test fun needsBlankBase() {
        val textOnly = se.gendut.klipp.engine.LayerPlanner.plan(snap(), mediaDur = { 10.0 })!!
        assertTrue(textOnly.layers.isEmpty() && textOnly.overlays.isNotEmpty())
        assertTrue(CompositionBuilder.needsBlankBase(textOnly, 0, null, export = true))
        assertFalse("a picture sequence", CompositionBuilder.needsBlankBase(textOnly, 1, null, export = true))
        assertFalse("a part (pre-render)", CompositionBuilder.needsBlankBase(textOnly, 0, 0.0..2.0, export = true))
        assertFalse("the preview", CompositionBuilder.needsBlankBase(textOnly, 0, null, export = false))
        assertFalse("no text", CompositionBuilder.needsBlankBase(textOnly.copy(overlays = emptyList()), 0, null, export = true))
        assertFalse("no plan", CompositionBuilder.needsBlankBase(null, 0, null, export = true))
    }

    /** The preview draws the text itself and is left as it was: no base (title only, no sound: nothing to play). */
    @Test fun previewUnchanged() {
        assertNull(CompositionBuilder.buildFull(snap(), uriOf, overlays = false))
        val c = CompositionBuilder.buildFull(snap(withAudio = true), uriOf, overlays = false)!!.composition
        assertTrue(videoSeqs(c).isEmpty())
    }
}
