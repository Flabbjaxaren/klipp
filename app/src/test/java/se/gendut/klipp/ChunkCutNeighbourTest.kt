package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.Snapshot

/**
 * A grade changed after a hard cut must not make the picture before the cut again. V2 ends three frames before V1's cut
 * (2.76 and 2.88 s at 25 fps): the stretch between them is shorter than RenderCache's shortest chunk and is merged with a
 * neighbour. Merged over the cut, the chunk 2.76–6 held both A and B, and B's nodes replaced the picture at 2.80. It now
 * goes with the stretch before it, which shows the same clip.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ChunkCutNeighbourTest {
    private val uriOf: (Long) -> Uri? = { id -> Uri.parse(if (id == PICTURE) "file:///media/$id.jpg" else "file:///media/$id.mp4") }

    private fun clip(id: Long, start: Double, end: Double, item: Long = 1L) = JSONObject()
        .put("id", id).put("item", item).put("start", start).put("duration", end - start).put("sourceIn", 1.0).put("speed", 1.0)
        .put("name", "c$id").put("opacity", 100.0).put("rotation", 0.0).put("scale", 100.0).put("x", 640.0).put("y", 360.0)
        .put("enabled", true)

    private fun track(id: Long, vararg clips: JSONObject) = JSONObject()
        .put("id", id).put("name", "V$id").put("enabled", true).put("locked", false).put("muted", false).put("solo", false)
        .put("pan", 0.0).put("volumeDb", 0.0).put("clips", JSONArray(clips.toList())).put("transitions", JSONArray())

    private fun dissolve(id: Long, start: Double, end: Double, from: Long?, to: Long?) = JSONObject().put("id", id).put("effect", "cross_dissolve")
        .put("start", start).put("duration", end - start).put("from", from ?: JSONObject.NULL).put("to", to ?: JSONObject.NULL)

    /** V1: A 0–2.88 | B 2.88–6 | C 6–8, hard cuts unless [transitions] are given; one clip on V2, with [upperFades]. */
    private fun snap(upperStart: Double, upperEnd: Double, transitions: JSONArray = JSONArray(), upperItem: Long = 1L, upperFades: JSONArray = JSONArray()): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        o.getJSONObject("sequence").put("duration", 8.0).put("captions", JSONArray()).put("audio", JSONArray())
            .put("video", JSONArray(listOf(track(2, clip(A, 0.0, 2.88), clip(B, 2.88, 6.0), clip(C, 6.0, 8.0)).put("transitions", transitions),
                track(3, clip(UPPER, upperStart, upperEnd, upperItem)).put("transitions", upperFades))))
        return Snapshot.parse(o)
    }

    /** The project it was seen in: V2 is a picture file 0–2.76 that fades in 0–0.96 and out 2.24–2.76. */
    private fun fadedPicture(transitions: JSONArray = JSONArray()) = snap(0.0, 2.76, transitions, PICTURE,
        JSONArray().put(dissolve(401, 0.0, 0.96, null, UPPER)).put(dissolve(402, 2.24, 2.76, UPPER, null)))

    private fun List<RenderCache.Chunk>.starts() = map { Math.round(it.a * 100) / 100.0 }

    private fun chunks(s: Snapshot, b: ClipGrade, upper: ClipGrade? = null): List<RenderCache.Chunk> {
        val grades = mapOf(A to film, B to b, UPPER to upper)
        return RenderCache.chunks(LayerPlanner.plan(s) { 10.0 }!!, { grades[it] }, uriOf, 25.0, 720)
    }

    private fun List<RenderCache.Chunk>.at(t: Double) = single { t >= it.a - 1e-6 && t < it.b - 1e-6 }

    @Test fun nodesAfterTheCutLeaveTheFramesBeforeItAlone() {
        val s = snap(1.0, 2.76)
        val before = chunks(s, film)
        val after = chunks(s, filmAndThree)
        for (t in listOf(2.52, 2.80, 2.84)) assertEquals("the picture at $t s", before.at(t).hash, after.at(t).hash)
        assertNotEquals(before.at(2.88).hash, after.at(2.88).hash)
        assertEquals(2.88, after.at(2.88).a, 1e-6)
    }

    /** The real project: V2's fade ends where the short stretch begins, and is no reason to merge it over the cut. */
    @Test fun aPictureFadingOutJustBeforeTheCutLeavesTheCutAlone() {
        val s = fadedPicture()
        val before = chunks(s, film)
        val after = chunks(s, filmAndThree)
        assertEquals(listOf(0.0, 0.96, 2.24, 2.88, 6.0), before.starts())
        for (t in listOf(0.0, 1.0, 2.52, 2.80, 2.84)) assertEquals("the picture at $t s", before.at(t).hash, after.at(t).hash)
        assertNotEquals(before.at(2.88).hash, after.at(2.88).hash)
        // both fades are whole, each in one chunk
        assertEquals(before.at(0.0), before.at(0.92))
        assertEquals(before.at(2.24), before.at(2.72))
    }

    /** V2's picture and its effects belong to the chunks it is seen in, and to none after the cut. */
    @Test fun theFadedPicturesGradeStaysBeforeTheCut() {
        val s = fadedPicture()
        val before = chunks(s, film)
        val after = chunks(s, film, filmAndThree)
        for (t in listOf(0.0, 1.0, 2.24)) assertNotEquals("the picture at $t s", before.at(t).hash, after.at(t).hash)
        for (t in listOf(2.88, 6.0)) assertEquals("the picture at $t s", before.at(t).hash, after.at(t).hash)
        assertEquals(setOf(uriOf(1L), uriOf(PICTURE)), before.at(2.24).media)
        assertEquals(setOf(uriOf(1L)), before.at(2.88).media)
    }

    /** B fades in from the cut: its fade begins its own chunk there. */
    @Test fun aFadeBeginningAtTheCutKeepsItsBeginning() {
        val c = chunks(fadedPicture(JSONArray().put(dissolve(301, 2.88, 3.4, null, B))), film)
        assertEquals(listOf(0.0, 0.96, 2.24, 2.88, 3.4, 6.0), c.starts())
    }

    /** A dissolve A–B begins in the short stretch and goes on across the cut: whole in one chunk, after V2's fade. */
    @Test fun aDissolveAcrossTheCutStaysWholeAfterTheFade() {
        val c = chunks(fadedPicture(JSONArray().put(dissolve(301, 2.80, 3.36, A, B))), film)
        assertEquals(listOf(0.0, 0.96, 2.24, 2.76, 3.36, 6.0), c.starts())
    }

    /** V2's fade is itself too short for a chunk: it goes whole with the stretch before, not over the cut. */
    @Test fun aVeryShortFadeBeforeTheCutIsNotMergedOverIt() {
        val c = chunks(snap(1.0, 2.76, upperItem = PICTURE, upperFades = JSONArray().put(dissolve(402, 2.68, 2.76, UPPER, null))), film)
        assertEquals(listOf(0.0, 1.0, 2.88, 6.0), c.starts())
    }

    /** The stretch before V2 ends was never touched: why the change showed at 2.80 and not at 2.52. */
    @Test fun theChunkUnderTheUpperClipKeepsItsKey() {
        val s = snap(1.0, 2.76)
        assertEquals(chunks(s, film).at(2.52).hash, chunks(s, filmAndThree).at(2.52).hash)
    }

    /** The other way round (V2 begins just after the cut) the short stretch is B's own: always merging backwards would break it. */
    @Test fun aShortStretchAfterTheCutStaysWithItsOwnClip() {
        val s = snap(3.0, 4.0)
        val before = chunks(s, film)
        val after = chunks(s, filmAndThree)
        assertEquals(before.at(2.80).hash, after.at(2.80).hash)
        assertEquals(2.88, after.at(2.88).a, 1e-6)
        assertNotEquals(before.at(2.92).hash, after.at(2.92).hash)
    }

    /** The mirror: V2 begins three frames before the cut and lies over it – the lowest clip decides, not the overlay on both sides. */
    @Test fun anUpperClipBeginningJustBeforeTheCutLeavesTheCutAlone() {
        val s = snap(2.76, 4.0)
        val before = chunks(s, film)
        val after = chunks(s, filmAndThree)
        assertEquals(listOf(0.0, 2.88, 4.0, 6.0), before.map { Math.round(it.a * 100) / 100.0 })
        for (t in listOf(2.52, 2.80, 2.84)) assertEquals("the picture at $t s", before.at(t).hash, after.at(t).hash)
        assertNotEquals(before.at(2.88).hash, after.at(2.88).hash)
    }

    /**
     * The last stretch has nothing after it: merged backwards, and the chunks still reach the timeline's end.
     * (V2 begins between two slots, 162.5 at 25 fps: its chunk begins on the next one, 163 = 6.52 s.)
     */
    @Test fun aShortLastStretchGoesWithTheOneBefore() {
        val c = chunks(snap(6.5, 7.88), film)
        assertEquals(listOf(0.0, 2.88, 6.0, 6.52), c.starts())
        assertEquals(8.0, c.last().b, 1e-9)
        c.zipWithNext().forEach { (x, y) -> assertEquals(x.b, y.a, 1e-9) }
    }

    /** A short dissolve over the cut (2.80–2.96) shows both clips: it stays whole in one chunk, not split at the cut. */
    @Test fun aShortDissolveIsNotSplitAtItsCut() {
        val c = chunks(snap(4.0, 5.0, JSONArray().put(dissolve(301, 2.80, 2.96, A, B))), film).at(2.80)
        assertEquals(2.80, c.a, 1e-6)
        assertEquals(4.0, c.b, 1e-6)
    }

    private companion object {
        const val A = 101L
        const val B = 102L
        const val C = 103L
        const val UPPER = 201L
        /** The media item that is a picture file. */
        const val PICTURE = 2L
        val film = ClipGrade(listOf(GradeNode(1, film = Film())))
        val filmAndThree = ClipGrade(film.nodes + listOf(GradeNode(2, contrast = 1.2f), GradeNode(3, sat = 0.8f), GradeNode(4, hue = 10f)))
    }
}
