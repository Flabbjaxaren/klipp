package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.MediaRefs
import se.gendut.klipp.engine.OwnSounds
import se.gendut.klipp.engine.OwnSounds.Problem
import se.gendut.klipp.engine.SoundFx
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * F0443: the user's own sounds. A zip becomes a pack, single files gather in one; nothing in an archive decides where
 * anything is written, nothing there is written over, a failed import leaves nothing, and a sound a project uses stays.
 * (Decoding is the phone's: here a "decoder" copies the WAV, and refuses one holding "bad".)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnSoundsTest {
    /** Hands out the files in [dir], by name, as a file picker does. */
    class FilesProvider : ContentProvider() {
        companion object { lateinit var dir: File }
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf<Any>(uri.lastPathSegment!!)) }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(File(dir, uri.lastPathSegment!!), ParcelFileDescriptor.MODE_READ_ONLY)
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    private val ctx = RuntimeEnvironment.getApplication()
    private val sfx = SoundFx.dir(ctx)
    private val limits = OwnSounds.Limits(reserve = 0)
    private val decoder = OwnSounds.Decoder { src, out, room ->
        room()
        if ("bad" in src.readText(Charsets.ISO_8859_1)) error("can't be decoded")
        src.copyTo(out)
    }

    @Before fun setUp() {
        sfx.deleteRecursively()
        FilesProvider.dir = File(ctx.cacheDir, "picked").apply { deleteRecursively(); mkdirs() }
        Robolectric.setupContentProvider(FilesProvider::class.java, "klipp.test.sounds")
    }

    private fun wav(fill: Int = 1, frames: Int = 4_800) = SoundFx.wavHeader(frames * 2L, 48_000, 1) + ByteArray(frames * 2) { fill.toByte() }

    private fun picked(name: String, bytes: ByteArray): Uri {
        File(FilesProvider.dir, name).writeBytes(bytes)
        return Uri.Builder().scheme("content").authority("klipp.test.sounds").appendPath(name).build()
    }

    private fun zip(name: String, vararg entries: Pair<String, ByteArray>, names: Charset = Charsets.UTF_8): Uri {
        val f = File(ctx.cacheDir, "made.zip")
        ZipOutputStream(f.outputStream(), names).use { z -> for ((n, b) in entries) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
        return picked(name, f.readBytes())
    }

    private fun take(vararg uris: Uri, limits: OwnSounds.Limits = this.limits, decoder: OwnSounds.Decoder = this.decoder) =
        runBlocking { OwnSounds.importAll(ctx, uris.toList(), limits, decoder) }

    private fun nothingLeft() = assertEquals("no part of it is left", emptyList<String>(), sfx.list().orEmpty().toList())

    @Test fun aZipBecomesAPackThatIsReadBackFromTheAppsOwnFiles() {
        val uri = zip("Forest.zip", "Birds/Koltrast å.wav" to wav(), "wind.WAV" to wav(), "license.txt" to "hi".toByteArray(),
            "old.aiff" to wav(), "__MACOSX/._wind.wav" to wav(), "cover.jpg" to ByteArray(9))
        val r = take(uri)
        assertEquals(2, r.added); assertEquals("the AIFF is said, the text and the picture aren't", 1, r.skipped); assertNull(r.problem)
        // the picked file is gone: the sounds are Klipp's own copies
        FilesProvider.dir.deleteRecursively()
        val p = OwnSounds.packs(ctx).single()
        assertEquals("Forest", p.name); assertEquals(r.pack, p.id)
        assertEquals(listOf("Koltrast å", "wind"), p.sounds.map { it.name })
        assertEquals("its folder in the zip", "Birds", p.sounds[0].author)
        assertEquals(0.1, p.sounds[0].seconds, 1e-9)
        assertTrue(p.sounds.all { it.file.isFile && it.file.parentFile!!.parentFile == sfx })
        assertEquals(listOf("Koltrast å"), OwnSounds.find(listOf(p), "KOL birds").map { it.name })
        assertEquals("by the pack's name", 2, OwnSounds.find(listOf(p), "forest").size)
        assertEquals(emptyList<Any>(), OwnSounds.find(listOf(p), "door"))
    }

    @Test fun namesInAZipNeverBecomePaths() {
        val before = ctx.filesDir.walk().toSet()
        // (Android refuses such a zip outright; a phone that doesn't must still write nothing outside the pack)
        val r = take(zip("evil.zip", "../../escaped.wav" to wav(), "/etc/abs.wav" to wav(), "..\\win.wav" to wav(), "a\u202Eb\u0007.wav" to wav()))
        val new = ctx.filesDir.walk().toSet() - before - sfx
        if (r.pack == null) { assertEquals(emptySet<File>(), new); return }
        val dir = File(sfx, r.pack!!)
        assertTrue("all in the pack's folder: $new", new.all { it == dir || it.parentFile == dir })
        assertEquals(listOf("ab", "abs", "escaped", "win"), OwnSounds.packs(ctx).single().sounds.map { it.name })
    }

    @Test fun theSameNamesStayApart() {
        val r = take(zip("Doors.zip", "a/door.wav" to wav(1), "b/Door.wav" to wav(2), "b/dö.wav" to wav(3), "b/dä.wav" to wav(4)))
        assertEquals(4, r.added)
        val first = OwnSounds.packs(ctx).single()
        assertEquals("four files with a sound each", 4, first.sounds.map { it.file.readBytes().last() }.toSet().size)
        // the same zip again: a pack beside the first, which isn't touched
        take(zip("Doors.zip", "door.wav" to wav(9)))
        val packs = OwnSounds.packs(ctx)
        assertEquals(setOf("Doors", "Doors 2"), packs.map { it.name }.toSet())
        assertEquals(first.sounds, packs.first { it.id == first.id }.sounds)
    }

    @Test fun singleFilesGatherWithoutWritingOver() {
        take(picked("boom.wav", wav(1)), picked("notes.wav", "just text".toByteArray()))
            .let { assertEquals(1, it.added); assertEquals("what a file is isn't its name", 1, it.skipped); assertEquals(OwnSounds.LOOSE, it.pack) }
        val old = OwnSounds.packs(ctx).single().sounds.single().file
        val bytes = old.readBytes()
        take(picked("boom.wav", wav(2)))
        val p = OwnSounds.packs(ctx).single()
        assertNull(p.name)
        assertEquals(listOf("boom", "boom"), p.sounds.map { it.name })
        assertArrayEquals("a project may link the first", bytes, old.readBytes())
    }

    @Test fun aSoundThatCantBeDecodedIsPassedOver() {
        val r = take(zip("Mix.zip", "good.wav" to wav(), "broken.wav" to wav() + "bad".toByteArray(), "fake.mp3" to "text".toByteArray()))
        assertEquals(1, r.added); assertEquals(2, r.skipped)
        val dir = File(sfx, r.pack!!)
        assertEquals(setOf("good.wav", "good.json", ".pack.json"), dir.list()!!.toSet())
    }

    @Test fun badArchivesLeaveNothing() {
        assertEquals(Problem.NO_SOUNDS, take(zip("text.zip", "a.txt" to ByteArray(3))).problem)
        nothingLeft()
        zip("whole.zip", "a.wav" to wav(), "b.wav" to ByteArray(200_000) { (it * 31 xor (it shr 3)).toByte() })
        val whole = File(FilesProvider.dir, "whole.zip").readBytes()
        assertEquals("cut short", Problem.UNREADABLE, take(picked("cut.zip", whole.copyOf(whole.size / 2))).problem)
        nothingLeft()
        val two = zip("two.zip", "a.wav" to wav(), "b.wav" to wav(frames = 100_000))
        assertEquals("unpacked size, as counted", Problem.TOO_LARGE, take(two, limits = limits.copy(maxZipBytes = 50_000)).problem)
        assertEquals("sounds", Problem.TOO_LARGE, take(two, limits = limits.copy(maxSounds = 1)).problem)
        assertEquals("entries", Problem.TOO_LARGE, take(two, limits = limits.copy(maxEntries = 1)).problem)
        assertEquals("as WAV", Problem.TOO_LARGE, take(two, limits = limits.copy(maxDecodedBytes = 50_000)).problem)
        assertEquals("a full phone", Problem.NO_SPACE, take(two, limits = limits.copy(reserve = Long.MAX_VALUE)).problem)
        nothingLeft()
        // one file too large: the others come
        take(two, limits = limits.copy(maxFileBytes = 50_000)).let { assertEquals(1, it.added); assertEquals(1, it.skipped) }
    }

    @Test fun aCancelledImportLeavesNothing() {
        var n = 0
        val stops = OwnSounds.Decoder { src, out, _ -> if (++n == 2) throw CancellationException("stop") else src.copyTo(out) }
        val r = runCatching { take(zip("a.zip", "1.wav" to wav(), "2.wav" to wav()), decoder = stops) }
        assertTrue(r.exceptionOrNull() is CancellationException)
        nothingLeft()
        // and what the app died in goes with the next import
        File(sfx, ".import-x").apply { mkdirs(); File(this, "half.wav").writeBytes(wav()) }
        assertEquals(emptyList<Any>(), OwnSounds.packs(ctx))
        take(picked("b.wav", wav()))
        assertEquals(listOf(OwnSounds.LOOSE), sfx.list()!!.toList())
    }

    /** Windows writes å in a zip as an old DOS character, without saying so. */
    @Test fun aZipWithOldNamesIsRead() {
        val r = take(zip("Gammal.zip", "gå.wav" to wav(), names = Charset.forName("IBM437")))
        assertEquals(1, r.added)
        assertEquals("gå", OwnSounds.packs(ctx).single().sounds.single().name)
    }

    @Test fun removingKeepsWhatProjectsUse() {
        val id = take(zip("Doors.zip", "door.wav" to wav(1), "bell.wav" to wav(2))).pack!!
        val door = OwnSounds.packs(ctx).single().sounds.first { it.name == "door" }
        val unknown = runBlocking { OwnSounds.remove(ctx, id) { MediaRefs.Inventory.UNKNOWN } }
        assertFalse("not every project could be read", unknown.checked)
        assertEquals(2, OwnSounds.packs(ctx).single().sounds.size)
        val used = MediaRefs.Inventory.of(setOf(Uri.fromFile(door.file).toString()))
        assertEquals(1, runBlocking { OwnSounds.remove(ctx, id) { used } }.kept)
        val p = OwnSounds.packs(ctx).single()
        assertEquals("still found, under the pack's name", "Doors", p.name)
        assertEquals(listOf(door), p.sounds)
        runBlocking { OwnSounds.remove(ctx, id) { MediaRefs.Inventory.of(emptySet()) } }
        nothingLeft()
    }

    @Test fun removingTakesOnlyTheSoundsThatWereShown() {
        val id = take(zip("Doors.zip", "door.wav" to wav(1), "bell.wav" to wav(2))).pack!!
        val sounds = OwnSounds.packs(ctx).single().sounds
        val shown = setOf(sounds.first { it.name == "door" }.file)
        val r = runBlocking { OwnSounds.remove(ctx, id, shown) { MediaRefs.Inventory.of(emptySet()) } }
        assertEquals("not said to be in use", 0, r.kept)
        val p = OwnSounds.packs(ctx).single()
        assertEquals(listOf("bell"), p.sounds.map { it.name })
        assertEquals("Doors", p.name)
    }

    @Test fun onlyOwnPacksCanBeRemoved() {
        val other = File(sfx, SoundFx.PACKS.first().id).apply { mkdirs(); File(this, "a.wav").writeBytes(wav()) }
        for (id in listOf(other.name, "own-/../${other.name}"))
            assertTrue(id, runCatching { runBlocking { OwnSounds.remove(ctx, id) { MediaRefs.Inventory.of(emptySet()) } } }.isFailure)
        assertTrue(File(other, "a.wav").isFile)
    }
}
