package se.gendut.klipp.engine

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest

/** What a broken-off, refused or wrong model download leaves behind, and how the next try goes on (no server: made-up answers). */
class SpeechCoverageDownloadTest {
    private val dir = Files.createTempDirectory("speech-download").toFile()
    private val body = ByteArray(5000) { (it * 31).toByte() }
    private val out = File(dir, "m.bin")
    private val part = File(dir, "m.bin.part")

    @After fun tearDown() { dir.deleteRecursively() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private class Answer(val code: Int, val stream: InputStream = ByteArray(0).inputStream()) : HttpURLConnection(URL("http://x/m.bin")) {
        var closed = 0
        val range: String? get() = getRequestProperty("Range")
        override fun getResponseCode() = code
        override fun getInputStream() = stream
        override fun connect() {}
        override fun disconnect() { closed++ }
        override fun usingProxy() = false
    }

    private fun download(a: Answer?, of: ByteArray = body, seen: (Long) -> Unit = {}) =
        runBlocking { Download("http://x/m.bin", sha(of), of.size.toLong(), out) { a ?: error("asked the server") }.run(seen) }

    @Test fun aConnectionThatEndsEarlyIsContinuedWhereItStopped() {
        val short = Answer(200, body.copyOf(2000).inputStream())
        val e = assertThrows(IllegalStateException::class.java) { download(short) }
        assertEquals("download incomplete (2000 of 5000 bytes)", e.message)
        assertNull("the first try asks for all of it", short.range)
        assertFalse(out.exists())
        val rest = Answer(206, body.copyOfRange(2000, 5000).inputStream())
        download(rest)
        assertEquals("bytes=2000-", rest.range)
        assertArrayEquals(body, out.readBytes())
        assertFalse(part.exists())
        // there now: the server isn't asked again
        val seen = ArrayList<Long>()
        download(null) { seen += it }
        assertEquals(listOf(5000L), seen)
    }

    @Test fun aServerThatSendsEverythingAgainStartsTheFileOver() {
        part.writeBytes(ByteArray(2000) { 9 })
        val all = Answer(200, body.inputStream())
        download(all)
        assertEquals("bytes=2000-", all.range)
        assertArrayEquals("not put after the old bytes", body, out.readBytes())
    }

    @Test fun aPartLongerThanTheFileIsDropped() {
        part.writeBytes(ByteArray(6000))
        val a = Answer(200, body.inputStream())
        download(a)
        assertNull(a.range)
        assertArrayEquals(body, out.readBytes())
    }

    @Test fun aServerErrorOrALostConnectionKeepsWhatWasFetched() {
        part.writeBytes(body.copyOf(1000))
        val busy = Answer(503)
        assertEquals("server responded 503", assertThrows(IllegalStateException::class.java) { download(busy) }.message)
        assertEquals(1, busy.closed)
        assertEquals(1000L, part.length())
        val lost = Answer(206, object : InputStream() {
            var sent = false
            override fun read(): Int = throw IOException("connection reset")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent) throw IOException("connection reset")
                sent = true
                body.copyInto(b, off, 1000, 2500)
                return 1500
            }
        })
        assertEquals("connection reset", assertThrows(IOException::class.java) { download(lost) }.message)
        assertEquals(1, lost.closed)
        assertArrayEquals(body.copyOf(2500), part.readBytes())
        download(Answer(206, body.copyOfRange(2500, 5000).inputStream()))
        assertArrayEquals(body, out.readBytes())
    }

    @Test fun aFileOfTheRightLengthButOtherContentIsNeverUsed() {
        val other = body.copyOf().also { it[4999] = (it[4999] + 1).toByte() }
        val e = assertThrows(IllegalStateException::class.java) { download(Answer(200, other.inputStream())) }
        assertTrue(e.message, e.message!!.contains("not the expected one"))
        assertFalse(out.exists())
        assertFalse("nothing wrong to continue from", part.exists())
    }

    @Test fun aFileThatCannotBeSavedIsKeptForTheNextTry() {
        // (something else has its name)
        File(out, "x").apply { parentFile!!.mkdirs(); writeText("x") }
        assertEquals("could not save the file", assertThrows(IllegalStateException::class.java) { download(Answer(200, body.inputStream())) }.message)
        assertEquals(5000L, part.length())
        out.deleteRecursively()
        download(null)
        assertArrayEquals(body, out.readBytes())
    }

    @Test fun aCallOffKeepsTheBytesWrittenAndClosesTheConnection() = runBlocking<Unit> {
        lateinit var stop: () -> Unit
        val a = Answer(200, object : InputStream() {
            var reads = 0
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (++reads == 2) stop()
                body.copyInto(b, off, (reads - 1) * 1000, reads * 1000)
                return 1000
            }
        })
        val job = launch(Dispatchers.Default, CoroutineStart.LAZY) { Download("http://x/m.bin", sha(body), 5000, out) { a }.run {} }
        stop = { job.cancel() }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, a.closed)
        assertArrayEquals(body.copyOf(1000), part.readBytes())
        assertFalse(out.exists())
    }

    @Test fun progressOnlyRisesAndEndsWithTheWholeFile() {
        val big = ByteArray(3_500_000) { (it % 251).toByte() }
        val seen = ArrayList<Long>()
        download(Answer(200, big.inputStream()), big) { seen += it }
        assertTrue("told on the way: $seen", seen.size in 3..5)
        assertTrue(seen.zipWithNext().all { (a, b) -> b > a })
        assertEquals(big.size.toLong(), seen.last())
    }
}
