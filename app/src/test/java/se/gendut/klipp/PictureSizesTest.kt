package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    /**
     * OPT02: a refit reads the sizes it needs once per file – a file that can't be read (offline, revoked, broken) was
     * read again for each clip that uses it – and still not kept as unknown: the next refit tries it again (a relinked
     * or newly granted file at the same address).
     */
    @Test fun anUnreadableFileIsReadOncePerBatch() {
        val ok = Uri.parse("file:///a/ok.mp4")
        val gone = Uri.parse("file:///a/gone.mp4")
        var reads = 0
        val sizes = PictureSizes { u -> reads++; if (u == ok) 1920 to 1080 else null }
        val got = sizes.ofAll(listOf(gone, gone, null, gone, ok))
        assertEquals(2, reads)
        assertEquals(mapOf(gone.toString() to null, ok.toString() to (1920 to 1080)), got)
        sizes.ofAll(listOf(gone))
        assertEquals(3, reads)
    }

    /**
     * OPT02: a Fill / Fit or format change read the clips' picture sizes on the main thread (the edit runs in the UI's
     * scope) – a file not yet in the cache was opened there with a metadata reader, then decoded for its bounds. The
     * sizes are now read on the IO dispatcher, by item, and the main thread only gets the table.
     */
    @Test fun sizesByItemAreReadOffTheMainThread() {
        val a = Uri.parse("file:///a/landscape.mp4")
        val b = Uri.parse("file:///b/portrait.mp4")
        val onMain = mutableListOf<Boolean>()
        val sizes = PictureSizes { u ->
            synchronized(onMain) { onMain += Looper.myLooper() == Looper.getMainLooper() }
            if (u == a) 1920 to 1080 else if (u == b) 1080 to 1920 else null
        }
        // (the test runs on Robolectric's main looper, as the controller's scope does)
        assertTrue(Looper.myLooper() == Looper.getMainLooper())
        val got = runBlocking { sizes.byItem(mapOf(1L to a, 2L to b, 3L to a, 4L to null), Dispatchers.IO) }
        assertEquals(mapOf(1L to (1920 to 1080), 2L to (1080 to 1920), 3L to (1920 to 1080), 4L to null), got)
        assertEquals("files read on the main thread", listOf(false, false), onMain)
    }
}
