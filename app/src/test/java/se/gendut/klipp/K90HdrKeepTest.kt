package se.gendut.klipp

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import org.json.JSONObject
import org.junit.After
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
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.HdrKeep
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.VideoHdr
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The black HDR film an export fills its empty stretches with, and which transfer the export keeps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaCodecShadow::class, K75MediaMuxerShadow::class])
class K90HdrKeepTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val uris = (1L..2L).associateWith { Uri.parse("file:///media/k90keep$it.mp4") }

    @Before fun setUp() = K75MediaPlatform.reset()
    @After fun tearDown() { uris.values.forEach { Perf.hdrForTest(it, null) }; K75MediaPlatform.reset() }

    private fun file(pq: Boolean, rate: Int) = File(ctx.cacheDir, "hdr_black_v1_${if (pq) "pq" else "hlg"}_$rate.mp4")
    private fun parts() = ctx.cacheDir.list()!!.filter { it.endsWith(".part") }

    @Test fun theBlackFilmHasEveryFrameInItsTransferAndIsMadeOnce() {
        K75MediaPlatform.addAac("k90.aac"); K75MediaPlatform.addHevc("k90.eight", tenBit = false); K75MediaPlatform.addHevc("k90.ten")
        for (pq in listOf(true, false)) {
            val f = HdrKeep.black(ctx, pq, 1)!!
            assertEquals(file(pq, 1), f)
            val movie = K75MediaMovie.of(f)
            assertEquals(List(20) { it * 1_000_000L }, movie.times("video"))
            assertEquals(MediaFormat.MIMETYPE_VIDEO_HEVC, movie.tracks.single().mime)
            val c = K75MediaPlatform.codecs.last()
            assertEquals("the encoder that takes ten bits", "k90.ten", c.name)
            assertEquals(if (pq) MediaFormat.COLOR_TRANSFER_ST2084 else MediaFormat.COLOR_TRANSFER_HLG, c.format.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
            assertEquals(MediaFormat.COLOR_STANDARD_BT2020, c.format.getInteger(MediaFormat.KEY_COLOR_STANDARD))
            assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, c.format.getInteger(MediaFormat.KEY_PROFILE))
            assertTrue(c.released && K75MediaPlatform.muxers.last().released)
            assertEquals("kept", f, HdrKeep.black(ctx, pq, 1))
        }
        assertEquals("one encode per transfer", 2, K75MediaPlatform.codecs.size)
        assertEquals(emptyList<String>(), parts())
    }

    @Test fun anEncoderWithoutInputPicturesGetsPackedLimitedRangeBlack() {
        K75MediaPlatform.addHevc("k90.ten")
        K75MediaPlatform.behaviour("k90.ten").apply { imageFormat = null; csd = "buffer" }
        val movie = K75MediaMovie.of(HdrKeep.black(ctx, true, 1)!!)
        assertEquals(20, movie.samples.size)
        assertTrue("the parameter sets are no picture", movie.samples.none { it.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 })
        val c = K75MediaPlatform.codecs.single()
        assertEquals(20L * 640 * 360 * 3, c.inputBytes)
        val b = ReflectionHelpers.getField<ByteBuffer>(c, "input").duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val luma = 640 * 360 * 2
        assertEquals(listOf(64, 64, 512, 512), listOf(0, luma - 2, luma, luma * 3 / 2 - 2).map { (b.getShort(it).toInt() and 0xffff) shr 6 })
    }

    @Test fun aFailedEncodeLeavesNoFileAndNothingOpen() {
        assertNull("no encoder", HdrKeep.black(ctx, false, 1))
        K75MediaPlatform.reset()
        K75MediaPlatform.addHevc("k90.eight", tenBit = false)
        assertNull("only eight bits", HdrKeep.black(ctx, false, 1))
        assertTrue(K75MediaPlatform.codecs.isEmpty())
        K75MediaPlatform.reset()
        K75MediaPlatform.addHevc("k90.ten")
        val b = K75MediaPlatform.behaviour("k90.ten")
        val faults = listOf<Pair<() -> Unit, () -> Unit>>(
            { b.openError = IOException("busy") } to { b.openError = null },
            { b.configureError = IllegalArgumentException("no") } to { b.configureError = null },
            { b.outputError = K75MediaPlatform.codecError("died"); b.failAtSample = 5 } to { b.outputError = null },
            { b.loses = 3 } to { b.loses = -1 },
        )
        for ((i, f) in faults.withIndex()) {
            f.first()
            assertNull("fault $i", HdrKeep.black(ctx, false, 1))
            assertFalse(file(false, 1).exists())
            assertEquals("fault $i", emptyList<String>(), parts())
            assertTrue(K75MediaPlatform.codecs.all { it.released } && K75MediaPlatform.muxers.all { it.released })
            f.second()
        }
        assertEquals("the next export makes it", 20, K75MediaMovie.of(HdrKeep.black(ctx, false, 1)!!).times("video").size)
    }

    private fun snapshot(edit: (JSONObject) -> Unit = {}): Snapshot =
        Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText()).also { edit(it.getJSONObject("sequence")) })

    private fun JSONObject.track(i: Int) = getJSONArray("video").getJSONObject(i)
    private fun JSONObject.clip(i: Int) = track(0).getJSONArray("clips").getJSONObject(i)

    @Test fun theFirstSeenHdrClipDecidesTheTransfer() {
        fun pq(s: Snapshot, uriOf: (Long) -> Uri? = { uris[it] }) = HdrKeep.keepsPq(ctx, s, uriOf)
        Perf.hdrForTest(uris[1L]!!, true, VideoHdr.Kind.HLG)
        Perf.hdrForTest(uris[2L]!!, true, VideoHdr.Kind.PQ)
        assertFalse("HLG first", pq(snapshot()))
        assertTrue("its file is missing", pq(snapshot()) { id -> uris[id].takeIf { id == 2L } })
        assertTrue("disabled clips don't count", pq(snapshot { q -> q.clip(0).put("enabled", false); q.clip(2).put("enabled", false) }))
        assertTrue("a title is no film", pq(snapshot { q -> for (i in listOf(0, 2)) q.clip(i).put("text", JSONObject().put("text", "T")) }))
        // the PQ clip starts later but lies on the bottom track; hidden, it doesn't count
        val layered = { hidden: Boolean -> snapshot { q ->
            val upper = q.clip(0)
            q.track(0).put("clips", org.json.JSONArray().put(q.clip(1))).put("enabled", !hidden)
            q.track(1).put("clips", org.json.JSONArray().put(upper))
        } }
        assertTrue(pq(layered(false)))
        assertFalse(pq(layered(true)))
        Perf.hdrForTest(uris[1L]!!, false)
        assertTrue("SDR first is passed over", pq(snapshot()))
        assertFalse("no sequence", pq(Snapshot.EMPTY))
    }

    @Test fun theExportGetsBlackAtItsOwnRate() {
        Perf.hdrForTest(uris[1L]!!, true, VideoHdr.Kind.PQ)
        for (rate in listOf(24, 30, 240)) file(true, rate).writeText("black $rate")
        for ((fps, rate) in listOf(23.976 to 24, Double.NaN to 30, Double.POSITIVE_INFINITY to 30, 0.5 to 30, 1000.0 to 240)) {
            val k = HdrKeep.forExport(ctx, snapshot(), { uris[it] }, fps)
            assertEquals("$fps", file(true, rate), k.black)
            assertTrue(k.pq)
            assertEquals(HdrKeep.PQ_WHITE, k.white, 0f)
            assertEquals("from 1 s in, a second left at the end", 18.0, k.pieceSec, 1e-9)
        }
        // an HLG export doesn't take the PQ film, and goes on without one when the phone can't make it
        Perf.hdrForTest(uris[1L]!!, true, VideoHdr.Kind.HLG)
        val hlg = HdrKeep.forExport(ctx, snapshot(), { uris[it] }, 24.0)
        assertNull(hlg.black)
        assertEquals(HdrKeep.HLG_WHITE, hlg.white, 0f)
    }
}
