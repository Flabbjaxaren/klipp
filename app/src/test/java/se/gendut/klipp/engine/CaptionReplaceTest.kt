package se.gendut.klipp.engine

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Auto captions go into the caption track chosen by id, in place, or into a new one – never into one found by its name. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CaptionReplaceTest {
    private fun cap(id: Long, text: String, track: Long = 4) = CaptionSnap(id, 0.0, 1.0, text, track)
    private fun q(tracks: List<CaptionTrackSnap>, shown: List<CaptionSnap> = emptyList(), hidden: List<CaptionSnap> = emptyList()) =
        SequenceSnap(1920, 1080, 9.0, emptyList(), emptyList(), captions = shown, captionTracks = tracks, hiddenCaptions = hidden)
    private fun track(id: Long, enabled: Boolean = true, locked: Boolean = false) = CaptionTrackSnap(id, "Auto captions", enabled, 1, locked = locked)

    @Test fun theChosenTrackIsReplacedInOneStepWithoutTouchingItsSettings() {
        val ran = ArrayList<Pair<String, JSONObject>>()
        val made = runBlocking { CaptionReplace.run(4, "/x.srt", "Auto captions") { id, p -> ran += id to p; JSONObject().put("track", 4) } }
        assertEquals(4L, made)
        // (no delete, style or name step: the engine keeps all that)
        assertEquals(listOf("captions.import"), ran.map { it.first })
        assertEquals(4L, ran[0].second.getLong("target"))
        assertEquals("/x.srt", ran[0].second.getString("path"))
        assertFalse("the track keeps its name", ran[0].second.has("name"))
    }

    @Test fun withoutATargetANewTrackIsMade() {
        val ran = ArrayList<Pair<String, JSONObject>>()
        val made = runBlocking { CaptionReplace.run(null, "/x.srt", "Auto captions") { id, p -> ran += id to p; JSONObject().put("track", 9) } }
        assertEquals(9L, made)
        assertEquals(listOf("captions.import"), ran.map { it.first })
        assertFalse(ran[0].second.has("target"))
        assertEquals("Auto captions", ran[0].second.getString("name"))
    }

    @Test fun anotherTrackThanTheChosenOneIsAnError() {
        for (answer in listOf(JSONObject().put("track", 9), JSONObject()))
            assertTrue(runCatching { runBlocking { CaptionReplace.run(4, "/x.srt", "Auto captions") { _, _ -> answer } } }.isFailure)
    }

    @Test fun aFailedImportRunsNothingMore() {
        val ran = ArrayList<String>()
        assertTrue(runCatching { runBlocking { CaptionReplace.run(4, "/x.srt", "Auto captions") { id, _ -> ran += id; error("not a captions file") } } }.isFailure)
        assertEquals(listOf("captions.import"), ran)
    }

    @Test fun onlyTheChosenTrackAsItWasMayBeReplaced() {
        val asked = q(listOf(track(4), track(5)), listOf(cap(1, "a"), cap(2, "b"), cap(3, "c", 5)))
        val target = CaptionReplace.asConfirmed(asked, 4)!!
        assertEquals(mapOf(1L to "a", 2L to "b"), target.lines.mapValues { it.value.text })
        assertTrue(CaptionReplace.ready(asked, target))
        assertTrue("another track's line", CaptionReplace.ready(q(listOf(track(4), track(5)), listOf(cap(1, "a"), cap(2, "b"), cap(3, "ändrad", 5))), target))
        assertFalse("a new line", CaptionReplace.ready(q(listOf(track(4)), listOf(cap(1, "a"), cap(2, "b"), cap(9, "min"))), target))
        assertFalse("a changed line", CaptionReplace.ready(q(listOf(track(4)), listOf(cap(1, "ändrad"), cap(2, "b"))), target))
        assertFalse("locked meanwhile", CaptionReplace.ready(q(listOf(track(4, locked = true)), listOf(cap(1, "a"), cap(2, "b"))), target))
        assertFalse("deleted, one with the same name left", CaptionReplace.ready(q(listOf(track(5))), target))
        assertFalse("no sequence", CaptionReplace.ready(null, target))
        assertNull(CaptionReplace.asConfirmed(asked, 6))
    }

    @Test fun writingOnTheTargetProtectsItEvenBeforeAutosave() {
        val target = CaptionReplace.asConfirmed(q(listOf(track(4), track(5)), listOf(cap(1, "a"), cap(2, "b", 5))), 4)!!
        assertTrue(CaptionReplace.busy(target, 1, null, null))
        assertTrue(CaptionReplace.busy(target, null, 4, null))
        assertTrue(CaptionReplace.busy(target, null, null, 1))
        assertFalse(CaptionReplace.busy(target, 2, 5, 2))
        assertFalse(CaptionReplace.busy(target, null, null, null))
    }

    @Test fun aHiddenTrackIsGuardedByItsHiddenLines() {
        val target = CaptionReplace.asConfirmed(q(listOf(track(4, enabled = false)), hidden = listOf(cap(1, "a"))), 4)!!
        assertEquals(mapOf(1L to "a"), target.lines.mapValues { it.value.text })
        assertFalse(CaptionReplace.ready(q(listOf(track(4, enabled = false)), hidden = listOf(cap(1, "ändrad"))), target))
        // (shown meanwhile: the same lines)
        assertTrue(CaptionReplace.ready(q(listOf(track(4)), listOf(cap(1, "a"))), target))
    }

    @Test fun aNewEmptyTrackCanBeFilledUnlessWrittenOnMeanwhile() {
        val target = CaptionReplace.asConfirmed(q(listOf(track(4))), 4)
        assertNotNull(target)
        assertTrue(CaptionReplace.ready(q(listOf(track(4))), target!!))
        assertFalse(CaptionReplace.ready(q(listOf(track(4)), listOf(cap(1, "min"))), target))
    }
}
