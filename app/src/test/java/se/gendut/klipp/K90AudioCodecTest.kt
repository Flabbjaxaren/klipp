@file:Suppress("UNUSED_PARAMETER", "FunctionName", "TestFunctionName")

package se.gendut.klipp

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaFormat
import android.view.Surface
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSystemClock
import se.gendut.klipp.engine.AacSink
import se.gendut.klipp.engine.Ac3Native
import se.gendut.klipp.engine.MediaDecoder
import se.gendut.klipp.engine.SoundFormat
import se.gendut.klipp.engine.SoundOutput
import se.gendut.klipp.engine.audioMovie
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.time.Duration

/** How the phone's codec and the AC-3 library answer. */
object K90AudioCodecs {
    var said: MediaFormat? = null
    var refuses: RuntimeException? = null
    var takes = 0; var units = 0; var unitFrames = 0; var firstUs = 0L; var ends = true; var early = false
    val calls = ArrayList<String>()
    val heard = ArrayList<Int>()
    var handle: () -> Long = { 7L }
    var decode: (ByteArray?, FloatBuffer, IntArray) -> Int = { _, _, _ -> 0 }

    fun reset() {
        said = null; refuses = null; takes = Int.MAX_VALUE; units = Int.MAX_VALUE; unitFrames = 1024; firstUs = 0; ends = true; early = false
        calls.clear(); heard.clear(); handle = { 7L }; decode = { _, _, _ -> 0 }
    }
}

/** One access unit per [K90AudioCodecs.unitFrames] frames; each call it has nothing for takes 11 s on Android's clock. */
@Implements(MediaCodec::class)
class K90AudioMediaCodec {
    private val b = K90AudioCodecs
    private var id = ""
    private val input = ByteBuffer.allocateDirect(4096).order(ByteOrder.nativeOrder())
    private val outs = ArrayDeque<Triple<ByteArray, Long, Int>>()
    private var held: ByteArray? = null
    private var told = false
    private var frame = 2
    private var total = 0L
    private var made = 0

    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean) { id = name }
    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean, pid: Int, uid: Int) { id = name }
    @Implementation fun getName(): String = id
    @Implementation fun configure(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
        b.calls += "configure"
        b.refuses?.let { throw it }
        frame = 2 * format!!.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        if (flags == MediaCodec.CONFIGURE_FLAG_ENCODE) outs.addLast(Triple(byteArrayOf(99, 99), 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG))
    }
    @Implementation fun start() { b.calls += "start" }
    @Implementation fun flush() { b.calls += "flush" }
    @Implementation fun stop() { b.calls += "stop" }
    @Implementation fun release() { b.calls += "release" }
    @Implementation fun dequeueInputBuffer(timeoutUs: Long): Int = if (b.takes-- > 0) 0 else { ShadowSystemClock.advanceBy(Duration.ofSeconds(11)); -1 }
    @Implementation fun getInputBuffer(index: Int): ByteBuffer? = input.also { it.clear() }
    @Implementation fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
        for (k in 0 until minOf(size / 2, 6 - b.heard.size)) b.heard += input.getShort(offset + 2 * k).toInt()
        total += size / frame
        val end = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        while (made < b.units && (total >= (made + 1L) * b.unitFrames || end && total > made.toLong() * b.unitFrames)) {
            outs.addLast(Triple(unit(made), b.firstUs + made * 21_333L, 0)); made++
        }
        if (end && b.ends || b.early) outs.addLast(Triple(ByteArray(0), 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM))
    }
    @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        if (!told && b.said != null) { told = true; return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED }
        val o = outs.removeFirstOrNull()
        if (o == null) { if (timeoutUs > 0) ShadowSystemClock.advanceBy(Duration.ofSeconds(11)); return MediaCodec.INFO_TRY_AGAIN_LATER }
        held = o.first
        info.set(0, o.first.size, o.second, o.third)
        return 0
    }
    @Implementation fun getOutputBuffer(index: Int): ByteBuffer? = ByteBuffer.wrap(held!!)
    @Implementation fun releaseOutputBuffer(index: Int, render: Boolean) { held = null }
    @Implementation fun getOutputFormat(): MediaFormat = b.said!!

    companion object { fun unit(k: Int) = ByteArray(3 + k % 5) { k.toByte() } }
}

@Implements(value = Ac3Native::class, isInAndroidSdk = false)
class K90AudioAc3Shadow {
    companion object {
        @JvmStatic @Implementation fun open(eac3: Boolean): Long { K90AudioCodecs.calls += "open $eac3"; return K90AudioCodecs.handle() }
        @JvmStatic @Implementation fun decode(h: Long, input: ByteBuffer?, size: Int, out: ByteBuffer, info: IntArray): Int {
            val packet = input?.duplicate()?.let { i -> i.clear(); ByteArray(size).also { i.get(it) } }
            return K90AudioCodecs.decode(packet, out.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer(), info)
        }
        @JvmStatic @Implementation fun flush(h: Long) { K90AudioCodecs.calls += "flush $h" }
        @JvmStatic @Implementation fun close(h: Long) { K90AudioCodecs.calls += "close $h" }
    }
}

