package se.gendut.klipp

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.ExportException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.SdEncoder

/** The OnePlus 7 Pro's 480p H.264 files said BT.601: Android's software encoder there, and nowhere else. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SdEncoderTest {
    private val st = ExportSettings(height = 480, bitrateMbps = 3f)
    private val all = SdEncoder.Caps(sizeAndRate = true, bitrate = true, bitrateMode = true, high = true)

    private fun format(w: Int, h: Int, color: ColorInfo? = ColorInfo.SDR_BT709_LIMITED, mime: String = MimeTypes.VIDEO_H264) =
        Format.Builder().setSampleMimeType(mime).setWidth(w).setHeight(h).setColorInfo(color).build()

    @Test fun onlyThatPhoneOnThatAndroid() {
        assertTrue(SdEncoder.affected("OnePlus", "GM1913", 30))
        assertFalse(SdEncoder.affected("OnePlus", "GM1913", 31))
        assertFalse(SdEncoder.affected("OnePlus", "GM1911", 30))
        assertFalse(SdEncoder.affected("samsung", "GM1913", 30))
    }

    @Test fun onlyTheFinishedOrdinaryFile() {
        assertTrue(SdEncoder.wanted(st, false, 30.0))
        assertTrue(SdEncoder.wanted(st, false, 23.976))
        // (null: a pre-render or any other render)
        assertFalse(SdEncoder.wanted(st, false, null))
        assertFalse(SdEncoder.wanted(st, false, 0.0))
        assertFalse(SdEncoder.wanted(st, false, 50.0))
        assertFalse(SdEncoder.wanted(st, true, 30.0))
        assertFalse(SdEncoder.wanted(st.copy(hdr = true), false, 30.0))
        assertFalse(SdEncoder.wanted(st.copy(hlg = true), false, 30.0))
        assertFalse(SdEncoder.wanted(st.copy(codec = MimeTypes.VIDEO_H265), false, 30.0))
    }

    @Test fun only480pInBt709() {
        assertTrue(SdEncoder.wanted(format(852, 480)))
        assertFalse(SdEncoder.wanted(format(1280, 720)))
        assertFalse(SdEncoder.wanted(format(640, 360)))
        assertFalse(SdEncoder.wanted(format(852, 480, mime = MimeTypes.VIDEO_H265)))
        assertFalse(SdEncoder.wanted(format(852, 480, color = null)))
        val hlg = ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorRange(C.COLOR_RANGE_LIMITED).setColorTransfer(C.COLOR_TRANSFER_HLG).build()
        assertFalse(SdEncoder.wanted(format(852, 480, color = hlg)))
    }

    @Test fun nothingChosenIsGivenUp() {
        assertNull(SdEncoder.missing(st, all))
        assertEquals("the size at this frame rate", SdEncoder.missing(st, all.copy(sizeAndRate = false)))
        assertEquals("3.0 Mbit/s", SdEncoder.missing(st, all.copy(bitrate = false)))
        assertEquals("variable bitrate", SdEncoder.missing(st, all.copy(bitrateMode = false)))
        assertEquals("constant bitrate", SdEncoder.missing(st.copy(cbr = true), all.copy(bitrateMode = false)))
        assertEquals("the High profile", SdEncoder.missing(st, all.copy(high = false)))
        // (the profile left to the encoder: nothing was chosen)
        assertNull(SdEncoder.missing(st.copy(highProfile = false), all.copy(high = false)))
    }

    @Test fun aFailedEncodeGoesToTheOrdinaryEncoder() {
        // (the public way to make one with a code of one's own)
        fun error(code: Int) = ExportException.createForAssetLoader(RuntimeException("x"), code)
        assertTrue(SdEncoder.retryOrdinary(error(ExportException.ERROR_CODE_ENCODING_FAILED)))
        assertTrue(SdEncoder.retryOrdinary(error(ExportException.ERROR_CODE_MUXING_TIMEOUT)))
        assertFalse(SdEncoder.retryOrdinary(error(ExportException.ERROR_CODE_IO_FILE_NOT_FOUND)))
        assertFalse(SdEncoder.retryOrdinary(error(ExportException.ERROR_CODE_DECODING_FAILED)))
        assertFalse(SdEncoder.retryOrdinary(kotlinx.coroutines.CancellationException("cancelled")))
        assertFalse(SdEncoder.retryOrdinary(null))
    }
}
