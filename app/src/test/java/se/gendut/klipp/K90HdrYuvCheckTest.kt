package se.gendut.klipp

import android.os.Looper
import androidx.media3.common.util.ListenerSet
import androidx.media3.effect.KlippPrecision
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.DecodeCalibration
import se.gendut.klipp.engine.SdrYuvCheck
import java.time.Duration

/** The phone's YUV check from start to kept answer: what the two clips' patches, or their failures, lead to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaTransformerShadow::class])
class K90HdrYuvCheckTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("sdryuv", 0)
    private val yuvKey get() = "v1|${android.os.Build.FINGERPRINT}|${KlippPrecision.highPrecision}"
    private val scaleKey get() = "ten1|${android.os.Build.FINGERPRINT}"
    private val was = KlippPrecision.sdrYuv to KlippPrecision.wideTenBitYuv
    private val eight = SdrYuvCheck.truth(ReflectionHelpers.getStaticField<Array<IntArray>>(SdrYuvCheck::class.java, "CODES8").toList(), 8)
    private val ten = SdrYuvCheck.tenBitPatches(false)
    private var done = 0

    @Before fun setUp() { K75MediaPlatform.reset(); prefs.edit().clear().commit(); SdrYuvCheck.init(ctx) }
    @After fun tearDown() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(41))
        prefs.edit().clear().commit(); SdrYuvCheck.init(ctx)
        KlippPrecision.sdrYuv = was.first; KlippPrecision.wideTenBitYuv = was.second
        K75MediaPlatform.reset()
    }

    private fun List<FloatArray>.off(d: Float) = map { c -> FloatArray(3) { c[it] + d } }

    /** The clip is decoded and its patches read as [patches]. */
    private fun sees(patches: List<FloatArray>): (K75MediaTransformerShadow) -> Unit = { t ->
        val probe = t.composition.sequences[0].editedMediaItems[0].effects.videoEffects.filterIsInstance<DecodeCalibration.ProbeEffect>().single()
        ReflectionHelpers.getField<(List<FloatArray>) -> Unit>(probe, "onRead")(patches)
        t.complete()
    }

    private val noDecoder: (K75MediaTransformerShadow) -> Unit = { t ->
        val e = ExportException.createForAssetLoader(IllegalStateException("none"), ExportException.ERROR_CODE_DECODER_INIT_FAILED)
        ReflectionHelpers.getField<ListenerSet<Transformer.Listener>>(t.real, "listeners")
            .sendEvent(-1) { it.onError(t.composition, ExportResult.Builder().build(), e) }
    }

    private fun check(vararg clips: (K75MediaTransformerShadow) -> Unit) {
        val left = ArrayDeque(clips.toList())
        K75MediaPlatform.onTransform = { left.removeFirst()(it) }
        SdrYuvCheck.check(ctx) { done++ }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("every clip decoded", left.isEmpty())
    }

    private fun kept() = prefs.getString(yuvKey, null) to prefs.getString(scaleKey, null)

    @Test fun aPhoneThatReadsBothClipsRightIsTurnedOnOnceAndForAll() {
        assertEquals("YUV sampling: not checked, 10-bit samples: not checked\n", SdrYuvCheck.describe())
        assertFalse(SdrYuvCheck.isDone(ctx))
        check(sees(eight), sees(ten))
        assertEquals("on" to "p010", kept())
        assertTrue(KlippPrecision.sdrYuv && !KlippPrecision.wideTenBitYuv && SdrYuvCheck.isDone(ctx))
        assertEquals("YUV sampling: on, 10-bit samples: p010\n", SdrYuvCheck.describe())
        check()
        assertEquals("answered at once the second time", 2 to 2, done to K75MediaPlatform.transforms.size)
        // the next start of the app reads it back
        KlippPrecision.sdrYuv = false
        SdrYuvCheck.init(ctx)
        assertTrue(KlippPrecision.sdrYuv)
    }

    @Test fun theWideScaleIsKeptAlsoWhenTheEightBitClipFails() {
        check(sees(eight.off(0.1f)), sees(SdrYuvCheck.tenBitPatches(true)))
        assertEquals("8-bit off by 25.5 code values" to "wide", kept())
        assertTrue(!KlippPrecision.sdrYuv && KlippPrecision.wideTenBitYuv)
        assertEquals("off (8-bit off by 25.5 code values)", SdrYuvCheck.line)
        SdrYuvCheck.init(ctx)
        assertEquals("off (8-bit off by 25.5 code values)", SdrYuvCheck.line)
        assertTrue(KlippPrecision.wideTenBitYuv)
    }

    @Test fun whatFailsInTheTenBitClipDecidesWhetherTheEightBitAnswerStands() {
        val cases = listOf(
            noDecoder to "on", // (it never plays such files)
            { t: K75MediaTransformerShadow -> t.fail("lost") } to "10-bit: ERROR_CODE_FAILED_RUNTIME_CHECK",
            { t: K75MediaTransformerShadow -> t.complete() } to "10-bit: no image",
            sees(ten.off(0.1f)) to "10-bit off by 25.5 code values",
        )
        for ((clip, answer) in cases) {
            prefs.edit().clear().commit(); SdrYuvCheck.init(ctx)
            check(sees(eight), clip)
            assertEquals(answer to "unknown", kept())
            assertEquals(answer == "on", KlippPrecision.sdrYuv)
        }
    }

    @Test fun aClipThatGivesNothingIsNamedAndTheEightBitFaultComesFirst() {
        check({ it.complete() }, noDecoder)
        assertEquals("8-bit: no image" to "unknown", kept())
        prefs.edit().clear().commit()
        check({ error("no surface") }, { throw IllegalStateException() })
        assertEquals("8-bit: no surface", kept().first)
        prefs.edit().clear().commit()
        check(sees(eight), { throw IllegalStateException() })
        assertEquals("10-bit: could not start", kept().first)
    }

    @Test fun onlyWhatIsMissingIsMeasured() {
        // the scale is known: a failed 8-bit clip ends the check
        prefs.edit().putString(scaleKey, "wide").commit(); SdrYuvCheck.init(ctx)
        check(sees(eight.take(3)))
        assertEquals("wide", kept().second)
        assertTrue(kept().first!!.startsWith("8-bit off by") && KlippPrecision.wideTenBitYuv)
        // the answer is known: only the scale is new
        prefs.edit().clear().putString(yuvKey, "on").commit(); SdrYuvCheck.init(ctx)
        check(sees(eight.off(0.1f)), sees(ten))
        assertEquals("on" to "p010", kept())
        assertTrue(KlippPrecision.sdrYuv && SdrYuvCheck.line == "on")
    }

    @Test fun aStuckCheckEndsAfterFortySecondsAndALateAnswerChangesNothing() {
        check({ })
        SdrYuvCheck.check(ctx) { done += 10 }
        assertEquals("one check at a time", 10 to 1, done to K75MediaPlatform.transforms.size)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(41))
        assertEquals("took too long" to "unknown", kept())
        assertEquals(11, done)
        K75MediaPlatform.onTransform = { sees(ten)(it) }
        val late = K75MediaPlatform.transforms.single()
        sees(eight)(late)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("took too long" to "unknown", kept())
        assertEquals("told once", 11, done)
        assertFalse(KlippPrecision.sdrYuv)
    }

    @Test fun aScaleBetweenTheTwoIsNoAnswer() {
        val wide = SdrYuvCheck.tenBitPatches(true)
        val between = ten.indices.map { i -> FloatArray(3) { (ten[i][it] + wide[i][it]) / 2 } }
        assertNull(SdrYuvCheck.readsWide(between))
        assertEquals("a missing patch is no small error", Double.MAX_VALUE, SdrYuvCheck.deviation(ten.take(15), ten), 0.0)
        assertEquals(0.25, SdrYuvCheck.deviation(ten.off(0.25f), ten), 1e-6)
    }
}
