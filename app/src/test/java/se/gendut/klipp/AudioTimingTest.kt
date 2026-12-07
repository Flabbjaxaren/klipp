package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.AudioTiming
import se.gendut.klipp.engine.AudioTiming.Verdict.IRREGULAR
import se.gendut.klipp.engine.AudioTiming.Verdict.REGULAR

/**
 * The check that sends a file's audio to a stand-in placed by its times (F90/F91): a stream that starts late or has a
 * gap is irregular; rounding of the times to whole milliseconds, a few ms of jitter, decoder priming before the file's
 * 0 and a small start offset are not.
 */
class AudioTimingTest {
    private val aac = "audio/mp4a-latm"
    private val raw = "audio/raw"
    private val opus = "audio/opus"

    /** AAC blocks of 1024 samples at [rate]: [n] of them from [startUs], [gap] (block index → extra µs before it). */
    private fun aacTimes(n: Int, rate: Int = 48_000, startUs: Long = 0, gap: Map<Int, Long> = emptyMap(), round: (Double) -> Long = { Math.round(it) }): LongArray {
        var extra = 0L
        return LongArray(n) { i -> extra += gap[i] ?: 0L; round(startUs + extra + i * 1024 * 1_000_000.0 / rate) }
    }

    private fun judge(t: LongArray, mime: String = aac, rate: Int = 48_000, sizes: IntArray = IntArray(t.size) { 300 }, channels: Int = 2, pcmBytes: Int = 2) =
        AudioTiming.judge(t, sizes, t.size, mime, rate, channels, pcmBytes)

    @Test fun aContinuousStreamIsRegular() {
        val r = judge(aacTimes(5000))
        assertEquals(REGULAR, r.verdict)
        assertEquals(0L, r.worstUs)
        assertEquals("aac 1024", r.how)
    }

    @Test fun timesRoundedToWholeMillisecondsAreRegularOverAnHour() {
        // 21.333 ms blocks stamped 0, 21000, 43000 … (a container with a 1 ms time base): never more than 1 ms off
        val r = judge(aacTimes(168_750, round = { Math.round(it / 1000.0) * 1000 }))
        assertEquals(REGULAR, r.verdict)
        assertTrue("rounding stays within a ms, was ${r.worstUs}", Math.abs(r.worstUs) <= 1000)
        // 44.1 kHz too (23.22 ms blocks)
        assertEquals(REGULAR, judge(aacTimes(50_000, 44_100, round = { Math.floor(it / 1000.0).toLong() * 1000 }), rate = 44_100).verdict)
    }

    @Test fun primingBeforeTheFilesZeroIsRegular() {
        // AAC's priming stamped before 0 (one or two blocks, as phone and camera files have it)
        assertEquals(REGULAR, judge(aacTimes(500, startUs = -21_333)).verdict)
        assertEquals(REGULAR, judge(aacTimes(500, 44_100, startUs = -47_891), rate = 44_100).verdict)
    }

    @Test fun aSmallStartOffsetIsRegularALateStartIsNot() {
        assertEquals(REGULAR, judge(aacTimes(500, startUs = 4_208)).verdict)
        assertEquals(REGULAR, judge(aacTimes(500, startUs = 39_000)).verdict)
        // a recorder that started its sound 59 ms after the picture: more than a frame at 25 fps
        assertEquals(IRREGULAR, judge(aacTimes(500, startUs = 59_292)).verdict)
        val late = judge(aacTimes(48, startUs = 2_978_667))
        assertEquals(IRREGULAR, late.verdict)
        assertEquals(2_978_667L, late.firstUs)
    }

    @Test fun anInternalGapIsIrregularAndMeasured() {
        val r = judge(aacTimes(95, startUs = -21_333, gap = mapOf(50 to 3_500_000L)))
        assertEquals(IRREGULAR, r.verdict)
        assertEquals(3_500_000L, r.worstUs)
        assertEquals(1, r.gaps.size)
    }

    @Test fun aLateStartAndAGapTogether() {
        val r = judge(aacTimes(300, startUs = 2_000_000, gap = mapOf(100 to 1_000_000L)))
        assertEquals(IRREGULAR, r.verdict)
        assertEquals(1_000_000L, r.worstUs)
        assertEquals(2_000_000L, r.firstUs)
    }

