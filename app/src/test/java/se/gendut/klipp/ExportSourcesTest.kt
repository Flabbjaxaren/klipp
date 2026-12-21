package se.gendut.klipp

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ChannelLayout
import se.gendut.klipp.engine.ChannelLayouts
import se.gendut.klipp.engine.ExportSources
import se.gendut.klipp.engine.SourceChangedException
import se.gendut.klipp.engine.SourceIds
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * The final review's point 1: the export reads its own verified copies of the sources, so a source changed while the
 * file is made – also changed and changed back with its size and change time restored – can't reach it, during the
 * preparation (while it is copied) or the encoding (after).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportSourcesTest {
    private val c = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val u = Uri.parse("content://media/external/video/media/77")
    private val block = 1 shl 20
    private val a = ByteArray(3 * block + 123) { (it % 251).toByte() }
    private val b = ByteArray(a.size) { (it % 13).toByte() }
    /** What the source holds now – a reader sees the bytes as they are when it reaches them (a file written in place). */
    @Volatile private var content: ByteArray = a
    private var reads = 0

    private fun sha(x: ByteArray) = MessageDigest.getInstance("SHA-256").digest(x).joinToString("") { "%02x".format(it) }

    private inner class Live : InputStream() {
        var pos = 0
        override fun read(): Int = if (pos >= content.size) -1 else content[pos++].toInt() and 0xff
        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            val now = content
            if (pos >= now.size) return -1
            val n = minOf(len, now.size - pos, block)
            System.arraycopy(now, pos, buf, off, n); pos += n
            return n
        }
    }

    @Before fun setUp() {
        SourceIds.resetForTest(c.filesDir)
        SourceIds.cheapForTest = { 5000L to 1234L }      // the same size and change time throughout
        SourceIds.hashForTest = { sha(content) }
        ExportSources.openForTest = { reads++; Live() }
        ExportSources.freeForTest = { Long.MAX_VALUE }
        ExportSources.dir(c).deleteRecursively()
        // the accepted identity: A
        runBlocking { SourceIds.verified(c, listOf(u)) }
    }

    @After fun tearDown() {
        ExportSources.openForTest = null; ExportSources.afterBlockForTest = null; ExportSources.freeForTest = null
        SourceIds.resetForTest()
    }

    private fun freeze() = runBlocking { ExportSources.freeze(c, listOf(u), mapOf(u to SourceIds.gen(u)), "t") }

    @Test fun theExportReadsAVerifiedCopy() {
        val f = freeze()
        val copy = File(f.copies.getValue(u).path!!)
        assertArrayEquals(a, copy.readBytes())
        assertEquals(f.copies.getValue(u), f.uriOf { u }(1))
        assertEquals("copies are named as their source in messages", SourceIds.nameOf(u), SourceIds.nameOf(f.copies.getValue(u)))
        f.release()
        assertFalse("the job deletes its copies", copy.exists())
    }

    /** A → B → A while it is copied (size and time the same throughout): the mixed copy is never accepted. */
    @Test fun aChangeAndChangeBackWhileCopyingIsNeverAccepted() {
        // (once: B written after the first block is read, A put back after the second)
        var flips = 0
        ExportSources.afterBlockForTest = { _, blk -> if (flips < 2 && blk == flips) { content = if (flips == 0) b else a; flips++ } }
        val f = freeze()
        assertArrayEquals("the copy is all of A", a, File(f.copies.getValue(u).path!!).readBytes())
        assertEquals("no change recorded – the file is A again", 1, SourceIds.gen(u))
        assertTrue("read again before deciding", reads >= 3)
        f.release()
    }

    /** A → B while it is copied, B kept: not A (mixed) – stopped; the next export finds B, a new generation, and stops. */
    @Test fun aRealChangeWhileCopyingStops() {
        ExportSources.afterBlockForTest = { _, blk -> if (blk == 0) content = b }
        try { freeze(); fail("a mixed copy was accepted") } catch (e: ExportSources.Refused) { }
        assertEquals(1, SourceIds.gen(u))
        ExportSources.afterBlockForTest = null
        try { freeze(); fail("a changed source was exported") } catch (e: SourceChangedException) { }
        assertEquals("B read twice: a new generation", 2, SourceIds.gen(u))
        assertTrue("nothing of the job left", ExportSources.dir(c).listFiles().orEmpty().isEmpty())
    }

    /** A → B → A while the file is made (after the copy): the export reads the copy, untouched. */
    @Test fun aChangeAndChangeBackDuringTheEncodingDoesntReachIt() {
        val f = freeze()
        val copy = File(f.copies.getValue(u).path!!)
        content = b
        assertArrayEquals(a, copy.readBytes())
        content = a
        assertArrayEquals(a, copy.readBytes())
        f.release()
    }

    /** Also with a real file: replaced in place with the same size and its change time put back. */
    @Test fun aRealFileReplacedWithItsSizeAndTimeRestored() {
        ExportSources.openForTest = null
        SourceIds.cheapForTest = null; SourceIds.hashForTest = null
        val src = File.createTempFile("src", ".mp4").apply { writeBytes(a); setLastModified(1_700_000_000_000L) }
        val fu = Uri.fromFile(src)
        runBlocking { SourceIds.verified(c, listOf(fu)) }
        val f = runBlocking { ExportSources.freeze(c, listOf(fu), mapOf(fu to SourceIds.gen(fu)), "r") }
        src.writeBytes(b); src.setLastModified(1_700_000_000_000L)
        assertArrayEquals(a, File(f.copies.getValue(fu).path!!).readBytes())
        src.writeBytes(a); src.setLastModified(1_700_000_000_000L)
        f.release(); src.delete()
    }

    @Test fun noSpaceIsSaidBeforeCopying() {
        ExportSources.freeForTest = { 1000L }
        try { freeze(); fail() } catch (e: ExportSources.Refused) { assertTrue(e.message!!.contains("GB")) }
        assertEquals("nothing read", 0, reads)
        assertTrue(ExportSources.dir(c).listFiles().orEmpty().isEmpty())
    }

    @Test fun aCancelledCopyLeavesNothing() {
        runBlocking {
            ExportSources.afterBlockForTest = { _, blk -> if (blk == 1) throw kotlinx.coroutines.CancellationException("cancelled") }
            val r = runCatching { ExportSources.freeze(c, listOf(u), mapOf(u to 1), "x") }
            assertTrue(r.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        }
        assertTrue("the job's part deleted", ExportSources.dir(c).listFiles().orEmpty().isEmpty())
    }

    @Test fun klippsOwnFilesArentCopied() {
        val own = File(c.filesDir, "prores/x.mp4").apply { parentFile!!.mkdirs(); writeBytes(a) }
        val f = runBlocking { ExportSources.freeze(c, listOf(Uri.fromFile(own)), emptyMap(), "o") }
        assertTrue(f.copies.isEmpty())
        assertEquals("nothing read", 0, reads)
    }

    /** What was chosen for the source (its channel layout) holds for its copy. */
    @Test fun aCopyFollowsTheSourcesChannelLayout() {
        val f = freeze()
        val l = ChannelLayouts.decode("FL,FR,FC,LFE,BL,BR")
        if (l != null) {
            ChannelLayouts.setUsers(mapOf("$u#0" to ChannelLayout(l.speakers, ChannelLayout.Source.USER)))
            assertEquals(ChannelLayout.Source.USER, ChannelLayouts.of(f.copies.getValue(u), 0, 6)?.source)
            ChannelLayouts.setUsers(emptyMap())
        }
        f.release()
        assertNull("forgotten with the job", ExportSources.originalOf(f.copies.getValue(u)))
    }

    /**
     * Copies a job left when the app's process died (its job never deleted them) go when the app starts again; a job
     * still running in this process – the activity made again under a running export – keeps its files.
     */
    @Test fun leftoversOfADeadProcessGoButARunningJobsFilesStay() {
        val d = ExportSources.dir(c).apply { mkdirs() }
        val left = File(d, "0123456789abcdef-old.mp4").apply { writeBytes(a) }
        val part = File(d, "job7-0.part").apply { writeBytes(a) }
        assertEquals(2, ExportSources.sweep(c))
        assertFalse(left.exists()); assertFalse(part.exists())
        // a sweep while a job copies (the app's start on a recreated activity): its part and finished copies stay
        var seen: List<String> = emptyList()
        ExportSources.afterBlockForTest = { _, blk -> if (blk == 1) { ExportSources.sweep(c); seen = d.list().orEmpty().toList() } }
        val f = freeze()
        assertTrue("the running job's part stayed", seen.any { it.endsWith(".part") })
        ExportSources.afterBlockForTest = null
        val copy = File(f.copies.getValue(u).path!!)
        ExportSources.sweep(c)
        assertTrue("a running job's copy stays", copy.exists())
        f.release()
        assertFalse(copy.exists())
    }

    /** Two files alike to the byte and by name, with different channel layouts chosen: each keeps its own copy. */
    @Test fun twoFilesAlikeKeepACopyEach() {
        val v = Uri.parse("content://other/77")
        runBlocking { SourceIds.verified(c, listOf(v)) }
        val f = runBlocking { ExportSources.freeze(c, listOf(u, v), emptyMap(), "t") }
        val (cu, cv) = f.copies.getValue(u) to f.copies.getValue(v)
        assertTrue(cu != cv)
        assertEquals(u, ExportSources.originalOf(cu))
        assertEquals(v, ExportSources.originalOf(cv))
    }
}
