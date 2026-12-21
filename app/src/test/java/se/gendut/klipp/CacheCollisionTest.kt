package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.Peaks
import se.gendut.klipp.engine.ScrubFrames
import java.io.File

/**
 * The waveform, scrub frame and MotionCam develop caches named their files by the source address's String.hashCode (and
 * length). "content://media/Aa/clip.mp4" and "content://media/BB/clip.mp4" share both (27, 0xbc050836): the second
 * source got the first one's waveform, frames or develop. The names are a SHA-256 now, each cache checks whose its file
 * is, and old-named files are never accepted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class CacheCollisionTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val a = "content://media/Aa/clip.mp4"
    private val b = "content://media/BB/clip.mp4"

    @Test fun thePairCollidesUnderTheOldName() {
        assertEquals(a.length, b.length)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test fun peaksGiveTheCollidingPairFilesOfTheirOwn() {
        assertNotEquals(Peaks.fileName(a), Peaks.fileName(b))
        val peaks = ByteArray(32) { (it * 7).toByte() }
        // a file holds its key: read as another key's it is a miss
        assertTrue(Peaks.unpack(a, Peaks.pack(a, peaks))!!.contentEquals(peaks))
        assertNull(Peaks.unpack(b, Peaks.pack(a, peaks)))
        assertNull(Peaks.unpack(a, ByteArray(3)))
    }

    @Test fun peaksIgnoreAnOldNamedFileAndAnotherKeysFile() {
        val dir = File(ctx.cacheDir, "peaks").apply { mkdirs() }
        // A's waveform under the old name, which B's address shared
        val legacy = File(dir, a.hashCode().toUInt().toString(16) + "_" + a.length + "_v2.pk")
        legacy.writeBytes(ByteArray(64) { 200.toByte() })
        // and A's waveform (with its key) put under B's own name
        File(dir, Peaks.fileName(b)).writeBytes(Peaks.pack(a, ByteArray(64) { 100.toByte() }))
        // neither is B's: B is decoded (a missing content address has no audio → null), not shown A's waveform
        assertNull(Peaks.loadLevels(ctx, Uri.parse(b)))
        // and A doesn't read the old-named file either (it can't be told whose it is)
        assertNull(Peaks.loadLevels(ctx, Uri.parse(a)))
    }

    @Test fun scrubFramesGiveTheCollidingPairFoldersOfTheirOwnAndRejectAForeignFolder() {
        assertNotEquals(ScrubFrames.dirName(a), ScrubFrames.dirName(b))
        val root = File(ctx.cacheDir, "scrub-test").apply { deleteRecursively(); mkdirs() }
        ScrubFrames.useRoot(root)
        // A's finished frames in B's folder: the folder says it is A's
        val foreign = File(root, ScrubFrames.dirName(b)).apply { mkdirs() }
        File(foreign, "0.jpg").writeBytes(ByteArray(8)); File(foreign, "klar").createNewFile(); File(foreign, "key").writeText(a)
        // and a finished folder named the old way (both A's and B's name)
        val legacy = File(root, Integer.toHexString(a.hashCode()) + "_" + a.length).apply { mkdirs() }
        File(legacy, "0.jpg").writeBytes(ByteArray(8)); File(legacy, "klar").createNewFile()
        ScrubFrames.sweep()
        assertTrue(ScrubFrames.indexOf(b).isEmpty())
        assertFalse(ScrubFrames.isDone(b))
        assertNull(ScrubFrames.nearestTime(Uri.parse(b), 0.0))
        assertTrue(ScrubFrames.indexOf(a).isEmpty())
        assertFalse(ScrubFrames.isDone(a))
        assertFalse(legacy.exists())
        // a folder that is the key's own is read as before
        val own = "content://media/own/clip.mp4"
        File(root, ScrubFrames.dirName(own)).apply { mkdirs(); File(this, "500.jpg").writeBytes(ByteArray(8)); File(this, "klar").createNewFile(); File(this, "key").writeText(own) }
        assertEquals(setOf(500L), ScrubFrames.indexOf(own).keys)
        assertTrue(ScrubFrames.isDone(own))
    }

    /** What the build keeps, the scrub finds: the lookup asked by the address alone, without the generation, and found nothing. */
    @Test fun theScrubFindsTheFramesTheBuildKept() {
        val root = File(ctx.cacheDir, "scrub-find").apply { deleteRecursively(); mkdirs() }
        ScrubFrames.useRoot(root)
        val media = Uri.parse("content://media/found/clip.mp4")
        val key = ScrubFrames.keyOf(media)
        File(root, ScrubFrames.dirName(key)).apply {
            mkdirs(); File(this, "key").writeText(key); File(this, "klar").createNewFile()
            val b = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888)
            File(this, "500.jpg").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        }
        ScrubFrames.indexOf(key)
        assertEquals(0.5, ScrubFrames.nearestTime(media, 0.55)!!, 1e-9)
        assertEquals(0.5, ScrubFrames.peek(media, 0.55, read = true)!!.first, 1e-9)
    }

    @Test fun motionCamDevelopsOfTheCollidingPairAreFilesOfTheirOwn() {
        val ma = Uri.parse("content://media/Aa/clip.mcraw")
        val mb = Uri.parse("content://media/BB/clip.mcraw")
        val fa = McrawStore.fileFor(ctx, ma, "clip.mcraw", 800)
        val fb = McrawStore.fileFor(ctx, mb, "clip.mcraw", 800)
        assertNotEquals(fa.name, fb.name)
        // a develop the index says is A's is not B's, even under B's name
        fb.writeBytes(ByteArray(16))
        McrawStore.notePlaceholder(ctx, Uri.fromFile(fb), ma, "clip.mcraw", 800, "slog3")
        assertFalse(McrawStore.reusable(ctx, fb, mb))
        assertTrue(McrawStore.reusable(ctx, fb, ma))
        val r = McrawStore.develop(ctx, mb, "clip.mcraw", 800) {}
        assertNull(r.uri)
        assertEquals(Str.t(R.string.mcraw_name_taken, fb.name), r.summary)
        assertTrue(fb.exists() && fb.length() == 16L)
        fb.delete()
    }

    @Test fun anOldNamedMotionCamDevelopIsNeverReused() {
        val ma = Uri.parse("content://media/Aa/take.mcraw")
        val mb = Uri.parse("content://media/BB/take.mcraw")
        // A's develop made under the old name (shared by B's)
        val key = ma.toString() + "|ei800"
        val legacy = File(McrawStore.dir(ctx), "take_ei800_" + key.hashCode().toUInt().toString(16) + ".mp4")
        legacy.writeBytes(ByteArray(16))
        McrawStore.notePlaceholder(ctx, Uri.fromFile(legacy), ma, "take.mcraw", 800, "slog3")
        // not even A is handed it now (F08): it carries no generation of its source, so nothing says it was made of the
        // file A holds today – it is developed again (no RAW library in a test → no file), never reused
        assertNotEquals(Uri.fromFile(legacy), McrawStore.develop(ctx, ma, "take.mcraw", 800) {}.uri)
        // B isn't handed it: B is developed (no RAW library in a test → no file), never A's
        assertNotEquals(Uri.fromFile(legacy), McrawStore.develop(ctx, mb, "take.mcraw", 800) {}.uri)
        legacy.delete()
    }
}