    @Test fun aGapInMillisecondRoundedTimesIsStillFound() {
        // rounding must not hide a real gap: 30 ms of missing sound in a ms-stamped stream
        val r = judge(aacTimes(2000, gap = mapOf(1000 to 30_000L), round = { Math.round(it / 1000.0) * 1000 }))
        assertEquals(IRREGULAR, r.verdict)
        assertTrue(r.worstUs in 29_000..31_000)
        // a gap of a whole block (a dropped block: 21 ms) too
        assertEquals(IRREGULAR, judge(aacTimes(2000, gap = mapOf(700 to 21_333L))).verdict)
    }

    @Test fun jitterOfAFewMillisecondsIsRegular() {
        // a recorder stamping each block with its own clock: ±4 ms around the sample count, not adding up
        val rnd = java.util.Random(7)
        val t = aacTimes(20_000).map { it + rnd.nextInt(8_001) - 4_000 }.toLongArray()
        t.sort()
        val r = judge(t)
        assertEquals(REGULAR, r.verdict)
        assertTrue(Math.abs(r.worstUs) <= 8_000)
    }

    @Test fun repeatedOrOverlappingBlocksAreIrregular() {
        // two blocks stamped at one time: the count would play everything after it a block late
        val t = aacTimes(1000).toMutableList()
        t.add(400, t[400])
        assertEquals(IRREGULAR, judge(t.toLongArray()).verdict)
    }

    @Test fun pcmBlocksOfAnyLengthFollowTheirSizes() {
        // raw PCM in blocks of uneven length (a camera's 24-bit sound in 1001-sample and 1000-sample blocks)
        val lens = IntArray(3000) { if (it % 5 == 0) 1001 else 1000 }
        val t = LongArray(lens.size)
        var pos = 0L
        for (i in lens.indices) { t[i] = pos * 1_000_000 / 48_000; pos += lens[i] }
        val sizes = IntArray(lens.size) { lens[it] * 3 * 1 }
        assertEquals(REGULAR, judge(t, raw, sizes = sizes, channels = 1, pcmBytes = 3).verdict)
        // the same with half a second missing in the middle
        val g = LongArray(t.size) { if (it >= 1500) t[it] + 500_000 else t[it] }
        val r = judge(g, raw, sizes = sizes, channels = 1, pcmBytes = 3)
        assertEquals(IRREGULAR, r.verdict)
        assertTrue(Math.abs(r.worstUs - 500_000) <= 1)
    }

    @Test fun anEvenCodecWithoutAFixedLengthIsJudgedByItsStepsAnUnevenOneByItsLongestBlocks() {
        // Opus in 20 ms frames, stamped in whole ms: even steps
        val even = LongArray(3000) { it * 20_000L }
        assertEquals(REGULAR, judge(even, opus).verdict)
        assertEquals(IRREGULAR, judge(LongArray(3000) { it * 20_000L + if (it >= 1500) 2_000_000 else 0 }, opus).verdict)
        // blocks of several lengths (Vorbis' long and short blocks; Opus frames of 20, 40, 60 ms): in time …
        var at = 0L
        val mixed = LongArray(3000) { val v = at; at += longArrayOf(20_000, 40_000, 60_000)[it % 3]; v }
        val r = judge(mixed, opus)
        assertEquals(r.how, REGULAR, r.verdict)
        assertTrue(r.how, r.how.startsWith("steps"))
        // … a gap is a step far past the longest ordinary block
        assertEquals(IRREGULAR, judge(LongArray(mixed.size) { if (it >= 1500) mixed[it] + 500_000 else mixed[it] }, opus).verdict)
        // … and a late start is late
        assertEquals(IRREGULAR, judge(LongArray(mixed.size) { mixed[it] + 300_000 }, opus).verdict)
    }

    @Test fun lacedBlocksStampedAlikeFollowOnAGapBetweenLacesIsStillFound() {
        // a laced Matroska block: its 8 frames carry the block's time
        val laced = aacTimes(4000).mapIndexed { i, t -> if (i % 8 == 0) t else -1 }.toMutableList()
        for (i in laced.indices) if (laced[i] < 0) laced[i] = laced[i - 1]
        val r = judge(laced.toLongArray())
        assertEquals(r.how + " " + r.worstUs, REGULAR, r.verdict)
        assertEquals("aac 1024", r.how)
        // ms-rounded laces too
        assertEquals(REGULAR, judge(laced.map { Math.round(it / 1000.0) * 1000 }.toLongArray()).verdict)
        // and a real 500 ms gap between two laces
        val g = laced.mapIndexed { i, t -> if (i >= 1600) t + 500_000 else t }.toLongArray()
        assertEquals(IRREGULAR, judge(g).verdict)
    }

