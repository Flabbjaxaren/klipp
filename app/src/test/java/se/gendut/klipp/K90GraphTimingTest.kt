package se.gendut.klipp

import android.content.Context
import android.media.AudioFormat
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.inspector.MediaExtractorCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.AudioTiming
import se.gendut.klipp.engine.AudioTiming.By
import se.gendut.klipp.engine.AudioTiming.Verdict.IRREGULAR
import se.gendut.klipp.engine.AudioTiming.Verdict.REGULAR
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

/** What both extractors (Android's and the player's) find in any file they open: tracks, and the blocks of the one selected. */
internal object K90GraphTape {
    class Block(val timeUs: Long, val data: ByteArray)

    @Volatile var formats: List<MediaFormat> = emptyList()
    @Volatile var blocks: List<Block> = emptyList()
    /** Thrown as a file is opened. */
    @Volatile var refuses: (() -> Throwable)? = null
    /** The block whose bytes can't be read. */
    @Volatile var brokenAt = -1
    val opened = AtomicInteger()
    val released = AtomicInteger()

    fun reset() { formats = emptyList(); blocks = emptyList(); refuses = null; brokenAt = -1; opened.set(0); released.set(0) }

    fun format(mime: String, rate: Int? = 48_000, channels: Int? = 2, vararg more: Pair<String, Int>) = MediaFormat().apply {
        setString(MediaFormat.KEY_MIME, mime)
        if (rate != null) setInteger(MediaFormat.KEY_SAMPLE_RATE, rate)
        if (channels != null) setInteger(MediaFormat.KEY_CHANNEL_COUNT, channels)
        for ((k, v) in more) setInteger(k, v)
    }

    class Reader {
        private var at = 0
        private var selected = -1
        private val now get() = if (selected < 0) null else blocks.getOrNull(at)
        fun open() { opened.incrementAndGet(); refuses?.let { throw it() } }
        fun select(i: Int) { selected = i; at = 0 }
        val track get() = if (now == null) -1 else selected
        val time get() = now?.timeUs ?: -1L
        val size get() = now?.data?.size?.toLong() ?: -1L
        fun advance(): Boolean { at++; return now != null }
        fun read(b: ByteBuffer, offset: Int): Int {
            val s = now ?: return -1
            if (at == brokenAt) throw IllegalArgumentException("the block can't be read")
            b.clear(); b.position(offset); b.put(s.data)
            return s.data.size
        }
        fun release() { released.incrementAndGet() }
    }
}

@Implements(MediaExtractor::class)
internal class K90GraphDeviceExtractor {
    private val r = K90GraphTape.Reader()
    @Implementation fun setDataSource(context: Context, uri: Uri, headers: Map<String, String>?) = r.open()
    @Implementation fun setDataSource(source: MediaDataSource) = r.open()
    @Implementation fun getTrackCount(): Int = K90GraphTape.formats.size
    @Implementation fun getTrackFormat(index: Int): MediaFormat = K90GraphTape.formats[index]
    @Implementation fun selectTrack(index: Int) = r.select(index)
    @Implementation fun getSampleTrackIndex(): Int = r.track
    @Implementation fun getSampleTime(): Long = r.time
    @Implementation fun getSampleSize(): Long = r.size
    @Implementation fun advance(): Boolean = r.advance()
    @Implementation fun readSampleData(b: ByteBuffer, offset: Int): Int = r.read(b, offset)
    @Implementation fun release() = r.release()
}

@Implements(value = MediaExtractorCompat::class, isInAndroidSdk = false)
internal class K90GraphPlayerExtractor {
    private val r = K90GraphTape.Reader()
    @Implementation fun setDataSource(uri: Uri, offset: Long) = r.open()
    @Implementation fun getTrackCount(): Int = K90GraphTape.formats.size
    @Implementation fun getTrackFormat(index: Int): MediaFormat = K90GraphTape.formats[index]
    @Implementation fun selectTrack(index: Int) = r.select(index)
    @Implementation fun getSampleTrackIndex(): Int = r.track
    @Implementation fun getSampleTime(): Long = r.time
    @Implementation fun getSampleSize(): Long = r.size
    @Implementation fun advance(): Boolean = r.advance()
    @Implementation fun readSampleData(b: ByteBuffer, offset: Int): Int = r.read(b, offset)
    @Implementation fun release() = r.release()
}

