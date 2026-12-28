package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc

/** A layer's player is given all of its segments' files or none: an item without an address crashed the app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LayerFilesTest {
    private val a = Uri.parse("file:///a.mp4")
    private val b = Uri.parse("file:///b.mp4")
    private val segs = listOf(
        Seg(0.0, 1.0, SegSrc.Media(1, 0.0, 1.0), null),
        Seg(1.0, 1.0, SegSrc.Still(2, 0.5), null),
        Seg(2.0, 1.0, SegSrc.Media(1, 3.0, 1.0), null),
    )

    private fun files(uris: Map<Long, Uri>, open: String = "old") = LayerFiles.of(segs, "old", open, uris::get)

    @Test fun everySegmentGetsItsFileInOrder() = assertEquals(listOf(a, b, a), files(mapOf(1L to a, 2L to b)))

    @Test fun oneMissingFileHoldsTheWholeListBack() {
        assertNull(files(mapOf(1L to a)))
        assertNull(files(mapOf(2L to b)))
        assertNull("all addresses cleared by a project switch", files(emptyMap()))
    }

    @Test fun theNextProjectsFilesAreNotTakenForTheOldSegments() {
        val uris = mapOf(1L to a, 2L to b)
        assertNull(files(uris, open = "new"))
        assertEquals("the switch failed: the old project is open again", listOf(a, b, a), files(uris))
    }

    @Test fun aLayerWithoutSegmentsNeedsNoFiles() = assertEquals(emptyList<Uri>(), LayerFiles.of(emptyList(), "old", "old") { null })
}