    /** Packets of [short] µs with one of [long] µs every [every] packets (an Opus stream's 20 and 60 ms frames), from [start]; with each packet's length. */
    private fun mixed(n: Int, short: Long, long: Long, every: Int, start: Long = 0, gapAt: Int = -1, gap: Long = 0, dropEvery: Int = 0): Pair<LongArray, LongArray> {
        var at = start
        val t = ArrayList<Long>(); val d = ArrayList<Long>()
        for (i in 0 until n) {
            if (i == gapAt) at += gap
            val len = if (i % every == every - 1) long else short
            // a dropped packet: its time passes, nothing of it is there
            if (dropEvery > 0 && i % dropEvery == dropEvery - 1) { at += len; continue }
            t += at; d += len; at += len
        }
        return t.toLongArray() to d.toLongArray()
    }

    private fun opusJudge(p: Pair<LongArray, LongArray>, withLengths: Boolean) =
        AudioTiming.judge(p.first, IntArray(p.first.size) { 300 }, p.first.size, opus, 48_000, 2, durations = if (withLengths) DoubleArray(p.second.size) { p.second[it].toDouble() } else null)

    @Test fun normalPacketsOfTwentyAndSixtyMsAreInTimeWhicheverIsCommon() {
        // the filtering by the median step used to drop the rarer length before the variation was seen: a stream of
        // mostly 60 ms with a 20 ms packet now and then counted every 20 ms packet as 40 ms early (and the other way round)
        for ((short, long, every) in listOf(Triple(60_000L, 20_000L, 50), Triple(20_000L, 60_000L, 50), Triple(20_000L, 60_000L, 2), Triple(20_000L, 60_000L, 7), Triple(60_000L, 20_000L, 3))) {
            for (n in listOf(300, 3000, 180_000)) {
                // with each packet's length (Opus' TOC byte, as the scan reads it) – any share, any length of file
                val r = opusJudge(mixed(n, short, long, every), true)
                assertEquals("lengths $short/$long every $every, $n packets: ${r.how} worst ${r.worstUs}", REGULAR, r.verdict)
                assertEquals("packet lengths", r.how)
                // by the steps alone (a codec whose packets don't say): the long length is used by ≥ 1 % of the steps
                val q = opusJudge(mixed(n, short, long, every), false)
                assertEquals("steps $short/$long every $every, $n packets: ${q.how} worst ${q.worstUs}", REGULAR, q.verdict)
            }
        }
        // lengths that aren't whole ms, stamped in whole ms (Vorbis at 44.1 kHz: 1024- and 128-sample blocks)
        var at = 0.0
        val vorbis = LongArray(5000) { i -> val v = Math.round(at / 1000.0) * 1000; at += if (i % 4 == 3) 2902.5 else 23219.95; v }
        val v = judge(vorbis, "audio/vorbis", rate = 44_100)
        assertEquals("${v.how} ${v.worstUs}", REGULAR, v.verdict)
        // (a single 60 ms step in a 20 ms stream whose packets don't say their length can't be told from a 40 ms gap:
        // it counts as a gap – the stand-in, placed by the times, is right either way. With the packet lengths it is in time.)
        val lone = mixed(3000, 20_000, 60_000, 1501)
        assertEquals(IRREGULAR, opusJudge(lone, false).verdict)
        assertEquals(REGULAR, opusJudge(lone, true).verdict)
    }

    @Test fun aGapOrLateStartInAVaryingStreamIsStillFound() {
        for ((short, long, every) in listOf(Triple(60_000L, 20_000L, 50), Triple(20_000L, 60_000L, 50), Triple(20_000L, 60_000L, 2))) {
            for (lengths in listOf(true, false)) {
                val g = opusJudge(mixed(3000, short, long, every, gapAt = 1500, gap = 300_000), lengths)
                assertEquals("gap in $short/$long every $every lengths=$lengths", IRREGULAR, g.verdict)
                assertTrue("${g.worstUs}", g.worstUs in 250_000..310_000)
                assertEquals("late $short/$long", IRREGULAR, opusJudge(mixed(3000, short, long, every, start = 200_000), lengths).verdict)
            }
        }
    }

