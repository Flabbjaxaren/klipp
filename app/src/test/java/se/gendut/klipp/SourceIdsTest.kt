package se.gendut.klipp

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.SourceIds
import java.io.File

/**
 * The alpha.15 review's F08: a source address is no promise of what it holds. A file replaced under the same address
 * (another length or size; or the same size and change time with other bytes; another frame rate or channels) gets a
 * new generation, and nothing made of the old file – proxies, reversed and rendered files, caches – is used for it,
 * in this run or after a restart. A job started on the old file never publishes as the new one's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SourceIdsTest {
    private val c = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val u = Uri.parse("content://media/external/video/media/41")
    /** What the fake source holds: (size, change time) and its bytes' hash; null = can't be read. */
    private var meta: Pair<Long, Long>? = 1000L to 5000L
    private var bytes: String? = "aaaa"

    private fun settle() { repeat(200) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); if (true) Thread.sleep(2) } }

    @Before fun fake() {
        SourceIds.resetForTest(c.filesDir)
        SourceIds.cheapForTest = { meta }
        SourceIds.hashForTest = { bytes }
    }
    @After fun clear() { SourceIds.resetForTest(); Reversals.clearForTest() }

    private fun full() { runBlocking { SourceIds.verified(c, listOf(u)) } }

    @Test fun anotherSizeOrTimeIsANewGenerationAtOnce() {
        full()
        assertEquals(1, SourceIds.gen(u))
        val before = SourceIds.tag(u)
        meta = 2000L to 5000L
        SourceIds.validate(c, listOf(u), full = false)
        assertEquals(2, SourceIds.gen(u))
        assertNotEquals(before, SourceIds.tag(u))
    }

    @Test fun theSameSizeAndTimeWithOtherBytesIsFoundByTheHash() {
        full()
        bytes = "bbbb"
        // the cheap signals say nothing
        SourceIds.validate(c, listOf(u), full = false)
        assertEquals(1, SourceIds.gen(u))
        // the content does
        full()
        assertEquals(2, SourceIds.gen(u))
        // and the same content again is the same generation
        full()
        assertEquals(2, SourceIds.gen(u))
    }

    /** A check begun the moment the last one is done reads the source again. */
    @Test fun aCheckRightAfterAnotherReadsTheSourceAgain() {
        repeat(2000) { i ->
            bytes = "content $i"
            full()
            assertEquals("content $i", SourceIds.record(u)?.sha256)
        }
    }

    @Test fun aSourceThatGoesAndComesBackKeepsItsGenerationIfItIsTheSame() {
        full()
        meta = null
        SourceIds.validate(c, listOf(u), full = false)
        assertEquals("unreadable: no evidence, nothing dropped", 1, SourceIds.gen(u))
        assertNull(runBlocking { SourceIds.verified(c, listOf(u)) })
        meta = 1000L to 5000L
        full()
        assertEquals("back the same", 1, SourceIds.gen(u))
        meta = 1000L to 9000L; bytes = "cccc"
        full()
        assertEquals("back changed", 2, SourceIds.gen(u))
    }

    @Test fun theGenerationsOutliveARestart() {
        full(); bytes = "bbbb"; full()
        assertEquals(2, SourceIds.gen(u))
        SourceIds.reloadForTest(c)
        assertEquals(2, SourceIds.gen(u))
        assertEquals("bbbb", SourceIds.record(u)?.sha256)
    }

    /** The export: its sources verified first, then checked again – a change in between is found. */
    @Test fun anExportFindsASourceThatChangedWhileItRan() {
        val gens = runBlocking { SourceIds.verified(c, listOf(u)) }!!
        assertTrue(runBlocking { SourceIds.changedSince(c, gens) }.isEmpty())
        bytes = "dddd"
        assertEquals(listOf(u), runBlocking { SourceIds.changedSince(c, gens) })
    }

    /** A proxy made of the old file is not the new file's (its key carries the generation). */
    @Test fun aProxyOfTheOldFileIsNotFoundForTheNewOne() {
        full()
        val f = File.createTempFile("proxy", ".mp4")
        Proxies.putReadyForTest(u, f, "1080-q")
        assertTrue(Proxies.hasProxy(u))
        bytes = "eeee"; full()
        assertFalse("the old file's proxy", Proxies.hasProxy(u))
        f.delete()
    }

    /** A reversed file made of the old file (a job started before the change) is never played for the new one. */
    @Test fun aReversedFileOfTheOldFileIsNotPlayed() {
        full()
        val clip = ClipSnap(1, 7, "a", 0.0, 4.0, 1.0, 1.0, null, reverse = true)
        val rev = File.createTempFile("rev", ".mp4")
        Reversals.putForTest(7, u.toString(), 0.5, 6.0, rev, null)
        assertNotEquals("played from its reversed file", clip.item, Reversals.rewrite(clip, false).item)
        bytes = "ffff"; full()
        assertSame("the old file's reversed file is not the new one's", clip.item, Reversals.rewrite(clip, false).item)
        rev.delete()
    }

    // ------------------------------------------------------------------ the final integration review (area 1)

    /** A probe that was reading when the file was replaced: its answer is the old file's – not kept. */
    @Test fun aProbeOfTheOldFileIsNotKept() {
        full()
        se.gendut.klipp.engine.MediaProbe.clearForTest()
        se.gendut.klipp.engine.MediaProbe.reader = { _, _ ->
            // the file is replaced while it is read
            bytes = "gggg"; full()
            se.gendut.klipp.engine.MediaProbe.Info(5.0, 0.0, 25.0)
        }
        se.gendut.klipp.engine.MediaProbe.probe(c, u)
        assertNull("not cached for the new file", se.gendut.klipp.engine.MediaProbe.cached(u))
        se.gendut.klipp.engine.MediaProbe.clearForTest()
    }

    /**
     * While an export runs, the sources' size and time are watched: a file changed – also one changed and changed back
     * (A → B → A), which a hash before and after can't see – moves its change time. Put back with its old time forced,
     * it can't be seen without copying the source: that is the limit the export states.
     */
    @Test fun theExportsWatchSeesAFileChangedAndChangedBack() {
        val w = se.gendut.klipp.engine.SourceWatch(c, listOf(u), periodMs = 60_000)
        assertNull(w.changed())
        meta = 1000L to 6000L      // B written
        meta = 1000L to 7000L      // A written back: another change time
        assertEquals(u, w.changed())
        w.stop()
        meta = 1000L to 5000L
        val forced = se.gendut.klipp.engine.SourceWatch(c, listOf(u), periodMs = 60_000)
        bytes = "hhhh"; bytes = "aaaa"  // changed and put back with the old time: not seen (the stated limit)
        assertNull(forced.changed())
        forced.stop()
    }

    /** On return to the app the content is hashed too, but a file hashed less than [minAgeMs] ago isn't read again. */
    @Test fun theReturnCheckHashesAtMostEveryTenMinutes() {
        var reads = 0
        SourceIds.hashForTest = { reads++; bytes }
        full(); assertEquals(1, reads)
        SourceIds.validate(c, listOf(u), full = true, minAgeMs = 10 * 60_000L); Thread.sleep(200)
        assertEquals("hashed a moment ago: not again", 1, reads)
        SourceIds.validate(c, listOf(u), full = true, minAgeMs = 0); Thread.sleep(200)
        assertEquals(2, reads)
    }

    /** The sound-timing verdict and stand-ins key by the content's generation too, not only size and time. */
    @Test fun theTimingVerdictFollowsTheGeneration() {
        full()
        val f = File.createTempFile("ident", ".mp4"); f.writeBytes(ByteArray(100))
        val fu = Uri.fromFile(f)
        SourceIds.cheapForTest = null
        SourceIds.hashForTest = { "x1" }
        runBlocking { SourceIds.verified(c, listOf(fu)) }
        val before = se.gendut.klipp.engine.AudioStreams.identity(c, fu)
        SourceIds.hashForTest = { "x2" }
        runBlocking { SourceIds.verified(c, listOf(fu)) }
        assertNotEquals("same size and time, other content", before, se.gendut.klipp.engine.AudioStreams.identity(c, fu))
        f.delete()
    }

    /**
     * A project's own stamps (area 2): its data was made of generation 1; the file was found changed (generation 2)
     * while another project was open, or just before the app died with this one unsaved – handled as changed when it is
     * opened. No record on this phone (a moved project): no evidence, the stamp goes. Another address: not this file.
     */
    @Test fun aProjectOpenedAfterAChangeElsewhereHandlesItAsChanged() {
        val stamps = HashMap<Long, Pair<String, Int>>()
        stamps[3L] = u.toString() to 1
        val uris = mapOf(3L to u)
        assertTrue(se.gendut.klipp.engine.SourceStamps.stale(uris, stamps) { 1 }.isEmpty())
        assertEquals(setOf(u), se.gendut.klipp.engine.SourceStamps.stale(uris, stamps) { 2 })
        // relinked to another address: the stamp says nothing about it
        val other = Uri.parse("content://media/external/video/media/99")
        assertTrue(se.gendut.klipp.engine.SourceStamps.stale(mapOf(3L to other), stamps) { 2 }.isEmpty())
        // linked in place of another file and stopped before the old one's data was dropped: that item's, not the file's
        val linked = hashMapOf(3L to (u.toString() to -1), 4L to (u.toString() to 1))
        val both = mapOf(3L to u, 4L to u)
        assertTrue(se.gendut.klipp.engine.SourceStamps.stale(both, linked) { 1 }.isEmpty())
        assertEquals(listOf(3L), se.gendut.klipp.engine.SourceStamps.replaced(both, linked))
        // no record on this phone: no evidence – the stamp goes, nothing is dropped
        assertTrue(se.gendut.klipp.engine.SourceStamps.stale(uris, stamps) { null }.isEmpty())
        assertNull(stamps[3L])
    }

    /**
     * A moment the file can't be read (a card, a grant away) is no evidence of a change: nothing gets a new generation,
     * the export's watch doesn't call it changed, and the check after the export says it couldn't be read – not changed.
     */
    @Test fun aReadErrorIsNoEvidenceOfAChange() {
        val gens = runBlocking { SourceIds.verified(c, listOf(u)) }!!
        val w = se.gendut.klipp.engine.SourceWatch(c, listOf(u), periodMs = 60_000)
        meta = null
        assertNull("the watch: no change", w.changed())
        assertEquals(u to true, runBlocking { SourceIds.afterExport(c, gens) })
        assertEquals("no new generation", 1, SourceIds.gen(u))
        meta = 1000L to 5000L
        assertNull(w.changed())
        assertNull(runBlocking { SourceIds.afterExport(c, gens) })
        bytes = "zzzz"
        assertEquals(u to false, runBlocking { SourceIds.afterExport(c, gens) })
        w.stop()
    }

    /**
     * A change told to the open project is "being dealt with" until the project says it is: an export ordered in that
     * moment stops (its snapshot may still hold the old file's words). A listener that fails doesn't leave it stuck.
     */
    @Test fun aChangeIsBeingDealtWithUntilTheProjectSaysSo() {
        full()
        val was = SourceIds.onProjectSource
        try {
            var told = 0
            SourceIds.onProjectSource = { told++ }
            bytes = "nnnn"; full()
            assertEquals(1, told)
            assertTrue(SourceIds.beingHandled(u))
            SourceIds.handled(u)
            assertFalse(SourceIds.beingHandled(u))
            SourceIds.onProjectSource = { throw IllegalStateException("x") }
            bytes = "oooo"; full()
            assertFalse("a failed listener isn't left pending", SourceIds.beingHandled(u))
        } finally { SourceIds.onProjectSource = was }
    }
}
