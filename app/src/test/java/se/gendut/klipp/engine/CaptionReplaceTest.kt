package se.gendut.klipp.engine

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The alpha.15 review's F25: replacing the auto captions deleted the old ones before the new ones were imported – an
 * import that failed left neither (an undo group doesn't roll back). The new ones go in first; the old go after.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CaptionReplaceTest {
    private val prev = listOf(CaptionTrackSnap(4, "Auto captions", true, 2, listOf(40L, 41L)))

    @Test fun aFailedImportLeavesTheOldCaptions() {
        val ran = ArrayList<String>()
        val failed = runCatching {
            kotlinx.coroutines.runBlocking { CaptionReplace.run(prev, "/x.srt", "Auto captions") { id, _ -> ran += id; if (id == "captions.import") error("not a captions file") else JSONObject() } }
        }
        assertTrue(failed.isFailure)
        assertEquals("nothing deleted", listOf("captions.import"), ran)
    }

    @Test fun theNewTrackGetsTheOldOnesLookThenTheOldGoes() {
        val ran = ArrayList<String>()
        kotlinx.coroutines.runBlocking { CaptionReplace.run(prev, "/x.srt", "Auto captions") { id, _ -> ran += id; if (id == "captions.import") JSONObject().put("track", 9) else JSONObject() } }
        assertEquals(listOf("captions.import", "captions.setStyle", "captions.setTrack", "captions.delete", "captions.deleteTrack"), ran)
    }
}