    @Test fun repeatedDropsOfOnePacketAddUp() {
        // Opus in 20 ms frames dropping a frame now and then: each drop is a 40 ms step – seen once it is 20 ms, but they
        // add up (and a drop repeated often must not become "a length of the stream")
        for (dropEvery in listOf(150, 60, 20)) {
            assertEquals("drop every $dropEvery, lengths", IRREGULAR, opusJudge(mixed(3000, 20_000, 20_000, 1, dropEvery = dropEvery), true).verdict)
        }
        assertEquals(IRREGULAR, opusJudge(mixed(3000, 20_000, 20_000, 1, dropEvery = 150), false).verdict)
        // MP3 (1152 samples at 44.1 kHz, 26.12 ms) dropping a frame 6 times in 3000
        val mp3 = 1152 * 1_000_000.0 / 44_100
        var at = 0.0
        val t = LongArray(3000) { i -> if (i % 500 == 499) at += mp3; val v = Math.round(at); at += mp3; v }
        val r = judge(t, "audio/mpeg", rate = 44_100)
        assertEquals(r.how + " " + r.worstUs, IRREGULAR, r.verdict)
    }

    @Test fun aGapAfterALaceIsFoundHoweverTheLaceIsStamped() {
        // 8 blocks a lace (21.33 ms each), a 300 ms gap: the lace's blocks stamped alike, or each at its own time
        val f = 1024 * 1_000_000.0 / 48_000
        val own = LongArray(3000) { i -> Math.round(i * f) + if (i >= 1600) 300_000 else 0 }
        val alike = LongArray(3000) { i -> own[i - i % 8] }
        for ((name, t) in listOf("own" to own, "alike" to alike)) {
            val r = judge(t, "audio/vorbis")
            assertEquals("$name: ${r.how} ${r.worstUs}", IRREGULAR, r.verdict)
        }
    }

    @Test fun aRepeatedOrOverlappingPacketOfAnotherCodecIsFound() {
        val mp3 = 1152 * 1_000_000.0 / 44_100
        val t = (0 until 3000).map { Math.round(it * mp3) }.toMutableList()
        t.add(1200, t[1200])
        assertEquals(IRREGULAR, judge(t.toLongArray(), "audio/mpeg", rate = 44_100).verdict)
        // and a packet stamped back over the one before
        val o = LongArray(3000) { i -> Math.round(i * mp3) - if (i >= 1500) 60_000 else 0 }
        assertEquals(IRREGULAR, judge(o, "audio/mpeg", rate = 44_100).verdict)
    }

    @Test fun vorbisFirstPacketGivesNoSoundAndIsNotAnOverlap() {
        // (as both extractors read an Ogg Vorbis file: the first two packets at 0, then every 21.33 ms)
        val f = 1024 * 1_000_000.0 / 48_000
        val t = LongArray(900) { i -> if (i == 0) 0 else Math.round((i - 1) * f) }
        assertEquals(REGULAR, judge(t, "audio/vorbis").verdict)
        assertEquals(IRREGULAR, judge(LongArray(900) { i -> if (i == 0) 0 else Math.round((i - 1) * f) + if (i > 450) 200_000 else 0 }, "audio/vorbis").verdict)
    }

    @Test fun mp3AndAc3FramesAreCountedByTheirOwnLength() {
        // 1152 samples at 44.1 kHz = 26122.449 µs, stamped floor(µs) (26122 or 26123): the median is 0.45 µs short a
        // frame, which over half an hour added up past 20 ms; and stamped in whole ms (26 / 27)
        val mp3 = 1152 * 1_000_000.0 / 44_100
        val floor = LongArray(70_000) { Math.floor(it * mp3).toLong() }
        assertEquals(REGULAR, judge(floor, "audio/mpeg", rate = 44_100).verdict)
        assertEquals(REGULAR, judge(LongArray(70_000) { Math.round(it * mp3 / 1000.0) * 1000 }, "audio/mpeg", rate = 44_100).verdict)
        val ac3 = 1536 * 1_000_000.0 / 44_100
        assertEquals(REGULAR, judge(LongArray(5000) { Math.round(it * ac3 / 1000.0) * 1000 }, "audio/ac3", rate = 44_100).verdict)
    }

    @Test fun inTimeByTheStepsAloneIsNotVerified() {
        // several lengths and no packet lengths: in time by the steps – inferred, not verified
        var at = 0L
        val mixed = LongArray(3000) { val v = at; at += longArrayOf(20_000, 40_000, 60_000)[it % 3]; v }
        val r = judge(mixed, "audio/vorbis")
        assertEquals(REGULAR, r.verdict)
        assertTrue(!r.verified)
        // one length throughout, AAC, PCM, packet lengths: verified
        assertTrue(judge(aacTimes(500)).verified)
        assertTrue(judge(LongArray(500) { it * 20_000L }, "audio/vorbis").verified)
        // every block at one time: nothing to follow – not verified
        assertTrue(!judge(LongArray(500), "audio/vorbis").verified)
        // a rare short packet (under 1 % of the steps) without packet lengths: the other length is the one length, the
        // short packet a 40 ms overlap – off its time (the stand-in, placed by the times, is right either way)
        var b = 0L
        val rare = LongArray(3000) { i -> val v = b; b += if (i % 200 == 199) 20_000 else 60_000; v }
        assertEquals(IRREGULAR, judge(rare, "audio/vorbis").verdict)
    }

