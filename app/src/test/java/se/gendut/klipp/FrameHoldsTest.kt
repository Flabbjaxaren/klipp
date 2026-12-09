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
import se.gendut.klipp.engine.HoldImage
import se.gendut.klipp.engine.HoldVideos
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
        FrameHolds.taker = { _, uri, _, _, _ -> if (uri == original) error("no decoder") else FrameHolds.pictureOf(frame(), HoldImage.FROM_CHAIN or HoldImage.FROM_PROXY) }
        val r = runCatching { kotlinx.coroutines.runBlocking { FrameHolds.await(app, listOf(original to 1.0)) } }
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
        // only the quick picture is there (the full one is still being made)
        val quick = FrameHolds.quickFor(u, 3.0)!!
        FrameHolds.storeChain(frame(), quick, HoldImage.FROM_CHAIN or HoldImage.FROM_PROXY)
        assertEquals(quick, FrameHolds.file(u, 3.0))
        assertNull("not the export's", FrameHolds.fullFile(u, 3.0)?.takeIf { it.exists() })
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

    @Test fun aSaveThatFailsLeavesNothingBehind() {
        val out = FrameHolds.fullFor(original, 2.0)!!
        FrameHolds.taker = { _, _, _, _, _ -> error("the chain stopped") }
        runCatching { kotlinx.coroutines.runBlocking { FrameHolds.await(app, listOf(original to 2.0)) } }
        assertFalse(out.exists())
        assertTrue(out.parentFile!!.listFiles().orEmpty().none { it.name.endsWith(".part") || it.name.endsWith(".tmp") })
    }

    /**
     * A pre-rendered part with a freeze frame was made from the 8-bit picture: its key changes with the pictures' version,
     * so it is made again (a stale render is never shown as current). Parts without one keep their keys and files.
     */
    @Test fun aPreRenderedPartWithAFreezeFrameIsMadeAgainFromTheNewPicture() {
        val k = se.gendut.klipp.engine.RenderCache.stillKey(original, 1.0)
        assertTrue(k, k.endsWith(",h${FrameHolds.VERSION}"))
        assertTrue(k.startsWith("S$original"))
    }

    @Test fun aFreezeFramesVideoKeepsTheValuesAPicturesStaysAsItWas() {
        val still = FrameHolds.fullFor(original, 1.0)!!
        val v = HoldVideos.outFor(still, 2.0, 1080)
        assertTrue("10-bit with the headroom mapping: ${v.name}", v.name.endsWith(se.gendut.klipp.engine.Headroom.SUFFIX))
        // played with the values brought back
        assertNotNull(CompositionBuilder.headroomOf(v, true, Uri.fromFile(still)))
        // a picture's (an 8-bit JPEG or PNG) as before
        val picture = HoldVideos.outFor(File("/m/photo.jpg"), 2.0, 1080)
        assertFalse(picture.name.endsWith(se.gendut.klipp.engine.Headroom.SUFFIX))
        assertNull(CompositionBuilder.headroomOf(picture, true, Uri.parse("file:///m/photo.jpg")))
    }
}