/** The timing rules for the streams the other tests don't have: rarer codecs and lengths, damaged pages and packets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90GraphTimingTest {
    private fun judge(t: LongArray, mime: String, rate: Int = 48_000, durations: DoubleArray? = null) =
        AudioTiming.judge(t, IntArray(t.size) { 300 }, t.size, mime, rate, 2, durations = durations)

    private fun even(n: Int, us: Double) = LongArray(n) { Math.round(it * us) }
    private fun us(v: Double) = "%.1f µs".format(Locale.ROOT, v)

    @Test fun heAacAndShortAacBlocksAreCountedByTheirOwnLength() {
        val he = even(2000, 2048e6 / 48_000)
        assertEquals("aac 2048" to REGULAR, judge(he, "audio/mp4a-latm").let { it.how to it.verdict })
        val gap = judge(LongArray(2000) { if (it >= 700) he[it] + 42_667 else he[it] }, "audio/mp4a-latm")
        assertEquals("one lost block", IRREGULAR, gap.verdict)
        assertEquals(42_667.0, gap.worstUs.toDouble(), 1.0)
        // 960 samples a block (radio): neither 1024 nor 2048
        assertEquals("one length ${us(20_000.0)}" to REGULAR, judge(even(2000, 20_000.0), "audio/mp4a-latm").let { it.how to it.verdict })
    }

    @Test fun eachCodecsFixedFrameIsItsNominalLength() {
        for ((mime, rate, len) in listOf(Triple("audio/mpeg", 22_050, 576e6 / 22_050), Triple("audio/mpeg", 32_000, 36_000.0),
            Triple("audio/eac3", 48_000, 32_000.0), Triple("audio/3gpp", 8_000, 20_000.0), Triple("audio/amr-wb", 16_000, 20_000.0))) {
            val r = judge(even(40_000, len), mime, rate)
            assertEquals("$mime $rate", "fixed frames ${us(len)}" to REGULAR, r.how to r.verdict)
        }
        // E-AC-3 frames of one 256-sample block: off the nominal length, the stream's own is used
        val r = judge(even(3000, 256e6 / 48_000), "audio/eac3")
        assertEquals("fixed frames ${us(256e6 / 48_000)}" to REGULAR, r.how to r.verdict)
    }

    @Test fun blocksAllAtOneLateTimeAreLateAndNotVerified() {
        for (n in listOf(2, 5)) {
            val r = judge(LongArray(n) { 200_000 }, "audio/vorbis")
            assertEquals(IRREGULAR, r.verdict)
            assertEquals(Triple("no steps", false, n), Triple(r.how, r.verified, r.packets))
        }
    }

    @Test fun packetLengthsCountOnlyWhenEveryPacketHasOne() {
        val t = even(500, 20_000.0)
        assertEquals("packet lengths", judge(t, "audio/opus", durations = DoubleArray(500) { 20_000.0 }).how)
        for (bad in listOf(0 to -1.0, 499 to 0.0, 250 to -1.0)) {
            val r = judge(t, "audio/opus", durations = DoubleArray(500) { if (it == bad.first) bad.second else 20_000.0 })
            assertEquals("$bad", "one length ${us(20_000.0)}" to REGULAR, r.how to r.verdict)
        }
    }

    @Test fun aStreamWithNoUsualLengthIsNotTakenForInTime() {
        // every step another length: none is the stream's own
        var at = 0L
        val r = judge(LongArray(151) { i -> at.also { at += 10_000 + 4_000L * i } }, "audio/vorbis")
        assertEquals(IRREGULAR, r.verdict)
        assertEquals("one length ${us(10_000.0)}", r.how)
    }

    @Test fun manyGapsAndAStepBackInAVaryingStream() {
        // 20 and 60 ms packets by turns; 300 ms lost 19 times
        var at = 0L
        val lost = judge(LongArray(3000) { i -> if (i > 0 && i % 150 == 0) at += 300_000; at.also { at += if (i % 2 == 1) 60_000 else 20_000 } }, "audio/opus")
        assertTrue(lost.how, lost.how.startsWith("steps"))
        assertEquals("they add up", 19 * 300_000L, lost.worstUs)
        assertEquals("only the first are listed", 8, lost.gaps.size)
        assertTrue(lost.gaps.all { it.second == 300_000L })
        // the clock set back 200 ms after a 60 ms packet
        at = 0
        val t = LongArray(3000) { i -> if (i == 1500) at -= 200_000; at.also { at += if (i % 2 == 1) 60_000 else 20_000 } }
        val back = judge(t, "audio/opus")
        assertEquals(Triple(IRREGULAR, -140_000L, t[1500]), Triple(back.verdict, back.worstUs, back.worstAtUs))
    }

    // ---- Ogg pages and Opus packets

    private fun page(granule: Long, body: ByteArray, serial: Int = 7): ByteArray =
        ByteBuffer.allocate(28 + body.size).order(ByteOrder.LITTLE_ENDIAN).put("OggS".toByteArray()).put(0).put(0).putLong(granule)
            .putInt(serial).putInt(0).putInt(0).put(1).put(body.size.toByte()).put(body).array()

    private fun vorbis(rate: Int, name: String = "vorbis"): ByteArray =
        ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN).put(1).put(name.toByteArray()).putInt(0).put(2).putInt(rate).array()

    @Test fun anOggVorbisFileEndsAtItsLastFinishedPage() {
        val head = page(0, vorbis(44_100))
        val end = page(88_200, ByteArray(20))
        assertEquals(2_000_000L, AudioTiming.oggEndUs(head, end))
        assertEquals("a page no packet ends on says −1", 2_000_000L, AudioTiming.oggEndUs(head, end + page(-1, ByteArray(20))))
        assertNull(AudioTiming.oggEndUs(head, page(-1, ByteArray(20))))
        assertNull("no page, only the beginnings of its mark", AudioTiming.oggEndUs(head, "OxOgxOggx".toByteArray() + ByteArray(40)))
        assertNull("shorter than a page", AudioTiming.oggEndUs(head, ByteArray(10)))
    }

    @Test fun anOggHeadThatCantBeReadGivesNoEnd() {
        val end = page(88_200, ByteArray(20))
        val heads = mapOf("no rate" to page(0, vorbis(0)), "a negative rate" to page(0, vorbis(-1)), "another codec" to page(0, "Speex   ".toByteArray() + ByteArray(20)),
            "a first byte alike" to page(0, vorbis(44_100, "theora")), "cut in the page's head" to page(0, vorbis(44_100)).copyOf(20),
            "cut in the codec's head" to page(0, vorbis(44_100)).copyOf(36), "no Ogg" to ByteArray(60))
        for ((why, head) in heads) assertNull(why, AudioTiming.oggEndUs(head, end))
    }

    @Test fun opusHybridAndMultiFramePackets() {
        assertEquals(listOf(10_000L, 20_000L, 10_000L, 20_000L), (12..15).map { AudioTiming.opusUs(it shl 3, -1) })
        assertEquals("two frames of unlike size", 40_000L, AudioTiming.opusUs((13 shl 3) or 2, 0))
        assertEquals("the count's flags aren't frames", 120_000L, AudioTiming.opusUs((3 shl 3) or 3, 0xC2))
        assertEquals("the frame count is missing", 0L, AudioTiming.opusUs((13 shl 3) or 3, -1))
    }

    // ---- PCM

    @Test fun pcmSampleSizesAreTheBlocksUnlessTheyMakeNoSense() {
        val still = LongArray(3)
        val said = mapOf(AudioFormat.ENCODING_PCM_8BIT to 1, AudioFormat.ENCODING_PCM_16BIT to 2, AudioFormat.ENCODING_PCM_24BIT_PACKED to 3,
            AudioFormat.ENCODING_PCM_32BIT to 4, AudioFormat.ENCODING_PCM_FLOAT to 4, 0x10000000 to 2, 0x50000000 to 3, 0x60000000 to 4, null to 2, 999 to 2)
        for ((enc, bytes) in said) assertEquals("$enc, nothing to measure", bytes, AudioTiming.pcmBytes(enc, still, IntArray(3) { 960 }, 3, 48_000, 1))
        val t = LongArray(20) { it * 10_000L }
        fun seen(enc: Int?, perSample: Int, channels: Int = 2) = AudioTiming.pcmBytes(enc, t, IntArray(20) { 480 * maxOf(channels, 1) * perSample }, 20, 48_000, channels)
        assertEquals("the blocks over the format", 3, seen(AudioFormat.ENCODING_PCM_16BIT, 3))
        assertEquals(4, seen(null, 4))
        assertEquals(2, seen(AudioFormat.ENCODING_PCM_16BIT, 2))
        assertEquals("no channel count", 3, seen(null, 3, channels = 0))
        assertEquals("a size no sample has: the format's", 3, seen(AudioFormat.ENCODING_PCM_24BIT_PACKED, 9))
        assertEquals("… or 16 bits", 2, seen(null, 9))
    }

    /** One of the app's own Ogg Vorbis sounds, read by the player's real extractor. */
    @Test fun aRealVorbisFileIsVerifiedByItsPacketsAndEndsWithItsPages() {
        val ctx = RuntimeEnvironment.getApplication()
        val bytes = ZipInputStream(ctx.assets.open("sounds/kenney-jingles-sounds-1.zip")).use { z ->
            generateSequence { z.nextEntry }.first { !it.isDirectory && it.name.endsWith(".ogg") }
            z.readBytes()
        }
        val f = File(ctx.cacheDir, "k90_jingle.ogg").apply { writeBytes(bytes) }
        val r = AudioTiming.scan(ctx, Uri.fromFile(f), by = By.MEDIA3)
        assertEquals(Triple(REGULAR, "packet lengths", true), Triple(r.verdict, r.how, r.verified))
        val end = AudioTiming.oggEndUs(bytes, bytes)!!
        assertTrue("the last packet at ${r.lastUs}, the pages end at $end", Math.abs(end - r.lastUs) < 100_000)
    }
}

