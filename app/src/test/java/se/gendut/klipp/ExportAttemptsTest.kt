package se.gendut.klipp

import androidx.media3.common.MimeTypes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ExportAttempts
import se.gendut.klipp.engine.ExportSettings

/** A15-F31: what the export tries again after a failure – and what it tells about it. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class) // (Media3's ExportException reads the phone's clock)
@org.robolectric.annotation.Config(sdk = [35])
class ExportAttemptsTest {
    /**
     * The plan's settings for a 10-bit SDR file: HEVC Main10, with H.264 and HLG asked for (HLG refused: not every clip
     * ready) – the 8-bit attempt was made with what was asked for, HLG on again.
     */
    private val plan = ExportSettings(codec = MimeTypes.VIDEO_H265, bitDepth = 10)

    private fun attempts(anyHdr: Boolean, once: (ExportAttempts.Attempt) -> Result<String>): Pair<ExportAttempts.Outcome<String>, List<ExportAttempts.Attempt>> {
        val tried = mutableListOf<ExportAttempts.Attempt>()
        val o = runBlocking { ExportAttempts.run(plan, tenBit = true, anyHdr = anyHdr) { a -> tried += a; once(a) } }
        return o to tried
    }

    @Test fun aFailed10BitEncodeIsMadeIn8BitWithThePlansSettingsAndSaidSo() {
        val (o, tried) = attempts(anyHdr = false) { a -> if (a.tenBit) Result.failure(IllegalStateException("encoder")) else Result.success("file") }
        assertEquals("file", o.result.getOrNull())
        assertTrue("the receipt is told", o.eightBit)
        assertEquals(2, tried.size)
        assertFalse(tried[1].tenBit)
        assertFalse("the refused HLG stays off", tried[1].settings.hlg)
        assertEquals("the plan's codec", MimeTypes.VIDEO_H265, tried[1].settings.codec)
    }

    /** 10 bits chosen by hand (test 606's trial): no 8-bit file in its place. */
    @Test fun tenBitsChosenByHandNeverBecomeAnEightBitFile() {
        val tried = mutableListOf<ExportAttempts.Attempt>()
        val o = runBlocking { ExportAttempts.run(plan, tenBit = true, anyHdr = true, eightBitAllowed = false) { a ->
            tried += a; if (a.tenBit) Result.failure(IllegalStateException("encoder")) else Result.success("file") } }
        assertTrue(o.tenBitRefused && o.result.isFailure && !o.eightBit)
        assertTrue("the other tone mapping is still tried, in 10 bits", tried.size == 2 && tried.all { it.tenBit })
        val save = runBlocking { ExportAttempts.run(plan, tenBit = true, anyHdr = false, eightBitAllowed = false) { Result.failure<String>(ExportAttempts.SaveFailed(java.io.IOException("full"))) } }
        assertFalse("a full card isn't the encoder's fault", save.tenBitRefused)
    }

    /** A file that changed while it was read isn't the encoder's fault: no other attempt, its own message. */
    @Test fun aChangedSourceIsNotTriedAgain() {
        val (o, tried) = attempts(anyHdr = true) { Result.failure(se.gendut.klipp.engine.SourceChangedException("changed")) }
        assertEquals(1, tried.size)
        assertEquals("changed", o.result.exceptionOrNull()?.message)
        assertFalse(ExportAttempts.videoFailed(o.result.exceptionOrNull()))
    }

    /** A full disk isn't the encoder's or the tone mapping's fault: not encoded up to four times, never 8-bit in its place. */
    @Test fun aFullDiskIsNotEncodedAgain() {
        val full = androidx.media3.transformer.ExportException.createForUnexpected(
            IllegalStateException("Failed to write sample", java.io.IOException("write failed: ENOSPC (No space left on device)")))
        val (o, tried) = attempts(anyHdr = true) { Result.failure(full) }
        assertEquals(1, tried.size)
        assertFalse(o.eightBit || o.usedAlternateTone || o.tenBitRefused)
        assertEquals(full, o.result.exceptionOrNull())
        // 10 bits chosen by hand: not said to be what the phone couldn't do
        val chosen = runBlocking { ExportAttempts.run(plan, tenBit = true, anyHdr = false, eightBitAllowed = false) { Result.failure<String>(full) } }
        assertFalse(chosen.tenBitRefused)
    }

    @Test fun aLowBitRateIsNotSaidToBeZero() {
        assertEquals("95 kbit/s", se.gendut.klipp.engine.rateText(95_000))
        assertEquals("1 Mbit/s", se.gendut.klipp.engine.rateText(1_200_000))
        assertEquals("12 Mbit/s", se.gendut.klipp.engine.rateText(12_000_000))
    }

    @Test fun aFailedSaveIsNotEncodedAgain() {
        // the file was made; only the copy where it goes failed: no re-encode (in 8-bit) for it, its own error said
        val (o, tried) = attempts(anyHdr = true) { Result.failure(ExportAttempts.SaveFailed(java.io.IOException("the card is full"))) }
        assertEquals(1, tried.size)
        assertTrue(o.result.exceptionOrNull() is java.io.IOException)
        assertFalse(o.eightBit)
    }

    @Test fun aWorking10BitExportIsNot8Bit() {
        val (o, tried) = attempts(anyHdr = true) { Result.success("file") }
        assertEquals(1, tried.size)
        assertFalse(o.eightBit)
    }

    @Test fun canUseTheOtherToneMapperWhenOnlyEightBitEncodingWorks() {
        val (o, tried) = attempts(true) { a ->
            if (!a.tenBit && a.hdrFallback) Result.success("file") else Result.failure(IllegalStateException())
        }
        assertEquals("file", o.result.getOrNull())
        assertEquals(4, tried.size)
        assertTrue(o.eightBit && o.usedAlternateTone)
        assertTrue(tried.takeLast(2).all { it.settings.bitDepth == 8 && !it.settings.hdr && !it.settings.hlg })
    }

    @Test fun neverRetryFailedSaveAfterSwitchingToEightBit() {
        val (o, tried) = attempts(true) { a ->
            if (a.tenBit) Result.failure(IllegalStateException())
            else Result.failure(ExportAttempts.SaveFailed(java.io.IOException("no space")))
        }
        assertEquals(3, tried.size)
        assertFalse(o.usedAlternateTone)
        assertTrue(o.result.exceptionOrNull() is java.io.IOException)
    }

    @Test fun aCancelIsNotTriedAgain() {
        val (o, tried) = attempts(anyHdr = true) { Result.failure(kotlinx.coroutines.CancellationException("stopped")) }
        assertEquals(1, tried.size)
        assertTrue(o.result.exceptionOrNull() is kotlinx.coroutines.CancellationException)
    }
}
