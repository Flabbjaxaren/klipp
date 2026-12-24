package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Proxies
import java.io.File

/** F05: two sources never share a proxy file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProxyNamesTest {
    @Test fun addressesWithTheSameHashCodeGetTheirOwnFiles() {
        // "Aa" and "BB" share String.hashCode, and these two addresses have the same length
        val a = "content://media/external/video/Aa"
        val b = "content://media/external/video/BB"
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(Proxies.fileName(a, "1080-1-8"), Proxies.fileName(b, "1080-1-8"))
        // the signature and the headroom ending stay in the name (what reads the file depends on them)
        assertTrue(Proxies.fileName(a, "1080-1-10h").endsWith(".h.mp4"))
        assertTrue(Proxies.fileName(a, "1080-1-8").contains("_1080-1-8"))
    }

    @Test fun indexEntriesSharingAFileAreBothDropped() {
        val f = File("/x/p_1.mp4")
        val shared = Proxies.shared(mapOf("A" to f, "B" to File("/x/p_1.mp4"), "C" to File("/x/p_2.mp4")))
        assertEquals(setOf("A", "B"), shared)
    }
}

/** F14: a proxy queued before a format change is made in the new format. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProxyFormatTest {
    /** Until [done], at most 5 s: the queue is made again in steps (it is empty in between), some of them on another thread. */
    private fun waitFor(done: () -> Boolean) {
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        val until = System.currentTimeMillis() + 5000
        do { looper.idle(); if (done()) return; Thread.sleep(5) } while (System.currentTimeMillis() < until)
    }

    @Test fun aQueuedProxyFollowsAFormatChange() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        Proxies.init(ctx)
        Proxies.setFormat(ctx, quality = 1, bits = 8)
        Proxies.hold(true)
        try {
            Proxies.request(ctx, android.net.Uri.parse("file:///m/develop.mp4"))
            waitFor { Proxies.queuedSigs().any { it.contains("-1-8") } }
            assertTrue(Proxies.queuedSigs().toString(), Proxies.queuedSigs().any { it.contains("-1-8") })
            Proxies.setFormat(ctx, quality = 3, bits = 8)
            waitFor { Proxies.queuedSigs().let { q -> q.isNotEmpty() && q.all { it.contains("-3-8") } } }
            assertTrue("now ${Proxies.queuedSigs()}", Proxies.queuedSigs().isNotEmpty() && Proxies.queuedSigs().all { it.contains("-3-8") })
        } finally {
            Proxies.hold(false)
            Proxies.setFormat(ctx, quality = 1, bits = 0)
        }
    }
}
