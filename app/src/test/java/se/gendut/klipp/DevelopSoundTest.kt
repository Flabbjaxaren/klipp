package se.gendut.klipp

import android.content.Context
import android.media.MediaCodec
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CodecLoop
import se.gendut.klipp.engine.DevelopSound
import se.gendut.klipp.engine.McrawConvert
import se.gendut.klipp.engine.McrawConvert.SoundLoss
import se.gendut.klipp.engine.Mcraw
import se.gendut.klipp.engine.RawLib
import se.gendut.klipp.engine.RawSource
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A15-F19: the RAW develop's sound when it doesn't end. The develop waits for it only so long, then goes on without it and
 * closes its own source, video encoder and muxer. The sound reads through a handle of its own and lets it go itself –
 * nothing it still does afterwards touches a handle that was closed, and its codec is stopped and released however it
 * answers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DevelopSoundTest {
    /** Handles on a source: which are open, how often each was closed, and every use of one already closed. */
    private class Handles {
        private val next = AtomicLong(1)
        val open: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        val closes = ConcurrentHashMap<Long, AtomicInteger>()
        val usedClosed = CopyOnWriteArrayList<Long>()
        fun source(): RawSource {
            val h = next.getAndIncrement()
            open += h
            return RawSource(h) { open -= h; closes.getOrPut(h) { AtomicInteger() }.incrementAndGet() }
        }
        fun use(h: Long) { if (h !in open) usedClosed += h }
    }

    /**
     * A RAW library whose sound read never ends by itself (a native read, a decoder that doesn't answer – it doesn't even
     * listen to the stop) until [letGo]; it reads the handle it was given the whole time.
     */
    private class EndlessSound(val hs: Handles, val letGo: AtomicBoolean) : RawLib {
        val reads = AtomicInteger()
        val readFrom: MutableSet<Long> = ConcurrentHashMap.newKeySet()
        override val available = true
        override fun openSource(ctx: Context, uri: Uri): RawSource = hs.source()
        override fun info(h: Long) = "{}"
        override fun decodeTo(h: Long, index: Int, out: ByteBuffer): String? = null
        override fun thumb(ctx: Context, uri: Uri): Mcraw.Thumb? = null
        override fun audio(h: Long): Pair<ShortArray, Long>? {
            readFrom += h
            while (!letGo.get()) { hs.use(h); reads.incrementAndGet(); Thread.sleep(1) }
            hs.use(h)
            return null
        }
    }

    /**
     * The develop's own sound ([McrawConvert.soundFor]) with a sound read that doesn't end: the develop gives up on it
     * after its wait and closes its source – the sound goes on reading, but its own handle, never the develop's; once it
     * ends it closes that handle itself, once.
     */
    @Test(timeout = 30_000) fun aSoundThatNeverEndsNeverReadsTheDevelopsClosedSource() {
        val hs = Handles()
        val letGo = AtomicBoolean(false)
        val lib = EndlessSound(hs, letGo)
        val ctx = RuntimeEnvironment.getApplication()
        val src = Uri.parse("file:///raw/take.mcraw")
        // the develop's own source (the frames, the levels – the sound read it too)
        val develop = lib.openSource(ctx, src)
        val sound = McrawConvert.soundFor(lib, ctx, src, rate = 48_000, channels = 2, t0ns = 0L)!!.start()
        // the develop waits for the sound at most its while, then goes on without it and closes what is its own
        assertNull(sound.await(150))
        assertFalse(sound.done)
        develop.close()
        val before = lib.reads.get()
        Thread.sleep(100)
        assertTrue("the sound still reads", lib.reads.get() > before)
        assertFalse("not the develop's source", develop.h in lib.readFrom)
        letGo.set(true)
        assertTrue("the sound ended", sound.join(5_000))
        assertEquals("no read of a closed handle", emptyList<Long>(), hs.usedClosed.toList())
        assertTrue("every handle closed: ${hs.open}", hs.open.isEmpty())
        assertTrue("each closed once: ${hs.closes}", hs.closes.values.all { it.get() == 1 })
    }

    /** No sound in the source: no thread, no second handle. */
    @Test fun aSourceWithoutSoundHasNone() {
        val hs = Handles()
        val lib = EndlessSound(hs, AtomicBoolean(true))
        val develop = hs.source()
        assertNull(McrawConvert.soundFor(lib, RuntimeEnvironment.getApplication(), Uri.parse("file:///raw/x.mcraw"), 0, 0, 0L))
        assertEquals(setOf(develop.h), hs.open.toSet())
    }

    /**
     * A sound codec that never answers: the develop gives up (it is told to stop), its loop ends with an error, and the
     * codec is released although its stop() throws (a codec in its error state) – before, stop() threw and release() was
     * never called. Its handle goes with it.
     */
    @Test(timeout = 30_000) fun aCodecThatNeverAnswersIsStoppedAndReleasedEvenWhenItsStopThrows() {
        val hs = Handles()
        val stopped = AtomicInteger()
        val released = AtomicInteger()
        val sound = DevelopSound<String, String>("sound-test", { hs.source() }) { h, stop, _ ->
            try {
                CodecLoop.run(
                    dequeueIn = { hs.use(h); Thread.sleep(1); MediaCodec.INFO_TRY_AGAIN_LATER },
                    input = { error("no input buffer was given") },
                    dequeueOut = { Thread.sleep(1); MediaCodec.INFO_TRY_AGAIN_LATER },
                    output = { error("no output buffer was given") },
                    cancelled = stop,
                )
                "never"
            } finally {
                CodecLoop.close({ stopped.incrementAndGet(); error("stop() in the error state") }, { released.incrementAndGet() })
            }
        }.start()
        // (well before the loop's own stall limit: the stop ends it)
        assertNull(sound.await(100))
        assertTrue(sound.join(5_000))
        assertTrue("${sound.failure}", sound.failure is IllegalStateException)
        assertEquals(1, stopped.get())
        assertEquals("released although stop() threw", 1, released.get())
        assertTrue(hs.open.isEmpty())
        assertEquals(emptyList<Long>(), hs.usedClosed.toList())
    }

    /** A sound that ends in time: its format first (the muxer's track), then the sound; its handle closed by itself. */
    @Test(timeout = 30_000) fun aSoundInTimeComesWithItsFormat() {
        val hs = Handles()
        val sound = DevelopSound<String, String>("sound-test", { hs.source() }) { h, _, onFormat ->
            hs.use(h); onFormat("aac"); Thread.sleep(20); "sound"
        }.start()
        assertEquals("aac", sound.format(5))
        assertEquals("sound", sound.await(5_000))
        assertTrue(sound.done)
        assertNull(sound.failure)
        assertTrue(sound.join(5_000))
        assertTrue(hs.open.isEmpty())
    }

    /**
     * A sound that ends a moment after the develop's wait ran out: done when the develop looks, but not in time – the file
     * is without it because it was slow (not a source without sound, as reading [DevelopSound.done] then would say).
     */
    @Test(timeout = 30_000) fun aSoundThatEndsJustAfterTheWaitWasNotInTime() {
        val hs = Handles()
        val go = java.util.concurrent.CountDownLatch(1)
        val sound = DevelopSound<String, String>("sound-test", { hs.source() }) { _, _, _ -> go.await(); null }.start()
        assertNull(sound.await(50))
        go.countDown()
        assertTrue(sound.join(5_000))
        assertTrue(sound.done)
        assertFalse(sound.inTime)
        assertEquals(SoundLoss(SoundLoss.SLOW), McrawConvert.soundLoss(muxed = false, done = sound.inTime, failure = sound.failure, encoded = false, tracked = true))
        // one that ends in time and has none: no loss
        val none = DevelopSound<String, String>("sound-test", { hs.source() }) { _, _, _ -> null }.start()
        assertNull(none.await(5_000))
        assertTrue(none.inTime)
        assertNull(McrawConvert.soundLoss(muxed = false, done = none.inTime, failure = none.failure, encoded = false, tracked = true))
    }

    /** A source that can't be opened for its sound: an error the develop can name, not a hang. */
    @Test(timeout = 30_000) fun aSourceThatCantBeOpenedIsAFailure() {
        val sound = DevelopSound<String, String>("sound-test", { null }) { _, _, _ -> "never" }.start()
        assertNull(sound.format(5))
        assertNull(sound.await(5_000))
        assertTrue(sound.done)
        assertTrue(sound.failure is IllegalStateException)
    }
}
