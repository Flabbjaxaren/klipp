package se.gendut.klipp.engine.mix

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Snapshot

/**
 * F68 step 6: what the preview plays when its order can't be had. A project the core can't play is a decision made
 * before (the old path, said); a planning that fails is a failure – said, no sound, never the old path instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContinuousPreviewTest {
    private val s = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))
    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }

    private fun settled(p: ContinuousPreview): ContinuousExport.Mix? {
        val end = System.currentTimeMillis() + 5000
        var m = p.update(s, uriOf, "p#1", 1f)
        while (p.state == "preparing") { check(System.currentTimeMillis() < end) { "never planned" }; Thread.sleep(5); m = p.update(s, uriOf, "p#1", 1f) }
        return m
    }

    private fun preview(planner: (Snapshot, (Long) -> Uri?, Float, android.content.Context) -> ContinuousOrder) =
        ContinuousPreview(ApplicationProvider.getApplicationContext(), { true }, planner)

    @Test fun aPlanningThatFailsIsAFailureNotTheOldPath() {
        val p = preview { _, _, _, _ -> throw IllegalStateException("a bug") }
        try {
            val m = settled(p)
            assertTrue("state: ${p.state}", p.state.startsWith("failed: IllegalStateException: a bug"))
            assertTrue("no sound, not the old path (null would play the old pieces)", m != null && m.uri == null)
        } finally { p.release() }
    }

    @Test fun aProjectTheCoreCantPlayIsTheOldPathSaid() {
        val p = preview { _, _, _, _ -> ContinuousOrder.Unsupported("denoise as a track insert") }
        try {
            assertNull("the old path", settled(p))
            assertEquals("old path: denoise as a track insert", p.state)
        } finally { p.release() }
    }

    @Test fun aReversedFileBeingMadeIsTheOldPathUntilReady() {
        val p = preview { _, _, _, _ -> throw PreparedSoundMissing("clip 14: its reversed sound isn't ready") }
        try {
            assertNull(settled(p))
            assertTrue(p.state, p.state.startsWith("old path: clip 14") && p.state.endsWith("(yet)"))
        } finally { p.release() }
    }
}
