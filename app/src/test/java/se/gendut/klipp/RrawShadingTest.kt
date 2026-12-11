package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Rraw

/** #22: a .rraw's lens shading map as the develop takes it, and where the stored frame lies in the area it covers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RrawShadingTest {
    @Test fun theNativeMapBecomesFourChannelArraysRowByRow() {
        // 2 × 2 points, each R, Gr, Gb, B
        val g = floatArrayOf(2f, 2f, 1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f, 10f, 11f, 12f, 13f, 14f, 15f, 16f)
        val j = Rraw.shadingJson(g, 2, 2)
        assertEquals(4, j.length())
        assertEquals(listOf(1.0, 5.0, 9.0, 13.0), (0 until 4).map { j.getJSONArray(0).getDouble(it) })
        assertEquals(listOf(4.0, 8.0, 12.0, 16.0), (0 until 4).map { j.getJSONArray(3).getDouble(it) })
    }

    @Test fun theStoredFrameIsPlacedInTheMapArea() {
        // the map covers the raw frame from (8, 6); the stored frame starts at raw x 104
        val head = JSONObject("""{"shadingMapArea":{"x":8,"y":6,"width":4080,"height":3060},"area":{"x":104,"width":3840,"rows":2160}}""")
        val o = Rraw.origin(head, JSONObject())!!
        assertEquals(listOf(96, -6), (0 until 2).map { o.getInt(it) })
        val s = Rraw.span(head, JSONObject())!!
        assertEquals(listOf(4080, 3060), (0 until 2).map { s.getInt(it) })
    }

    @Test fun theCameraObjectMayHoldTheAreas() {
        val cam = JSONObject("""{"shadingMapArea":{"x":0,"y":0,"width":4000,"height":3000}}""")
        assertEquals(listOf(0, 0), Rraw.origin(JSONObject(), cam)!!.let { o -> (0 until 2).map { o.getInt(it) } })
    }

    @Test fun aFileWithoutAMapAreaUsesTheWholeFrame() {
        assertNull(Rraw.origin(JSONObject(), JSONObject()))
        assertNull(Rraw.span(JSONObject(), JSONObject()))
        assertNull(Rraw.span(JSONObject("""{"shadingMapArea":{"x":0,"y":0,"width":0,"height":0}}"""), JSONObject()))
    }
}
