package se.gendut.klipp

import android.net.Uri
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * A caption file (SRT) imported into a project that has no sequence yet: one is made for the captions first. When the
 * engine couldn't read the file, that sequence stayed – an empty project got an empty sequence (in the provisional
 * format) and an undo step for it, from an import that took nothing in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class CaptionImportEmptyProjectTest {
    @get:Rule val film = ProjectCoverageFixture()

    private fun srt(text: String): Uri {
        val f = File(film.context.cacheDir, "in-${System.nanoTime()}.srt")
        f.writeText(text)
        return Uri.fromFile(f)
    }

    @Test fun aBrokenSrtInAnEmptyProjectLeavesNoSequenceBehind() {
        film.run { newProject() }
        assertNull("the project starts without a sequence", film.controller.snapshot.sequence)
        val steps = film.controller.snapshot.undoIds
        film.engine.refuse("captions.import", "unreadable captions")
        film.messages.clear()
        film.run { importCaptionsFrom(srt("not a caption file")) }
        film.call { refresh(force = true) }
        assertEquals("no step is left in the engine", emptyList<String>(), film.engine.labels)
        assertNull("no provisional format remains", film.controller.projectSession.openFormat)
        assertNull("no sequence is left from an import that failed", film.controller.snapshot.sequence)
        assertEquals("no undo step is left", steps, film.controller.snapshot.undoIds)
        assertEquals(false, film.controller.snapshot.canRedo)
        assertEquals(film.messages.toString(), 1, film.messages.size)
        assertTrue(film.messages.single(), film.messages.single().contains("unreadable captions"))
    }

    @Test fun aReadableSrtInAnEmptyProjectKeepsItsSequence() {
        film.run { newProject() }
        film.engine.answer("captions.import") { JSONObject().put("captions", 1) }
        film.run { importCaptionsFrom(srt("1\n00:00:00,000 --> 00:00:01,000\nHej\n")) }
        assertNotNull("the sequence made for the captions stays", film.controller.snapshot.sequence)
    }

    @Test fun aBrokenSrtInAProjectWithASequenceKeepsThatSequence() {
        film.openFilm()
        val before = film.seq
        val steps = film.controller.snapshot.undoIds
        film.engine.refuse("captions.import", "unreadable captions")
        film.run { importCaptionsFrom(srt("not a caption file")) }
        film.call { refresh(force = true) }
        assertEquals("nothing else is undone", before, film.seq)
        assertEquals(steps, film.controller.snapshot.undoIds)
    }

    @Test fun oneFailedHistoryReadStillAllowsImportInAnEmptyProject() {
        film.run { newProject() }
        film.engine.answer("captions.import") { JSONObject().put("captions", 1) }
        film.engine.snapshotFailures = 1
        film.run { importCaptionsFrom(srt("1\n00:00:00,000 --> 00:00:01,000\nHej\n")) }
        assertNotNull(film.controller.snapshot.sequence)
        assertEquals(1, film.engine.calls("captions.import").size)
    }

    @Test fun unreadableHistoryStopsImportBeforeProvisionalFormat() {
        film.run { newProject() }
        film.engine.snapshotFailures = 2
        film.run { importCaptionsFrom(srt("1\n00:00:00,000 --> 00:00:01,000\nHej\n")) }
        assertEquals(0, film.engine.snapshotFailures)
        assertNull(film.controller.snapshot.sequence)
        assertNull(film.controller.projectSession.openFormat)
        assertTrue(film.engine.calls("captions.import").isEmpty())
    }
}
