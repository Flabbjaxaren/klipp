package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.PictureSizes

/** F34: a picture's size is the file's – a reused item id (another project, an Undo) never gets another file's size. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PictureSizesTest {
    @Test fun eachFileHasItsOwnSize() {
        val files = mapOf("file:///a/landscape.mp4" to (1920 to 1080), "file:///b/portrait.mp4" to (1080 to 1920))
        var reads = 0
        val sizes = PictureSizes { u -> reads++; files[u.toString()] }
        // item 1 in the first project, then item 1 in the next one – another file
        assertEquals(1920 to 1080, sizes.of(Uri.parse("file:///a/landscape.mp4")))
        assertEquals(1080 to 1920, sizes.of(Uri.parse("file:///b/portrait.mp4")))
        // read once per file
        assertEquals(1920 to 1080, sizes.of(Uri.parse("file:///a/landscape.mp4")))
        assertEquals(2, reads)
    }
}
