package se.gendut.klipp

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.Snapshot
import java.io.File

/** Pre-rendering: the chunks, their keys and how finished chunks are swapped into the playback plan. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RenderCacheTest {
    private fun snap(effect: String): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        o.getJSONObject("sequence").getJSONArray("video").getJSONObject(0).getJSONArray("transitions").getJSONObject(0).put("effect", effect)
        return Snapshot.parse(o)
    }
    private val uriOf: (Long) -> Uri? = { id -> Uri.parse("file:///media/$id.mp4") }

    // the files put there as rendered ones hold no video: read as 10 s of frames at 30 fps (whole – see A15-F24, a file
    // whose frames can't be read is not)
    @Before fun wholeFiles() { RenderCache.frameTimesForTest = { (0 until 300).map { it * 33_333L } } }
    @After fun realFiles() { RenderCache.frameTimesForTest = null }

    @Test fun chunksSplitAtEveryEdgeAndKnowWhatIsHeavy() {
        // A (0–3 s) | B (3–6 s) with a transition 2.6–3.4: the transition is one chunk (no edge inside its window)
        val plan = LayerPlanner.plan(snap("wipe")) { 30.0 }!!
        val c = RenderCache.chunks(plan, { null }, uriOf, 30.0, 1080)
        assertEquals(listOf(0.0, 2.6, 3.4), c.map { Math.round(it.a * 10) / 10.0 })
        assertEquals(6.0, c.last().b, 1e-9)
        // A is moved, scaled, rotated and semi-transparent: heavy; B is an ordinary clip – heavy only in the transition
        assertEquals(listOf(true, true, false), c.map { it.heavy })
        // a grade on B makes B's part heavy and only changes the keys where B is visible
        val g = ClipGrade(listOf(GradeNode(1, "Primär", contrast = 1.2f)))
        val c2 = RenderCache.chunks(plan, { id -> if (id == 13L) g else null }, uriOf, 30.0, 1080)
        assertTrue(c2[2].heavy)
        assertEquals(c[0].hash, c2[0].hash)
        assertNotEquals(c[1].hash, c2[1].hash); assertNotEquals(c[2].hash, c2[2].hash)
        // same timeline: same keys (the files stay valid even after a restart)
        assertEquals(c.map { it.hash }, RenderCache.chunks(LayerPlanner.plan(snap("wipe")) { 30.0 }!!, { null }, uriOf, 30.0, 1080).map { it.hash })
        // another preview size or another transition: other files
        assertNotEquals(c[1].hash, RenderCache.chunks(plan, { null }, uriOf, 30.0, 720)[1].hash)
        assertNotEquals(c[1].hash, RenderCache.chunks(LayerPlanner.plan(snap("whip")) { 30.0 }!!, { null }, uriOf, 30.0, 1080)[1].hash)
    }

    @Test fun aNewLutUnderTheSameNameMakesTheChunksAgain() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        se.gendut.klipp.engine.LutStore.init(ctx)
        fun cube(v: Float) = "LUT_3D_SIZE 2\n" + (0 until 8).joinToString("\n") { "$v $v $v" }
        fun import(v: Float): String {
            val f = File(ctx.cacheDir, "LUT.cube").apply { writeText(cube(v)) }
            return se.gendut.klipp.engine.LutStore.import(ctx, Uri.fromFile(f))
        }
        val name = import(0.2f)
        val plan = LayerPlanner.plan(snap("wipe")) { 30.0 }!!
        val g = ClipGrade(listOf(GradeNode(1, "Primär", lut = name)))
        val before = RenderCache.chunks(plan, { id -> if (id == 13L) g else null }, uriOf, 30.0, 1080)
        import(0.8f)
        val after = RenderCache.chunks(plan, { id -> if (id == 13L) g else null }, uriOf, 30.0, 1080)
        // where B (with the LUT) is seen, the keys change; the part with only A stays
        assertEquals(before[0].hash, after[0].hash)
        assertNotEquals(before[2].hash, after[2].hash)
        // and the chunk made under the new key is rendered with the new table (the same node object as before)
        assertEquals(0.8f, g.nodes[0].params().lut!!.data[0], 1e-6f)
    }

    /**
     * OPT05: a grade's key (its whole JSON, with every frame of a stabilization's or tracked window's path) is made once
     * per planning, not again for every chunk the clip is in and each of its longer files – and the chunks' keys are the
     * same as when every clip has a grade object of its own.
     */
    @Test fun eachGradeIsKeyedOncePerPlanning() {
        // A (10) and B (13) on the main track, the upper clip (17) over both; B's last chunk has longer files
        val plan = LayerPlanner.plan(snap("wipe")) { 30.0 }!!
        val shared = ClipGrade(listOf(GradeNode(1, "Primär", contrast = 1.2f)))
        val other = ClipGrade(listOf(GradeNode(1, "Primär", sat = 0.5f)))
        val grades = mapOf(10L to other, 13L to shared, 17L to shared)
        val made = ArrayList<ClipGrade>()
        val c = RenderCache.chunks(plan, { grades[it] }, uriOf, 30.0, 1080) { g -> made += g; ",G" + g.toJson() }
        assertTrue(c.any { it.longer.isNotEmpty() })
        assertEquals(2, made.size)
        assertTrue(made.any { it === shared } && made.any { it === other })
        // the next planning keys them again (nothing is kept between calls: a new LUT under the same name is read)
        RenderCache.chunks(plan, { grades[it] }, uriOf, 30.0, 1080) { g -> made += g; ",G" + g.toJson() }
        assertEquals(4, made.size)
        // the real keys: one object shared by three clips gives the same chunks as three equal objects
        val copies = mapOf(10L to shared.copy(), 13L to shared.copy(), 17L to shared.copy())
        assertEquals(
            RenderCache.chunks(plan, { copies[it] }, uriOf, 30.0, 1080).map { it.hash to it.longer },
            RenderCache.chunks(plan, { if (it in grades) shared else null }, uriOf, 30.0, 1080).map { it.hash to it.longer },
        )
    }

    /** F58: the same table under another DOMAIN is another picture – the chunks are made again; the identical file keeps them. */
    @Test fun aLutWithAnotherDomainMakesTheChunksAgain() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        se.gendut.klipp.engine.LutStore.init(ctx)
        // an identity table (red fastest), so the domain really changes the picture
        val table = (0 until 8).joinToString("\n") { i -> "${i and 1} ${(i shr 1) and 1} ${(i shr 2) and 1}" }
        fun import(domain: String): String {
            val f = File(ctx.cacheDir, "LUT.cube").apply { writeText("LUT_3D_SIZE 2\n" + domain + table) }
            return se.gendut.klipp.engine.LutStore.import(ctx, Uri.fromFile(f))
        }
        val name = import("")
        val plan = LayerPlanner.plan(snap("wipe")) { 30.0 }!!
        val g = ClipGrade(listOf(GradeNode(1, "Primär", lut = name)))
        val before = RenderCache.chunks(plan, { id -> if (id == 13L) g else null }, uriOf, 30.0, 1080)
        val mid = se.gendut.klipp.engine.LutStore.get(name)!!.applyTetrahedral(0.5f, 0.5f, 0.5f)[0]
        assertEquals(name, import("DOMAIN_MAX 2 2 2\n"))
        // the picture differs (0.5 is now a quarter of the way)
        assertNotEquals(mid, se.gendut.klipp.engine.LutStore.get(name)!!.applyTetrahedral(0.5f, 0.5f, 0.5f)[0], 1e-4f)
        val after = RenderCache.chunks(plan, { id -> if (id == 13L) g else null }, uriOf, 30.0, 1080)
        assertEquals(before[0].hash, after[0].hash)
        assertNotEquals(before[2].hash, after[2].hash)
        // the identical file again: the same key, nothing is made again
        import("DOMAIN_MAX 2 2 2\n")
        assertEquals(after.map { it.hash }, RenderCache.chunks(plan, { id -> if (id == 13L) g else null }, uriOf, 30.0, 1080).map { it.hash })
    }

    /**
     * F59: a proxy made again in another format (size, quality, bit depth, headroom) is another picture – the chunks
     * rendered from it are made again; the same proxy keeps them, and so does no proxy at all.
     */
    @Test fun aNewProxyFormatMakesTheChunksAgain() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val u = Uri.parse("file:///media/1.mp4")
        val dir = File(ctx.cacheDir, "proxies-f59").apply { mkdirs() }
        fun proxy(sig: String?) {
            val f = File(dir, se.gendut.klipp.engine.Proxies.fileName(u.toString(), sig ?: "x")).apply { writeBytes(ByteArray(10)) }
            se.gendut.klipp.engine.Proxies.putReadyForTest(u, f, sig)
        }
        val plan = LayerPlanner.plan(snap("wipe")) { 30.0 }!!
        fun keys(short: Int = 1080) = RenderCache.chunks(plan, { null }, uriOf, 30.0, short)
        try {
            proxy(null)
            val none = keys()
            proxy("720-0-8")
            val low = keys()
            proxy("1080-3-8")
            val high = keys()
            proxy("1080-3-10")
            val ten = keys()
            proxy("1080-3-10h")
            val headroom = keys()
            proxy("1080-3-10")
            val same = keys()
            // every chunk shows the clip with the proxy (both clips are item 1): each format gives other files
            for (i in none.indices) {
                val all = listOf(none, low, high, ten, headroom).map { it[i].hash }
                assertEquals("chunk $i: $all", all.size, all.toSet().size)
            }
            // and the longer files a plain part could borrow are other files too
            for (i in low.indices) for (j in low[i].longer.indices) assertNotEquals(low[i].longer[j].first, high[i].longer[j].first)
            // an unchanged proxy: the same keys, the files stay valid
            assertEquals(ten.map { it.hash }, same.map { it.hash })
            assertEquals(ten.map { it.longer }, same.map { it.longer })
            // the timeline's full size (renderFull: short 0) from a proxy as large as the timeline: quality counts there too
            proxy("1080-1-8")
            val fullNormal = keys(0)
            proxy("1080-3-8")
            assertNotEquals(fullNormal.map { it.hash }, keys(0).map { it.hash })
            // no proxy again: the keys without one
            proxy(null)
            assertEquals(none.map { it.hash }, keys().map { it.hash })
        } finally {
            se.gendut.klipp.engine.Proxies.putReadyForTest(u, File(dir, "x"), null)
            dir.deleteRecursively()
        }
    }

    /**
     * F59: a chunk whose clip got a proxy (or one in another format) after its key was worked out is not rendered under
     * that key – the render would decode the new file and keep the new picture under the old key.
     */
    @Test fun aChunkWhoseProxyChangedIsNotRenderedUnderItsOldKey() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val u = Uri.parse("file:///media/1.mp4")
        val dir = File(ctx.cacheDir, "proxies-f59b").apply { mkdirs() }
        fun proxy(sig: String?) {
            val f = File(dir, se.gendut.klipp.engine.Proxies.fileName(u.toString(), sig ?: "x")).apply { writeBytes(ByteArray(10)) }
            se.gendut.klipp.engine.Proxies.putReadyForTest(u, f, sig)
        }
        val plan = LayerPlanner.plan(snap("wipe")) { 30.0 }!!
        try {
            proxy(null)
            val none = RenderCache.chunks(plan, { null }, uriOf, 30.0, 1080)[1]
            assertFalse(RenderCache.sourcesMoved(none, 1080, 720))
            proxy("720-0-8")
            assertTrue("a proxy appeared", RenderCache.sourcesMoved(none, 1080, 720))
            val low = RenderCache.chunks(plan, { null }, uriOf, 30.0, 1080)[1]
            assertFalse("the same proxy", RenderCache.sourcesMoved(low, 1080, 720))
            proxy("1080-3-8")
            assertTrue("made again in another format", RenderCache.sourcesMoved(low, 1080, 720))
            proxy(null)
            assertTrue("proxy gone", RenderCache.sourcesMoved(low, 1080, 720))
        } finally {
            se.gendut.klipp.engine.Proxies.putReadyForTest(u, File(dir, "x"), null)
            dir.deleteRecursively()
        }
    }

    @Test fun readyChunksReplaceAllLayersThere() {
        RenderCache.init(ApplicationProvider.getApplicationContext())
        RenderCache.clear()
        val plan = LayerPlanner.plan(snap("wipe")) { 30.0 }!!
        val chunks = RenderCache.chunks(plan, { null }, uriOf, 30.0, 1080)
        assertTrue(RenderCache.substitute(plan, chunks) === plan)
        // the transition's chunk (2.6–3.4) is rendered
        val dir = File(ApplicationProvider.getApplicationContext<android.content.Context>().filesDir, "render")
        for (c in chunks.subList(1, 2)) File(dir, c.hash + ".mp4").writeBytes(ByteArray(10))
        val sub = RenderCache.substitute(plan, chunks)
        // no upper layer left (the transition's layer was only there) – the compositor is not needed
        assertEquals(1, sub.layers.size)
        val segs = sub.layers.single().segs
        assertEquals(listOf(0.0 to 2.6, 2.6 to 3.4, 3.4 to 6.0), segs.map { Math.round(it.start * 10) / 10.0 to Math.round(it.end * 10) / 10.0 })
        // the rendered chunk plays from its file, without clipping (no effects on top)
        for (r in segs.subList(1, 2)) {
            assertTrue(r.clip == null && r.windows.isEmpty() && r.fx == null)
            assertEquals(0.0, (r.src as SegSrc.Media).srcIn, 0.0)
            assertTrue(RenderCache.uriOf(r.src.item)!!.path!!.endsWith(".mp4"))
        }
        // B continues after the transition at the right place in the source (5.0 + 0.4)
        assertEquals(5.4, (segs[2].src as SegSrc.Media).srcIn, 1e-9)
        assertEquals(1.0, (segs[0].src as SegSrc.Media).srcIn, 1e-9)
        assertEquals(listOf(2.6..3.4).map { Math.round(it.start * 10) to Math.round(it.endInclusive * 10) },
            sub.rendered.map { Math.round(it.start * 10) to Math.round(it.endInclusive * 10) })
        // a change in the chunk: the file is no longer valid
        val g = ClipGrade(listOf(GradeNode(1, "Primär", contrast = 1.2f)))
        val changed = RenderCache.chunks(plan, { id -> if (id == 13L) g else null }, uriOf, 30.0, 1080)
        assertFalse(RenderCache.isReady(changed[1]))
        RenderCache.clear()
        assertTrue(RenderCache.substitute(plan, chunks) === plan)
    }

    @Test fun aSliceStartsLaterButKeepsTimelineTimes() {
        val plan = LayerPlanner.plan(snap("slide")) { 30.0 }!!
        val sl = LayerPlanner.slice(plan, 2.6, 3.4)
        assertEquals(2.6, sl.origin, 0.0); assertEquals(3.4, sl.total, 0.0); assertEquals(0.8, sl.length, 1e-9)
        assertTrue(sl.overlays.isEmpty())
        val base = sl.layers.last().segs
        assertEquals(2.6, base.first().start, 1e-9); assertEquals(3.4, base.last().end, 1e-9)
        // A trimmed at the start: the source shifted by the same amount (1.0 + 2.6)
        assertEquals(3.6, (base.first().src as SegSrc.Media).srcIn, 1e-9)
        // the transition's window remains in timeline time
        assertEquals(2.6, base.first().windows.single().t0, 1e-9)
    }

    @Test fun aTransitionAddedLaterKeepsTheRestOfTheRenderedClip() {
        RenderCache.init(ApplicationProvider.getApplicationContext())
        RenderCache.clear()
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        o.getJSONObject("sequence").getJSONArray("video").getJSONObject(0).put("transitions", org.json.JSONArray())
        val bare = LayerPlanner.plan(Snapshot.parse(o)) { 30.0 }!!
        val g = ClipGrade(listOf(GradeNode(1, "Primär", contrast = 1.2f)))
        val grades = { id: Long -> if (id == 13L) g else null }
        val rendered = RenderCache.chunks(bare, grades, uriOf, 30.0, 1080)
        assertEquals(3.0, rendered.last().a, 1e-9)
        // (the cache's folder is set once per process, the test's data folder differs per test)
        val dir = RenderCache::class.java.getDeclaredField("dir").apply { isAccessible = true }.get(RenderCache) as File
        File(dir, rendered.last().hash + ".mp4").writeBytes(ByteArray(10))
        // B (3–6 s) was rendered as a whole; the transition 2.6–3.4 leaves 3.4–6 unchanged
        val plan = LayerPlanner.plan(snap("push")) { 30.0 }!!
        val chunks = RenderCache.chunks(plan, grades, uriOf, 30.0, 1080)
        assertTrue(RenderCache.isReady(chunks.last()))
        assertFalse(chunks.dropLast(1).any { RenderCache.isReady(it) })
        val tail = RenderCache.substitute(plan, chunks).layers.last().segs.last()
        assertTrue(tail.clip == null)
        assertEquals(0.4, (tail.src as SegSrc.Media).srcIn, 1e-6)
        // another grade: another picture, not the old file
        val other = ClipGrade(listOf(GradeNode(1, "Primär", contrast = 1.5f)))
        assertFalse(RenderCache.isReady(RenderCache.chunks(plan, { id -> if (id == 13L) other else null }, uriOf, 30.0, 1080).last()))
        RenderCache.clear()
    }

    @Test fun aTransitionShowingOnePictureAtATimeIsAChunkOfItsOwn() {
        // A (0–3 s) | B (3–6 s), a whip 2.6–3.4 (one picture at a time: no pieces of its own in the plan) – its window is
        // a chunk of its own (one, across the cut), and the rest of B keeps the key it had without the transition
        for (effect in listOf("whip", "cross_zoom", "dip_to_black")) {
            val plan = LayerPlanner.plan(snap(effect)) { 30.0 }!!
            val c = RenderCache.chunks(plan, { null }, uriOf, 30.0, 1080)
            assertEquals(effect, listOf(0.0, 2.6, 3.4), c.map { Math.round(it.a * 10) / 10.0 })
            val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
            o.getJSONObject("sequence").getJSONArray("video").getJSONObject(0).put("transitions", org.json.JSONArray())
            val bare = RenderCache.chunks(LayerPlanner.plan(Snapshot.parse(o)) { 30.0 }!!, { null }, uriOf, 30.0, 1080)
            // (the bare B starts at 3.0: the rest from 3.4 is a new slice of it, keyed by its own range)
            assertEquals(effect, 3.4, c.last().a, 1e-9)
            assertFalse(effect, c.last().hash == bare.last().hash && bare.last().a != 3.4)
        }
    }

    @Test fun chunkEdgesLieOnTheTimelinesGrid() {
        // A (0–3 s) | B (3–6 s), a transition 2.6–3.4 s (one chunk, no edge at the cut inside it), in a 7 fps timeline:
        // neither of its edges is a slot – each moves up to the next slot, and the chunks still meet edge to edge
        val plan = LayerPlanner.plan(snap("whip")) { 30.0 }!!
        val c = RenderCache.chunks(plan, { null }, uriOf, 7.0, 1080)
        // 2.6 s = slot 18.2 → 19; 3.4 s = slot 23.8 → 24
        assertEquals(listOf(0L, 19L, 24L), c.map { Math.round(it.a * 7) })
        c.forEach { k -> assertEquals(k.a * 7, Math.round(k.a * 7).toDouble(), 1e-6) }
        c.zipWithNext().forEach { (x, y) -> assertEquals(x.b, y.a, 1e-9) }
        assertEquals(0.0, c.first().a, 1e-9)
    }

    @Test fun aRenderInProgressStopsWhenPlaybackStarts() {
        kotlinx.coroutines.runBlocking {
            // allowed all the way: the block's own answer
            assertEquals(7, RenderCache.whileAllowed({ true }) { kotlinx.coroutines.delay(150); 7 })
            // no longer allowed in the middle (playback started): the block is cancelled, and the answer says so
            var allowed = true
            var cancelled = false
            val t = System.nanoTime()
            val out = RenderCache.whileAllowed({ allowed }) {
                try { kotlinx.coroutines.delay(250); allowed = false; kotlinx.coroutines.delay(60_000); 7 }
                catch (e: kotlinx.coroutines.CancellationException) { cancelled = true; throw e }
            }
            assertEquals(null, out)
            assertTrue(cancelled)
            assertTrue((System.nanoTime() - t) / 1_000_000 < 5_000)
            // cancelled from outside (the timeline changed): cancelled as usual, not taken for a pause
            val outer = launch { RenderCache.whileAllowed({ true }) { kotlinx.coroutines.delay(60_000) }; org.junit.Assert.fail("went on") }
            kotlinx.coroutines.delay(100)
            outer.cancel()
            outer.join()
            assertTrue(outer.isCancelled)
        }
    }
    @Test fun aLongStretchIsRenderedInPieces() {
        // A (0–3 s) | B (3–30 s), no transition: B in pieces of at most four seconds, on fixed places of the timeline
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val q = o.getJSONObject("sequence")
        q.put("duration", 30.0)
        q.getJSONArray("video").getJSONObject(0).put("transitions", org.json.JSONArray())
        q.getJSONArray("video").getJSONObject(0).getJSONArray("clips").getJSONObject(1).put("duration", 27.0)
        val plan = LayerPlanner.plan(Snapshot.parse(o)) { 60.0 }!!
        val c = RenderCache.chunks(plan, { null }, uriOf, 25.0, 1080)
        // (no piece at 4 s: it would leave B a first piece of one second)
        assertEquals(listOf(0.0, 3.0, 8.0, 12.0, 16.0, 20.0, 24.0, 28.0), c.map { it.a })
        assertEquals(30.0, c.last().b, 1e-9)
        assertTrue(c.all { it.b - it.a >= RenderCache.MAX_CHUNK / 2 && it.b - it.a <= RenderCache.MAX_CHUNK * 1.5 + 1e-9 })
        // each piece its own key; the same timeline gives the same ones
        assertEquals(c.size, c.map { it.hash }.toSet().size)
        assertEquals(c.map { it.hash }, RenderCache.chunks(plan, { null }, uriOf, 25.0, 1080).map { it.hash })
    }
}
