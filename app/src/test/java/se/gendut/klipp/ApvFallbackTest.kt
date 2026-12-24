package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CameraLog
import se.gendut.klipp.engine.ProRes
import se.gendut.klipp.engine.ProResPlan
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * APV on a phone without an APV decoder (the S22 Ultra): found in the file's boxes, nothing plays until the user allows
 * a playable copy (asked once, skippable), the export sees it as undecided (refused at its start, not at 88 %), and once
 * allowed it goes the ProRes way – queued for an intermediate, the original untouched. A phone with a decoder plays it as it is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApvFallbackTest {
    @After fun clear() { ProRes.clearForTest(); CameraLog.clearForTest() }

    private val ctx get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun box(type: String, vararg body: ByteArray): ByteArray {
        val content = body.fold(ByteArray(0)) { a, b -> a + b }
        return int(8 + content.size) + type.toByteArray(Charsets.ISO_8859_1) + content
    }
    private fun int(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun full(vararg body: ByteArray) = byteArrayOf(0, 0, 0, 0) + body.fold(ByteArray(0)) { a, b -> a + b }
    private fun track(handler: String, entry: String) = box("trak",
        box("tkhd", ByteArray(84)),
        box("mdia",
            box("mdhd", ByteArray(24)),
            box("hdlr", full("mhlr".toByteArray(), handler.toByteArray(), ByteArray(12))),
            box("minf", box("stbl",
                box("stsd", full(int(1), box(entry, ByteArray(70)))),
                box("stsz", ByteArray(12)),
            )),
        ),
    )

    /** An MP4 with an APV picture (apv1) and AAC sound, as the vivo and the OnePlus record. */
    private fun apvFile(name: String): File = File(ctx.cacheDir, name).apply {
        val o = ByteArrayOutputStream()
        o.write(box("ftyp", "isom".toByteArray(), int(0)))
        o.write(box("moov", track("vide", "apv1"), track("soun", "mp4a")))
        writeBytes(o.toByteArray())
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun apvIsFoundByItsSampleEntryAndNeedsACopyOnlyWithoutADecoder() {
        for (t in listOf("apv1", "APV1")) assertTrue(t, ProResPlan.isApv(t))
        for (t in listOf("avc1", "hvc1", "apcn", "apv", "", null)) assertFalse("$t", ProResPlan.isApv(t))
        assertTrue(ProResPlan.apvNeedsCopy(listOf("apv1"), phoneDecodesApv = false))
        assertFalse(ProResPlan.apvNeedsCopy(listOf("apv1"), phoneDecodesApv = true))
        assertFalse(ProResPlan.apvNeedsCopy(listOf("hvc1"), phoneDecodesApv = false))
        assertFalse(ProResPlan.apvNeedsCopy(emptyList(), phoneDecodesApv = false))
        // (APV is never taken for ProRes: a phone with an APV decoder keeps reading the file itself)
        assertFalse(ProResPlan.isProRes("apv1"))
    }

    @Test fun aPhoneWithAnApvDecoderPlaysTheFileAsItIs() {
        ProRes.apvDecoderForTest = true
        val f = apvFile("deco.mp4")
        val u = Uri.fromFile(f)
        assertFalse(ProRes.probe(ctx, u))
        idle()
        assertEquals(u, ProRes.playable(u))
        assertFalse(ProRes.isApvSource(u))
        assertNull(ProRes.statusOf(u))
        assertTrue(ProRes.apvAsk.isEmpty())
        assertTrue(ProRes.apvUndecided(listOf(u)).isEmpty())
        f.delete()
    }

    @Test fun withoutADecoderTheUserIsAskedAndNothingPlaysUntilACopyIsAllowed() {
        ProRes.apvDecoderForTest = false
        val f = apvFile("s22.mp4")
        val u = Uri.fromFile(f)
        // not ProRes, and not converted on its own: the user decides
        assertFalse(ProRes.probe(ctx, u))
        idle()
        assertTrue(ProRes.isApvSource(u))
        assertFalse(ProRes.isProRes(u) == true)
        // the player is never given a file it can't decode
        assertNull(ProRes.playable(u))
        assertTrue(ProRes.statusOf(u) is ProRes.Status.Failed)
        assertTrue(u.toString() in ProRes.apvAsk.keys)
        // the export refuses at its start
        assertEquals(listOf(u), ProRes.apvUndecided(listOf(u)))

        ProRes.acceptApv(ctx, listOf(u.toString()))
        assertTrue(ProRes.apvAsk.isEmpty())
        assertEquals(true, ProRes.isProRes(u))
        assertTrue(ProRes.apvUndecided(listOf(u)).isEmpty())
        // queued like a ProRes source (the export waits for its intermediate); still nothing to play meanwhile
        assertEquals(ProRes.Status.Queued, ProRes.statusOf(u))
        assertNull(ProRes.playable(u))
        // the original is left as it was
        assertTrue(f.isFile && f.length() > 0)
        f.delete()
    }

    @Test fun anAllowedCopyIsRememberedForTheNextRun() {
        ProRes.apvDecoderForTest = false
        val f = apvFile("kept.mp4")
        val u = Uri.fromFile(f)
        ProRes.probe(ctx, u)
        idle()
        ProRes.acceptApv(ctx, listOf(u.toString()))
        // a new run: the leave is read back, no question, converted the ProRes way
        ProRes.clearForTest()
        ProRes.apvDecoderForTest = false
        ProRes.init(ctx)
        assertTrue(ProRes.probe(ctx, u))
        idle()
        assertTrue(ProRes.apvAsk.isEmpty())
        assertTrue(ProRes.apvUndecided(listOf(u)).isEmpty())
        ctx.getSharedPreferences("prores_apv", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        f.delete()
    }

    @Test fun aSkippedFileIsNotAskedAgainUntilTheExportNeedsIt() {
        ProRes.apvDecoderForTest = false
        val f = apvFile("skip.mp4")
        val u = Uri.fromFile(f)
        ProRes.probe(ctx, u)
        idle()
        ProRes.skipApv(ProRes.apvAsk.keys.toList())
        assertTrue(ProRes.apvAsk.isEmpty())
        // opened again in this run: no new question
        ProRes.probe(ctx, u)
        idle()
        assertTrue(ProRes.apvAsk.isEmpty())
        // still undecided: the export refuses and asks again
        assertEquals(listOf(u), ProRes.apvUndecided(listOf(u)))
        ProRes.askApv(listOf(u)) { "skip.mp4" }
        assertEquals("skip.mp4", ProRes.apvAsk[u.toString()])
        assertNull(ProRes.playable(u))
        f.delete()
    }

    @Test fun anApvSourceStandsInLikeProRes() {
        val waiting = Uri.parse("content://media/external/video/media/10")
        val allowed = Uri.parse("content://media/external/video/media/11")
        ProRes.putApvForTest(waiting, accepted = false)
        ProRes.putApvForTest(allowed, accepted = true)
        assertNull(ProRes.playable(waiting))
        assertNull(ProRes.playable(allowed))
        assertEquals(listOf(waiting), ProRes.apvUndecided(listOf(waiting, allowed)))
        assertEquals(ProRes.Status.Queued, ProRes.statusOf(allowed))
    }
}
