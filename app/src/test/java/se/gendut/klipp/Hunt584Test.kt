package se.gendut.klipp

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.MaskKey
import se.gendut.klipp.engine.MaskOnStab
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.MotionFlow
import se.gendut.klipp.engine.Placeholder
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.Stabilization
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TitleArt
import se.gendut.klipp.engine.TitleLook
import se.gendut.klipp.engine.TitleTemplate
import se.gendut.klipp.engine.WindowTrack
import java.io.File

/** The findings of the hunt after test 583 (grades, tracking on stabilized clips, names, rolls, reversed files). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Hunt584Test {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    private fun track(n: Int, x: (Int) -> Float) = WindowTrack(0.0, 0.04, FloatArray(n) { x(it) }, FloatArray(n), FloatArray(n) { 1f }, FloatArray(n) { 1f }, 0f)
    private fun colored(v: Float) = ClipGrade(nodes = listOf(GradeNode(1, mix = v, lut = "l$v")))

    @Test fun aMaskOnOneGroupedClipLeavesTheOthersColorAlone() {
        val gs = GradeState()
        gs.set(1, colored(0.3f)); gs.set(2, colored(0.6f))
        gs.siblings = { id -> listOf(1L, 2L) - id }
        gs.set(1, gs.of(1).copy(layer = LayerFx(mask = LayerMask())))
        assertEquals(0.6f, gs.of(2).nodes[0].mix)
        // a color still goes to all of them
        gs.set(1, gs.of(1).copy(nodes = colored(0.9f).nodes))
        assertEquals(0.9f, gs.of(2).nodes[0].mix)
        assertNull(gs.of(2).layer)
    }

    @Test fun undoBringsNoAnalysisOfAReplacedFileBack() {
        val gs = GradeState()
        val steps = ArrayList<Pair<() -> Unit, () -> Unit>>()
        gs.history = { _, undo, redo -> steps += undo to redo }
        val keys = listOf(MaskKey(0.0, .5f, .5f, .2f, .2f, tracked = true), MaskKey(1.0, .6f, .5f, .2f, .2f))
        gs.set(1, colored(0.5f).copy(stab = Stabilization(track(5) { 0f }), layer = LayerFx(mask = LayerMask(keys = keys))))
        gs.set(1, colored(0.5f))
        gs.sourceReplaced(listOf(1))
        steps.last().first()
        assertTrue(gs.of(1).stab!!.needsAnalysis)
        assertEquals("the person's own keyframe stays", listOf(keys[1]), gs.of(1).layer!!.mask!!.keys)
        // one in the grade as the file is replaced goes at once
        gs.set(2, ClipGrade(layer = LayerFx(mask = LayerMask(keys = keys))))
        gs.sourceReplaced(listOf(2))
        assertEquals(listOf(keys[1]), gs.of(2).layer!!.mask!!.keys)
    }

    /** The camera shakes, the object stands still in the scene: on the stabilized picture the mask follows the smooth path. */
    @Test fun aMaskOnAStabilizedClipDoesNotShakeWithTheCamera() {
        val shake = { i: Int -> if (i % 2 == 0) 0.02f else -0.02f }
        val stab = Stabilization(track(60, shake), strength = 1f, mode = 1, maxZoom = 1.4f)
        val at = MaskOnStab(stab, 16f / 9f, 0.7f, 0.4f, 0.0)
        assertTrue(at.scaleAtRef > 1.01f)
        // what the tracker sees in the file: the object moves with the camera
        val out = at.shown(track(60) { shake(it) - shake(0) })
        assertEquals(0f, out.dx[0], 1e-4f)
        for (i in 0 until 60) { assertEquals("frame $i", 0f, out.dx[i], 1e-3f); assertEquals(0f, out.dy[i], 1e-3f); assertEquals(1f, out.s[i], 1e-3f) }
    }

    @Test fun aMaskThatKeepsItsSizeKeepsItOnAStabilizedClip() {
        val t = WindowTrack(0.0, 0.04, FloatArray(40), FloatArray(40), FloatArray(40) { 1f + it * 0.004f }, FloatArray(40) { 1f }, 0f)
        val at = MaskOnStab(Stabilization(t, strength = 1f, mode = 1, maxZoom = 1.4f), 16f / 9f, 0.5f, 0.5f, 0.0)
        assertTrue(at.shown(track(40) { 0f }, size = false).s.all { it == 1f })
        assertFalse(at.shown(track(40) { 0f }).s.all { it == 1f })
    }

    @Test fun aLargeCreditsRollHoldsAllItsLines() {
        val name = TitleLook(template = TitleTemplate.ROLL).encode()
        for (lines in listOf(3, 10, 80)) for (px in listOf(60.0, 400.0)) {
            val t = TextSnap((1..lines).joinToString("\n") { "Namn $it" }, px, null, null, name = name)
            val size = TitleArt.rollSize(t, 1080)
            val last = size + (lines - 1) * size * 1.5f * t.look.leading
            assertTrue("$lines lines at $px", last + size * 0.4f <= TitleArt.rollTextHeight(t, 1920, 1080) + 1)
            assertTrue(TitleArt.rollTextHeight(t, 1920, 1080) <= 14 * 1080 + 1)
            if (px == 60.0) assertEquals(60f, size, 0f)
        }
    }

    @Test fun aClipNamedDraftOrPlaceholderIsNone() {
        val d = McrawStore.dir(ctx)
        fun u(n: String) = Uri.fromFile(File(d, n))
        assertFalse(McrawStore.isDraft(ctx, u("semester_draft_01_ei800_0123abcd.mp4")))
        assertTrue(McrawStore.isDraft(ctx, u("semester_draft_01_ei800_draft_0123abcd.mp4")))
        assertFalse(Placeholder.isPlaceholder(u("semester_placeholder_01_ei800_0123abcd.mp4")))
        assertTrue(Placeholder.isDraft(u("semester_placeholder_01_placeholder_q17.mp4")))
        assertEquals("semester_placeholder_01", Placeholder.clipName(u("semester_placeholder_01_placeholder_q17.mp4")))
    }

    @Test fun unevenFramesKeepTheirLengthsReversed() {
        val times = listOf(0L, 20_000L, 120_000L)  // shown 20, 100 and 40 ms
        assertEquals(listOf(140_000L, 40_000L, 0L), times.indices.map { Reversals.reversedStart(times, it, 40_000L, 160_000L) })
    }

    @Test fun linesWrittenDuringACaptionsRunAreNotReplaced() {
        fun q(vararg c: se.gendut.klipp.engine.CaptionSnap) = se.gendut.klipp.engine.SequenceSnap(1920, 1080, 9.0, emptyList(), emptyList(), captions = c.toList(), captionTracks = listOf(se.gendut.klipp.engine.CaptionTrackSnap(5, "Auto", true, c.size)))
        fun cap(id: Long, text: String, start: Double = 0.0) = se.gendut.klipp.engine.CaptionSnap(id, start, 1.0, text, 5)
        val rep = se.gendut.klipp.engine.CaptionReplace
        val then = rep.asConfirmed(q(cap(1, "a"), cap(2, "b")), "Auto")
        assertTrue(rep.unchanged(5, q(cap(1, "a", 3.0)), then))
        assertFalse("a new line", rep.unchanged(5, q(cap(1, "a"), cap(3, "min")), then))
        assertFalse("a changed line", rep.unchanged(5, q(cap(1, "ändrad")), then))
        assertFalse("an empty track filled meanwhile", rep.unchanged(5, q(cap(1, "min")), rep.asConfirmed(q(), "Auto")))
        assertFalse("another track", rep.unchanged(6, q(), then))
    }

    @Test fun flowFilesNoProjectNamesGo() {
        val projects = File(ctx.cacheDir, "flowprojects").apply { deleteRecursively(); File(this, "versions/p1").mkdirs() }
        val used = MotionFlow.file(ctx, "used"); val version = MotionFlow.file(ctx, "version"); val left = MotionFlow.file(ctx, "left"); val fresh = MotionFlow.file(ctx, "fresh")
        for (f in listOf(used, version, left, fresh)) { f.parentFile!!.mkdirs(); f.writeText("x"); f.setLastModified(1000) }
        fresh.setLastModified(9000)
        File(projects, "p1.media.json").writeText("{\"grades\":{\"1\":{\"mblur\":{\"flow\":\"used\"}}}}")
        File(projects, "versions/p1/1.media.json").writeText("cut short \"version\"")
        assertEquals("no projects folder: nothing goes", 0, MotionFlow.sweep(ctx, File(projects, "missing"), before = 5000))
        assertEquals(1, MotionFlow.sweep(ctx, projects, before = 5000))
        assertFalse(left.exists())
        assertTrue(used.exists() && version.exists() && fresh.exists())
    }
}
