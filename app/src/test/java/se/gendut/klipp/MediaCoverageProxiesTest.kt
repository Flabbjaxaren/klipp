package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.media3.transformer.Composition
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
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.SourceIds
import java.io.File

/** Which file plays for a source with a proxy, what is said of it, the settings' limits and the files on disk. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaCoverageProxiesTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val dir = File(ctx.filesDir, "proxies").apply { mkdirs() }
    private val a = Uri.parse("file:///media-coverage/proxies/a.mp4")
    private val b = Uri.parse("file:///media-coverage/proxies/b.mp4")

    @Before fun setUp() {
        Proxies.hold(true) // (nothing is transcoded)
        Proxies.ensure(ctx, emptyList()) // (no other test's media is probed when the format changes)
        Proxies.clear(ctx)
        Proxies.switchForSession(true)
        Proxies.setFormat(ctx, 1080, 1, 0)
    }

    @After fun tearDown() {
        Proxies.clear(ctx)
        Proxies.switchForSession(true)
        Proxies.setFormat(ctx, 1080, 1, 0)
        Proxies.hold(false)
        dir.deleteRecursively()
    }

    private fun made(u: Uri, sig: String, tone: Int? = null, size: Int = 100): File =
        File(dir, Proxies.fileName(u.toString(), sig)).apply { writeBytes(ByteArray(size)); Proxies.putReadyForTest(u, this, sig, tone) }

    private fun key(u: Uri) = "$u|${SourceIds.tag(u)}"

    @Test fun aProxyPlaysOnlyWhileProxiesAreOn() {
        val f = made(a, "1440-2-10")
        assertTrue(Proxies.hasProxy(a)); assertFalse(Proxies.hasProxy(b))
        assertEquals(1440, Proxies.proxyShort(a)); assertNull(Proxies.proxyShort(b))
        assertEquals(Uri.fromFile(f), Proxies.videoUri(a)); assertEquals(b, Proxies.videoUri(b))
        assertEquals("in use (1440 2 10)", Proxies.statusOf(a))
        assertEquals("none (not needed)", Proxies.statusOf(b))
        val before = Proxies.revision
        Proxies.switchForSession(false)
        assertTrue("the players are told", Proxies.revision > before)
        assertEquals(a, Proxies.videoUri(a))
        assertEquals("ready but disabled (1440 2 10)", Proxies.statusOf(a))
    }

    @Test fun aProxyBeingMadeAgainSaysWhatPlaysMeanwhile() {
        val f = made(a, "720-0-8")
        Proxies.progress[key(a)] = -1; Proxies.progress[key(b)] = -1
        assertTrue(Proxies.isPending(a))
        assertEquals("queued (previous in use: 720-0-8)", Proxies.statusOf(a))
        assertEquals("queued", Proxies.statusOf(b))
        Proxies.progress[key(a)] = 42; Proxies.progress[key(b)] = 0
        assertEquals("creating 42 % (previous in use: 720-0-8)", Proxies.statusOf(a))
        assertEquals("creating 0 %", Proxies.statusOf(b))
        assertEquals("the old one plays until the new one is there", Uri.fromFile(f), Proxies.videoUri(a))
    }

    @Test fun anHdrProxyMadeTheOtherWaySaysSo() {
        val gl = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        val mc = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
        val sig = Proxies.sig(1080, 1, 10, headroom = false, tone = gl)
        made(a, sig, tone = gl); made(b, sig, tone = mc)
        assertFalse(Proxies.statusOf(a), "tone mapping" in Proxies.statusOf(a))
        assertTrue(Proxies.statusOf(b), "made with mc tone mapping" in Proxies.statusOf(b))
    }

    @Test fun settingsOutsideTheChoicesFallBack() {
        val prefs = ctx.getSharedPreferences("klipp", Context.MODE_PRIVATE)
        fun saved() = listOf("proxyShort", "proxyQuality", "proxyBits").map { prefs.getInt(it, -1) }
        Proxies.setFormat(ctx, short = 720, quality = 0, bits = 10)
        assertEquals(listOf(720, 0, 10), listOf(Proxies.shortSide, Proxies.quality, Proxies.bitDepth))
        assertEquals(listOf(720, 0, 10), saved())
        assertTrue(Proxies.describe(), Proxies.describe().startsWith("proxy: on 720p Low 10-bit, 0 ready"))
        Proxies.setFormat(ctx, short = 999, quality = 9, bits = 12)
        assertEquals(listOf(1080, 3, 0), listOf(Proxies.shortSide, Proxies.quality, Proxies.bitDepth))
        assertEquals(listOf(1080, 3, 0), saved())
        Proxies.setFormat(ctx, quality = -1)
        assertEquals(0, Proxies.quality)
    }

    @Test fun aNewFormatKeepsTheOldProxyPlaying() {
        val f = made(a, "1080-1-8")
        Proxies.setFormat(ctx, short = 2160, quality = 3, bits = 8)
        assertTrue(f.exists())
        assertEquals(Uri.fromFile(f), Proxies.videoUri(a))
    }

    @Test fun theIndexHoldsEachProxysFileFormatAndToneMapping() {
        val fa = made(a, "1080-1-8"); val fb = made(b, "1080-1-10", tone = 3)
        Proxies.saveForTest(ctx)
        val o = JSONObject(File(dir, "index.json").readText())
        assertEquals(setOf(key(a), key(b)), o.keys().asSequence().toSet())
        val ea = o.getJSONObject(key(a)); val eb = o.getJSONObject(key(b))
        assertEquals(fa.absolutePath, ea.getString("f")); assertEquals("1080-1-8", ea.getString("s")); assertFalse(ea.has("t"))
        assertEquals(fb.absolutePath, eb.getString("f")); assertEquals(3, eb.getInt("t"))
    }

    @Test fun clearingRemovesEveryFileAndTheSourcePlaysItself() {
        made(a, "1080-1-8", size = 70); made(b, "1080-1-8", size = 30)
        File(dir, "half.mp4.tmp").writeBytes(ByteArray(500))
        assertEquals("a half-made file is no proxy", 100L, Proxies.size(ctx))
        Proxies.progress[key(b)] = 5
        val before = Proxies.revision
        Proxies.clear(ctx)
        assertEquals(0, dir.listFiles()!!.size)
        assertEquals(0L, Proxies.size(ctx))
        assertEquals(a, Proxies.videoUri(a)); assertFalse(Proxies.isPending(b))
        assertTrue(Proxies.revision > before)
    }

    @Test fun aKeysAddressIsWithoutItsGenerationOnly() {
        assertEquals("content://x/1", Proxies.addressOf("content://x/1|g12"))
        assertEquals("an older index's key", "content://x/1", Proxies.addressOf("content://x/1"))
        assertEquals("content://x/a|g1b", Proxies.addressOf("content://x/a|g1b"))
    }

    /** A part rendered at the timeline's full size is not made from a proxy smaller than the timeline. */
    @Test fun aFullSizeRenderReadsTheOriginalWhenTheProxyIsSmaller() {
        val proxy = Uri.fromFile(made(a, "1080-1-8"))
        assertEquals(proxy, RenderCache.sourceOf(a, short = 720, seqShort = 2160))
        assertEquals(a, RenderCache.sourceOf(a, short = 0, seqShort = 2160))
        assertEquals(proxy, RenderCache.sourceOf(a, short = 0, seqShort = 1080))
        assertEquals("no proxy", b, RenderCache.sourceOf(b, short = 0, seqShort = 1080))
    }
}
