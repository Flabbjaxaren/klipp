package se.gendut.klipp

import android.net.Uri
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.HoldFrame
import se.gendut.klipp.engine.HoldFrames
import se.gendut.klipp.engine.HoldImage
import se.gendut.klipp.engine.HoldVideos
import se.gendut.klipp.engine.LiveCuts
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.VideoStill
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A15-F23: where freeze frames come from and which one is used. The export (and the pre-render) reads only the picture
 * taken from the original at full size – never the quick one from the proxy, which only stands in for it in the preview
 * while it is made; a picture the original can't give is not replaced by the proxy's behind the export's back. Older
 * (8-bit) pictures don't survive the version change; the freeze frame's video for live playback keeps the values
 * (10 bits, the headroom mapping) and is read back with them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class FrameHoldsTest {
    private val original = Uri.parse("file:///m/1.mp4")
    private val proxy = Uri.parse("file:///proxies/1.h.mp4")
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() {
        FrameHolds.init(app)
        se.gendut.klipp.engine.AudioStreams.timingForTest = { se.gendut.klipp.engine.AudioStreams.Timing.REGULAR }
    }

    @After fun tearDown() {
        FrameHolds.taker = null
        FrameHolds.proxyOf = { u -> se.gendut.klipp.engine.Proxies.videoUri(u).takeIf { it != u } }
        File(app.filesDir, "holds").listFiles()?.forEach { it.delete() }
        se.gendut.klipp.engine.AudioStreams.timingForTest = null
    }

    /** A small frame of mid grey as VideoStill reads it. */
    private fun frame(w: Int = 8, h: Int = 4): VideoStill.Frame {
        val hi = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        val lo = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        val u = HoldImage.sample(0.5f)
        for (i in 0 until w * h * 4) { hi.put(i, (u ushr 8).toByte()); lo.put(i, u.toByte()) }
        return VideoStill.Frame(w, h, hi, lo)
    }

    @Test fun theExportNeverTakesTheProxysPictureForTheOriginals() {
        FrameHolds.proxyOf = { u -> if (u == original) proxy else null }
        // the original can't be read (as MediaMetadataRetriever with APV), the proxy can
        FrameHolds.taker = { _, uri, _, _, _, _ -> if (uri == original) error("no decoder") else FrameHolds.pictureOf(frame(), HoldImage.FROM_CHAIN or HoldImage.FROM_PROXY) }
        val r = runCatching { kotlinx.coroutines.runBlocking { FrameHolds.await(app, listOf(FrameHolds.Hold(original, 1.0))) } }
        assertTrue("the export stops instead of using the proxy's picture", r.isFailure)
        assertNull(FrameHolds.fullFile(original, 1.0)?.takeIf { it.exists() })
    }

    @Test fun theExportReadsTheFullPictureOnlyThePreviewTheQuickOneMeanwhile() {
        val s0 = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText()))
        val q = s0.sequence!!
        // the first clip as a freeze frame at 3 s of its file
        val first = q.video[0].clips.minBy { it.start }
        val s = s0.copy(sequence = q.copy(video = q.video.mapIndexed { i, t ->
            if (i == 0) t.copy(clips = t.clips.map { c -> if (c.id == first.id) c.copy(hold = 3.0) else c }) else t
        }))
        val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }
        val u = uriOf(first.item)!!
        // (the frame chosen as playback shows it, 521: the plan's pick)
        val pick = se.gendut.klipp.engine.HoldPicks.of(s).getValue(first.id)
        // only the quick picture is there (the full one is still being made)
        val quick = FrameHolds.quickFor(u, 3.0, pick = pick)!!
        FrameHolds.storeChain(frame(), quick, HoldImage.FROM_CHAIN or HoldImage.FROM_PROXY)
        assertEquals(quick, FrameHolds.file(u, 3.0, pick = pick))
        assertNull("not the export's", FrameHolds.fullFile(u, 3.0, pick = pick)?.takeIf { it.exists() })
        fun stills(c: androidx.media3.transformer.Composition) = c.sequences.flatMap { it.editedMediaItems }
            .mapNotNull { it.mediaItem.localConfiguration?.uri }.filter { it.scheme == "file" && it.path?.contains("/holds/") == true }
        val preview = CompositionBuilder.buildFull(s, uriOf, forceSingle = true)!!.composition
        assertEquals(listOf(Uri.fromFile(quick)), stills(preview))
        val export = CompositionBuilder.build(s, uriOf, output = ExportSettings())!!
        assertEquals("the export never builds with the quick picture", emptyList<Uri>(), stills(export))
    }

    @Test fun olderPicturesAndUnfinishedSavesAreRemoved() {
        val d = File(app.filesDir, "holds").apply { mkdirs() }
        val current = FrameHolds.fullFor(original, 1.0)!!
        FrameHolds.storeChain(frame(), current)
        // pictures of the 8-bit version (named by their key alone), their videos, and what an interrupted save left
        val old = listOf("0123abcd.png", "0123abcd.q.png", "0123abcd_v2s_1080.mp4", current.name + "12345.part", "x.png99.tmp").map { File(d, it).apply { writeText("x") } }
        FrameHolds.clean(d)
        assertTrue(current.exists())
        for (f in old) assertFalse(f.name, f.exists())
    }

    @Test fun theKeyIsAVersionLaterThanThe8BitPictures() {
        val v2 = java.security.MessageDigest.getInstance("SHA-1").digest("v2|$original@1000".toByteArray()).joinToString("") { "%02x".format(it) }
        assertNotEquals(v2, FrameHolds.key(original, 1.0))
        assertFalse(FrameHolds.fullFor(original, 1.0)!!.name.startsWith(v2))
    }

    /**
     * F08 with F23: another file behind the same address (a new generation, see SourceIds) – neither the export nor
     * playback takes the old file's freeze frame. The export takes it again from the original (never from the proxy,
     * whatever the proxy has meanwhile) and gets a picture of its own.
     */
    @Test fun anOlderFilesFreezeFrameIsNeverTheNewOnes() {
        se.gendut.klipp.engine.SourceIds.resetForTest()
        try {
            var meta = 100L to 1L
            se.gendut.klipp.engine.SourceIds.cheapForTest = { meta }
            se.gendut.klipp.engine.SourceIds.validate(app, listOf(original), full = false)
            val old = FrameHolds.fullFor(original, 1.0)!!
            FrameHolds.storeChain(frame(), old)
            FrameHolds.storeChain(frame(), FrameHolds.quickFor(original, 1.0)!!, HoldImage.FROM_CHAIN or HoldImage.FROM_PROXY)
            assertEquals(old, FrameHolds.fullFile(original, 1.0))
            // the file replaced under the same address: a new generation
            meta = 200L to 2L
            se.gendut.klipp.engine.SourceIds.validate(app, listOf(original), full = false)
            assertEquals(2, se.gendut.klipp.engine.SourceIds.gen(original))
            assertNull("the old file's picture is not the export's", FrameHolds.fullFile(original, 1.0))
            assertNull("nor playback's (full or quick)", FrameHolds.file(original, 1.0))
            // the export takes it again: from the original only
            FrameHolds.proxyOf = { u -> if (u == original) proxy else null }
            val asked = ArrayList<Uri>()
            FrameHolds.taker = { _, uri, _, _, _, _ -> synchronized(asked) { asked += uri }; FrameHolds.pictureOf(frame()) }
            kotlinx.coroutines.runBlocking { FrameHolds.await(app, listOf(FrameHolds.Hold(original, 1.0))) }
            assertEquals(listOf(original), asked)
            val now = FrameHolds.fullFile(original, 1.0)
            assertNotNull(now)
            assertNotEquals(old, now)
        } finally {
            se.gendut.klipp.engine.SourceIds.resetForTest()
        }
    }

    /**
     * HDR with a freeze frame (A15-F23, ExportPlan.Kind.HDR_STILLS): what the dialog shows is what the export runs – the
     * same plan from the same function – and the settings it runs with have no HDR, HLG or Dolby Vision left in them, at
     * the bit depth chosen (10 bits: HEVC Main10; 8: 8; Auto with 10-bit sources: 10). The file is then SDR (BT.709,
     * the tone-mapped clips' and the stills' own), and the freeze frame – tone-mapped once, when it was taken – goes in
     * as an SDR picture, which the export's tone mapping (HDR inputs only) leaves alone.
     */
    @Test fun hdrWithAFreezeFrameRunsTheSdrPlanItShows() {
        val hevc = androidx.media3.common.MimeTypes.VIDEO_H265
        val caps = object : se.gendut.klipp.engine.EncoderInfo {
            override val codecs = listOf(androidx.media3.common.MimeTypes.VIDEO_H264, hevc)
            override fun size(mime: String, w: Int, h: Int) = se.gendut.klipp.engine.Support.YES
            override fun rate(mime: String, w: Int, h: Int, fps: Double) = se.gendut.klipp.engine.Support.YES
            override fun tenBit(mime: String) = if (mime == hevc) se.gendut.klipp.engine.Support.YES else se.gendut.klipp.engine.Support.NO
            override val hdr = se.gendut.klipp.engine.Support.YES
            override val dolbyVision = se.gendut.klipp.engine.Support.YES
        }
        // (the export's call: the sources probed, hlgReady = the settings' HLG; the dialog's: HDR possible with an HDR
        // encoder, its own HLG readiness – see ExportOptions)
        fun plan(s: ExportSettings, anyTen: Boolean?, hlgReady: Boolean = s.hlg) = se.gendut.klipp.engine.ExportPlan.resolve(s, 3840, 2160, 30.0,
            anyHdr = true, anyTenBit = anyTen, graded = false, caps = caps, hlgReady = hlgReady, stills = true)
        for ((s, ten) in listOf(
            ExportSettings(hdr = true, dolby = true, bitDepth = 10, codec = hevc) to true,
            ExportSettings(hdr = true, bitDepth = 8) to false,
            ExportSettings(hdr = true, bitDepth = 0) to true,
        )) {
            val p = plan(s, anyTen = true)
            assertEquals("$s", listOf(se.gendut.klipp.engine.ExportPlan.Kind.HDR_STILLS), p.warnings.map { it.kind })
            assertFalse(p.hdr); assertFalse(p.hlg)
            assertFalse("no HDR left in what runs", p.effective.hdr || p.effective.hlg || p.effective.dolby)
            assertEquals("$s", ten, p.tenBit)
            if (ten) assertEquals(hevc, p.effective.codec)
            // the dialog's call and the export's give the same
            assertEquals(p, plan(s, anyTen = true, hlgReady = true))
        }
    }

    @Test fun aSaveThatFailsLeavesNothingBehind() {
        val out = FrameHolds.fullFor(original, 2.0)!!
        FrameHolds.taker = { _, _, _, _, _, _ -> error("the chain stopped") }
        runCatching { kotlinx.coroutines.runBlocking { FrameHolds.await(app, listOf(FrameHolds.Hold(original, 2.0))) } }
        assertFalse(out.exists())
        assertTrue(out.parentFile!!.listFiles().orEmpty().none { it.name.endsWith(".part") || it.name.endsWith(".tmp") })
    }

    /**
     * A pre-rendered part with a freeze frame was made from the 8-bit picture: its key changes with the pictures' version,
     * so it is made again (a stale render is never shown as current). Parts without one keep their keys and files.
     */
    @Test fun aPreRenderedPartWithAFreezeFrameIsMadeAgainFromTheNewPicture() {
        val k = se.gendut.klipp.engine.RenderCache.stillKey(original, 1.0)
        assertTrue(k, k.contains(",h${FrameHolds.VERSION},"))
        assertTrue(k.startsWith("S$original"))
    }

    private val keep = androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR
    private val first get() = se.gendut.klipp.engine.VideoPipeline.toneMapMode(true, false)
    private val fallback get() = se.gendut.klipp.engine.VideoPipeline.toneMapMode(true, true)

    /**
     * A15-F23: an HDR clip's freeze frame is made with the tone mapping of the composition that shows it. The export's
     * fallback attempt (ExportAttempts: the other path after the first failed) and the preview after its first path failed
     * (hdrCodecFailed) tone-map the moving clip the other way – their freeze frame is a picture of its own, taken with that
     * path, never the first path's under the same name. A composition that keeps HDR (the preview's HDR clips all from
     * their proxies) shows the first path's.
     */
    @Test fun theFallbackToneMappingHasAFreezeFrameOfItsOwn() {
        se.gendut.klipp.engine.Perf.hdrForTest(original, true)
        try {
            assertNotEquals(first, fallback)
            val asked = ArrayList<Int>()
            FrameHolds.taker = { _, _, _, _, _, mode ->
                val tone = FrameHolds.toneFor(mode)
                synchronized(asked) { asked += tone }
                FrameHolds.pictureOf(frame(), HoldImage.FROM_CHAIN or HoldImage.TONE_MAPPED, tone)
            }
            kotlinx.coroutines.runBlocking { FrameHolds.await(app, listOf(FrameHolds.Hold(original, 1.0)), first) }
            val a = FrameHolds.fullFile(original, 1.0, first)
            assertNotNull(a)
            assertNull("the fallback's export has no picture yet – not the first path's", FrameHolds.fullFile(original, 1.0, fallback))
            assertNull("nor the preview after its first path failed", FrameHolds.file(original, 1.0, fallback))
            // the fallback attempt's await takes it with the fallback's path
            kotlinx.coroutines.runBlocking { FrameHolds.await(app, listOf(FrameHolds.Hold(original, 1.0)), fallback) }
            val b = FrameHolds.fullFile(original, 1.0, fallback)
            assertNotNull(b)
            assertNotEquals(a, b)
            assertEquals(listOf(first, fallback), asked)
            assertEquals("the picture says how it was tone-mapped", fallback, b!!.inputStream().use { HoldImage.info(it) }!!.toneMap)
            assertEquals(first, a!!.inputStream().use { HoldImage.info(it) }!!.toneMap)
            // HDR kept in the composition (its HDR clips from their proxies): the first path's picture
            assertEquals(a, FrameHolds.fullFile(original, 1.0, keep))
            // an SDR clip's picture is the same whatever the composition's HDR mode
            se.gendut.klipp.engine.Perf.hdrForTest(original, false)
            assertEquals(FrameHolds.fullFor(original, 1.0, first), FrameHolds.fullFor(original, 1.0, fallback))
            assertEquals(FrameHolds.fullFor(original, 1.0, keep), FrameHolds.fullFor(original, 1.0, fallback))
        } finally {
            se.gendut.klipp.engine.Perf.hdrForTest(original, null)
        }
    }

    /**
     * A15-F23: whatever changes the freeze frame's values before the effects is part of its identity – the chain's
     * precision (floating point or 8 bits), its YUV read (unclamped: super-whites kept) and an HDR clip's tone mapping (the
     * setting) – and of every pre-rendered part made with it (RenderCache.stillKey): a part rendered from a picture made
     * another way is rendered again. An SDR clip's key doesn't follow the tone-mapping setting.
     */
    @Test fun theDecodingAndToneMappingArePartOfTheFreezeFramesIdentity() {
        val yuv = androidx.media3.effect.KlippPrecision.sdrYuv
        val float = androidx.media3.effect.KlippPrecision.highPrecision
        val tone = se.gendut.klipp.engine.VideoPipeline.hdrToneMap
        val sdr = Uri.parse("file:///m/sdr.mp4")
        se.gendut.klipp.engine.Perf.hdrForTest(original, true)
        se.gendut.klipp.engine.Perf.hdrForTest(sdr, false)
        try {
            fun ids() = listOf(FrameHolds.key(original, 1.0, keep), se.gendut.klipp.engine.RenderCache.stillKey(original, 1.0),
                FrameHolds.key(sdr, 1.0, keep), se.gendut.klipp.engine.RenderCache.stillKey(sdr, 1.0))
            androidx.media3.effect.KlippPrecision.sdrYuv = false
            androidx.media3.effect.KlippPrecision.highPrecision = true
            val base = ids()
            androidx.media3.effect.KlippPrecision.sdrYuv = true
            val unclamped = ids()
            for (i in base.indices) assertNotEquals("the YUV read ($i)", base[i], unclamped[i])
            androidx.media3.effect.KlippPrecision.highPrecision = false
            val eight = ids()
            for (i in base.indices) assertNotEquals("8-bit textures ($i)", unclamped[i], eight[i])
            androidx.media3.effect.KlippPrecision.highPrecision = true
            assertEquals(unclamped, ids())
            // the tone-mapping setting: the HDR clip's picture and parts change, the SDR clip's stay
            se.gendut.klipp.engine.VideoPipeline.setHdrToneMap(app, 1 - tone)
            val other = ids()
            assertNotEquals(unclamped[0], other[0])
            assertNotEquals(unclamped[1], other[1])
            assertEquals(unclamped[2], other[2])
            assertEquals(unclamped[3], other[3])
        } finally {
            androidx.media3.effect.KlippPrecision.sdrYuv = yuv
            androidx.media3.effect.KlippPrecision.highPrecision = float
            se.gendut.klipp.engine.VideoPipeline.setHdrToneMap(app, tone)
            se.gendut.klipp.engine.Perf.hdrForTest(original, null)
            se.gendut.klipp.engine.Perf.hdrForTest(sdr, null)
        }
    }

    /**
     * The one renderer's freeze frame (A15-F23): its picture's frame ([HoldFrames]) over the black carrier, drawn by
     * [HoldFrame], played without any headroom mapping – its values are the picture's. A project picture's video stays as
     * it was. The old version's 10-bit videos go with the version.
     */
    @Test fun aFreezeFramePlaysItsPicturesValuesAPicturesVideoStaysAsItWas() {
        val still = FrameHolds.fullFor(original, 1.0)!!
        val f = HoldVideos.frameFor(still)
        assertTrue(f.name, HoldFrames.isFrame(f))
        assertTrue(f.name.startsWith(still.nameWithoutExtension))
        assertEquals(LiveCuts.GAP_URI, HoldVideos.carrierOf(f))
        assertEquals(LiveCuts.GAP_LENGTH_S, HoldVideos.mediaLength(f, 2.0)!!, 0.0)
        assertEquals(HoldFrame(f), HoldVideos.frameEffect(f))
        assertNull("its values as they are", CompositionBuilder.headroomOf(f, true, Uri.fromFile(still)))
        // a picture's (an 8-bit JPEG or PNG) as before
        val picture = HoldVideos.outFor(File("/m/photo.jpg"), 2.0, 1080)
        assertFalse(picture.name.endsWith(se.gendut.klipp.engine.Headroom.SUFFIX))
        assertFalse(HoldFrames.isFrame(picture))
        assertEquals(Uri.fromFile(picture), HoldVideos.carrierOf(picture))
        assertEquals(2.0, HoldVideos.mediaLength(picture, 1.0)!!, 0.0)
        assertNull(HoldVideos.frameEffect(picture))
        assertNull(CompositionBuilder.headroomOf(picture, true, Uri.parse("file:///m/photo.jpg")))
        // version 4's videos (10-bit, the headroom mapping) are deleted at start
        val d = still.parentFile!!.apply { mkdirs() }
        val old = File(d, "h4_0123abcd_v2s_1080_10.h.mp4").apply { writeText("x") }
        FrameHolds.clean(d)
        assertFalse(old.exists())
    }

    /** The timeline of snapshot.json with its first clip a freeze frame at 3 s of its file: (snapshot, files, that file). */
    private fun frozenTimeline(): Triple<Snapshot, (Long) -> Uri?, Uri> {
        val s0 = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText()))
        val q = s0.sequence!!
        val first = q.video[0].clips.minBy { it.start }
        val s = s0.copy(sequence = q.copy(video = q.video.mapIndexed { i, t ->
            if (i == 0) t.copy(clips = t.clips.map { c -> if (c.id == first.id) c.copy(hold = 3.0) else c }) else t
        }))
        val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }
        return Triple(s, uriOf, uriOf(first.item)!!)
    }

    /** The frozen timeline's freeze frame's pick (521: as the plan chooses its frame). */
    private fun pickOf(s: se.gendut.klipp.engine.Snapshot) = se.gendut.klipp.engine.HoldPicks.of(s).values.single()

    /** The freeze frames' pictures a composition reads as images. */
    private fun stillsOf(c: androidx.media3.transformer.Composition) = c.sequences.flatMap { it.editedMediaItems }
        .mapNotNull { it.mediaItem.localConfiguration?.uri }.filter { it.scheme == "file" && it.path?.contains("/holds/") == true }

    /**
     * A15-F23 in the builds: an HDR clip's freeze frame in the export (each attempt), the pre-render and the preview is the
     * picture made for the composition's own HDR mode – the export's fallback attempt's, the preview's after its first path
     * failed (hdrCodecFailed) – never the first path's under its name. A preview that keeps HDR (its HDR clips all from their
     * proxies) shows the first path's.
     */
    @Test fun theCompositionsReadTheFreezeFrameMadeForTheirToneMapping() {
        val (s, uriOf, u) = frozenTimeline()
        se.gendut.klipp.engine.Perf.hdrForTest(u, true)
        try {
            val a = FrameHolds.fullFor(u, 3.0, first, pickOf(s))!!.also { FrameHolds.storeChain(frame(), it, HoldImage.FROM_CHAIN or HoldImage.TONE_MAPPED, first) }
            val b = FrameHolds.fullFor(u, 3.0, fallback, pickOf(s))!!.also { FrameHolds.storeChain(frame(), it, HoldImage.FROM_CHAIN or HoldImage.TONE_MAPPED, fallback) }
            assertNotEquals(a, b)
            assertEquals("the export's first attempt", listOf(Uri.fromFile(a)), stillsOf(CompositionBuilder.build(s, uriOf, hdrMode = first, output = ExportSettings())!!))
            assertEquals("its fallback attempt", listOf(Uri.fromFile(b)), stillsOf(CompositionBuilder.build(s, uriOf, hdrMode = fallback, output = ExportSettings())!!))
            assertEquals("the preview after its first path failed", listOf(Uri.fromFile(b)),
                stillsOf(CompositionBuilder.buildFull(s, uriOf, forceSingle = true, hdrMode = fallback)!!.composition))
            assertEquals("a preview keeping HDR", listOf(Uri.fromFile(a)),
                stillsOf(CompositionBuilder.buildFull(s, uriOf, forceSingle = true, hdrMode = keep)!!.composition))
        } finally {
            se.gendut.klipp.engine.Perf.hdrForTest(u, null)
        }
    }

    /**
     * A15-F23, live playback with one renderer: a freeze frame whose frame is ready plays the black carrier with the
     * picture drawn over it ([HoldFrame] first after the pre-roll drop, so the preview's downscale and the grade come after
     * it as they do after the image), the carrier's own length, no headroom decode. The export still reads the picture.
     */
    @Test fun theOneRendererPlaysAFreezeFrameFromItsPictureOverTheCarrier() {
        val (s, uriOf, u) = frozenTimeline()
        assertTrue(LiveCuts.oneRenderer)
        val still = FrameHolds.fullFor(u, 3.0, pick = pickOf(s))!!.also { FrameHolds.storeChain(frame(64, 36), it) }
        val f = HoldVideos.frameFor(still)
        HoldFrames.write(still, HoldFrames.factorFor(FrameHolds.shortSide(still)!!, se.gendut.klipp.engine.VideoPipeline.previewShort), f)
        val items = CompositionBuilder.buildFull(s, uriOf, forceSingle = true)!!.composition.sequences.flatMap { it.editedMediaItems }
        val item = items.single { i -> i.effects.videoEffects.any { it is HoldFrame } }
        assertEquals(LiveCuts.GAP_URI, item.mediaItem.localConfiguration!!.uri)
        val fx = item.effects.videoEffects
        assertTrue("${fx.map { it.javaClass.simpleName }}", fx[0] is se.gendut.klipp.engine.PrerollDrop)
        assertEquals(HoldFrame(f), fx[1])
        assertTrue("no headroom decode: ${fx.map { it.javaClass.simpleName }}", fx.none { it is se.gendut.klipp.engine.DecodeCalibration.CorrectionEffect })
        assertEquals(Math.round(LiveCuts.GAP_LENGTH_S * 1e6), item.durationUs)
        assertTrue("the picture isn't played as an image beside it", stillsOf(CompositionBuilder.buildFull(s, uriOf, forceSingle = true)!!.composition).isEmpty())
        assertEquals("the export reads the picture", listOf(Uri.fromFile(still)), stillsOf(CompositionBuilder.build(s, uriOf, output = ExportSettings())!!))
    }

    /**
     * 523 (review of 522): a chain read whose job wasn't confirmed stopped ends the picture – no second chain read and no
     * frame grabber in its place (Android's grabber on this test file would throw another error) – and the export says why.
     */
    @Test fun aReadNotConfirmedStoppedEndsThePictureWithoutAnotherRead() {
        val u = Uri.parse("file:///nowhere/unstopped.mp4")
        val times = LongArray(90) { Math.round(it * 1e6 / 30) }
        FrameHolds.samplesOf = { _, _ -> se.gendut.klipp.engine.HoldTarget.Samples { _, _ -> se.gendut.klipp.engine.HoldTarget.Read(times, 0L, true) } }
        var reads = 0
        try {
            FrameHolds.chainRead = { _, _, _, _, _, _, _, _ -> reads++; throw se.gendut.klipp.engine.StopGate.Unstopped("read 1 not stopped within 5000 ms") }
            val r = runCatching { FrameHolds.take(app, u, 1.0, se.gendut.klipp.engine.HoldPick.From, 64, 1000L, androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR) }
            assertTrue(r.exceptionOrNull() is se.gendut.klipp.engine.StopGate.Unstopped)
            assertEquals("one read, no second try", 1, reads)
            // the export: the reason said, the picture not made
            reads = 0
            val e = runCatching { kotlinx.coroutines.runBlocking { FrameHolds.await(app, listOf(FrameHolds.Hold(u, 1.0))) } }.exceptionOrNull()
            assertNotNull(e)
            assertTrue(e!!.message, FrameHolds.unstopped(e))
            assertEquals(Str.t(R.string.holds_read_unstopped, "unstopped.mp4", 1.0), e.message)
            assertEquals(1, reads)
            assertNull(FrameHolds.fullFile(u, 1.0)?.takeIf { it.exists() })
            // a read that gave no frame (a timeout whose job was stopped): the second try, as before
            reads = 0
            FrameHolds.chainRead = { _, _, _, _, _, _, _, _ -> reads++; if (reads == 1) null else VideoStill.Frame(8, 4,
                java.nio.ByteBuffer.allocateDirect(128), java.nio.ByteBuffer.allocateDirect(128), ptsUs = 1_000_000L) }
            FrameHolds.take(app, u, 1.0, se.gendut.klipp.engine.HoldPick.From, 64, 1000L, androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR)
            assertEquals(2, reads)
        } finally {
            FrameHolds.chainRead = { c, uu, sec, side, w, tone, hlg, from -> VideoStill.grabFrame(c, uu, sec, side, w, tone, hlg = hlg, startUs = from) }
            FrameHolds.samplesOf = { c, uu -> se.gendut.klipp.engine.HoldTarget.media3(c, uu) }
        }
    }
}
