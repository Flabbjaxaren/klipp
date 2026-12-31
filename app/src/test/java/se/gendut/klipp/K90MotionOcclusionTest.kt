package se.gendut.klipp

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.Layer
import se.gendut.klipp.engine.Occlusion
import se.gendut.klipp.engine.Ramp
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegFx
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.TransitionType
import java.io.File
import java.util.UUID

/** When a layer may be taken as still while the ones below are skipped, and the sizes of the files that decide it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class K90MotionOcclusionTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx get() = RuntimeEnvironment.getApplication()

    private val clip = ClipSnap(1, 1, "test", 0.0, 4.0, 0.0, 1.0, null)
    private val seg = Seg(0.0, 4.0, SegSrc.Media(1, 0.0, 1.0), clip)

    /** Still from 1.0 to 1.5 s? */
    private fun Seg.still() = Occlusion.stable(this, 1.0, 1.5)
    private fun keyed(key: String, vararg t: Double) = seg.copy(clip = clip.copy(kf = mapOf(key to t.mapIndexed { i, x -> Kf(i.toLong(), x, listOf(100.0)) })))

    @Test fun whatHappensBeforeOrAfterTheStretchLeavesItStill() {
        assertTrue("a fade that is over", seg.copy(ramp = Ramp(0.0, 1.0, 0f, 1f)).still())
        assertTrue("a fade to come", seg.copy(ramp = Ramp(1.6, 4.0, 1f, 0f)).still())
        assertFalse("a fade that begins on its last moment", seg.copy(ramp = Ramp(1.5, 4.0, 1f, 0f)).still())
        assertTrue("an animation that is over", keyed(KfKeys.SCALE, 0.0, 1.0).still())
        assertTrue("one to come", keyed(KfKeys.SCALE, 1.6, 3.0).still())
        assertFalse("one across all of it", keyed(KfKeys.SCALE, 0.0, 3.0).still())
    }

    @Test fun onlyWhatChangesThePictureCounts() {
        assertTrue("the sound's level", keyed(KfKeys.LEVEL, 1.1, 1.3).still())
        assertTrue("one keyframe holds its value", keyed(KfKeys.OPACITY, 1.2).still())
        assertTrue("a picture without a clip", seg.copy(clip = null).still())
        val push = SegFx(TransitionType.PUSH, true, false, 3.0, 4.0, 3.5, false)
        assertFalse("a transition of the whole piece", seg.copy(fx = push).still())
        assertFalse("or within it", seg.copy(windows = listOf(push)).still())
    }

    @Test fun piecesWithoutAClipAreNeverTakenForOneAnother() {
        val none = seg.copy(clip = null)
        val other = seg.copy(clip = clip.copy(id = 2))
        assertEquals(emptySet<Long>(), Occlusion.repeatedIds(listOf(Layer("V1", listOf(none, seg, none)), Layer("V2", listOf(none, other)))))
        assertEquals("twice on one track", setOf(2L), Occlusion.repeatedIds(listOf(Layer("V1", listOf(other, seg, other)))))
        assertTrue(Occlusion.stableBelow(none, 1.0, 1.5, true, emptySet()))
        assertFalse("its end can't be told from another's", Occlusion.stableBelow(none, 3.8, 4.3, true, emptySet()))
    }

    @Test fun aBoxStickingOutOnAnySideIsNotCovered() {
        val cover = Occlusion.Box(0.0, 0.0, 100.0, 50.0)
        assertTrue(cover.contains(cover))
        assertTrue("half a pixel is nothing", cover.contains(Occlusion.Box(-0.5, -0.5, 100.5, 50.5)))
        for (out in listOf(Occlusion.Box(-1.0, 0.0, 100.0, 50.0), Occlusion.Box(0.0, -1.0, 100.0, 50.0), Occlusion.Box(0.0, 0.0, 101.0, 50.0), Occlusion.Box(0.0, 0.0, 100.0, 51.0)))
            assertFalse("$out", cover.contains(out))
        assertFalse(cover.contains(Occlusion.Box(-0.1, 0.0, 100.0, 50.0), tol = 0.0))
    }

    @Test fun aQuarterTurnSwapsTheSidesOfTheBox() {
        val b = Occlusion.box(1920.0, 1080.0, 1920.0, 1080.0, 0.5, 100.0, -20.0, 90.0)
        assertEquals(540.0, b.r - b.l, 1e-6)
        assertEquals(960.0, b.b - b.t, 1e-6)
        assertEquals(1060.0, (b.l + b.r) / 2, 1e-6)
        assertEquals(520.0, (b.t + b.b) / 2, 1e-6)
    }

    @Test fun withoutASizeNothingIsCovered() {
        fun covers(fw: Double = 1920.0, fh: Double = 1080.0, vw: Double = 1920.0, vh: Double = 1080.0) =
            Occlusion.covers(fw, fh, vw, vh, 1.0, 0.0, 0.0, 0.0, 1f, true, true, true)
        assertTrue(covers())
        assertFalse(covers(vw = 0.0)); assertFalse(covers(vh = 0.0)); assertFalse(covers(fw = 0.0)); assertFalse(covers(fh = -1.0))
    }

    // ---------------------------------------------------------------- sizes

    /** (The sizes are kept for the whole run: every file has a name of its own.) */
    private fun file(type: String) = File(tmp.root, "${UUID.randomUUID()}.$type")

    /** Asks for the size of [f], waits for the reading and asks again. */
    private fun sizeOf(f: File): Pair<Int, Int>? {
        val uri = Uri.fromFile(f)
        val first = Occlusion.Sizes.of(ctx, uri)
        for (t in Thread.getAllStackTraces().keys.filter { it.name == "videosize" }) { t.join(10_000); assertFalse("the reading ends", t.isAlive) }
        assertNull("never read while it is asked for", first)
        return Occlusion.Sizes.of(ctx, uri)
    }

    private fun video(w: String?, h: String?, turned: String?): Pair<Int, Int>? {
        val f = file("mp4").apply { writeText("film") }
        val keys = listOf(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH to w, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT to h, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION to turned)
        for ((k, v) in keys) if (v != null) ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(ctx, Uri.fromFile(f)), k, v)
        return sizeOf(f)
    }

    @Test fun aVideosSizeIsTheOneItIsShownIn() {
        assertEquals(1920 to 1080, video("1920", "1080", null))
        assertEquals(1920 to 1080, video("1920", "1080", "180"))
        assertEquals("a phone held upright", 1080 to 1920, video("1920", "1080", "90"))
        assertEquals(1080 to 1920, video("1920", "1080", "270"))
        assertEquals("a turn that is no number is none", 1920 to 1080, video("1920", "1080", "up"))
    }

    @Test fun aVideoWithoutAWholeSizeStaysUnknown() {
        assertNull(video(null, "1080", null))
        assertNull(video("1920", null, "90"))
        assertNull(video("0", "1080", null))
        assertNull(video("1920", "0", null))
        assertNull(video("wide", "1080", null))
    }

    @Test fun aPicturesSizeComesFromThePictureItself() {
        val png = file("png")
        png.outputStream().use { assertTrue(Bitmap.createBitmap(48, 20, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)) }
        assertEquals(48 to 20, sizeOf(png))
        val damaged = file("png").apply { writeText("no picture") }
        assertNull(sizeOf(damaged))
        // read once: not tried again at every frame
        png.copyTo(damaged, overwrite = true)
        assertNull(sizeOf(damaged))
    }
}
