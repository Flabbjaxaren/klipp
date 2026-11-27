package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.MediaKindFilter
import se.gendut.klipp.engine.Stills

/** The media panel's kinds, list order and file sizes, and which files are pictures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaListTest {
    private fun m(id: Long, name: String, kind: String, dur: Double = 0.0, w: Int = 0, h: Int = 0, size: Long? = null, video: Boolean = kind != "audio") =
        MediaInfo(id, name, null, dur, video, kind != "still", w, h, 25.0, null, null, kind = kind, fileSize = size)

    private val clip = m(1, "b_clip.mp4", "movie", 12.0, 3840, 2160, 400_000_000)
    private val photo = m(2, "a_photo.heic", "still", 0.0, 4096, 3072, 3_000_000)
    private val song = m(3, "c_song.m4a", "audio", 180.0, size = 6_000_000)

    @Test fun eachFileHasItsKind() {
        assertEquals(MediaKindFilter.VIDEO, clip.panelKind)
        assertEquals(MediaKindFilter.IMAGES, photo.panelKind)
        assertEquals(MediaKindFilter.AUDIO, song.panelKind)
        assertTrue(photo.still)
        assertFalse(clip.still)
    }

    @Test fun theListSortsByAColumnBothWays() {
        val all = listOf(clip, photo, song)
        assertEquals(listOf(2L, 1L, 3L), sortMedia(all, MediaSort(MediaColumn.NAME, true)) { 0 }.map { it.id })
        // a picture has no length: first going up
        assertEquals(listOf(2L, 1L, 3L), sortMedia(all, MediaSort(MediaColumn.LENGTH, true)) { 0 }.map { it.id })
        assertEquals(listOf(1L, 3L, 2L), sortMedia(all, MediaSort(MediaColumn.FILE, false)) { 0 }.map { it.id })
        assertEquals(listOf(3L, 2L, 1L), sortMedia(all, MediaSort(MediaColumn.USED, true)) { if (it == 1L) 2 else if (it == 2L) 1 else 0 }.map { it.id })
    }

    @Test fun fileSizesReadAsPeopleSayThem() {
        assertEquals("–", fileSizeText(null))
        assertEquals("820 kB", fileSizeText(820_000))
        assertEquals("%.1f MB".format(12.4), fileSizeText(12_400_000))
        assertEquals("%.1f GB".format(1.3), fileSizeText(1_300_000_000))
    }

    @Test fun picturesAreKnownByTheirNames() {
        for (n in listOf("IMG_1.HEIC", "a.jpg", "b.JPEG", "logo.png", "x.webp")) assertTrue(n, Stills.isImageName(n))
        for (n in listOf("clip.mp4", "song.m4a", "raw.dng", "noext")) assertFalse(n, Stills.isImageName(n))
        assertTrue(Stills.isStillFile(android.net.Uri.parse("file:///data/media/p1/abc.jpg")))
        assertFalse(Stills.isStillFile(android.net.Uri.parse("content://media/external/images/1.jpg")))
    }
}
