package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The log inputs from Klipp Lab (utalpt): Insta360 I-Log against the table in Insta360's I-Log White Paper (June 2026). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LogInputsTest {
    private fun lin(code: Float) = OpenDrt.oetf(code, OpenDrt.Input.ILOG.oetf)

    @Test fun theWhitePapersPointsAreMet() {
        assertEquals(0f, lin(0.0905593f), 1e-5f)
        assertEquals(0.18f, lin(0.422003f), 1e-4f)
        assertEquals(22f, lin(1.0f), 0.01f)
    }

    @Test fun theToeMeetsTheLog() {
        val t = 0.154402f
        assertEquals(lin(t - 1e-5f), lin(t + 1e-5f), 1e-4f)
        assertEquals(0.01104854f, lin(t), 1e-4f)
    }

    @Test fun itIsAnInputWithBt2020() {
        assertEquals(OpenDrt.Input.ILOG, OpenDrt.Input.of("ilog"))
        assertEquals("Insta360 I-Log", OpenDrt.Input.ILOG.label)
    }

    // (the bytes after the model in an X6 clip's trailer, v1.3.598: I-Log and the standard profile)
    private fun hex(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun tail(trailer: String, end: Boolean = true) =
        ByteArray(300) { 0x7e } + hex(trailer) + ByteArray(1400) { 3 } + if (end) "8db42d694ccc418790edff439fe026bf".toByteArray() else ByteArray(0)
    private val iLog = "496e7374613336302058361a0776312e332e353938ef918aeed6cd0448c0fa974a500e9001019a010608801e10f010a0011eb20105495f4c6f67c001bdb8c7c001c90185eb51b81e853340d201350818"
    private val standard = "496e7374613336302058361a0776312e332e353938a8918aeed6cd0448c4a69a1150039001019a010608801e10f010a0011eb201087374616e64617264c001bec5edb101c90185eb51b81e853340d201"

    @Test fun anX6ClipInILogIsFound() = assertEquals(OpenDrt.Input.ILOG, CameraLog.insta(tail(iLog)))
    @Test fun theStandardProfileIsNot() = assertEquals(null, CameraLog.insta(tail(standard)))
    @Test fun noTrailerEndNothing() = assertEquals(null, CameraLog.insta(tail(iLog, end = false)))
    @Test fun anEmptyTailNothing() = assertEquals(null, CameraLog.insta(ByteArray(0)))
    @Test fun theCamerasOwnFileHasTheTrailer() {
        assertEquals(true, CameraLog.instaTrailer(tail(standard)))
        assertEquals(false, CameraLog.instaTrailer(tail(standard, end = false)))
    }

    // Mi-Log - colour-science's log_decoding_MiLog(0.45345968) = 0.18; GP-Log2 - GoPro's 18 % at code 0.542
    @Test fun miLogGrey() = assertEquals(0.18, OpenDrt.oetf(0.45345968f, OpenDrt.Input.MILOG.oetf).toDouble(), 0.001)
    @Test fun gpLog2Grey() = assertEquals(0.18, OpenDrt.oetf(0.5416f, OpenDrt.Input.GPLOG2.oetf).toDouble(), 0.002)
    @Test fun gpLog2Black() = assertEquals(0.0, OpenDrt.oetf(0f, OpenDrt.Input.GPLOG2.oetf).toDouble(), 1e-6)

    // a GoPro MISSION 1 Pro's GPMF colour setting, as in its files ("GPLOG2\0IC", "FLAT\0ATIC")
    private fun ptcl(v: String) = byteArrayOf(1, 2) + "PTCL".toByteArray() + byteArrayOf('c'.code.toByte(), 1, 0, 10) + v.toByteArray()
    @Test fun goproLog2() = assertEquals(OpenDrt.Input.GPLOG2, CameraLog.gopro(ptcl("GPLOG2\u0000IC")))
    @Test fun goproFlat() = assertEquals(null, CameraLog.gopro(ptcl("FLAT\u0000ATIC")))

    // Apple's log tag (MotionCam's Apple Log 2 export); Apple Log 2 keeps Apple Log's curve
    @Test fun appleLog2Tag() = assertEquals(OpenDrt.Input.APPLE2,
        CameraLog.detect(emptyList(), mapOf("com.apple.proapps.customgamma" to "com.apple.apple-wide-gamut.apple-log")))
    @Test fun appleLogTag() = assertEquals(OpenDrt.Input.APPLE,
        CameraLog.detect(emptyList(), mapOf("com.apple.proapps.customgamma" to "com.apple.log")))
    private val mc = mapOf("com.apple.quicktime.make" to "MotionCam")
    @Test fun motionCamVlog() = assertEquals(OpenDrt.Input.VLOG, CameraLog.motionCam("261201_191151_VIDEO_24mm_PANASONIC VLOG_PANASONIC-WG.mov", mc))
    @Test fun motionCamLogC3() = assertEquals(OpenDrt.Input.LOGC3, CameraLog.motionCam("261201_191151_VIDEO_24mm_LOGC3_ARRI-WG3.mov", mc))
    @Test fun motionCamDi() = assertEquals(OpenDrt.Input.DI, CameraLog.motionCam("261201_191151_VIDEO_24mm_DAVINCI_DAVINCI-WG.mov", mc))
    @Test fun motionCamAces() = assertEquals(OpenDrt.Input.ACESCCT, CameraLog.motionCam("261201_191151_VIDEO_24mm_ACES CCT_ACES-AP1.mov", mc))
    @Test fun motionCamPairNamed() {
        assertEquals("BT.709 / DAVINCI-WG", CameraLog.motionCamUnknown("261201_191151_VIDEO_24mm_BT.709_DAVINCI-WG.mov", mc))
        assertEquals("SONY S-LOG3 / REC2020", CameraLog.motionCamUnknown("261201_191151_VIDEO_24mm_SONY S-LOG3_REC2020.mov", mc))
        assertEquals(null, CameraLog.motionCamUnknown("261201_191151_VIDEO_24mm_LOGC3_ARRI-WG3.mov", mc))
        assertEquals(null, CameraLog.motionCamUnknown("261201_191151_VIDEO_24mm_BT.709_DAVINCI-WG.mov", emptyMap()))
        assertEquals(null, CameraLog.motionCamUnknown("VID_20261208_111534.mp4", mc))
    }
    @Test fun motionCamSlog3() = assertEquals(OpenDrt.Input.SLOG3, CameraLog.motionCam("261204_110008_VIDEO_24mm_SONY S-LOG3_S-GAMUT3C.mov", mc))
    @Test fun motionCamOtherMake() = assertEquals(null, CameraLog.motionCam("x_LOGC3_ARRI-WG3.mov", mapOf("com.apple.quicktime.make" to "Apple")))
    @Test fun motionCamUnknownPair() = assertEquals(null, CameraLog.motionCam("x_CANON LOG 3_CANON-CINEMA.mov", mc))
    @Test fun appleLog2Grey() = assertEquals(0.18, OpenDrt.oetf(0.48823529f, OpenDrt.Input.APPLE2.oetf).toDouble(), 0.002)

    // a Xiaomi log clip names no curve: it is read in the one picked in the settings (S-Log3 by default)
    @Test fun xiaomiLogTakesThePickedCurve() {
        val u = android.net.Uri.parse("content://test/xiaomi.mp4")
        CameraLog.rememberXiaomi(u)
        assertEquals(OpenDrt.Input.SLOG3, CameraLog.of(u))
        CameraLog.xiaomiInput = OpenDrt.Input.MILOG
        try { assertEquals(OpenDrt.Input.MILOG, CameraLog.of(u)) } finally { CameraLog.xiaomiInput = OpenDrt.Input.SLOG3 }
    }

    // a metadata box that doesn't add up (a keys box too short for its own header) reads as nothing, not as an error
    @Test fun aBrokenKeysBoxIsNoValue() {
        val b = ByteArray(4) + "keys".toByteArray() + ByteArray(40)
        assertEquals(null, VideoHdr.mdtaValue(b, "com.xiaomi.record_log"))
    }

    // Apple Wide Gamut's matrix is the one its primaries (R 0.725 0.301, G 0.221 0.814, B 0.068 −0.076, D65) give
    @Test fun appleWideGamutWhiteIsD65() {
        val m = OpenDrt.M.APPLEWG_TO_XYZ
        // (D65 as x 0.3127, y 0.3290)
        assertEquals(0.3127f / 0.3290f, m[0] + m[1] + m[2], 1e-5f); assertEquals(1f, m[3] + m[4] + m[5], 1e-5f)
        assertEquals((1 - 0.3127f - 0.3290f) / 0.3290f, m[6] + m[7] + m[8], 1e-5f)
    }
}
