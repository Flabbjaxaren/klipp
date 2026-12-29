package se.gendut.klipp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A clip on its way out when the project is changed: it goes from its own project, never from the next one (their clips have the same numbers). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class RemovalAcrossProjectsTest {
    @get:Rule val fx = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk

    @Before fun setUp() { desk = K75ControllerDesk(fx) }
    @After fun tearDown() = desk.close()

    /** What a timeline shown now would do with the clips it finds on their way out. */
    private fun timelineShown() = fx.run { fx.state.removing.toList().forEach { fx.state.finishRemove(it) } }

    @Test fun theClipGoesFromTheProjectItWasDeletedIn() {
        desk.openFilm()
        fx.write("two", "Andra")
        fx.state.requestRemove(100, ripple = false)
        fx.run { openProject("two") }
        timelineShown()
        assertEquals("two", fx.controller.currentId)
        assertTrue("the next project keeps its clip", fx.has(100))
        assertNull("deleted before the film was saved", fx.savedStart("film", 100))
    }

    @Test fun aGroupGoesFromItsOwnProjectToo() {
        desk.openFilm()
        fx.write("two", "Andra")
        val ids = fx.state.clips.take(2).map { it.id }
        fx.state.lassoSelect(ids.toSet())
        assertTrue(fx.state.removeMarked(ripple = false))
        fx.run { openProject("two") }
        timelineShown()
        for (id in ids) {
            assertTrue("$id", fx.has(id))
            assertNull("$id", fx.savedStart("film", id))
        }
    }

    @Test fun aNewProjectStartsWithNothingOnItsWayOut() {
        desk.openFilm()
        fx.state.requestRemove(100, ripple = false)
        fx.run { newProject("Ny") }
        assertTrue(fx.state.removing.isEmpty())
        assertNull(fx.savedStart("film", 100))
    }

    @Test fun aDeleteThatWasUndoneStaysUndone() {
        desk.openFilm()
        fx.write("two", "Andra")
        fx.state.requestRemove(100, ripple = false)
        assertTrue(fx.state.undo())
        fx.run { openProject("two") }
        assertNotNull(fx.savedStart("film", 100))
    }
}
