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

    @Test fun displaySizeSwapsOnlyForQuarterTurns() {
        assertEquals(listOf(-90, 90, 270), listOf(-90, 0, 90, 180, 270, 360).filter(VideoLibrary::swapsAxes))
    }

    @Test fun missingMediaRequestsOnlyItsOwnCollections() {
        val uris = listOf("content://media/external/images/media/7", "content://media/1A2B-33/audio/media/9",
            "content://other/external/video/media/12", "content://media/picker/0/file", "file:///video/example")
        val kinds = uris.mapNotNull { VideoLibrary.collection(Uri.parse(it)) }.toSet()
        assertEquals(setOf(VideoLibrary.Kind.IMAGES, VideoLibrary.Kind.AUDIO), kinds)
        val permissions = VideoLibrary.permissionsFor(kinds)
        assertEquals(setOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
            "android.permission.READ_MEDIA_AUDIO"), permissions.toSet())
        assertEquals(3, permissions.size)
        assertEquals(VideoLibrary.Kind.VIDEO, VideoLibrary.collection(Uri.parse("content://media/external/video/media/1")))
    }

    @Test @Config(sdk = [29]) fun oldStoragePermissionIsRequestedOnlyOnce() {
        assertEquals(listOf("android.permission.READ_EXTERNAL_STORAGE"),
            VideoLibrary.permissionsFor(VideoLibrary.Kind.values().toSet()).toList())
    }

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
