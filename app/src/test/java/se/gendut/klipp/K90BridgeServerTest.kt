package se.gendut.klipp

import android.net.Credentials
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A listening socket in memory: nothing is bound on the computer, and who connects is up to the test. */
@Implements(LocalServerSocket::class)
class K90BridgeServerShadow {
    companion object {
        val opened = CopyOnWriteArrayList<K90BridgeServerShadow>()
        /** The name can't be bound. */
        @Volatile var refuse: IOException? = null
        fun reset() { opened.clear(); refuse = null }
    }

    private val calls = LinkedBlockingQueue<Any>()
    lateinit var name: String
        private set
    @Volatile var closed = false
        private set
    /** Connects in the moment the server is being closed. */
    @Volatile var late: LocalSocket? = null

    fun connect(s: LocalSocket) = calls.put(s)
    fun fail(e: IOException) = calls.put(e)

    @Implementation fun __constructor__(name: String) {
        refuse?.let { throw it }
        this.name = name
        opened += this
    }
    @Implementation fun accept(): LocalSocket = when (val c = calls.take()) { is LocalSocket -> c; else -> throw c as IOException }
    @Implementation fun close() {
        closed = true
        late?.let { calls.put(it) }
        calls.put(IOException("closed"))
    }
}

/** Who the bridge answers, and what is left of its connections when it is turned off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90BridgeServerShadow::class])
class K90BridgeServerTest {
    @get:Rule val bridge = K75BridgeCalls()

    /** A client running as [uid] (null: the system can't tell) that sends one ping, and hangs up unless it [stays]. */
    private class Client(private val uid: Int?, private val stays: Boolean = false) : LocalSocket() {
        val closed = CountDownLatch(1)
        /** Its request has been read and the bridge waits for the next one. */
        val waiting = CountDownLatch(1)
        private val sent = ByteArrayOutputStream()
        private val body = """{"jsonrpc":"2.0","id":7,"method":"ping"}"""
        private val request = ByteArrayInputStream("POST /mcp HTTP/1.1\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
        private val received = object : InputStream() {
            override fun read(): Int = request.read().also { if (it < 0) hold() }
            override fun read(b: ByteArray, off: Int, len: Int): Int = request.read(b, off, len).also { if (it < 0) hold() }
            private fun hold() { if (stays) { waiting.countDown(); closed.await(20, TimeUnit.SECONDS) } }
        }
        val answer: String get() = String(sent.toByteArray())

        override fun getPeerCredentials(): Credentials = Credentials(1, uid ?: throw IOException("the peer is gone"), 1)
        override fun getInputStream(): InputStream = received
        override fun getOutputStream(): OutputStream = sent
        override fun close() = closed.countDown()
    }

    private val server get() = K90BridgeServerShadow.opened.last()
    private val other = generateSequence(10_001) { it + 1 }.first { it != Process.myUid() }

    @Before fun setUp() { McpBridge.stop(); K90BridgeServerShadow.reset() }
    @After fun tearDown() { McpBridge.stop(); K90BridgeServerShadow.reset() }

    private fun ended(what: String, l: CountDownLatch) = assertTrue(what, l.await(10, TimeUnit.SECONDS))
    private fun assertAnswered(c: Client) {
        ended("the connection ends with the client", c.closed)
        assertTrue(c.answer, c.answer.startsWith("HTTP/1.1 200 OK\r\n"))
        assertEquals(7, JSONObject(c.answer.substringAfter("\r\n\r\n")).getInt("id"))
    }

    @Test fun onlyAdbAndTheAppItselfAreAnswered() {
        McpBridge.start()
        assertEquals(McpBridge.SOCKET, server.name)
        val stranger = Client(other)
        val unknown = Client(null)
        val shell = Client(2000)
        val own = Client(Process.myUid())
        for (c in listOf(stranger, unknown, shell, own)) server.connect(c)
        assertAnswered(shell)
        assertAnswered(own)
        for (c in listOf(stranger, unknown)) {
            ended("turned away", c.closed)
            assertEquals("not a word to another app", "", c.answer)
        }
    }

    @Test fun startingTwiceListensOnceAndAFailedAcceptDoesNotEndIt() {
        McpBridge.start()
        McpBridge.start()
        assertEquals(1, K90BridgeServerShadow.opened.size)
        server.fail(IOException("interrupted"))
        val c = Client(2000)
        server.connect(c)
        assertAnswered(c)
        assertFalse(server.closed)
    }

    @Test fun turningItOffDropsTheOpenConnectionAndTheOneJustComingIn() {
        McpBridge.start()
        val first = server
        val open = Client(2000, stays = true)
        first.connect(open)
        ended("the client was served", open.waiting)
        assertTrue(open.answer.startsWith("HTTP/1.1 200 OK"))
        assertEquals("kept open between requests", 1L, open.closed.count)
        val late = Client(2000)
        first.late = late
        McpBridge.stop()
        assertTrue(first.closed)
        ended("the open connection is dropped", open.closed)
        ended("the late one is let go", late.closed)
        assertEquals("and isn't answered any more", "", late.answer)
        // turned off already: nothing happens; turned on again: a server of its own
        McpBridge.stop()
        McpBridge.start()
        assertEquals(2, K90BridgeServerShadow.opened.size)
        val again = Client(2000)
        server.connect(again)
        assertAnswered(again)
    }

    @Test fun aNameThatIsTakenLeavesItOffUntilTheNextTry() {
        K90BridgeServerShadow.refuse = IOException("Address already in use")
        McpBridge.start()
        assertEquals(0, K90BridgeServerShadow.opened.size)
        K90BridgeServerShadow.refuse = null
        McpBridge.start()
        assertEquals("not taken for already running", 1, K90BridgeServerShadow.opened.size)
        val c = Client(2000)
        server.connect(c)
        assertAnswered(c)
    }
}
