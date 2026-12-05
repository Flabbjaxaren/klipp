package se.gendut.klipp

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import se.gendut.klipp.engine.SaveFaults
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The test build's save faults: each armed point hits once; outside the test build nothing is ever armed. */
class SaveFaultsTest {
    @After fun tearDown() { SaveFaults.clear(); SaveFaults.enabled = BuildConfig.TEST_HOOKS }

    @Test fun anArmedPointHitsOnce() {
        SaveFaults.enabled = true
        SaveFaults.arm(SaveFaults.At.SIDE_FILE)
        SaveFaults.failIf(SaveFaults.At.PROJECT_FILE)
        try { SaveFaults.failIf(SaveFaults.At.SIDE_FILE); fail("no fault") } catch (e: IOException) { assertTrue(e.message!!.contains("No space left")) }
        SaveFaults.failIf(SaveFaults.At.SIDE_FILE)
        assertTrue(SaveFaults.armed().isEmpty())
    }

    @Test fun aPackageWriteFailsAfter64KbWithThoseBytesWritten() {
        SaveFaults.enabled = true
        SaveFaults.arm(SaveFaults.At.PACKAGE_WRITE)
        val sink = ByteArrayOutputStream()
        val data = ByteArray(200_000) { (it % 251).toByte() }
        try { SaveFaults.packageOut(sink).use { it.write(data) }; fail("no fault") } catch (e: IOException) { assertEquals("Card removed (test fault)", e.message) }
        assertArrayEquals(data.copyOf(65_536), sink.toByteArray())
        // the next stream (the earlier file put back) is left alone
        val back = ByteArrayOutputStream()
        SaveFaults.packageOut(back).use { it.write(data) }
        assertEquals(data.size, back.size())
    }

    @Test fun aDeathInThePackageEndsTheProcessAt64Kb() {
        SaveFaults.enabled = true
        var died = 0
        val was = SaveFaults.die
        SaveFaults.die = { died++ }
        try {
            SaveFaults.arm(SaveFaults.At.KILL_IN_PACKAGE)
            val sink = ByteArrayOutputStream()
            runCatching { SaveFaults.packageOut(sink).use { it.write(ByteArray(100_000)) } }
            assertEquals(1, died)
            assertEquals(65_536, sink.size())
        } finally { SaveFaults.die = was }
    }

    @Test fun nothingIsArmedOutsideTheTestBuild() {
        SaveFaults.enabled = false
        assertTrue(runCatching { SaveFaults.arm(SaveFaults.At.SIDE_FILE) }.isFailure)
        SaveFaults.failIf(SaveFaults.At.SIDE_FILE)
        assertFalse(SaveFaults.hit(SaveFaults.At.SIDE_FILE))
    }
}
