package se.gendut.klipp.engine

import android.media.MediaFormat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EncoderTuningTest {
    private val st = ExportSettings()

    private fun format() = MediaFormat.createVideoFormat("video/avc", 1280, 720)

    private fun withKeys(keys: JSONObject?, block: () -> Unit) {
        val old = EncoderTuning.testKeys
        try {
            EncoderTuning.testKeys = keys
            block()
        } finally {
            EncoderTuning.testKeys = old
        }
    }

    private fun apply(f: MediaFormat) = EncoderTuning.apply("enc", f, st)

    @Test fun intKeyIsSet() {
        val f = format()
        withKeys(JSONObject("""{"bitrate":5000000}""")) { apply(f) }
        assertEquals(5_000_000, f.getInteger("bitrate"))
    }

    @Test fun longOutsideIntIsSetAsLong() {
        val keys = JSONObject("""{"big":3000000000}""")
        assertTrue(keys.get("big") is Long)
        keys.put("small", 7L)
        val f = format()
        withKeys(keys) { apply(f) }
        assertEquals(3_000_000_000L, f.getLong("big"))
        assertEquals(7L, f.getLong("small"))
    }

    @Test fun decimalIsSetAsFloat() {
        val keys = JSONObject("""{"a":1.5,"b":0.1}""")
        assertTrue(keys.get("a") is Double)
        val f = format()
        withKeys(keys) { apply(f) }
        assertEquals(1.5f, f.getFloat("a"), 0f)
        assertEquals(0.1f, f.getFloat("b"), 0f)
    }

    @Test fun stringIsSet() {
        val f = format()
        withKeys(JSONObject().put("name", "hello")) { apply(f) }
        assertEquals("hello", f.getString("name"))
    }

    @Test fun rejectedTypesDoNotOverwriteOrAdd() {
        val f = format()
        f.setInteger("a", 1)
        f.setString("b", "x")
        f.setInteger("c", 2)
        f.setInteger("d", 3)
        val keys = JSONObject()
            .put("a", true)
            .put("b", JSONArray().put(1))
            .put("c", JSONObject().put("x", 1))
            .put("d", JSONObject.NULL)
            .put("e", false)
            .put("ok", 9)
        withKeys(keys) { apply(f) }
        assertEquals(1, f.getInteger("a"))
        assertEquals("x", f.getString("b"))
        assertEquals(2, f.getInteger("c"))
        assertEquals(3, f.getInteger("d"))
        assertFalse(f.containsKey("e"))
        assertEquals(9, f.getInteger("ok"))
    }

    @Test fun nullTestKeysLeavesFormatUntouched() {
        val f = format()
        f.setInteger("keep", 4)
        val before = f.toString()
        withKeys(null) { apply(f) }
        assertEquals(before, f.toString())
        assertEquals(4, f.getInteger("keep"))
    }

    @Test fun clearingBetweenTwoExportsLeavesNoTrace() {
        val first = format()
        val second = format()
        val third = format()
        withKeys(JSONObject().put("a", 1)) { apply(first) }
        withKeys(null) { apply(second) }
        withKeys(JSONObject().put("b", 2)) { apply(third) }
        assertEquals(1, first.getInteger("a"))
        assertFalse(second.containsKey("a"))
        assertEquals(2, third.getInteger("b"))
        assertFalse(third.containsKey("a"))
    }

}
