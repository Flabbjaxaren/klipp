package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.soundExportSnapshot
import se.gendut.klipp.engine.thumbnailClip

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectContentTest {
    private val camera = ClipSnap(1, 1, "film", 0.0, 60.0, 0.0, 1.0, null)
    private val picture = TrackSnap(1, "V1", false, false, listOf(camera))
    private val music = TrackSnap(2, "A1", false, false, listOf(camera.copy(id = 2, item = 2, duration = 4.0)))
    private val q = SequenceSnap(1920, 1080, 60.0, listOf(picture), listOf(music))

    @Test fun soundCopiesOnlyTheTracksThatPlay() {
        fun export(vararg audio: TrackSnap, master: Float = 1f): SequenceSnap {
            val s = Snapshot(0.0, 25.0, false, false, emptyList(), q.copy(audio = audio.toList()))
            return soundExportSnapshot(s, master).sequence!!
        }
        val original = picture.copy(id = 3, name = "A2")
        val sound = export(original.copy(muted = true), music)
        assertEquals(q.copy(video = emptyList()), sound)
        assertEquals(listOf(2L), export(original, music.copy(solo = true)).audio.map { it.id })
        assertEquals(0, export(original, music, master = 0f).audio.size)
    }

    @Test fun noThumbnailAfterTheLastPictureIsGone() {
        val title = camera.copy(text = TextSnap("a", 72.0, null, null))
        assertNull(q.copy(video = emptyList()).thumbnailClip())
        assertNull(q.copy(video = listOf(picture.copy(enabled = false))).thumbnailClip())
        assertNull(q.copy(video = listOf(picture.copy(clips = listOf(title, camera.copy(enabled = false))))).thumbnailClip())
        assertEquals(camera, q.copy(video = listOf(picture.copy(clips = listOf(title)), picture)).thumbnailClip())
    }
}
