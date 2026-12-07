package se.gendut.klipp.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** F102: a whole .part is checked and saved without the server; a 416 for a part that isn't whole drops it. */
class DownloadResumeTest {
    private val body = ByteArray(5000) { (it * 7).toByte() }
    private val sha = java.security.MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
    private fun dir() = File(System.getProperty("java.io.tmpdir"), "dl-${System.nanoTime()}").apply { mkdirs() }

    private class Fake(val code: Int, val data: ByteArray = ByteArray(0)) : HttpURLConnection(URL("http://x/m.bin")) {
        var asked = false
        override fun getResponseCode(): Int { asked = true; return code }
        override fun getInputStream() = data.inputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
    }

    @Test fun aWholePartIsSavedWithoutAskingTheServer() = runBlocking {
        val out = File(dir(), "m.bin"); File(out.path + ".part").writeBytes(body)
        var conns = 0
        Download("http://x/m.bin", sha, body.size.toLong(), out) { conns++; Fake(416) }.run {}
        assertEquals("no request for bytes after the end", 0, conns)
        assertTrue(out.readBytes().contentEquals(body))
        assertFalse(File(out.path + ".part").exists())
    }

    @Test fun a416ForAPartThatIsntWholeDropsIt() = runBlocking {
        val out = File(dir(), "m.bin"); File(out.path + ".part").writeBytes(body.copyOf(1000))
        try { Download("http://x/m.bin", sha, body.size.toLong(), out) { Fake(416) }.run {}; fail("saved") } catch (e: IllegalStateException) {}
        assertFalse("the next attempt starts over", File(out.path + ".part").exists())
        // and the next attempt downloads it whole
        Download("http://x/m.bin", sha, body.size.toLong(), out) { Fake(200, body) }.run {}
        assertTrue(out.readBytes().contentEquals(body))
    }

    @Test fun aResumedDownloadIsCheckedAndSaved() = runBlocking {
        val out = File(dir(), "m.bin"); File(out.path + ".part").writeBytes(body.copyOf(1000))
        Download("http://x/m.bin", sha, body.size.toLong(), out) { Fake(206, body.copyOfRange(1000, body.size)) }.run {}
        assertTrue(out.readBytes().contentEquals(body))
    }
}
