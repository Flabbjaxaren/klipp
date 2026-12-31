package se.gendut.klipp

import android.content.Context
import android.media.*
import android.net.Uri
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowSystemClock
import se.gendut.klipp.engine.DoviNits
import java.nio.ByteBuffer

/** A film's tracks and samples (null: the read fails); sample [big] needs more than 8 MB, [slow]: 16 s a read. */
@Implements(MediaExtractor::class)
class K90HdrFilm {
    private var at = 0
    @Implementation fun setDataSource(context: Context, uri: Uri, headers: Map<String, String>?) { opens++; if (formats.isEmpty()) throw java.io.IOException("no file") }
    @Implementation fun getTrackCount(): Int = formats.size
    @Implementation fun getTrackFormat(index: Int): MediaFormat = formats[index]
    @Implementation fun seekTo(timeUs: Long, mode: Int) { at = 0 }
    @Implementation fun getSampleTime(): Long = if (at < samples.size) at * 33_333L else -1L
    @Implementation fun advance(): Boolean = ++at < samples.size
    @Implementation fun readSampleData(buffer: ByteBuffer, offset: Int): Int {
        val s = samples[at] ?: return -1
        require(at != big || buffer.capacity() > 8 shl 20) { "too small" }
        if (slow) ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(16))
        buffer.clear(); buffer.put(s)
        return s.size
    }
    @Implementation fun release() { closes++ }
    companion object {
        var formats = emptyList<MediaFormat>(); var samples = emptyList<ByteArray?>(); var big = -1; var slow = false; var opens = 0; var closes = 0
    }
}

