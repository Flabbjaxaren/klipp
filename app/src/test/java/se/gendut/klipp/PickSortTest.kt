package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class PickSortTest {
    private fun v(name: String, time: Long, ms: Long, bytes: Long) =
        VideoLibrary.Video(Uri.parse("content://media/$name"), name, ms, 1920, 1080, time, "Camera", bytes = bytes)

    @Test fun eachSortOrdersTheCards() {
        val l = listOf(v("b.mp4", 2, 30_000, 500), v("A.mp4", 3, 10_000, 900), v("c.mp4", 1, 60_000, 100))
        fun names(s: PickSort) = s.apply(l).map { it.name }
        assertEquals(listOf("A.mp4", "b.mp4", "c.mp4"), names(PickSort.NEWEST))
        assertEquals(listOf("c.mp4", "b.mp4", "A.mp4"), names(PickSort.OLDEST))
        assertEquals(listOf("A.mp4", "b.mp4", "c.mp4"), names(PickSort.NAME))
        assertEquals(listOf("c.mp4", "b.mp4", "A.mp4"), names(PickSort.LONGEST))
        assertEquals(listOf("A.mp4", "b.mp4", "c.mp4"), names(PickSort.LARGEST))
    }
}
