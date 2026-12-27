package se.gendut.klipp

import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.TransitionSnap
import java.time.Duration

/** The monitor's own decisions, without a composition: sizes, places, which files are scrubbed, when a stand-in leaves. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class K75RealDecisionsTest {
    private fun clip(id: Long, item: Long, start: Double, length: Double, enabled: Boolean = true) =
        ClipSnap(id, item, "c$id", start, length, 1.0, 1.0, null, enabled = enabled)
    private fun track(id: Long, vararg clips: ClipSnap, enabled: Boolean = true, transitions: List<TransitionSnap> = emptyList()) =
        TrackSnap(id, "V$id", false, false, clips.toList(), enabled = enabled, transitions = transitions)
    private fun sequence(vararg video: TrackSnap) = SequenceSnap(1280, 720, 5.0, video.toList(), emptyList())
    private fun film(vararg video: TrackSnap) = Snapshot(0.0, 25.0, false, false, emptyList(), sequence(*video))
    private val uris: (Long) -> Uri? = { if (it == 9L) null else Uri.parse("file:///k75/$it.mp4") }
    private fun files(s: Snapshot, uriOf: (Long) -> Uri? = uris) = scrubFiles(s, uriOf) { null }.map { it.lastPathSegment }

    // ---------------------------------------------------------------- text and the source monitor

    @Test fun lengthsAreSaidInMinutesAndUnderASecondInTenths() {
        assertEquals("0:00", durText(0.0))
        assertEquals("%.1f s".format(0.4), durText(0.4))
        assertEquals("0:01", durText(1.0))
        assertEquals("1:05", durText(65.9))
        assertEquals("61:01", durText(3661.0))
    }

    @Test fun theSourceStartsOverAtItsInPointUnlessNothingIsLeftAfterIt() {
        assertEquals(3.0, sourceRestart(3.0, 10.0, 0.04), 0.0)
        assertEquals(0.0, sourceRestart(null, 10.0, 0.04), 0.0)
        assertEquals("the in point on the last frame", 0.0, sourceRestart(9.98, 10.0, 0.04), 0.0)
        assertEquals("an in point before the file", 0.0, sourceRestart(-1.0, 10.0, 0.04), 0.0)
    }

    @Test fun anUnknownPictureSizeIsTakenAsWidescreen() {
        assertEquals(9f / 16f, sourceAspect(1080, 1920), 1e-6f)
        assertEquals(16f / 9f, sourceAspect(0, 1080), 1e-6f)
        assertEquals(16f / 9f, sourceAspect(1920, 0), 1e-6f)
    }

    @Test fun thePickerAsksForVideoPicturesSoundAndUntypedFiles() {
        assertEquals(listOf("video/*", "image/*", "audio/*", "application/octet-stream"), videoRequest().toList())
    }

    // ---------------------------------------------------------------- the monitor's surface

    @Test fun theLoopTurnsHalfAFrameBeforeTheNextClip() {
        assertEquals(Long.MAX_VALUE, monitorLoopBoundary(null, 25.0))
        assertEquals(1_980_000L, monitorLoopBoundary(2.0, 25.0))
        // an end that isn't on the grid goes by its nearest slot
        assertEquals(monitorLoopBoundary(2.0, 25.0), monitorLoopBoundary(2.01, 25.0))
    }

    // ---------------------------------------------------------------- blend modes and stand-ins

    @Test fun onlyABlendModeOrAClipKeptApartNeedsATexture() {
        val screen = mapOf(1L to ClipGrade(layer = LayerFx(blend = BlendMode.SCREEN)))
        assertTrue(usesBlendModes(screen))
        assertFalse(usesBlendModes(mapOf(1L to ClipGrade(), 2L to ClipGrade(layer = LayerFx()))))
        assertTrue(blendTexture(emptyMap(), setOf(1L)))
        assertTrue(blendTexture(screen, emptySet()))
        assertFalse(blendTexture(emptyMap(), emptySet()))
    }

    @Test fun onePictureIsWholeButTwoLayersAreNot() {
        val base = track(1, clip(1, 1, 0.0, 5.0))
        assertFalse(aloneInPicture(null, 1.0))
        assertTrue(aloneInPicture(sequence(base), 1.0))
        val stacked = sequence(base, track(2, clip(2, 2, 1.0, 1.0)))
        assertTrue(aloneInPicture(stacked, 0.5))
        assertFalse(aloneInPicture(stacked, 1.0))
        assertTrue("the upper clip's end is not in it", aloneInPicture(stacked, 2.0))
        assertTrue("a hidden track", aloneInPicture(sequence(base, track(2, clip(2, 2, 1.0, 1.0), enabled = false)), 1.5))
        assertTrue("a disabled clip", aloneInPicture(sequence(base, track(2, clip(2, 2, 1.0, 1.0, enabled = false))), 1.5))
    }

    @Test fun aStandInLeavesALittleAfterTheFirstMoveAndNeverComesBack() {
        val leave = LeaveTime()
        assertFalse(leave.reached(false, 10_000))
        assertFalse(leave.reached(true, 10_000))
        assertFalse(leave.reached(true, 10_299))
        assertTrue("counted from the first move", leave.reached(true, 10_300))
        assertTrue("also when the playhead is back", leave.reached(false, 10_400))
    }

    @Test fun aStandingPictureIsOldOncePlayingScrubbingOrElsewhere() {
        val moves = listOf<(EditorState) -> Unit>({ it.playing = true }, { it.scrubbing = true }, { it.playhead = 3f })
        for (move in moves) {
            val state = EditorState(emptyList()).apply { playhead = 1f }
            val picture = StandingPicture(ImageBitmap(2, 2), state.monitorTime())
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
            assertFalse("it stands as long as nothing moves", picture.outdated(state))
            move(state)
            assertFalse(picture.outdated(state))
            ShadowSystemClock.advanceBy(Duration.ofMillis(300))
            assertTrue(picture.outdated(state))
        }
    }

    @Test fun withoutASurfaceThereIsNoStandIn() = runBlocking {
        val cover = SurfaceCover()
        val one = sequence(track(1, clip(1, 1, 0.0, 5.0)))
        val two = sequence(track(1, clip(1, 1, 0.0, 5.0)), track(2, clip(2, 2, 0.0, 5.0)))
        for (q in listOf(one, two)) {
            cover.image = StandingPicture(ImageBitmap(2, 2), 1.0)
            cover.standing = StandingPicture(ImageBitmap(2, 2), 1.0)
            cover.handOver(q, 1.0)
            assertNull("the old one is let go", cover.image)
            assertNull("nothing to stand in", cover.standing)
            assertFalse(cover.taking)
        }
        assertNull(cover.grab(texture = true))
        assertNull(cover.take(texture = false, at = 1.0))
    }

    // ---------------------------------------------------------------- the files a scrub reads

    @Test fun aScrubReadsEachSeenFileOnce() {
        val s = film(track(1, clip(1, 1, 0.0, 2.0), clip(2, 2, 2.0, 2.0), clip(3, 1, 4.0, 1.0)))
        assertEquals(setOf("1.mp4", "2.mp4"), files(s).toSet())
        assertEquals(2, files(s).size)
        assertEquals("two items of one file", 1, files(s) { Uri.parse("file:///k75/same.mp4") }.size)
    }

    @Test fun hiddenDisabledAndMissingFilesAreNotScrubbed() {
        val s = film(
            track(1, clip(1, 1, 0.0, 2.0), clip(2, 2, 2.0, 1.0, enabled = false), clip(3, 9, 3.0, 2.0)),
            track(2, clip(4, 4, 0.0, 2.0), enabled = false),
        )
        assertEquals(listOf("1.mp4"), files(s))
        assertTrue(files(s) { null }.isEmpty())
        assertTrue(files(Snapshot.EMPTY).isEmpty())
    }

    @Test fun bothClipsOfATransitionAreScrubbed() {
        val s = film(track(1, clip(1, 1, 0.0, 2.0), clip(2, 2, 2.0, 3.0),
            transitions = listOf(TransitionSnap(7, "cross_dissolve", 1.5, 1.0, 1, 2))))
        assertEquals(setOf("1.mp4", "2.mp4"), files(s).toSet())
    }
}
