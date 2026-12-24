package se.gendut.klipp

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MimeTypes
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import se.gendut.klipp.engine.*

/**
 * What the phone can encode, asked the way the app asks. These tests hand their settings straight to Exporter.transform,
 * past ExportPlan: without this they force files the app never tries to make there (the Galaxy S21 Ultra can't make the
 * 10-bit surface and fails on its first frame, the S22 Ultra's encoder never gives a 10-bit picture back).
 *
 * Only a known no skips a test. A phone that says yes, or can't tell, runs it – and fails if the export does.
 */
internal object HdrDevice {
    /**
     * VideoPipeline ready, and the 10-bit try-out finished: it would share the encoder with the test. Then the YUV
     * sampling's check, which MainActivity starts in the app: how the phone reads 10-bit samples is known only after it.
     */
    fun init(context: Context) {
        VideoPipeline.init(context)
        TenBitProbe.await(15_000)
        Handler(Looper.getMainLooper()).post { SdrYuvCheck.check(context) }
        val end = SystemClock.uptimeMillis() + 45_000 // (the check gives up after 40 s)
        while (!SdrYuvCheck.isDone(context) && SystemClock.uptimeMillis() < end) Thread.sleep(50)
        check(SdrYuvCheck.isDone(context)) { "the YUV sampling's check never finished" }
        // (its answer is saved just before it is put to use, on the main thread)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {}
    }

    /** 10-bit SDR (HEVC Main10) – the app's own answer. */
    val tenBit: Boolean get() = VideoPipeline.tenBitProfile(MimeTypes.VIDEO_H265) != null

    /** Skips the test on a phone where the app doesn't offer HLG (and PQ with [pq], 10-bit SDR with [sdr]). */
    fun assumeHdrExport(pq: Boolean = false, sdr: Boolean = false) {
        val missing = listOfNotNull(
            "HLG".takeIf { !EncoderCaps.hlgSupported },
            "PQ".takeIf { pq && !EncoderCaps.pqSupported },
            "10-bit SDR".takeIf { sdr && !tenBit },
        )
        assumeTrue("${Build.MODEL} can't encode ${missing.joinToString()} (10-bit surface ${VideoPipeline.tenBitInput}, " +
            "10-bit encoder ${TenBitProbe.works})", missing.isEmpty())
    }
}
