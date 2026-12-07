package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The still cache's names: every frame of a clip has its own, whatever the clip's frame rate. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FramesKeyTest {
    private val uri = Uri.parse("file:///m/a.mp4")

    @Test fun framesNextToEachOtherHaveTheirOwnNames() {
        // (the name counted 25ths of a second: at 60 fps frames 2 and 3 – 33 and 50 ms – were both "1")
        for (fps in listOf(24.0, 25.0, 30.0, 50.0, 60.0, 120.0)) {
            val names = (0 until 240).map { Frames.key(uri, it / fps, true) }
            assertEquals("$fps fps", names.size, names.toSet().size)
        }
        // the same frame asked for through a float and a double is one frame
        assertEquals(Frames.key(uri, 2.48, true), Frames.key(uri, 2.48f.toDouble(), true))
        assertNotEquals(Frames.key(uri, 2.48, true), Frames.key(Uri.parse("file:///m/b.mp4"), 2.48, true))
    }
}