/** Dolby Vision's brightness over a whole clip, from RPUs written bit by bit here. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90HdrFilm::class])
class K90HdrDoviTest {
    private class Bits {
        val s = StringBuilder()
        fun u(n: Int, v: Int = 0) = apply { if (n > 0) s.append(v.toString(2).padStart(n, '0')) }
        fun ue(vararg v: Int) = apply { for (x in v) (x + 1).toString(2).let { s.append("0".repeat(it.length - 1)).append(it) } }
        fun align() = apply { while (s.length % 8 != 0) s.append('0') }
        /** The NAL unit: its header, and a 3 put in wherever the bytes would look like a start code. */
        fun nal(): ByteArray {
            val out = arrayListOf(0x7c, 1); var zeros = 0
            for (b in align().u(8, 0x80).s.chunked(8).map { it.toInt(2) }) {
                if (zeros >= 2 && b <= 3) { out += 3; zeros = 0 }
                out += b; zeros = if (b == 0) zeros + 1 else 0
            }
            return ByteArray(out.size) { out[it].toByte() }
        }
    }

    private fun rpu(l1: List<Int>? = listOf(12, 2292, 1759), prefix: Int = 0x19, type: Int = 2, fmt: Int = 0, cdt: Int? = 0, residual: Boolean = false,
                    prev: Boolean = false, curve: Int = 0, linear: Int = 0, dm: Boolean = true): ByteArray {
        val b = Bits().u(8, prefix).u(6, type).u(11, fmt).u(4, 1).u(4).u(1, if (cdt != null) 1 else 0)
        if (cdt != null) {
            b.u(1).u(2, cdt); if (cdt == 0) b.ue(23); b.u(3)
            if (fmt == 0) b.ue(2, 2, 4).u(5).u(1, if (residual) 0 else 1)
        }
        b.u(1, if (dm) 1 else 0).u(1, if (prev) 1 else 0).ue(0)
        if (!prev) {
            b.ue(0, 0); repeat(3) { b.ue(0).u(10).u(10, 1023) }; b.ue(0, 0)
            fun coefs(n: Int) = repeat(n) { if (cdt == 1) b.u(32) else b.ue(1).u(if (cdt == null) 0 else 23) }
            repeat(3) { b.ue(curve); if (curve == 0) { b.ue(0).u(1, linear); coefs(2) } else { b.u(2, 1); coefs(15) } }
        }
        if (dm) {
            b.ue(0, 0, 0).u(475).u(12, 62).u(12, 3079).u(10, 42).ue(if (l1 == null) 0 else 2)
            // another level's block before L1
            if (l1 != null) { b.align().ue(1).u(8, 3).u(8, 0x55).ue(5).u(8, 1); l1.forEach { b.u(12, it) }; b.u(4) }
        }
        return b.nal()
    }

    private val aud = byteArrayOf(0x46, 1, 0x50)
    private fun startCodes(vararg n: ByteArray) = n.fold(ByteArray(0)) { a, x -> a + byteArrayOf(0, 0, 0, 1) + x }
    private fun lengths(vararg n: ByteArray) = n.fold(ByteArray(0)) { a, x -> a + byteArrayOf(0, 0, (x.size shr 8).toByte(), x.size.toByte()) + x }
    private fun frame(peak: Int, avg: Int) = startCodes(aud, rpu(listOf(0, peak, avg)))
    private fun video(edit: MediaFormat.() -> Unit = {}) = MediaFormat.createVideoFormat("video/dolby-vision", 1920, 1080).apply(edit)

    @Before @After fun reset() { K90HdrFilm.apply { formats = listOf(video()); samples = emptyList(); big = -1; slow = false; opens = 0; closes = 0 } }
    private fun summary(vararg s: ByteArray?, uri: Uri = Uri.parse("file:///k90/${n++}.mp4")): DoviNits.Summary? {
        K90HdrFilm.samples = s.toList()
        return DoviNits.summary(RuntimeEnvironment.getApplication(), uri).also { assertEquals("closed", K90HdrFilm.opens, K90HdrFilm.closes) }
    }

    @Test fun theBrightestFrameAndTheAveragesRangeAreFoundInEitherFramingAndReadOnce() {
        K90HdrFilm.formats = listOf(MediaFormat(), MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2), video())
        val uri = Uri.parse("file:///k90/walk.mp4")
        val s = summary(frame(2292, 1759), lengths(aud, rpu(listOf(0, 3079, 2000))), frame(2000, 1500), uri = uri)!!
        assertEquals(listOf(3079, 1500, 2000, 3079).map { DoviNits.nits(it).toInt() }, listOf(s.peak, s.avgLow, s.avgHigh, s.masterMax))
        assertEquals(3 to 1, s.frames to s.every)
        assertSame(s, summary(uri = uri))
        assertEquals(1, K90HdrFilm.opens)
    }

    @Test fun aLongClipIsSampledByItsFrameRate() {
        val rates = listOf(30f to 2, 60 to 4, null to 2)
        for ((rate, every) in rates) {
            K90HdrFilm.formats = listOf(video { setLong("durationUs", 240_000_000L); when (rate) { is Float -> setFloat("frame-rate", rate); is Int -> setInteger("frame-rate", rate); else -> Unit } })
            // the frames between are brighter: not read
            val s = summary(*Array(5) { frame(if (it % every == 0) 1500 else 3079, 1000) })!!
            assertEquals(every to 4 / every + 1, s.every to s.frames)
            assertEquals(DoviNits.nits(1500).toInt(), s.peak)
        }
    }

    @Test fun aFilmWithoutBrightnessSaysNothingAndIsNotReadAgain() {
        val whole = rpu()
        for ((i, bad) in listOf(startCodes(aud), startCodes(rpu(l1 = null)), startCodes(rpu(prefix = 0x18)), lengths(whole.copyOf(12)), lengths(whole).copyOf(40), byteArrayOf(0, 0)).withIndex()) {
            val uri = Uri.parse("file:///k90/none$i.mp4")
            assertNull("$i", summary(bad, bad, bad, frame(3079, 2000), uri = uri))
            assertNull(summary(frame(3079, 2000), uri = uri))
            assertEquals("$i", i + 1, K90HdrFilm.opens)
        }
        assertNull("the first read fails", summary(null, frame(3079, 2000)))
        assertNull("no samples", summary())
        K90HdrFilm.formats = listOf(MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2))
        assertNull(summary(frame(3079, 2000)))
        K90HdrFilm.formats = emptyList()
        assertNull("can't be opened", summary(frame(3079, 2000)))
    }

    @Test fun framesWithoutMetadataLargeSamplesAndSlowReadsAreGotThrough() {
        K90HdrFilm.big = 2
        val s = summary(startCodes(aud), startCodes(aud), frame(2292, 1759), startCodes(aud))!!
        assertEquals(1 to DoviNits.nits(2292).toInt(), s.frames to s.peak)
        K90HdrFilm.big = -1; K90HdrFilm.slow = true
        assertEquals("what fifteen seconds gave", 1, summary(frame(2292, 1759), frame(3079, 2000))!!.frames)
    }

    @Test fun everyCurveTypeLeadsToTheSameBrightnessAndWhatCannotBeReadIsNone() {
        for (b in listOf(rpu(), rpu(curve = 1), rpu(cdt = 1), rpu(cdt = 1, curve = 1), rpu(cdt = null), rpu(fmt = 0x100), rpu(prev = true))) {
            val r = DoviNits.parse(b)!!
            assertArrayEquals(intArrayOf(12, 2292, 1759), r.l1)
            assertEquals(listOf(1, 62, 3079), listOf(r.profile, r.srcMinPq, r.srcMaxPq))
        }
        for (b in listOf(rpu(type = 1), rpu(residual = true), rpu(curve = 2), rpu(linear = 1))) assertNull(DoviNits.parse(b))
        assertNull("no display metadata", DoviNits.parse(rpu(dm = false))!!.l1)
    }

    private companion object { var n = 0 }
}
