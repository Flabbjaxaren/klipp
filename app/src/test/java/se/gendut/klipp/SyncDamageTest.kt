package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SyncDamage

/** Syncing by sound never covers a clip in silence (the trial's film editor: two parts of one take on V1). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncDamageTest {
    private fun snap(change: (JSONArray) -> Unit = {}): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        change(o.getJSONObject("sequence").getJSONArray("video").getJSONObject(0).getJSONArray("clips"))
        return Snapshot.parse(o)
    }

    @Test fun aClipThatIsGoneOrCutShortIsNamed() {
        val before = snap(); val name = before.sequence!!.video[0].clips[0].name
        fun hit(change: (JSONArray) -> Unit) = SyncDamage.first(before.sequence, snap(change).sequence, 25.0)
        assertNull(hit {})
        assertEquals(name, hit { it.remove(0) })
        assertEquals(name, hit { val c = it.getJSONObject(0); c.put("duration", c.getDouble("duration") - 0.5) })
        assertNull("moved is fine", hit { val c = it.getJSONObject(0); c.put("start", c.getDouble("start") + 20) })
        assertNull("a frame, on the grid", hit { val c = it.getJSONObject(0); c.put("duration", c.getDouble("duration") - 0.04) })
    }
}
