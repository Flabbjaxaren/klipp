package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F24: the preview's still is asked for again for every frame – at 50, 60 and 120 fps too – and for another file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StillAskTest {
    @Test fun neighbouringFramesAndAnotherFileAreAskedAgain() {
        val u = Uri.parse("file:///m/a.mp4")
        for (fps in listOf(25.0, 50.0, 60.0, 120.0)) for (k in 0 until 240) {
            assertNotEquals("$fps fps, frame $k", Frames.stillAsk(1, u, k / fps, false), Frames.stillAsk(1, u, (k + 1) / fps, false))
        }
        assertNotEquals(Frames.stillAsk(1, u, 1.0, false), Frames.stillAsk(1, Uri.parse("file:///m/a.proxy.mp4"), 1.0, false))
        assertEquals(Frames.stillAsk(1, u, 1.0, true), Frames.stillAsk(1, u, 1.0004, true))
    }
}
