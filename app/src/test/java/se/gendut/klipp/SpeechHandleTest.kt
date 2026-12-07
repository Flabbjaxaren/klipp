package se.gendut.klipp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.NativeHandle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** F12: a speech model loaded while its job is called off is still freed – once. */
class SpeechHandleTest {
    @Test fun aHandleMadeAfterTheCallOffIsFreedOnce() = runBlocking {
        val loading = CountDownLatch(1)
        val started = CountDownLatch(1)
        val freed = AtomicInteger()
        val job = launch(Dispatchers.Default) {
            NativeHandle.use(init = { started.countDown(); loading.await(); 42L }, free = { h -> if (h == 42L) freed.incrementAndGet() }) { delay(60_000) }
        }
        started.await()
        // called off while the model loads; the load then finishes
        job.cancel()
        loading.countDown()
        job.join()
        assertEquals(1, freed.get())
    }

    @Test fun aNormalRunFreesOnce() = runBlocking {
        val freed = AtomicInteger()
        val r = NativeHandle.use(init = { 7L }, free = { freed.incrementAndGet() }) { h -> h * 2 }
        assertEquals(14L, r)
        assertEquals(1, freed.get())
    }
}
