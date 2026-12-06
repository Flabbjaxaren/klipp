package se.gendut.klipp.engine.mix

import android.media.MediaCodec
import android.media.MediaFormat
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/**
 * The decoder and the clip source with failures injected at every point of their making, using and closing: whatever
 * was made is released exactly once, a cancellation stops decoding inside a call, and a decoder that gets nowhere is given
 * up on (a fake clock, no waiting).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DecoderFailureTest {
    private class Count { var exOpened = 0; var exClosed = 0; var codecs = 0; var released = 0; var stopped = 0 }

    private class FakeExtractor(val c: Count, val failAt: String?, val audio: Boolean = true, val samples: Int = 50) : AudioExtractor {
        var read = 0
        init { if (failAt == "open") throw IllegalStateException("open"); c.exOpened++ }
        override val trackCount get() = 1
        override fun format(track: Int): MediaFormat {
            if (failAt == "format") throw IllegalStateException("format")
            return MediaFormat.createAudioFormat(if (audio) "audio/raw" else "video/avc", 48000, 2).apply { setInteger(MediaFormat.KEY_ENCODER_DELAY, 0) }
        }
        override fun select(track: Int) { if (failAt == "select") throw IllegalStateException("select") }
        override fun seekTo(us: Long) { if (failAt == "seek") throw IllegalStateException("seek") }
        override fun readSample(buf: ByteBuffer): Int {
            if (read >= samples) return -1
            buf.clear(); repeat(256) { buf.putShort(1000) }
            return 512
        }
        override val sampleTime get() = read * 64L * 1_000_000 / 48000
        override fun advance() { read++ }
        override fun close() { c.exClosed++; if (failAt == "exclose") throw IllegalStateException("ex close") }
    }

    /** A codec that passes 16-bit stereo through – or, [mode]: "silent" (takes nothing, gives nothing), "formats" (only
     * format changes), "empty" (only empty buffers). */
    private class FakeCodec(val c: Count, val failAt: String?, val mode: String = "ok") : AudioCodec {
        private val pending = ArrayDeque<Triple<Int, Long, Boolean>>()
        private val buf = ByteBuffer.allocate(4096).order(ByteOrder.nativeOrder())
        init { if (failAt == "codec") throw IllegalStateException("codec"); c.codecs++ }
        override fun configure(format: MediaFormat) { if (failAt == "configure") throw IllegalStateException("configure") }
        override fun start() { if (failAt == "start") throw IllegalStateException("start") }
        override fun dequeueInput(timeoutUs: Long) = if (mode == "ok") 0 else -1
        override fun inputBuffer(i: Int): ByteBuffer = buf
        override fun queueInput(i: Int, size: Int, timeUs: Long, end: Boolean) { pending += Triple(size, timeUs, end) }
        override fun dequeueOutput(info: MediaCodec.BufferInfo, timeoutUs: Long): Int = when (mode) {
            "formats" -> MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            "empty" -> { info.set(0, 0, 0, 0); 0 }
            "silent" -> MediaCodec.INFO_TRY_AGAIN_LATER
            else -> {
                if (failAt == "decode") throw IllegalStateException("decode")
                val p = pending.removeFirstOrNull()
                if (p == null) MediaCodec.INFO_TRY_AGAIN_LATER
                else { info.set(0, p.first, p.second, if (p.third) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0); 0 }
            }
        }
        override val outputFormat: MediaFormat get() = MediaFormat.createAudioFormat("audio/raw", 48000, 2)
        override fun outputBuffer(i: Int): ByteBuffer = buf.duplicate().also { it.clear() }
        override fun releaseOutput(i: Int) {}
        override fun stop() { c.stopped++; if (failAt == "stop") throw IllegalStateException("stop") }
        override fun release() { c.released++; if (failAt == "release") throw IllegalStateException("release") }
    }

    /**
     * [body] in a thread of its own, given [seconds]: without the guard under test it would never return, and neither a
     * JUnit time limit nor Robolectric stops a loop – it failed the test but left the run spinning. A daemon thread that
     * never ends doesn't keep the run from finishing.
     */
    private fun <T> within(seconds: Long, body: () -> T): T {
        var result: Result<T>? = null
        val t = Thread { result = runCatching(body) }.apply { isDaemon = true; start() }
        t.join(seconds * 1000)
        if (t.isAlive) fail("still running after $seconds s: it would wait forever")
        return result!!.getOrThrow()
    }

    private fun decoder(c: Count, failAt: String?, mode: String = "ok", audio: Boolean = true, guard: DecodeGuard = DecodeGuard()) =
        MediaPcmDecoder({ FakeExtractor(c, failAt, audio) }, { FakeCodec(c, failAt, mode) }, guard)

    @Test fun whateverWasMadeIsReleasedWhenTheMakingFails() {
        for (at in listOf("open", "format", "select", "codec", "configure", "start", "no audio")) {
            val c = Count()
            try { decoder(c, at, audio = at != "no audio"); fail("$at: made") } catch (e: Exception) {}
            assertEquals("$at: the extractor", c.exOpened, c.exClosed)
            assertEquals("$at: the codec", c.codecs, c.released)
        }
    }

    @Test fun closingRunsEveryStepEvenWhenSomeFail() {
        for (at in listOf("stop", "release", "exclose")) {
            val c = Count()
            val d = decoder(c, at)
            try { d.close(); fail("$at: no failure") } catch (e: IllegalStateException) {}
            assertEquals("$at: stopped", 1, c.stopped); assertEquals("$at: released", 1, c.released); assertEquals("$at: extractor closed", 1, c.exClosed)
            d.close()
            assertEquals("$at: closed once", 1, c.released)
        }
    }

    @Test fun aDecoderThatGetsNowhereIsGivenUpOn() {
        for (mode in listOf("silent", "formats", "empty")) {
            var now = 0L
            val c = Count()
            val d = decoder(c, null, mode, guard = DecodeGuard(stallNs = 1_000_000_000L, nanoTime = { now.also { now += 50_000_000L } }))
            try { within(10) { d.next() }; fail("$mode: no failure") } catch (e: java.io.IOException) { assertTrue(e.message!!.contains("progress")) }
            d.close()
            assertEquals(c.codecs, c.released); assertEquals(c.exOpened, c.exClosed)
        }
    }

    @Test fun aCancellationStopsDecodingInsideACall() {
        var checks = 0
        val c = Count()
        val guard = DecodeGuard(checkCancelled = { if (++checks > 3) throw CancellationException("stop") })
        val src = ClipAudioSource(decoder(c, null, "silent", guard = guard), 0, 1.0, emptyList(), TrackFormat(48000, 2), 1000, guard)
        try { within(10) { src.read(0, 100, FloatArray(200)) }; fail("not cancelled") } catch (e: CancellationException) {}
        src.close()
        assertEquals(c.codecs, c.released); assertEquals(c.exOpened, c.exClosed)
    }

    @Test fun aDecodeFailureLeavesTheSourceClosable() {
        val c = Count()
        val src = ClipAudioSource(decoder(c, "decode"), 0, 1.0, emptyList(), TrackFormat(48000, 2), 1000)
        try { src.read(0, 100, FloatArray(200)); fail("no failure") } catch (e: IllegalStateException) {}
        src.close()
        assertEquals(1, c.released); assertEquals(1, c.exClosed)
    }

    @Test fun theSourceClosesItsDecoderWhenItCantBeMade() {
        val c = Count()
        try { ClipAudioSource(decoder(c, "seek"), 0, 1.0, emptyList(), TrackFormat(48000, 2), 1000); fail("made") } catch (e: IllegalStateException) {}
        assertEquals(1, c.released); assertEquals(1, c.exClosed)
        val c2 = Count()
        try { ClipAudioSource(decoder(c2, null), 0, -1.0, emptyList(), TrackFormat(48000, 2), 1000); fail("made with speed −1") } catch (e: IllegalArgumentException) {}
        assertEquals(1, c2.released); assertEquals(1, c2.exClosed)
    }

    /** A resampler that can't be set up is reset (freed), and the source and its decoder close as ever. */
    @Test fun aResamplerThatCantBeSetUpIsFreed() {
        var resets = 0
        val bad = { _: Float, _: Int ->
            object : AudioProcessor {
                override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat = throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
                override fun isActive() = true
                override fun queueInput(inputBuffer: ByteBuffer) {}
                override fun queueEndOfStream() {}
                override fun getOutput(): ByteBuffer = ByteBuffer.allocate(0)
                override fun isEnded() = false
                override fun reset() { resets++ }
            } as AudioProcessor
        }
        val c = Count()
        val src = ClipAudioSource(decoder(c, null), 0, 2.0, emptyList(), TrackFormat(48000, 2), 1000, resampler = bad)
        try { src.read(0, 100, FloatArray(200)); fail("set up") } catch (e: AudioProcessor.UnhandledAudioFormatException) {}
        assertEquals(1, resets)
        src.close()
        assertEquals(1, c.released); assertEquals(1, c.exClosed)
    }

    /** Blocks that give nothing and never move on in time (a decoder going round in circles) are given up on. */
    @Test fun blocksThatGetNowhereAreGivenUpOn() {
        val stuck = object : PcmDecoder {
            var closed = 0
            override fun seek(us: Long) {}
            override fun next() = PcmDecoder.Block(0, 48000, 2, FloatArray(0))
            override fun close() { closed++ }
        }
        val src = ClipAudioSource(stuck, 0, 1.0, emptyList(), TrackFormat(48000, 2), 1000)
        try { within(10) { src.read(0, 10, FloatArray(20)) }; fail("no failure") } catch (e: java.io.IOException) {}
        src.close()
        assertEquals(1, stuck.closed)
    }
}
