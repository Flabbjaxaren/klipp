package se.gendut.klipp

import android.content.Context
import se.gendut.klipp.engine.FaceCompute
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90cFaceReportTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    @Before fun reset() = FaceCompute.setMode(ctx, FaceCompute.Mode.AUTO)
    @After fun clean() = FaceCompute.setMode(ctx, FaceCompute.Mode.AUTO)

    @Test fun summaryAfterSuccess() = runBlocking {
        FaceCompute.gpuFirst(ctx, {}) { gpu, _ -> assertEquals(true, gpu) }
        assertEquals("Face analysis: auto, last GPU", FaceCompute.summary())
    }

    @Test fun messagelessGpuErrorFallsBackAndStaysOnCpu() = runBlocking {
        val calls = mutableListOf<Boolean>()
        val why = "GPU run: RuntimeException"
        suspend fun analyse() = FaceCompute.gpuFirst(ctx, {}) { gpu, _ ->
            calls += gpu
            if (gpu) throw FaceCompute.GpuFailure("run", RuntimeException())
            "ok"
        }
        assertEquals("ok", analyse())
        assertEquals(why, FaceCompute.gpuFailure)
        assertEquals("Face analysis: auto, GPU off here ($why), last CPU (GPU failed: $why)", FaceCompute.summary())
        assertEquals("ok", analyse())
        assertEquals(listOf(true, false, false), calls)
        assertEquals("Face analysis: auto, GPU off here ($why), last CPU", FaceCompute.summary())
    }

    @Test fun reasonKeepsBracketAndCollapsesSpaces() {
        val cause = RuntimeException("  graph failed:   [  delegate\n\t error  ]  ")
        assertEquals("GPU run: [ delegate error ]", FaceCompute.reason(FaceCompute.GpuFailure("run", cause)))
    }
}