/** The sound encoder's file as it can be read back, Klipp's own AC-3 decoder, and what each does when a codec misbehaves. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90AudioMediaCodec::class, K90AudioAc3Shadow::class, K75MediaProResShadow::class])
class K90AudioCodecTest {
    private val codec = K90AudioCodecs
    private val file get() = File(RuntimeEnvironment.getApplication().cacheDir, "k90.m4a")

    @Before fun fresh() { K75MediaPlatform.reset(); K75MediaProResSource.reset(); codec.reset() }
    @After fun forget() { K75MediaPlatform.reset(); K75MediaProResSource.reset(); codec.reset() }

    // ---- AAC

    private fun aac(rate: Int = 48_000, channels: Int = 2, delay: Int? = null, csd: Boolean = true) = MediaFormat.createAudioFormat("audio/mp4a-latm", rate, channels).apply {
        if (csd) setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0x11, 0x90.toByte())))
        if (delay != null) setInteger(MediaFormat.KEY_ENCODER_DELAY, delay)
    }

    private fun encode(encoder: String = "c2.android.aac.encoder", written: Int = 3000, frames: Int = written, cancel: () -> Unit = {}): ByteArray {
        K75MediaPlatform.reset(); K75MediaPlatform.addAac(encoder)
        file.delete()
        val loud = floatArrayOf(1f, -1f, 0.5f, -7f, 0f, 0.25f)
        RandomAccessFile(file, "rw").use { f ->
            AacSink(f, SoundOutput(SoundFormat.AAC, 48_000, 2, 192), frames.toLong(), "Åska", cancel).use { it.write(FloatArray(written * 2) { i -> loud[i % 6] }, written); it.finish() }
        }
        return file.readBytes()
    }

    private fun problem(what: () -> Unit): Throwable = runCatching(what).exceptionOrNull() ?: throw AssertionError("nothing was said")
    /** The number [k] (of 32 bits) in the box [type]. */
    private fun ByteArray.number(type: String, k: Int) = ByteBuffer.wrap(this).getInt(String(this, Charsets.ISO_8859_1).lastIndexOf(type) + 4 + 4 * k)

    @Test fun theEncodersDelayIsCutAndWhatItGaveTooMuchLeftOut() {
        val own = "c2.android.aac.encoder"
        fun case(encoder: String, said: MediaFormat, delay: Int, firstUs: Long = 0) {
            codec.reset(); codec.said = said; codec.firstUs = firstUs
            val b = encode(encoder)
            val n = (3000 + delay + 1023) / 1024
            val units = (0 until n).map { K90AudioMediaCodec.unit(it) }
            assertEquals("$encoder: its delay and the film's length", delay to 3000, b.number("elst", 3) to b.number("elst", 2))
            assertEquals(units.map { it.size }, List(b.number("stsz", 2)) { b.number("stsz", 3 + it) })
            val data = units.reduce { x, y -> x + y }
            assertEquals(data.size + 8, ByteBuffer.wrap(b).getInt(28))
            assertArrayEquals("the units, not the configuration", data, b.copyOfRange(36, 36 + data.size))
            assertEquals("the index ends the file", b.size - 36 - data.size, ByteBuffer.wrap(b).getInt(36 + data.size))
            assertTrue("Åska" in String(b))
            assertEquals("release", codec.calls.last())
        }
        case(own, aac(), 2048)
        assertEquals("rounded, held at full scale", listOf(32767, -32768, 16384, -32768, 0, 8192), codec.heard)
        case("OMX.google.aac.encoder", aac(), 2048)
        case("c2.vendor.aac.encoder", aac(), 1024)
        case(own, aac(delay = 1600), 1600)
        case(own, aac(delay = 0), 2048)
        case(own, aac(), 2112, firstUs = -44_000)
    }

    @Test fun moreUnitsThanTheListBeganWithAreAllCounted() {
        codec.said = aac(); codec.unitFrames = 16
        val b = encode(written = 70_000)
        val n = (70_000 + 2048 + 1023) / 1024
        assertEquals(n, b.number("stsz", 2))
        assertEquals((0 until n).sumOf { 3 + it % 5 } + 8, ByteBuffer.wrap(b).getInt(28))
    }

    @Test fun anEncoderThatFailsIsSaidAndReleased() {
        fun case(expected: String?, written: Int = 3000, frames: Int = written, cancel: () -> Unit = {}, set: () -> Unit) {
            codec.reset(); codec.said = aac(); set()
            val e = problem { encode(written = written, frames = frames, cancel = cancel) }
            if (expected != null) assertEquals(expected, e.message) else assertTrue("$e", e is IllegalStateException)
            assertEquals("released once", 1, codec.calls.count { it == "release" })
        }
        val name = "c2.android.aac.encoder"
        case("AAC: $name takes no more sound") { codec.takes = 1 }
        case("AAC: $name stopped answering") { codec.ends = false }
        case("AAC: 2 of 5 frames from $name") { codec.units = 2 }
        case("no such rate") { codec.refuses = IllegalArgumentException("no such rate") }
        case(null) { codec.said = aac(rate = 44_100) }
        case(null) { codec.said = aac(channels = 1) }
        case(null) { codec.said = aac(csd = false) }
        case(null) { codec.said = null }
        case(null) { codec.early = true }
        case(null, written = 100, frames = 200) {}
        var asked = 0
        case("cancelled", cancel = { if (++asked > 3) throw InterruptedException("cancelled") }) {}
        K75MediaPlatform.reset()
        RandomAccessFile(file, "rw").use { f -> assertTrue(problem { AacSink(f, SoundOutput(SoundFormat.AAC, 48_000, 2, 192), 1, "") {} } is IllegalStateException) }
    }

    @Test fun aRateTheSampleEntryCantHoldIsOnlyInTheTimescale() {
        fun movie(rate: Int, config: Int = 2) = audioMovie(SoundOutput(SoundFormat.AAC, rate, 2, 256), 10, 0, ByteArray(config), intArrayOf(5), 36, "x")
        assertEquals(0 to 96_000, movie(96_000).let { it.number("mp4a", 6) to it.number("mdhd", 3) })
        assertEquals(48_000 shl 16, movie(48_000).number("mp4a", 6))
        for (bad in listOf(1, 101)) assertTrue(problem { movie(48_000, bad) } is IllegalArgumentException)
    }

    // ---- AC-3

    private fun ac3(mime: String = "audio/eac3", float: Boolean = false) = MediaDecoder.audio(mime).also { d ->
        d.configure(MediaFormat.createAudioFormat(mime, 48_000, 6).apply { if (float) setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT) }, null, null, 0)
        d.start()
    }
    private fun MediaDecoder.give(size: Int, us: Long, flags: Int = 0) { assertEquals(0, dequeueInputBuffer(0)); queueInputBuffer(0, 0, size, us, flags) }
    /** Two frames of stereo per packet, [tail] more at the end. */
    private fun sound(tail: Int = 0, rate: () -> Int = { 48_000 }, mask: () -> Int = { 12 }) {
        codec.decode = { packet, out, info ->
            info[0] = rate(); info[1] = 2; info[2] = mask()
            out.put(floatArrayOf(0.5f, -1f, 2f, -7f)); if (packet == null) tail else 2
        }
    }
    private val end = MediaCodec.BUFFER_FLAG_END_OF_STREAM
    private val again = MediaCodec.INFO_TRY_AGAIN_LATER
    private val changed = MediaCodec.INFO_OUTPUT_FORMAT_CHANGED

    @Test fun aPacketsSoundComesOutInItsFormatAtItsTime() {
        var rate = 48_000; var mask = 12
        sound(rate = { rate }, mask = { mask })
        val packets = ArrayList<List<Byte>?>()
        val inner = codec.decode
        codec.decode = { p, o, i -> packets += p?.toList(); inner(p, o, i) }
        val d = ac3()
        val info = MediaCodec.BufferInfo()
        assertEquals("klipp.ac3.decoder", d.name)
        assertEquals("as asked for until sound comes", 6 to AudioFormat.ENCODING_PCM_16BIT, d.outputFormat.let { it.getInteger("channel-count") to it.getInteger("pcm-encoding") })
        assertEquals(again, d.dequeueOutputBuffer(info, 0))
        assertEquals(0, d.dequeueInputBuffer(0))
        assertEquals("one buffer", again, d.dequeueInputBuffer(0))
        assertNull(d.getInputBuffer(1))
        d.getInputBuffer(0)!!.put(byteArrayOf(1, 2, 3, 9, 8))
        d.queueInputBuffer(0, 3, 2, 1000, 0)
        assertEquals("from its offset", listOf(listOf<Byte>(9, 8)), packets.toList())
        assertEquals("its output waits", again, d.dequeueInputBuffer(0))
        assertEquals(changed, d.dequeueOutputBuffer(info, 0))
        assertEquals(2 to 12, d.outputFormat.let { it.getInteger("channel-count") to it.getInteger("channel-mask") })
        val i = d.dequeueOutputBuffer(info, 0)
        assertEquals(1000L to 8, info.presentationTimeUs to info.size)
        assertEquals(listOf<Short>(16384, -32768, 32767, -32768), d.getOutputBuffer(i)!!.asShortBuffer().let { s -> List(4) { s.get(it) } })
        d.releaseOutputBuffer(i, false)
        assertNull(d.getOutputBuffer(i))
        d.give(2, 2000)
        assertTrue("the same format isn't told again", d.dequeueOutputBuffer(info, 0) >= 0)
        for (change in listOf({ rate = 44_100 }, { mask = 0 })) {
            change(); d.give(2, 3000)
            assertEquals(changed, d.dequeueOutputBuffer(info, 0)); assertTrue(d.dequeueOutputBuffer(info, 0) >= 0)
        }
        assertEquals(44_100 to false, d.outputFormat.let { it.getInteger("sample-rate") to it.containsKey("channel-mask") })
    }

    @Test fun theEndCarriesTheTailOrIsEmptyAndAFlushBeginsAnew() {
        val info = MediaCodec.BufferInfo()
        for (tail in listOf(1, 0)) {
            sound(tail = tail)
            val d = ac3("audio/ac3", float = true)
            d.give(2, 1000); assertEquals(changed, d.dequeueOutputBuffer(info, 0))
            val i = d.dequeueOutputBuffer(info, 0)
            assertEquals("floats past full scale kept", -7f, d.getOutputBuffer(i)!!.asFloatBuffer().get(3), 0f)
            d.give(0, 0, end)
            assertTrue(d.dequeueOutputBuffer(info, 0) >= 0)
            assertEquals("after the last frame", listOf(1041L, tail * 8L, end.toLong()), listOf(info.presentationTimeUs, info.size.toLong(), info.flags.toLong()))
            assertEquals("ended", again, d.dequeueInputBuffer(0))
            d.flush()
            assertEquals(0, d.dequeueInputBuffer(0))
            d.stop(); d.release(); d.release(); d.stop()
            assertEquals(1, codec.calls.count { it == "close 7" })
            assertEquals(again, d.dequeueInputBuffer(0)); assertNull(d.getInputBuffer(0))
            assertEquals(listOf("released", "released"), listOf(problem { d.flush() }, problem { d.queueInputBuffer(0, 0, 0, 0, 0) }).map { it.message })
            codec.calls.clear()
        }
    }

    @Test fun aBrokenPacketIsTheDecodersErrorAndABadBufferTheCallers() {
        codec.decode = { _, _, _ -> throw IOException("no sync word") }
        val d = ac3()
        val e = problem { d.give(4, 0) }
        assertTrue(e is IllegalStateException && e.message == "no sync word" && e.cause is IOException)
        for ((index, size) in listOf(1 to 4, 0 to -1, 0 to (1 shl 18) + 1)) assertTrue(problem { d.queueInputBuffer(index, 0, size, 0, 0) } is IllegalArgumentException)
    }

    @Test fun withoutTheLibraryThePhonesDecoderIsUsed() {
        fun name(mime: String) = MediaDecoder.audio(mime).name
        assertEquals("audio/mp4a-latm", name("audio/mp4a-latm"))
        assertFalse("never asked for another sound", codec.calls.any { it.startsWith("open") })
        for (answer in listOf<() -> Long>({ 0L }, { throw IOException("no decoder") }, { throw UnsatisfiedLinkError("open") })) { codec.handle = answer;assertEquals("audio/ac3", name("audio/ac3")) }
        codec.handle = { 7L }
        assertEquals("klipp.ac3.decoder", name("audio/eac3-joc"))
        assertEquals(listOf("open false", "open false", "open false", "open true"), codec.calls.toList())
        K75MediaProResSource.loadError = UnsatisfiedLinkError("no library")
        assertEquals("audio/eac3", name("audio/eac3"))

        codec.calls.clear(); codec.said = MediaFormat.createAudioFormat("audio/raw", 48_000, 6)
        val d = ac3()
        val info = MediaCodec.BufferInfo()
        assertEquals(0, d.dequeueInputBuffer(0))
        d.getInputBuffer(0)!!.putShort(77)
        d.queueInputBuffer(0, 0, 12, 0, end)
        assertEquals(changed, d.dequeueOutputBuffer(info, 0))
        assertEquals(6, d.outputFormat.getInteger("channel-count"))
        val i = d.dequeueOutputBuffer(info, 0)
        assertEquals(77 to 3, codec.heard.first() to d.getOutputBuffer(i)!!.remaining())
        d.releaseOutputBuffer(i, false); d.flush(); d.stop(); d.release()
        assertEquals(listOf("configure", "start", "flush", "stop", "release"), codec.calls.toList())
    }
}
