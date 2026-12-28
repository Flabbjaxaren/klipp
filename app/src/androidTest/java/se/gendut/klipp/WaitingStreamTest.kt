package se.gendut.klipp

import android.graphics.Color
import androidx.media3.common.ColorInfo
import androidx.media3.common.DebugViewProvider
import androidx.media3.common.Effect
import androidx.media3.common.Format
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.VideoFrameProcessor
import androidx.media3.effect.DefaultVideoFrameProcessor
import androidx.media3.effect.KlippPrecision
import androidx.media3.effect.RgbFilter
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Two streams registered in a row while the first one's frame waits in the last stage, as in a paused player. The layer
 * players' processor replaces the waiting stream; the default one (exports) keeps every stream, in order.
 */
class WaitingStreamTest {
    private val first = emptyList<Effect>()
    private val second = listOf<Effect>(RgbFilter.createGrayscaleFilter())
    private val third = listOf<Effect>(RgbFilter.createInvertedFilter())

    private class Chain(replace: Boolean) : AutoCloseable {
        val configured = CopyOnWriteArrayList<List<Effect>>()
        val error = AtomicReference<Exception?>()
        private val streams = Semaphore(0)
        private val frames = Semaphore(0)
        private val format = Format.Builder().setWidth(64).setHeight(64).setColorInfo(ColorInfo.SDR_BT709_LIMITED).build()
        val processor: DefaultVideoFrameProcessor = DefaultVideoFrameProcessor.Factory.Builder()
            .setKlippReplaceWaitingStream(replace).build()
            .create(
                InstrumentationRegistry.getInstrumentation().targetContext, DebugViewProvider.NONE,
                ColorInfo.SDR_BT709_LIMITED, /* renderFramesAutomatically= */ false, { it.run() },
                object : VideoFrameProcessor.Listener {
                    override fun onInputStreamRegistered(inputType: Int, format: Format, effects: List<Effect>) {
                        configured.add(effects.toList())
                        streams.release()
                    }
                    override fun onOutputFrameAvailableForRendering(presentationTimeUs: Long, isRedrawnFrame: Boolean) { frames.release() }
                    override fun onError(exception: VideoFrameProcessingException) { error.set(exception) }
                },
            )

        init {
            @Suppress("DEPRECATION")
            processor.setInputDefaultBufferSize(64, 64)
        }

        fun register(effects: List<Effect>) =
            processor.registerInputStream(VideoFrameProcessor.INPUT_TYPE_SURFACE, format, effects, 0)

        fun awaitStream() = assertTrue("a stream configured, error=${error.get()}", streams.tryAcquire(5, TimeUnit.SECONDS))

        /** One frame in and through the chain to the last stage, where it waits for its release. */
        fun frame() {
            assertTrue("frame accepted", processor.registerInputFrame())
            val surface = processor.inputSurface
            val canvas = surface.lockCanvas(null)
            canvas.drawColor(Color.RED)
            surface.unlockCanvasAndPost(canvas)
            assertTrue("frame through the chain, error=${error.get()}", frames.tryAcquire(5, TimeUnit.SECONDS))
        }

        /** Registers [streams] in turn on a thread of their own, as the playback thread does; open when every call has returned. */
        fun registerAll(vararg streams: List<Effect>): CountDownLatch {
            val done = CountDownLatch(1)
            thread(isDaemon = true) { streams.forEach { register(it) }; done.countDown() }
            return done
        }

        override fun close() = processor.release()
    }

    private fun run(replace: Boolean, block: Chain.() -> Unit) {
        // (with it a frame waiting in the last stage doesn't hold up the next stream: here it stands for any held frame)
        val early = KlippPrecision.earlyStreamEnd
        KlippPrecision.earlyStreamEnd = false
        try {
            Chain(replace).use { c ->
                c.register(first)
                c.awaitStream()
                c.frame()
                c.block()
                assertNull(c.error.get())
            }
        } finally {
            KlippPrecision.earlyStreamEnd = early
        }
    }

    @Test fun aPausedLayerTakesTwoEffectChangesInARow() = run(replace = true) {
        assertTrue("the playback thread is locked", registerAll(second, third).await(5, TimeUnit.SECONDS))
        assertEquals("nothing configured while the frame waits", listOf(first), configured.toList())
        // the seek that follows
        processor.flush()
        awaitStream()
        assertEquals("the last effects only", listOf(first, third), configured.toList())
        frame()
    }

    @Test fun anExportKeepsEveryStream() = run(replace = false) {
        val done = registerAll(second, third)
        assertFalse("the third stream waits for the second", done.await(500, TimeUnit.MILLISECONDS))
        processor.renderOutputFrame(System.nanoTime())
        assertTrue(done.await(5, TimeUnit.SECONDS))
        awaitStream()
        awaitStream()
        assertEquals(listOf(first, second, third), configured.toList())
    }
}
