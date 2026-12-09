package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.HoldVideos
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The freeze frame video's size: the preview's, never above the image's; at full resolution (0) the image's own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HoldVideosTest {
    @Test fun aFullResolutionPreviewUsesTheImagesSize() {
        assertEquals(1080, HoldVideos.shortFor(1080, 2160))
        assertEquals(720, HoldVideos.shortFor(1080, 720))
        assertEquals(2160, HoldVideos.shortFor(0, 2160))
        assertEquals(1080, HoldVideos.shortFor(0, null))
        assertEquals(1080, HoldVideos.shortFor(1080, null))
    }

    /**
     * A freeze frame's frame (A15-F23) has the size the preview's image decoder reads its picture at – the largest power
     * of two that keeps the preview's short side – so the preview's downscale after it is the image's.
     */
    @Test fun aFreezeFramesFrameIsThePictureAsThePreviewReadsIt() {
        assertEquals(2, se.gendut.klipp.engine.HoldFrames.factorFor(2160, 1080))
        assertEquals(1080, se.gendut.klipp.engine.HoldFrames.shortAt(2160, 2))
        assertEquals(2, se.gendut.klipp.engine.HoldFrames.factorFor(2160, 720))
        assertEquals(1, se.gendut.klipp.engine.HoldFrames.factorFor(2160, 0))
        assertEquals(1, se.gendut.klipp.engine.HoldFrames.factorFor(720, 1080))
        assertEquals(541, se.gendut.klipp.engine.HoldFrames.shortAt(1081, 2))
        for ((short, preview) in listOf(2160 to 1080, 2160 to 720, 1080 to 1440, 3000 to 720)) {
            assertEquals(se.gendut.klipp.engine.HoldBitmaps.factorFor(short * 2, short, preview), se.gendut.klipp.engine.HoldFrames.factorFor(short, preview))
        }
    }
}

/** A node's film turned off keeps its settings, and they come back with it (found on the phone: on gave the default film). */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class FilmOffTest {
    @org.junit.Test fun offKeepsTheFilmAndItSurvivesSaving() {
        val f = se.gendut.klipp.engine.Film(film = "kodak_vision3_500t", print = "kodak_2383")
        val off = se.gendut.klipp.engine.GradeNode(id = 1).copy(film = null, filmOff = f)
        val back = se.gendut.klipp.engine.GradeNode.fromJson(off.toJson())
        org.junit.Assert.assertNull(back.film)
        org.junit.Assert.assertEquals("kodak_vision3_500t", back.filmOff?.film)
        org.junit.Assert.assertTrue("off is neutral", back.isNeutral)
    }
}