/** A scan of a file as its extractor gives it: growing over thousands of packets, damaged packets, formats, failures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90GraphDeviceExtractor::class, K90GraphPlayerExtractor::class])
class K90GraphScanTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val file = Uri.parse("file:///k90/sound")

    @Before fun empty() = K90GraphTape.reset()

    private fun tape(format: MediaFormat, blocks: List<K90GraphTape.Block>) { K90GraphTape.formats = listOf(format); K90GraphTape.blocks = blocks }
    private fun scan(by: By = By.ANDROID, stream: Int = 0, stop: () -> Boolean = { false }) = AudioTiming.scan(ctx, file, stream, by, stop)
    private fun allReleased() = assertEquals("every extractor is released", K90GraphTape.opened.get(), K90GraphTape.released.get())

    /** Opus of 20 ms packets with one of 60 ms (three frames) in five; [gap] µs lost before packet 3000. */
    private fun opus(n: Int, gap: Long = 0): List<K90GraphTape.Block> {
        var at = 0L
        return List(n) { i ->
            if (i == 3000) at += gap
            val long = i % 5 == 4
            val data = if (long) byteArrayOf(0xFB.toByte(), 3) else if (i % 5 == 0) byteArrayOf(0xF8.toByte()) else byteArrayOf(0xF8.toByte(), 0)
            K90GraphTape.Block(at, data).also { at += if (long) 60_000 else 20_000 }
        }
    }

    @Test fun opusPacketsSayTheirOwnLengthOverALongFile() {
        for (by in By.entries) {
            var asked = 0
            tape(K90GraphTape.format("audio/opus"), opus(5000))
            val r = scan(by) { asked++; false }
            assertEquals(Triple(REGULAR, "packet lengths", 5000), Triple(r.verdict, r.how, r.packets))
            assertEquals(K90GraphTape.blocks.last().timeUs, r.lastUs)
            assertEquals("asked to stop every 1024 packets", 4, asked)
            tape(K90GraphTape.format("audio/opus"), opus(5000, gap = 300_000))
            val g = scan(by)
            assertEquals(IRREGULAR, g.verdict)
            assertEquals(listOf(K90GraphTape.blocks[3000].timeUs to 300_000L), g.gaps)
        }
        allReleased()
    }

    @Test fun aPacketThatCantBeReadLeavesTheStepsToJudge() {
        val whole = List(100) { K90GraphTape.Block(it * 20_000L, byteArrayOf(0xF8.toByte(), 0)) }
        tape(K90GraphTape.format("audio/opus"), whole.mapIndexed { i, b -> if (i == 40) K90GraphTape.Block(b.timeUs, ByteArray(0)) else b })
        assertEquals("one length 20000.0 µs" to REGULAR, scan().let { it.how to it.verdict })
        tape(K90GraphTape.format("audio/opus"), whole)
        K90GraphTape.brokenAt = 40
        assertEquals("one length 20000.0 µs" to REGULAR, scan().let { it.how to it.verdict })
    }

    /** Vorbis as Media3's Ogg reader gives it: each packet ends with its sample count, [said] of the packet and its true count. */
    private fun vorbis(n: Int = 400, said: (Int, Int) -> Int = { _, c -> c }): List<K90GraphTape.Block> {
        var g = 0L
        return List(n) { i ->
            val count = if (i == 0) 0 else if (i % 4 == 3) 128 else 1024
            val data = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).put(1).putInt(said(i, count)).array()
            K90GraphTape.Block(g * 1_000_000 / 44_100, data).also { g += count }
        }
    }
    private val vorbisFormat get() = K90GraphTape.format("audio/vorbis", 44_100)

    @Test fun vorbisSampleCountsVerifyThePlayersReadingOnly() {
        tape(vorbisFormat, vorbis())
        val p = scan(By.MEDIA3)
        assertEquals(Triple(REGULAR, "packet lengths", true), Triple(p.verdict, p.how, p.verified))
        val d = scan(By.ANDROID)
        assertEquals("Android puts no counts there", REGULAR to false, d.verdict to d.verified)
        assertTrue(d.how, d.how.startsWith("steps"))
    }

    @Test fun vorbisCountsThatCantBeRightAreNotUsed() {
        val wrong = mapOf(
            "negative" to vorbis { i, c -> if (i == 9) -5 else c }, "larger than a packet" to vorbis { i, c -> if (i == 9) 16_385 else c },
            "half the file" to vorbis { _, c -> c / 2 }, "a packet too short to hold one" to vorbis().mapIndexed { i, b -> if (i == 9) K90GraphTape.Block(b.timeUs, ByteArray(4)) else b },
        )
        for ((why, blocks) in wrong) {
            tape(vorbisFormat, blocks)
            val r = scan(By.MEDIA3)
            assertTrue("$why: ${r.how}", r.how.startsWith("steps") && !r.verified)
        }
        tape(vorbisFormat, List(6) { K90GraphTape.Block(0, byteArrayOf(1, 0, 4, 0, 0)) })
        assertEquals("all at one time", "no steps" to false, scan(By.MEDIA3).let { it.how to it.verified })
        tape(vorbisFormat, vorbis(1))
        assertEquals("one block", scan(By.MEDIA3).how)
    }

    @Test fun onlyPcmTheStandInReadsIsDecodable() {
        val exo = "exo-pcm-encoding-int"
        val enc = MediaFormat.KEY_PCM_ENCODING
        // the format's words, bytes per sample in the blocks, whether a stand-in can be made of it
        val cases = listOf<Triple<List<Pair<String, Int>>, Int, Boolean>>(
            Triple(emptyList(), 2, true), Triple(listOf(enc to AudioFormat.ENCODING_PCM_16BIT), 2, true), Triple(listOf(enc to AudioFormat.ENCODING_PCM_FLOAT), 4, true),
            Triple(listOf(enc to AudioFormat.ENCODING_PCM_16BIT, exo to AudioFormat.ENCODING_PCM_16BIT), 2, true),
            Triple(listOf(enc to AudioFormat.ENCODING_PCM_24BIT_PACKED), 3, false), Triple(listOf(enc to AudioFormat.ENCODING_PCM_32BIT), 4, false),
            Triple(listOf(enc to AudioFormat.ENCODING_PCM_8BIT), 1, false), Triple(listOf(enc to AudioFormat.ENCODING_PCM_16BIT, exo to 0x10000000), 2, false),
            Triple(emptyList(), 3, false), Triple(listOf(enc to AudioFormat.ENCODING_PCM_16BIT), 3, false), Triple(listOf(enc to AudioFormat.ENCODING_PCM_24BIT_PACKED), 2, false),
        )
        for ((says, bytes, ok) in cases) for (channels in listOf(2, null)) {
            tape(K90GraphTape.format("audio/raw", 48_000, channels, *says.toTypedArray()), List(50) { K90GraphTape.Block(it * 10_000L, ByteArray(480 * 2 * bytes)) })
            val r = scan()
            assertEquals("$says $bytes", Triple("pcm sizes", 0L, ok), Triple(r.how, r.worstUs, r.decodable))
            assertEquals(REGULAR, r.verdict)
        }
    }

    @Test fun theStreamAskedForIsReadPastTracksWithoutSound() {
        K90GraphTape.formats = listOf(MediaFormat(), MediaFormat.createVideoFormat("video/avc", 64, 64), K90GraphTape.format("audio/mp4a-latm"), K90GraphTape.format("audio/opus"))
        K90GraphTape.blocks = List(10) { K90GraphTape.Block(it * 20_000L, byteArrayOf(0xF8.toByte())) }
        assertEquals("packet lengths", scan(stream = 1).how)
        for ((by, whose) in listOf(By.ANDROID to "device's", By.MEDIA3 to "player's")) {
            val e = assertThrows(AudioTiming.Unreadable::class.java) { scan(by, stream = 2) }
            assertEquals("the file has no audio stream 3 the $whose extractor can read", e.message)
        }
        allReleased()
    }

    @Test fun aTrackWithoutBlocksOrRateIsUnreadableNotInTime() {
        for ((by, whose) in listOf(By.ANDROID to "device's", By.MEDIA3 to "player's")) {
            tape(K90GraphTape.format("audio/raw"), emptyList())
            assertEquals("the $whose extractor gives no sound from the stream", assertThrows(AudioTiming.Unreadable::class.java) { scan(by) }.message)
            tape(K90GraphTape.format("audio/vorbis", rate = null), vorbis(20))
            assertEquals("the audio stream has no sample rate", assertThrows(AudioTiming.Unreadable::class.java) { scan(by) }.message)
        }
        allReleased()
    }

    @Test fun aFileThatCantBeOpenedNowIsNoVerdict() {
        for (by in By.entries) for ((error, why) in listOf(IOException("no grant") to "no grant", IOException() to "IOException")) {
            K90GraphTape.refuses = { error }
            assertEquals("the file can't be opened ($why)", assertThrows(AudioTiming.CantOpen::class.java) { scan(by) }.message)
        }
        allReleased()
    }

    @Test fun aStoppedScanLetsTheFileGo() {
        tape(K90GraphTape.format("audio/opus"), opus(5000))
        var asked = 0
        assertThrows(InterruptedException::class.java) { scan { ++asked == 2 } }
        assertEquals(2, asked)
        assertFalse("something was opened", K90GraphTape.opened.get() == 0)
        allReleased()
    }
}
