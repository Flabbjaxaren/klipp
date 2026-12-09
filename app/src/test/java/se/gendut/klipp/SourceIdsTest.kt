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
}
