package se.gendut.klipp.engine

import android.net.Uri
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** F104: a proxy request begun before the proxies are cleared queues nothing after the clear. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProxyClearTest {
    @Test fun aRequestBegunBeforeAClearQueuesNothing() {
        val ctx = RuntimeEnvironment.getApplication()
        val u = Uri.parse("file:///m/develop-${System.nanoTime()}.mp4")
        Proxies.hold(true) // (nothing is made in the test: the queue is what is looked at)
        try {
            Proxies.request(ctx, u)
            Thread.sleep(500) // the request's thread has posted by now (the main looper hasn't run it)
            Proxies.clear(ctx)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(Proxies.statusOf(u), Proxies.statusOf(u).startsWith("none"))
            // a request after the clear is queued as before
            Proxies.request(ctx, u)
            Thread.sleep(500)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(Proxies.statusOf(u), Proxies.statusOf(u).startsWith("queued") || Proxies.statusOf(u).startsWith("creating"))
        } finally {
            Proxies.clear(ctx)
            Proxies.hold(false)
        }
    }
}