    @Test fun aLacedVorbisStreamWithItsPrimingPacketIsInTime() {
        // the priming packet, then laces of 8 blocks stamped alike (Matroska): the priming packet is left out once
        val f = 1024 * 1_000_000.0 / 44_100
        val t = LongArray(4001) { i -> if (i == 0) 0 else Math.round(((i - 1) - (i - 1) % 8) * f) }
        val r = judge(t, "audio/vorbis", rate = 44_100)
        assertEquals("${r.how} ${r.worstUs}", REGULAR, r.verdict)
    }

    @Test fun vorbisPacketLengthsDontLoseTimeOverALongFile() {
        // Media3's Ogg times: floor(granule × 1e6 / rate) of the running sample count; each packet's own count (1024 or
        // 128 samples) at 44.1 kHz – whole µs a packet lost up to 1 µs each, past 20 ms in under 10 minutes
        val n = 40_000
        val counts = IntArray(n) { if (it % 33 == 7) 128 else 1024 }
        var g = 0L
        val t = LongArray(n) { i -> val v = g * 1_000_000L / 44_100; g += counts[i]; v }
        val d = DoubleArray(n) { counts[it] * 1_000_000.0 / 44_100 }
        val r = AudioTiming.judge(t, IntArray(n) { 100 }, n, "audio/vorbis", 44_100, 2, durations = d)
        assertEquals("${r.how} ${r.worstUs}", REGULAR, r.verdict)
        assertEquals("packet lengths", r.how)
    }

    @Test fun noBlocksIsNotVerified() {
        assertTrue(!AudioTiming.judge(LongArray(0), IntArray(0), 0, aac, 48_000, 2).verified)
    }

    @Test fun anOggFilesOwnPagesSayWhereItsSoundEnds() {
        // an OpusHead page (pre-skip 312) and a last page at granule 312 + 48000 × 3: the sound ends at 3 s
        fun page(granule: Long, serial: Int, body: ByteArray): ByteArray {
            val b = java.nio.ByteBuffer.allocate(27 + 1 + body.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put("OggS".toByteArray()).put(0).put(0).putLong(granule).putInt(serial).putInt(0).putInt(0).put(1).put(body.size.toByte()).put(body)
            return b.array()
        }
        val head = java.nio.ByteBuffer.allocate(19).order(java.nio.ByteOrder.LITTLE_ENDIAN).put("OpusHead".toByteArray()).put(1).put(2).putShort(312).putInt(48_000).putShort(0).put(0).array()
        assertEquals(3_000_000L, AudioTiming.oggEndUs(page(0, 7, head), page(312 + 48_000L * 3, 7, ByteArray(10))))
        // another stream's page last: not taken
        assertEquals(3_000_000L, AudioTiming.oggEndUs(page(0, 7, head), page(312 + 48_000L * 3, 7, ByteArray(10)) + page(999_999, 8, ByteArray(10))))
        assertEquals(null, AudioTiming.oggEndUs(ByteArray(40), ByteArray(40)))
    }

    @Test fun theOpusTocGivesEachPacketsLength() {
        // config 1 (SILK NB 20 ms), one frame; config 3 (60 ms); config 31 (CELT 20 ms) with code 3 and 3 frames
        assertEquals(20_000L, AudioTiming.opusUs(1 shl 3, -1))
        assertEquals(60_000L, AudioTiming.opusUs(3 shl 3, -1))
        assertEquals(40_000L, AudioTiming.opusUs((1 shl 3) or 1, -1))
        assertEquals(60_000L, AudioTiming.opusUs((31 shl 3) or 3, 3))
        assertEquals(2_500L, AudioTiming.opusUs(16 shl 3, -1))
    }

    @Test fun noBlocksOrOneBlock() {
        assertEquals(REGULAR, AudioTiming.judge(LongArray(0), IntArray(0), 0, aac, 48_000, 2).verdict)
        assertEquals(REGULAR, judge(longArrayOf(0)).verdict)
        assertEquals(IRREGULAR, judge(longArrayOf(500_000)).verdict)
    }
}
