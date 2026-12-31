package se.gendut.klipp

import android.media.MediaFormat as F
import org.junit.Assert.*
import org.junit.Test
import se.gendut.klipp.engine.*
import se.gendut.klipp.engine.ProResPlan as P

class K90gRawDeliveryTest {
    private fun pcm(n: Int) = ShortArray(n) { (it + 1).toShort() }
    private fun place(a: ShortArray, vararg b: Long, rate: Int = 1000, ch: Int = 1) = RawSound.place(a, b, rate, ch)
    private fun track(i: Int, ch: Int = 1, rate: Int = 48000, codec: String = "pcm_s16le", ok: Boolean = true) = P.AudioTrack(i, codec, ch, rate, ok)

    @Test fun colorMetadata() {
        val sdr = F.COLOR_TRANSFER_SDR_VIDEO; val lim = F.COLOR_RANGE_LIMITED
        val s709 = F.COLOR_STANDARD_BT709; val s2020 = F.COLOR_STANDARD_BT2020
        val pal = F.COLOR_STANDARD_BT601_PAL; val ntsc = F.COLOR_STANDARD_BT601_NTSC
        assertEquals(P.Colors(pal, sdr, lim, 5, 1, 5, 1), P.colors(5, 1, 5, 1))
        assertEquals(P.Colors(ntsc, sdr, lim, 6, 6, 6, 1), P.colors(6, 6, 6, 1))
        assertEquals(P.Colors(pal, sdr, lim, 5, 1, 5, 1), P.colors(2, 2, 5, 1))
        assertEquals(P.Colors(ntsc, sdr, lim, 6, 1, 6, 1), P.colors(2, 2, 6, 1))
        assertEquals(P.Colors(s709, sdr, lim, 1, 1, 1, 1), P.colors(2, 2, 2, 0))
        assertEquals(P.Colors(s2020, sdr, lim, 9, 14, 9, 1), P.colors(9, 14, 9, 1))
        assertEquals(P.Colors(s2020, sdr, lim, 9, 15, 9, 1), P.colors(2, 15, 10, 1))
        val hlg = P.colors(9, 18, 9, 1); val pq = P.colors(9, 16, 10, 2)
        assertEquals(P.Colors(s2020, F.COLOR_TRANSFER_HLG, lim, 9, 18, 9, 1), hlg)
        assertEquals(P.Colors(s2020, F.COLOR_TRANSFER_ST2084, F.COLOR_RANGE_FULL, 9, 16, 9, 2), pq)
        assertEquals(listOf(true, true, false), listOf(hlg.hdr, pq.hdr, P.colors(1, 1, 1, 1).hdr))
    }
    @Test fun sizeRateAndMime() {
        assertEquals(P.Size(1920, 1080), P.outputSize(1921, 1081) { _, _ -> true })
        assertEquals(P.Size(1280, 720), P.outputSize(3840, 2160) { w, _ -> w <= 1280 })
        assertNull(P.outputSize(1920, 1080) { _, _ -> false })
        assertNull(P.outputSize(0, 1080) { _, _ -> true }); assertNull(P.outputSize(1920, -1) { _, _ -> true })
        assertFalse(P.Size(1920, 1080).scaledFrom(1921, 1081)); assertTrue(P.Size(1280, 720).scaledFrom(3840, 2160))
        for (f in doubleArrayOf(30.0, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) assertEquals(54_120_960, P.bitrate(1920, 1080, f))
        assertEquals(45_100_800, P.bitrate(1920, 1080, 25.0))
        assertEquals(43_253_514, P.bitrate(1920, 1080, P.fps(24000, 1001)))
        assertEquals(76_538_595, P.bitrate(1920, 1080, 60.0))
        assertEquals(10_000_000, P.bitrate(320, 240, 30.0)); assertEquals(10_000_000, P.bitrate(1920, 1080, 30.0, 1))
        assertEquals(20_000_000, P.bitrate(1920, 1080, 30.0, 20_000_000))
        assertEquals(400_000_000, P.bitrate(8192, 4320, 60.0, Int.MAX_VALUE))
        for ((n, d) in listOf(0 to 1, 25 to 0, -25 to 1, 25 to -1)) assertEquals(0.0, P.fps(n, d), 0.0)
        for (m in listOf(null, "", "video/avc", "garbage")) assertFalse(P.isProResMime(m))
        assertTrue(P.isProResMime("video/PRORES")); assertTrue(P.isApv("APV1"))
        assertFalse(P.isApv(null)); assertFalse(P.isProRes(null))
    }
    @Test fun audioPlanDrops() {
        assertEquals(P.AudioPlan.None, P.audioPlan(emptyList()))
        val bad = listOf(track(0, ch = 0), track(1, rate = 0), track(2, ok = false))
        assertEquals(P.AudioPlan.None, P.audioPlan(listOf(track(5, ch = 0, codec = "aac"))))
        assertEquals(P.AudioPlan.None, P.audioPlan(bad))
        assertEquals(P.AudioPlan.Copy(3, listOf(null, null, null, P.Slot(0, 2))), P.audioPlan(bad + track(3, 2, codec = "aac")))
        val mixed = listOf(track(0, 2), track(1, rate = 44100), track(2, ok = false), track(3))
        assertEquals(P.AudioPlan.Keep(listOf(0, 3), 3, 48000, listOf(P.Slot(0, 2), null, null, P.Slot(2, 1))), P.audioPlan(mixed))
        val many = P.audioPlan(List(17) { track(it) }) as P.AudioPlan.Keep
        assertEquals((0..15).toList(), many.streams); assertNull(many.slots[16])
        assertEquals(P.AudioPlan.Keep(listOf(0), 64, 48000, listOf(P.Slot(0, 64), null)), P.audioPlan(listOf(track(0, 64), track(1))))
    }
    @Test fun untouchedInputs() {
        val a = pcm(20)
        for (r in intArrayOf(0, -1)) assertSame(a, place(a, 0, 10, 50_000_000, 10, rate = r))
        assertSame(a, place(a, 0, 10, 50_000_000, 10, ch = 0))
        assertSame(a, place(a)); assertSame(a, place(a, 0, 20))
        assertSame(a, place(a, -1, 10, 50_000_000, 10)); assertSame(a, place(a, 0, 10, -1, 10))
        for (t in longArrayOf(5_000_000, 15_000_000, 10_011_000_000, 86_400_000_000_001, Long.MAX_VALUE))
            assertSame(a, place(a, 0, 10, t, 10))
        assertSame(a, place(a, 1_000_000_000_000_000, 10, 0, 10))
    }
    @Test fun gapOverlapAndDuplicate() {
        val a = pcm(20); val head = a.copyOf(10); val tail = a.copyOfRange(10, 20)
        assertArrayEquals(head + ShortArray(6) + tail, place(a, 0, 10, 16_000_000, 10))
        assertArrayEquals(head + ShortArray(10_000) + tail, place(a, 0, 10, 10_010_000_000, 10))
        assertArrayEquals(head + a.copyOfRange(16, 20), place(a, 0, 10, 4_000_000, 10))
        assertArrayEquals(head, place(a, 0, 10, 0, 10))
    }
    @Test fun oddStereoAndTruncatedPcm() {
        assertArrayEquals(shortArrayOf(1, 2, 3, 4, 6, 7, 8, 9), place(pcm(9), 0, 5, 2_000_000, 4, ch = 2))
        val head = pcm(10)
        assertArrayEquals(head + ShortArray(6) + shortArrayOf(11, 12, 13) + ShortArray(7), place(pcm(13), 0, 10, 16_000_000, 10))
        assertArrayEquals(pcm(5) + ShortArray(21), place(pcm(5), 0, 10, 16_000_000, 10))
    }
    @Test fun rejectsMoreThanMaxIntBeforeAllocating() {
        val e = assertThrows(IllegalStateException::class.java) { place(pcm(2), 0, 1L shl 31, 0, 3, rate = 48000, ch = 2) }
        assertEquals("RAW sound too long", e.message)
    }

    @Test fun tooSmallSizeIsRejectedBeforeAskingEncoder() {
        for ((w, h) in listOf(0 to 0, 1 to 1080, 1920 to 1))
            assertNull(P.outputSize(w, h) { _, _ -> error("encoder asked") })
        assertEquals(P.Size(2, 2), P.outputSize(3, 3) { _, _ -> true })
    }

    @Test fun invalidPcmDoesNotDecideRate() {
        val p = P.audioPlan(listOf(track(0, ch = 0), track(1, ch = 65), track(2, ch = 2, rate = 96000))) as P.AudioPlan.Keep
        assertEquals(listOf(2) to 96000, p.streams to p.rate)
        assertEquals(listOf(null, null, P.Slot(0, 2)), p.slots)
    }

    @Test fun channelLimitHoldsWithoutOverflow() {
        val p = P.audioPlan(listOf(track(0), track(1, ch = Int.MAX_VALUE), track(2, ch = 63), track(3))) as P.AudioPlan.Keep
        assertEquals(listOf(0, 2) to 64, p.streams to p.channels)
        assertEquals(listOf(P.Slot(0, 1), null, P.Slot(1, 63), null), p.slots)
    }

    @Test fun invalidPcmFallsBackToAacOrNone() {
        val bad = listOf(track(0, ch = 0), track(1, ch = 65))
        assertEquals(P.AudioPlan.None, P.audioPlan(bad))
        assertEquals(P.AudioPlan.Copy(2, listOf(null, null, P.Slot(0, 2))), P.audioPlan(bad + track(2, ch = 2, codec = "aac")))
    }
}
