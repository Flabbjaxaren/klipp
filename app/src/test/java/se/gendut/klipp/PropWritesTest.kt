package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.PropWrites

/** F29: a gesture in the viewer writes only what it changes (and the controller makes that one undo step). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PropWritesTest {
    private val c = ClipSnap(1, 1, "c", 0.0, 5.0, 0.0, 1.0, null, x = 960.0, y = 540.0, scale = 120.0, rotation = 0.0)

    private fun params(x: Float?, y: Float?, scale: Float?, rotation: Float?) =
        PropWrites.of(c, 1920, 1080, x, y, scale, rotation, null, null).map { it.param }

    @Test fun aMoveWritesThePositionOnly() {
        // the viewer sends all four; scale and rotation unchanged
        assertEquals(listOf("position"), params(1000f, 540f, 120f, 0f))
    }

    @Test fun aMoveAndAScaleWriteTwo() {
        assertEquals(listOf("position", "scale"), params(1000f, 540f, 150f, 0f))
    }

    @Test fun nothingChangedWritesNothing() {
        assertEquals(emptyList<String>(), params(960f, 540f, 120f, 0f))
    }
}

/** F37: a title's (and a caption's) typing session saves replace their own step while it is the latest. */
class TypingStepsTest {
    private val s = Any()

    @Test fun theSameSessionReplacesItsOwnLatestStep() {
        val last = Triple(s, 7L, 41L)
        assertEquals(true, se.gendut.klipp.engine.TypingSteps.replaces(last, s, 7L, 41L))
        // another session, another clip, a step done in between, or no session: a step of its own
        assertEquals(false, se.gendut.klipp.engine.TypingSteps.replaces(last, Any(), 7L, 41L))
        assertEquals(false, se.gendut.klipp.engine.TypingSteps.replaces(last, s, 8L, 41L))
        assertEquals(false, se.gendut.klipp.engine.TypingSteps.replaces(last, s, 7L, 42L))
        assertEquals(false, se.gendut.klipp.engine.TypingSteps.replaces(last, null, 7L, 41L))
        assertEquals(false, se.gendut.klipp.engine.TypingSteps.replaces(null, s, 7L, 41L))
    }
}
