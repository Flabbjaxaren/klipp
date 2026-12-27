package se.gendut.klipp

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.HlgRoute.Limit as HlgLimit
import se.gendut.klipp.engine.Look

/** The look and the master as the project keeps them, and what the HLG note says of the grades. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K75AppValuesTest {
    @Before fun setUp() = Str.init(RuntimeEnvironment.getApplication())

    @Test fun lookAndMasterComeBackFromTheProject() = runBlocking {
        val g = ColorGrade()
        val m = AudioMix()
        val look = LookValues(0.5f, -0.25f, 0.125f, 0.0625f, 0.75f, "missing.cube", 0.5f, false)
        look.applyTo(g)
        m.gains[AudioMix.MASTER].snapTo(0.375f)
        m.normDb = -6f
        m.normBoostDb = 4f
        m.normTarget = -23f
        val saved = JSONObject(gradeToJson(g, m).toString())
        val g2 = ColorGrade()
        val m2 = AudioMix()
        gradeFromJson(saved, g2, m2)
        // (a LUT that isn't on this phone keeps its name)
        assertEquals(look, LookValues.of(g2))
        assertEquals(MasterValues(0.375f, -6f, 4f), MasterValues.of(m2))
        assertEquals(-23f, m2.normTarget, 0f)
        assertNull("but there is no table to draw with", lookFromJson(saved).lut)
        assertEquals(lookOf(g2), lookFromJson(saved))
        assertEquals(mixMaster(m2), masterFromJson(saved), 1e-6f)
    }

    @Test fun anOlderOrDamagedProjectGetsTheDefaults() = runBlocking {
        val g = ColorGrade()
        val m = AudioMix()
        gradeFromJson(JSONObject(), g, m)
        assertTrue(lookOf(g).isNeutral)
        assertEquals(1f, mixMaster(m), 1e-6f)
        assertEquals(-14f, m.normTarget, 0f)
        for (bad in listOf(3.0, -80.0)) {
            gradeFromJson(JSONObject().put("normTarget", bad), g, m)
            assertEquals("$bad", -14f, m.normTarget, 0f)
        }
        val words = JSONObject().put("norm", "x").put("normBoost", "x")
        gradeFromJson(words, g, m)
        assertEquals(0f, m.normDb, 0f)
        assertEquals(1f, masterFromJson(words), 1e-6f)
    }

    @Test fun theRaiseIsHeldToWhatTheLimiterTakes() {
        assertEquals(0f, boostFromJson(JSONObject()), 0f)
        assertEquals(12f, boostFromJson(JSONObject().put("normBoost", 12)), 0f)
        assertEquals(30f, boostFromJson(JSONObject().put("normBoost", 99)), 0f)
        assertEquals(0f, boostFromJson(JSONObject().put("normBoost", -3)), 0f)
    }

    @Test fun theMasterFaderIsSilentAtTheBottomAndUnityAtThreeQuarters() = runBlocking {
        val m = AudioMix()
        m.gains[AudioMix.MASTER].snapTo(0f)
        assertEquals(0f, mixMaster(m), 0f)
        m.gains[AudioMix.MASTER].snapTo(0.375f)
        assertEquals(0.25f, mixMaster(m), 1e-6f)
        m.gains[AudioMix.MASTER].snapTo(0.75f)
        assertEquals(1f, mixMaster(m), 1e-6f)
        assertEquals(10f, mixMaster(m, 20f), 1e-3f)
    }

    private val drt = ClipGrade(nodes = listOf(GradeNode(1, drt = Drt())))
    private val sat = ClipGrade(nodes = listOf(GradeNode(1, sat = 1.3f)))
    private fun hit(reason: HlgLimit) = HlgAffected(1, "Beach", 0.0, reason)

    @Test fun clipsMappedBeforeTheirGradeAreCountedApart() {
        val own = HlgInputs(emptyList(), true, listOf(hit(HlgLimit.BEFORE_DRT)))
        assertEquals(0, own.toneMapped)
        assertTrue(own.hdrBeforeDrt)
        assertNull(hlgToneMappedNote(own))
        assertTrue(own.note()!!.contains(Str.t(R.string.app_hlg_hdr_before_drt)))
        val mapped = HlgInputs(emptyList(), true, listOf(hit(HlgLimit.LUT), hit(HlgLimit.HSL)))
        assertEquals(2, mapped.toneMapped)
        assertFalse(mapped.hdrBeforeDrt)
        assertFalse(mapped.eightBit)
        assertTrue(hlgToneMappedNote(mapped)!!.contains(Str.t(R.string.app_hlg_tm_nodes)))
        val depth = HlgInputs(emptyList(), true, listOf(hit(HlgLimit.DEPTH)))
        assertTrue(depth.eightBit)
        assertTrue(hlgToneMappedNote(depth)!!.contains(Str.t(R.string.app_hlg_tm_8bit)))
    }

    @Test fun theNoteIsSilentOnlyWhenEveryGradeGoesInAsHdr() {
        assertNull(HlgInputs(listOf(drt), false).note())
        assertTrue(HlgInputs(listOf(sat), false).note()!!.startsWith(Str.t(R.string.app_hlg_none_graded)))
        val log = HlgInputs(emptyList(), false, logStatus = R.string.hlg_log_active)
        assertEquals(Str.t(R.string.hlg_log_active), log.note())
        val both = HlgInputs(listOf(sat), true, logStatus = R.string.hlg_log_depth).note()!!
        assertTrue(both.startsWith(Str.t(R.string.hlg_log_depth) + "\n"))
    }

    @Test fun aPhoneWithoutAnHdrEncoderSaysThatFirst() {
        // (Robolectric has no encoders)
        assertEquals(Str.t(R.string.app_hlg_no_encoder), hlgWhyNot(listOf(drt), Look(exposure = 1f)))
        assertFalse(hlgReadyOf(listOf(drt), Look.NONE))
    }
}
