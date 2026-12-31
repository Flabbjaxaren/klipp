package se.gendut.klipp

import android.net.Uri
import java.io.IOException
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNotEquals
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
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
        Str.init(c)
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
        ExportSources.setNoRoomForTest(false)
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
        f.release()
    }

    private fun freezeJob(job: String, progress: (Int) -> Unit = {}) = runBlocking {
        ExportSources.freeze(c, listOf(u), mapOf(u to SourceIds.gen(u)), job, progress)
    }
    private fun assertClean(job: String) {
        assertEquals(emptyList<String>(), ExportSources.dir(c).list().orEmpty().toList())
        File(ExportSources.dir(c), "$job-probe").writeText("x")
        assertEquals("job prefix released", 1, ExportSources.sweep(c))
    }
    private fun refused(job: String) =
        assertThrows(ExportSources.Refused::class.java) { freezeJob(job) }

    @Test fun noSpacePreflightReleasesJob() {
        ExportSources.freeForTest = { 0L }
        try { refused("pre"); assertClean("pre") }
        finally { ExportSources.setNoRoomForTest(false) }
    }

    @Test fun unreadablePreflightReleasesJob() {
        SourceIds.cheapForTest = { null }
        refused("cheap"); assertClean("cheap")
    }

    @Test fun finalProgressFailureCleansUp() {
        SourceIds.cheapForTest = { a.size.toLong() to 1234L }
        var made = emptyList<File>()
        assertThrows(IllegalStateException::class.java) {
            freezeJob("prog") {
                // Only throw after the verified copy has been published.
                if (it == 100 && ExportSources.dir(c).listFiles()!!.any { f -> f.extension != "part" }) {
                    made = ExportSources.dir(c).listFiles()!!.toList()
                    error("ui")
                }
            }
        }
        assertEquals(1, made.size)
        assertNull(ExportSources.originalOf(Uri.fromFile(made[0])))
        assertClean("prog")
    }

    @Test fun overlappingJobsOwnTheirFiles() {
        val x = freezeJob("o1"); val y = freezeJob("o2")
        val yf = File(y.copies.getValue(u).path!!)
        assertNotEquals(x.copies[u], y.copies[u])
        x.release()
        assertArrayEquals(a, yf.readBytes())
        assertEquals(u, ExportSources.originalOf(y.copies.getValue(u)))
        val z = freezeJob("o3")
        assertEquals(x.copies[u], z.copies[u])
        x.release()
        assertTrue(File(z.copies.getValue(u).path!!).exists())
        assertEquals(u, ExportSources.originalOf(z.copies.getValue(u)))
        y.release(); z.release()
    }

    @Test fun persistentIoErrorIsRefused() {
        ExportSources.openForTest = { object : InputStream() {
            override fun read(): Int = throw IOException("EIO")
        } }
        refused("eio"); assertClean("eio")
    }

    @Test fun transientIoErrorIsRetried() {
        var opens = 0
        ExportSources.openForTest = {
            if (++opens == 1) object : InputStream() {
                override fun read(): Int = throw IOException("EIO")
            } else Live()
        }
        val f = freezeJob("retry")
        assertEquals(3, opens)
        f.release(); assertClean("retry")
    }

    @Test fun enospcIsSaidAndCleanedUp() {
        ExportSources.afterBlockForTest = { _, _ -> throw IOException("write failed: ENOSPC") }
        assertEquals(Str.t(R.string.export_sources_no_space_during, SourceIds.nameOf(u)), refused("full").message)
        assertClean("full")
    }

    @Test fun cancellationDuringVerificationCleansUp() {
        var opens = 0
        lateinit var job: Job
        ExportSources.openForTest = {
            if (++opens == 1) "other".byteInputStream() else object : InputStream() {
                override fun read(): Int = error("unexpected byte read")
                override fun read(b: ByteArray, off: Int, len: Int): Int { job.cancel(); b[off] = 1; return 1 }
            }
        }
        runBlocking {
            job = launch {
                ExportSources.freeze(c, listOf(u), mapOf(u to SourceIds.gen(u)), "cancel")
            }
            job.join()
        }
        assertTrue(job.isCancelled)
        assertEquals(2, opens)
        assertClean("cancel")
    }

    @Test fun unreadableSourceWithoutAnAcceptedHashIsRefused() {
        val unknown = Uri.parse("content://other/88")
        assertNull(SourceIds.record(unknown))
        ExportSources.openForTest = { object : InputStream() {
            override fun read(): Int = throw IOException("EIO")
        } }
        val failure = assertThrows(ExportSources.Refused::class.java) {
            runBlocking { ExportSources.freeze(c, listOf(unknown), emptyMap(), "unknown") }
        }
        assertEquals(Str.t(R.string.playback_source_unreadable, SourceIds.nameOf(unknown)), failure.message)
        assertClean("unknown")
    }

    @Test fun changedSourceIsRefusedDespiteExtraRead() {
        val extra = Uri.parse("content://test/extra")
        runBlocking { SourceIds.verified(c, listOf(extra)) }
        val known = mapOf(u to SourceIds.gen(u))

        content = content + 1.toByte()
        val changed = SourceIds.accept(c, u, sha(content))
        assertNotEquals(known[u], changed)
        // The extra read was never part of the project snapshot.
        val extraGen = SourceIds.accept(c, extra, sha(content))

        // Copy the extra read first to exercise cleanup on rejection.
        val reads = listOf(extra, u)
        val expected = ExportSources.expectedGenerations(known, reads)
        assertEquals(mapOf(extra to extraGen, u to known.getValue(u)), expected)

        val error = runCatching {
            runBlocking { ExportSources.freeze(c, reads, expected, "changed") }
        }.exceptionOrNull()

        assertTrue(error is SourceChangedException)
        assertTrue(ExportSources.dir(c).listFiles().orEmpty().isEmpty())
    }

    private fun swapAt(at: Int) = runCatching {
        var gets = 0
        val base = mapOf(u to SourceIds.gen(u))
        val known = object : Map<Uri, Int> by base {
            override fun get(key: Uri): Int? {
                if (++gets == at) { content = b; SourceIds.accept(c, u, sha(b)) }
                return base[key]
            }
        }
        runBlocking { ExportSources.freeze(c, listOf(u), known, "t") }
    }
    private fun bytes(f: ExportSources.Frozen, x: Uri = u) = File(f.copies[x]!!.path!!).readBytes()

    // A change between generation lookup and hash lookup must never make the new bytes eligible.
    @Test fun snapshotNeverUsesNewBytesUnderAnOldGeneration() {
        swapAt(2).onSuccess {
            try { assertArrayEquals(a, bytes(it)) } finally { it.release() }
        }.onFailure { assertTrue(it is SourceChangedException) }
    }

    @Test fun changedBeforeIdentityLookupStopsCopy() {
        assertTrue(swapAt(1).exceptionOrNull() is SourceChangedException)
        assertClean("t")
    }

    private val u2 = Uri.parse("content://test/new")

    @Test fun firstCopyEstablishesAnIdentityFromTwoMatchingReads() {
        val f = runBlocking { ExportSources.freeze(c, listOf(u2), mapOf(u2 to 1), "t") }
        try {
            assertEquals(2, reads)
            assertArrayEquals(a, bytes(f, u2))
            assertEquals(sha(a), SourceIds.record(u2)?.sha256)
        } finally { f.release() }
    }

    @Test fun unstableRetryAfterMatchingVerificationIsRefused() {
        var n = 0
        ExportSources.openForTest = { content = when (++n) { 1 -> b; 2 -> a; else -> "third".toByteArray() }; Live() }
        val failure = refused("unstable")
        assertEquals(3, n)
        assertEquals(Str.t(R.string.export_sources_unstable, SourceIds.nameOf(u)), failure.message)
        assertClean("unstable")
    }

    @Test fun unknownTotalStillReportsCompletion() {
        SourceIds.cheapForTest = { 0L to 1234L }
        val progress = mutableListOf<Int>()
        val f = freezeJob("zero") { progress.add(it) }
        try {
            assertEquals(100, progress.last())
            assertEquals(0, progress.first())
            assertArrayEquals(a, bytes(f))
        } finally { f.release() }
    }

    // The source is replaced and accepted after the Record was read, as the first copy opens it.
    @Test fun replacementAcceptedAfterRecordReadStopsExport() {
        val expected = SourceIds.gen(u)
        // Precondition: without an accepted hash for a, this would test first-time identification instead.
        assertEquals(sha(a), SourceIds.record(u)?.sha256)

        var opens = 0
        ExportSources.openForTest = {
            if (++opens == 1) {
                content = b
                SourceIds.accept(c, u, sha(b))
            }
            Live()
        }

        val error = runCatching {
            runBlocking { ExportSources.freeze(c, listOf(u), mapOf(u to expected), "t") }
        }.exceptionOrNull()

        assertTrue("$error", error is SourceChangedException)
        assertEquals(2, opens)                              // copy + verification read
        assertNotEquals(expected, SourceIds.gen(u))         // the replacement got a new generation
        assertEquals(sha(b), SourceIds.record(u)?.sha256)
        assertClean("t")
    }

    @Test fun preflightUsesOneObservationPerDistinctExternalSource() {
        val probes = mutableListOf<Uri>()
        SourceIds.cheapForTest = { probes += it; a.size.toLong() to 1234L }
        ExportSources.freeForTest = { ExportSources.MARGIN_BYTES + a.size }
        val own = Uri.fromFile(File(c.filesDir, "local.mp4"))
        val f = runBlocking { ExportSources.freeze(c, listOf(u, own, u), mapOf(u to SourceIds.gen(u)), "one") }
        try {
            assertEquals(listOf(u), probes)
            assertFalse(ExportSources.noRoom)
            assertEquals(setOf(u), f.copies.keys)
            assertArrayEquals(a, bytes(f))
        } finally { f.release() }
    }

    @Test fun preflightMissingFirstObservationIsNotAnEmptySource() {
        var probes = 0
        SourceIds.cheapForTest = { if (++probes == 1) null else a.size.toLong() to 1234L }
        ExportSources.freeForTest = { ExportSources.MARGIN_BYTES }
        val e = assertThrows(ExportSources.Refused::class.java) { freezeJob("missing").release() }
        assertEquals(Str.t(R.string.playback_source_unreadable, SourceIds.nameOf(u)), e.message)
        assertEquals(1, probes)
        assertEquals(0, reads)
        assertClean("missing")
    }

    @Test fun preflightRequiresTheEntireMarginEvenForHugeLengths() {
        for (size in listOf(a.size.toLong(), Long.MAX_VALUE)) {
            SourceIds.cheapForTest = { size to 1L }
            ExportSources.freeForTest = { if (size == Long.MAX_VALUE) Long.MAX_VALUE else ExportSources.MARGIN_BYTES + size - 1 }
            assertThrows(ExportSources.Refused::class.java) { freezeJob("full").release() }
            assertTrue(ExportSources.noRoom)
            assertEquals(0, reads)
            assertClean("full")
        }
    }

    @Test fun preflightCannotWrapTheSumOfTwoLengths() {
        SourceIds.cheapForTest = { (Long.MAX_VALUE / 2 + 5) to 1L }
        ExportSources.freeForTest = { 1L shl 40 }
        assertThrows(ExportSources.Refused::class.java) {
            runBlocking { ExportSources.freeze(c, listOf(u, u2), emptyMap(), "sum").release() }
        }
        assertTrue(ExportSources.noRoom)
        assertEquals(0, reads)
        assertClean("sum")
    }

    @Test fun preflightUnknownLengthDiskFullCleansThePreviousCopyToo() {
        SourceIds.cheapForTest = { -1L to 1L }
        ExportSources.freeForTest = { ExportSources.MARGIN_BYTES }
        var previous: File? = null
        ExportSources.openForTest = { uri ->
            if (uri == u) Live() else {
                previous = ExportSources.dir(c).listFiles()!!.single()
                assertEquals(u, ExportSources.originalOf(Uri.fromFile(previous!!)))
                object : InputStream() { override fun read(): Int = throw IOException("ENOSPC") }
            }
        }
        val e = assertThrows(ExportSources.Refused::class.java) {
            runBlocking { ExportSources.freeze(c, listOf(u, u2), emptyMap(), "unknown").release() }
        }
        assertEquals(Str.t(R.string.export_sources_no_space_during, SourceIds.nameOf(u2)), e.message)
        assertNull(ExportSources.originalOf(Uri.fromFile(previous!!)))
        assertClean("unknown")
    }

    @Test fun preflightLostPartialFileCannotBecomeAnAlias() {
        val part = File(ExportSources.dir(c), "lost-0.part")
        ExportSources.afterBlockForTest = { _, _ -> if (part.exists()) assertTrue(part.delete()) }
        val e = refused("lost")
        assertEquals(Str.t(R.string.export_sources_unreadable_copy, SourceIds.nameOf(u)), e.message)
        assertClean("lost")
    }

    @Test fun preflightCollisionWithLiveWriterDoesNotRemoveItsPart() {
        var tried = false
        ExportSources.afterBlockForTest = { _, _ ->
            if (!tried) {
                tried = true
                assertThrows(IllegalStateException::class.java) { freezeJob("same").release() }
                assertTrue(File(ExportSources.dir(c), "same-0.part").isFile)
            }
        }
        val f = freezeJob("same")
        try {
            assertTrue(tried)
            assertArrayEquals(a, bytes(f))
        } finally { f.release() }
        assertClean("same")
    }

    @Test fun preflightExistingFileAndReservedAliasAreNeverReplaced() {
        val d = ExportSources.dir(c)
        val stem = sha(a).take(16)
        val taken = File(d, "$stem-77")
        val reserved = Uri.fromFile(File(d, "$stem-1-77"))
        ExportSources.afterBlockForTest = { _, _ ->
            if (!taken.exists()) {
                taken.writeText("other job")
                ExportSources.aliasForTest(reserved, u2)
            }
        }
        try {
            val f = freezeJob("safe")
            try {
                assertEquals(Uri.fromFile(File(d, "$stem-2-77")), f.copies.getValue(u))
                assertArrayEquals(a, bytes(f))
            } finally { f.release() }
            assertEquals("other job", taken.readText())
            assertEquals(u2, ExportSources.originalOf(reserved))
        } finally {
            ExportSources.aliasForTest(reserved, null)
            taken.delete()
        }
    }

    @Test fun preflightMissingInputOnEitherReadLeavesNoCopy() {
        val missing = Uri.fromFile(File(c.filesDir.parentFile!!.parentFile, "absent-source.mp4"))
        assertFalse(ExportSources.appOwned(c, missing))
        for (first in listOf(true, false)) {
            var attempts = 0
            ExportSources.openForTest = { if (++attempts == 1 && !first) Live() else null }
            val e = assertThrows(ExportSources.Refused::class.java) {
                runBlocking { ExportSources.freeze(c, listOf(missing), emptyMap(), "absent").release() }
            }
            assertEquals(Str.t(R.string.playback_source_unreadable, SourceIds.nameOf(missing)), e.message)
            assertEquals(2, attempts)
            assertClean("absent")
        }
    }

    @Test fun preflightOpaqueFileAndMalformedPathsAreNotAppOwned() {
        assertFalse(ExportSources.appOwned(c, Uri.parse("file:opaque")))
        assertFalse(ExportSources.appOwned(c, Uri.parse("file:///bad%00path")))
        assertFalse(ExportSources.appOwned(c, Uri.fromFile(File(c.dataDir.parentFile, c.dataDir.name + "-other/foo"))))
    }
}
