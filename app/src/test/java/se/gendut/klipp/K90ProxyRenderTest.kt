package se.gendut.klipp

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.FrameGrid
import se.gendut.klipp.engine.FrameSnap
import se.gendut.klipp.engine.Layer
import se.gendut.klipp.engine.LayerPlan
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.RenderCache.Chunk
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.VideoPipeline
import java.io.File
import java.io.RandomAccessFile

/** Pre-rendering's waits, failures and limits, and what a part's key, reading start and first frame are worked out from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaTransformerShadow::class, K75MediaMuxerShadow::class, K75MediaExtractorShadow::class])
class K90ProxyRenderTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private lateinit var dir: File
    private lateinit var src: Uri
    private lateinit var snap: Snapshot
    private lateinit var chunks: List<Chunk>
    private var before: File? = null
    private val autoWas = RenderCache.auto
    private val uriOf: (Long) -> Uri? = { src }
    private val made get() = K75MediaPlatform.transforms
    private val key get() = "$src|${SourceIds.tag(src)}"

    @Before fun setUp() {
        K75MediaPlatform.reset(); FrameSnap.clearForTest()
        RenderCache.init(ctx)
        before = RenderCache.dirForTest
        dir = File(ctx.cacheDir, "k90-render").apply { deleteRecursively(); mkdirs() }
        RenderCache.dirForTest = dir
        RenderCache.clear()
        src = film(List(250) { it * 40_000L })
        snap = snapshot()
        chunks = planned()
        K75MediaPlatform.onTransform = { t -> t.path.writeBytes(K75MediaMovie.video(times()).bytes()); t.complete() }
    }

    @After fun tearDown() {
        McrawStore.importing = false; Proxies.progress.remove(key); Proxies.putReadyForTest(src, dir, null)
        RenderCache.liveUpperLayers = RenderCache.LIVE_UPPER_LAYERS
        RenderCache.wanted = emptySet(); RenderCache.clear(); RenderCache.setAuto(ctx, autoWas)
        RenderCache.dirForTest = before
        FrameSnap.clearForTest(); K75MediaPlatform.reset()
        dir.deleteRecursively()
    }

    private fun film(times: List<Long>) = Uri.fromFile(File(ctx.cacheDir, "k90-${System.nanoTime()}.mp4").apply { writeBytes(K75MediaMovie.video(times).bytes()) })
        .also { Perf.hdrForTest(it, false) }
    private fun snapshot(edit: (JSONObject) -> Unit = {}) = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText()).also(edit))
    private fun clips(o: JSONObject, track: Int) = o.getJSONObject("sequence").getJSONArray("video").getJSONObject(track).getJSONArray("clips")
    /** The timeline's parts as they are now; they are the ones wanted. */
    private fun planned() = RenderCache.chunks(LayerPlanner.plan(snap) { 10.0 }!!, { null }, uriOf, 25.0, VideoPipeline.renderShortFor(1280, 720))
        .also { c -> RenderCache.wanted = c.mapTo(HashSet()) { it.hash } }
    /** The frames of the part being rendered, with the one past its end. */
    private fun times() = RenderCache.current!!.let { (a, b) -> List(Math.round((b - a) * 25).toInt() + if (b < 5.99) 1 else 0) { it * 40_000L } }
    private fun begin(todo: List<Chunk> = chunks.take(1), canWork: () -> Boolean = { true }) =
        K75MediaPlatform.begin { runBlocking { RenderCache.render(ctx, snap, uriOf, emptyMap(), todo, canWork) {}.fold({ it }, { throw it }) } }
    private fun render(todo: List<Chunk> = chunks.take(1)) = K75MediaPlatform.end(begin(todo))
    private fun fails(): String? = assertThrows(Exception::class.java) { render() }.message
    private fun leftovers() = dir.list()!!.filter { it.endsWith(".tmp") && !it.startsWith("sources") || it.endsWith(".cut") }

    // ------------------------------------------------------------------ waits and failures

    @Test fun aPartWaitsForTheDevelopAndThenForTheProxy() {
        McrawStore.importing = true; Proxies.progress[key] = -1
        val f = begin()
        K75MediaPlatform.until("it waits for the develop") { RenderCache.waitingForDevelop }
        McrawStore.importing = false
        K75MediaPlatform.until("it waits for the proxy") { RenderCache.waitingForProxy }
        assertFalse(RenderCache.waitingForDevelop); assertTrue(made.isEmpty())
        Proxies.progress.remove(key)
        assertEquals(1, K75MediaPlatform.end(f))
        assertFalse(RenderCache.waitingForProxy); assertTrue(RenderCache.isReady(chunks[0]))
    }

    @Test fun anEditEndsEitherWait() {
        for ((set, waiting) in listOf<Pair<(Boolean) -> Unit, () -> Boolean>>(
            { on: Boolean -> McrawStore.importing = on } to { RenderCache.waitingForDevelop },
            { on: Boolean -> if (on) Proxies.progress[key] = -1 else Proxies.progress.remove(key); Unit } to { RenderCache.waitingForProxy },
        )) {
            set(true)
            val f = begin()
            K75MediaPlatform.until("it waits", waiting)
            RenderCache.stopForClear()
            assertEquals(0, K75MediaPlatform.end(f))
            assertFalse(waiting()); assertTrue(made.isEmpty()); assertNull(RenderCache.progress)
            set(false); planned()
        }
    }

    @Test fun aProxyFinishedDuringTheWaitIsNotRenderedUnderTheOldKey() {
        Proxies.progress[key] = -1
        val f = begin()
        K75MediaPlatform.until("it waits for the proxy") { RenderCache.waitingForProxy }
        Proxies.putReadyForTest(src, File(film(List(250) { it * 40_000L }).path!!), "720-1-8")
        Proxies.progress.remove(key)
        assertEquals(0, K75MediaPlatform.end(f))
        assertTrue(made.isEmpty()); assertFalse(RenderCache.isReady(chunks[0]))
        val now = planned()
        assertNotEquals(chunks[0].hash, now[0].hash)
        assertEquals(1, render(now.take(1)))
        assertTrue(RenderCache.isReady(now[0]))
    }

    @Test fun nothingBeginsDuringPlaybackAndAnEditMeanwhileLeavesThePart() {
        val allowed = java.util.concurrent.atomic.AtomicBoolean(false)
        val f = begin { allowed.get() }
        K75MediaPlatform.until("the render is there") { RenderCache.progress == 0f }
        assertTrue(made.isEmpty())
        K75MediaPlatform.onTransform = {}
        allowed.set(true)
        K75MediaPlatform.until("it has begun") { made.size == 1 }
        RenderCache.generation++; allowed.set(false)
        assertEquals("still wanted, but keyed anew by the next list", 0, K75MediaPlatform.end(f))
        assertTrue(made.single().cancelled); assertEquals(emptyList<String>(), leftovers())
    }

    private fun begin(canWork: () -> Boolean) = begin(chunks.take(1), canWork)

    @Test fun aFullDiskIsNotTriedAgain() {
        K75MediaPlatform.onTransform = { it.path.writeText("half"); it.fail("write failed: ENOSPC (No space left on device)") }
        fails()
        assertEquals(1, made.size); assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun aPartThatCannotBeCutOrPutInPlaceIsNotKept() {
        // a sample with a time the muxer refuses, after the part's own frames
        K75MediaPlatform.onTransform = { t -> t.path.writeBytes(K75MediaMovie.video(times() + -1L).bytes()); t.complete() }
        assertEquals("could not cut the chunk", fails())
        assertFalse(RenderCache.isReady(chunks[0])); assertEquals(emptyList<String>(), leftovers())
        // something that can't be removed lies in its place
        val place = File(dir, "${chunks[0].hash}.mp4").apply { mkdirs(); File(this, "x").writeText("x") }
        K75MediaPlatform.onTransform = { t -> t.path.writeBytes(K75MediaMovie.video(times()).bytes()); t.complete() }
        assertEquals("could not save", fails())
        assertFalse(RenderCache.isReady(chunks[0])); assertEquals(emptyList<String>(), leftovers())
        RenderCache.noteForTest(chunks[0].hash, listOf(src))
        assertEquals("what stays is not said to be freed", 0L, RenderCache.clearFor(setOf(src.toString())))
        assertTrue(place.exists())
    }

    // ------------------------------------------------------------------ files

    /** (The two old files are holes: they take no space on the disk.) */
    @Test fun theOldestFilesGoWhenTheCacheIsFull() {
        val old = listOf("0a00000001", "0a00000002").mapIndexed { i, h ->
            File(dir, "$h.mp4").apply { RandomAccessFile(this, "rw").use { it.setLength(2L shl 30) }; setLastModified(1_000_000L * (i + 1)) }
        }
        assertEquals(1, render())
        assertEquals(listOf(false, true), old.map { it.exists() }); assertTrue(RenderCache.isReady(chunks[0]))
    }

    @Test fun aRestartFindsTheFilesAndWhoseTheyAre() {
        val d = File(ctx.filesDir, "render").apply { deleteRecursively(); mkdirs() }
        val whole = File(d, "00000000ab.mp4").apply { writeBytes(ByteArray(7)) }
        File(d, "00000000ac.mp4").writeBytes(ByteArray(0)); val half = File(d, "00000000ab-1.tmp").apply { writeText("half") }
        File(d, "sources.json").writeText("""{"00000000ab":["u","v"],"00000000ad":["u"],"00000000ae":5}""")
        ctx.getSharedPreferences("klipp", Context.MODE_PRIVATE).edit().putBoolean("renderAuto", true).commit()
        RenderCache.dirForTest = null
        RenderCache.init(ctx)
        fun id(n: Long) = -(1L shl 52) - n
        assertEquals(Uri.fromFile(whole), RenderCache.uriOf(id(0xab))); assertNull("empty", RenderCache.uriOf(id(0xac)))
        assertFalse(half.exists()); assertTrue(RenderCache.auto)
        assertEquals("one noted without a file takes nothing", 7L, RenderCache.sizeOf(setOf("u")))
        assertEquals(7L, RenderCache.clearFor(setOf("v"))); assertNull(RenderCache.uriOf(id(0xab)))
    }

    @Test fun aJoinKeepsTheRotationAndADamagedPieceLeavesTheOthersToPlayAlone() {
        val frames = List(25) { it * 40_000L }
        fun put(hash: String, a: Double, times: List<Long>) = Chunk(a, a + 1.0, hash, heavy = true).also {
            val m = K75MediaMovie.video(times); File(dir, "$hash.mp4").writeBytes(K75MediaMovie(-90, m.tracks, m.samples).bytes())
        }
        val turned = listOf(put("b000000001", 0.0, frames), put("b000000002", 1.0, frames))
        RenderCache.joinRuns(turned)
        val joined = K75MediaMovie.of(RenderCache.diagFiles(turned).single { it.first == "join" }.third)
        assertEquals(270, joined.rotation); assertEquals(List(50) { it * 40_000L }, joined.times("video"))
        val damaged = listOf(put("b000000003", 0.0, frames + -1L), put("b000000004", 1.0, frames))
        RenderCache.joinRuns(damaged)
        assertEquals(listOf("chunk", "chunk"), RenderCache.diagFiles(damaged).map { it.first })
        assertEquals(emptyList<String>(), leftovers()); assertTrue(damaged.all { RenderCache.isReady(it) })
    }

    @Test fun aStretchToTheEndIsReadFromTheProxyOrForAnExportTheOriginal() {
        val proxy = film(List(250) { it * 40_000L })
        Proxies.putReadyForTest(src, File(proxy.path!!), "720-1-8")
        val out = File(dir, "stretch.mov"); val file = K75MediaMovie.video(List(25) { it * 40_000L }).bytes()
        K75MediaPlatform.onTransform = { it.path.writeBytes(file); it.complete() }
        for ((export, read) in listOf(null to proxy, ExportSettings(height = 720, audio = false) to src)) {
            assertTrue(K75MediaPlatform.offMain { runBlocking { RenderCache.renderRange(ctx, snap, uriOf, emptyMap(), 5.0, 6.0, out, export) } }.isSuccess)
            assertEquals("nothing after it to cut away", out, made.last().path); assertTrue(file.contentEquals(out.readBytes()))
            val uris = made.last().composition.sequences.flatMap { it.editedMediaItems }.filter { !it.removeVideo }.mapNotNull { it.mediaItem.localConfiguration?.uri }
            assertEquals(setOf(read), uris.filter { it == src || it == proxy }.toSet())
        }
        val none = K75MediaPlatform.offMain { runBlocking { RenderCache.renderRange(ctx, Snapshot.EMPTY, uriOf, emptyMap(), 0.0, 1.0, out) } }
        assertTrue(none.exceptionOrNull()!!.message!!.startsWith("nothing to render")); assertEquals(2, made.size)
    }

    // ------------------------------------------------------------------ the parts and their keys

    private fun plan(total: Double, vararg layers: List<Seg>) = LayerPlan(1280, 720, total, layers.mapIndexed { i, s -> Layer("V${layers.size - i}", s) })
    private fun parts(p: LayerPlan, fps: Double = 25.0, uri: (Long) -> Uri? = uriOf) = RenderCache.chunks(p, { null }, uri, fps, 720)
    private fun media(a: Double, b: Double, at: Double = 1.0, speed: Double = 1.0, clip: ClipSnap? = null) = Seg(a, b - a, SegSrc.Media(1, at, speed), clip)
    private val clip = ClipSnap(1, 1, "c", 0.0, 6.0, 1.0, 1.0, null)

    @Test fun aFreezeFramesPartIsKeyedByItsFileAndItsFrame() {
        fun still(sec: Double, uri: (Long) -> Uri? = uriOf) = parts(plan(2.0, listOf(Seg(0.0, 2.0, SegSrc.Still(1, sec), null))), uri = uri).single()
        val c = still(1.0)
        assertTrue(c.heavy); assertEquals(setOf(src), c.media); assertTrue(c.sources.isEmpty() && c.longer.isEmpty())
        assertEquals(c.hash, still(1.0).hash); assertNotEquals(c.hash, still(1.04).hash)
        val lost = still(1.0) { null }
        assertTrue(lost.media.isEmpty()); assertNotEquals(c.hash, lost.hash)
        val offline = parts(plan(2.0, listOf(media(0.0, 2.0)))) { null }.single()
        assertTrue(offline.media.isEmpty() && offline.sources.isEmpty() && !offline.heavy)
    }

    @Test fun onlyAPlainPartBorrowsTheWholeClipsFile() {
        fun under(c: ClipSnap) = parts(plan(6.0, listOf(media(2.0, 4.0)), listOf(media(0.0, 6.0, speed = c.speed, clip = c).let { s -> c.hold?.let { s.copy(src = SegSrc.Still(1, it)) } ?: s })))
        val whole = parts(plan(6.0, listOf(media(0.0, 6.0, clip = clip)))).single()
        val plain = under(clip)
        assertEquals(listOf(false, true, false), plain.map { it.heavy })
        assertTrue(whole.hash to 0.0 in plain[0].longer); assertTrue(whole.hash to 4.0 in plain[2].longer); assertTrue(plain[1].longer.isEmpty())
        for (c in listOf(clip.copy(speed = 0.5), clip.copy(reverse = true), clip.copy(hold = 1.0))) under(c)[0].let { assertTrue("$c", it.heavy && it.longer.isEmpty()) }
        for (c in listOf(clip.copy(opacity = 50.0), clip.copy(scale = 50.0))) under(c)[0].let { assertTrue("$c", it.heavy && it.longer.isNotEmpty() && whole.hash to 0.0 !in it.longer) }
    }

    @Test fun withoutAFrameRateALongClipIsStillRenderedInPieces() {
        assertEquals(List(8) { it * 4.0 }, parts(plan(30.0, listOf(media(0.0, 30.0))), fps = 0.0).map { it.a })
    }

    @Test fun overTwoSeparateStacksTheTopPictureIsLeftOutThereOnly() {
        val top = Seg(0.0, 10.0, SegSrc.Still(9, 1.5), null)
        val p = plan(12.0, listOf(top), listOf(media(2.0, 4.0), media(6.0, 8.0)), listOf(media(0.0, 12.0)))
        assertEquals(listOf(2.0..4.0, 6.0..8.0), RenderCache.overloadWindows(p, 1))
        val lanes = RenderCache.liveLanes(p, 1).layers
        assertEquals(2, lanes.size)
        assertEquals(listOf(0.0 to 2.0, 2.0 to 4.0, 4.0 to 6.0, 6.0 to 8.0, 8.0 to 10.0), lanes[0].segs.map { it.start to it.end })
        assertEquals("a freeze frame shows its frame in every piece", 3, lanes[0].segs.count { it.src == top.src })
    }

    @Test fun aTimelinesStacksAreFoundUnlessCovered() {
        val s = snapshot { o -> clips(o, 1).getJSONObject(0).put("item", 1).remove("text") }
        assertEquals(listOf(1.0..3.0), RenderCache.stackWindows(s, uriOf))
        assertTrue("within what plays live", RenderCache.overloadWindows(s, uriOf).isEmpty())
        RenderCache.liveUpperLayers = 0
        assertEquals(listOf(1.0..3.0), RenderCache.overloadWindows(s, uriOf))
        assertTrue(RenderCache.overloadWindows(s, uriOf) { it.copy(layers = it.layers.takeLast(1)) }.isEmpty())
        assertTrue(RenderCache.stackWindows(Snapshot.EMPTY, uriOf).isEmpty()); assertTrue(RenderCache.overloadWindows(Snapshot.EMPTY, uriOf).isEmpty())
    }

    // ------------------------------------------------------------------ where a part is read from, and its first frame

    @Test fun aPartIsReadFromTheFrameBeforeTheOneItsFirstSlotShows() {
        fun roll(s: Snapshot, a: Double, u: Uri?) = RenderCache.preRollFor(ctx, s, { u }, a, export = true)
        // frames to 2.0 s in the file and then none until 3.6: at 2 s on the timeline (3.0 in the file) the one at 2.0 is shown
        val gap = film(((0L..50L) + (90L..200L)).map { it * 40_000L })
        assertEquals(1.08, roll(snap, 2.0, gap), 1e-6)
        assertEquals("the clip's first frame", 0.04, roll(snap, 3.0, src), 1e-6)
        assertEquals("never before the timeline", 0.04, roll(snap, 0.04, src), 1e-6); assertEquals(0.0, roll(snap, 0.0, src), 0.0)
        // what can't be told is estimated (0.25 s), from a slot on
        val broken = Uri.fromFile(File(ctx.cacheDir, "broken.mp4").apply { writeText("no film") })
        for (u in listOf(null, broken)) assertEquals("$u", 0.28, roll(snap, 2.0, u), 1e-6)
        assertEquals(0.28, roll(snapshot { clips(it, 0).getJSONObject(0).put("reverse", true) }, 2.0, src), 1e-6)
        assertEquals("no slots to begin on", 0.25, roll(snap.copy(fps = 0.0), 2.0, src), 1e-9)
        assertEquals(0, K75MediaPlatform.openExtractors.get())
    }

    @Test fun aClipTakenUpAgainBeginsWithTheFrameItsSlotHolds() {
        val g = FrameGrid(30.0); val c = clip.copy(sourceIn = 0.0)
        val next = media(0.1, 1.1, at = 0.1, clip = c)
        // 25 frames a second on 30 slots: slot 3 (0.1 s) has none of its own and holds the one at 0.08 s, slot 4 has one
        assertEquals(0.077, RenderCache.heldStart(next, 3, g, 25.0)!!, 1e-6); assertNull(RenderCache.heldStart(next, 4, g, 25.0))
        for (s in listOf(next.copy(clip = null), next.copy(src = SegSrc.Still(1, 0.0)), next.copy(src = SegSrc.Media(1, 0.1, 0.0)),
            next.copy(clip = c.copy(reverse = true)), next.copy(clip = c.copy(reversedFile = true)))) assertNull("$s", RenderCache.heldStart(s, 3, g, 25.0))
        assertNull("a rate not known", RenderCache.heldStart(next, 3, g, 0.0))
        val piece = Seg(0.0, 0.1, SegSrc.Media(2, 0.0, 1.0), null)
        fun pinned(a: Seg, b: Seg, src: Double = 0.0) = RenderCache.pinAfter(listOf(a, b), 30.0, { src }) { _, _ -> true }
        for ((rate, at) in listOf(25.0 to 0.077, 0.0 to 0.084336)) pinned(piece, next, rate).let { (p, n) ->
            assertEquals(at, n.start, 1e-6); assertEquals(at, p.end, 1e-6); assertEquals(1.1, n.end, 1e-9)
            assertEquals("every frame keeps its time", at, (n.src as SegSrc.Media).srcIn, 1e-6); assertEquals(rate == 0.0, n.cut)
        }
        for ((a, b) in listOf(piece to next.copy(src = SegSrc.Still(1, 0.0)), piece to next.copy(start = 0.2), piece to next.copy(src = SegSrc.Media(1, 0.1, 0.0)),
            piece to next.copy(src = SegSrc.Media(1, 0.0, 1.0)), piece.copy(start = 0.09, dur = 0.01) to next, piece to next.copy(dur = 0.01))) assertEquals(listOf(a, b), pinned(a, b))
    }

    private fun hidden(name: String, vararg types: Class<*>) =
        RenderCache::class.java.getDeclaredMethod(name, *types).apply { isAccessible = true }

    @Test fun liveAfterChunksGoesByIdentityAndLeavesShortNext() {
        val piece = media(0.0, 1.0); val next = media(1.0, 2.0)
        val segs = listOf(piece, next)
        assertEquals(segs, RenderCache.liveAfterChunks(segs, emptyList(), 25.0))
        val pinned = RenderCache.liveAfterChunks(segs, listOf(piece), 25.0)
        val shift = piece.end - pinned[1].start
        assertTrue(shift > 0.0)
        assertEquals(pinned[0].end, pinned[1].start, 1e-9)
        assertEquals(next.end, pinned[1].end, 1e-9)
        assertEquals(segs, RenderCache.liveAfterChunks(segs, listOf(piece.copy()), 25.0))
        assertEquals(segs, RenderCache.liveAfterChunks(segs, listOf(piece, next), 25.0))
        // a next piece no longer than the shift is left alone
        val short = listOf(piece, next.copy(dur = shift))
        assertEquals(short, RenderCache.liveAfterChunks(short, listOf(piece), 25.0))
    }

    @Test fun renderEndAddsOneFrameOnlyWhenItFits() {
        val m = hidden("renderEnd", Snapshot::class.java, Chunk::class.java)
        fun end(s: Snapshot, b: Double) = m.invoke(RenderCache, s, chunks.first().copy(b = b)) as Double
        val s = snap.copy(fps = 25.0)
        val total = s.sequence!!.duration
        assertEquals(total, end(s, total - 0.04), 1e-9)
        assertEquals(total - 0.02, end(s, total - 0.02), 1e-9)
        assertEquals(total, end(s, total), 1e-9)
        assertEquals(0.5, end(s.copy(fps = 0.0), 0.5), 0.0)
        assertEquals(0.5, end(s.copy(sequence = null), 0.5), 0.0)
    }

    @Test fun proxyPendingOnlyForOverlapWithAPendingSource() {
        val m = hidden("proxyPending", Snapshot::class.java, Function1::class.java,
            Double::class.javaPrimitiveType!!, Double::class.javaPrimitiveType!!)
        val seq = snap.sequence!!
        val track = seq.video.first { it.clips.isNotEmpty() }
        val clip = track.clips.first()
        val one = snap.copy(sequence = seq.copy(video = listOf(track.copy(clips = listOf(clip)))))
        val from = clip.start; val to = clip.start + clip.duration
        fun pending(a: Double, b: Double, s: Snapshot = one, uri: (Long) -> Uri? = uriOf) =
            m.invoke(RenderCache, s, uri, a, b) as Boolean
        try {
            Proxies.progress.remove(key)
            assertFalse(pending(from, to))
            Proxies.progress[key] = 0
            assertTrue(pending(from, to))
            assertFalse(pending(to, to + 1.0))
            assertFalse(pending(from - 1.0, from))
            assertFalse(pending(from, to, uri = { null }))
            assertFalse(pending(from, to, s = one.copy(sequence = null)))
        } finally {
            Proxies.progress.remove(key)
        }
    }

    @Test fun notWholeSaysWhatIsMissing() {
        val m = hidden("notWhole", List::class.java, Long::class.javaObjectType)
        fun why(t: List<Long>?, len: Long?) = m.invoke(RenderCache, t, len) as String
        assertEquals("its frames couldn't be read", why(null, 1_000_000L))
        assertEquals("0 frame(s)", why(emptyList(), 1_000_000L))
        assertEquals("1 frame(s)", why(listOf(0L), null))
        assertEquals("no frames for 2000 ms, 4 frames", why(listOf(0L, 40_000L, 2_040_000L, 2_080_000L), 2_120_000L))
        assertEquals("its last frame at 80 ms of 2000 ms", why(listOf(0L, 40_000L, 80_000L), 2_000_000L))
    }

    @Test fun formatOfMissingEmptyBrokenAndWholeFile() {
        val m = hidden("formatOf", String::class.java)
        val fileOf = hidden("fileOf", String::class.java)
        fun format(h: String) = m.invoke(RenderCache, h) as String
        fun file(h: String) = fileOf.invoke(RenderCache, h) as File
        val hash = "k90f-${System.nanoTime()}"
        assertEquals("", format(hash))
        file(hash).writeBytes(ByteArray(0))
        assertEquals("", format(hash))
        file(hash).writeBytes(K75MediaMovie.video(List(25) { it * 40_000L }).bytes())
        val whole = format(hash)
        assertTrue(whole.isNotEmpty() && !whole.startsWith("?"))
        val broken = "$hash-broken"
        file(broken).writeText("not a movie")
        assertEquals("?$broken", format(broken))
    }

    private fun written(m: K75MediaMovie) = Uri.fromFile(File(dir, "k90f-${System.nanoTime()}.mp4")
        .apply { writeBytes(m.bytes()) }).also { Perf.hdrForTest(it, false) }
    private val audio = K75MediaMovie.Track("audio/mp4a-latm", 0, 0, 0)
    private fun sound() = List(300) { K75MediaMovie.Sample(0, it * 20_000L, 10, android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME) }
    private fun roll(s: Snapshot, u: Uri?, export: Boolean = true) =
        RenderCache.preRollFor(ctx, s, { u }, 2.0, export = export)

    @Test fun preRollFallsBackWhenNoFrameCanBeUsed() {
        val empty = written(K75MediaMovie.video(emptyList()))
        val audioOnly = written(K75MediaMovie(0, listOf(audio), sound()))
        val farOff = film(List(10) { 10_000_000L + it * 40_000L })
        for (u in listOf(empty, audioOnly, farOff)) assertEquals("$u", 0.28, roll(snap, u), 1e-6)
        assertEquals(0, K75MediaPlatform.openExtractors.get())
    }

    @Test fun preRollReadsTheVideoTrackAfterTheAudio() {
        val v = K75MediaMovie.video(((0L..50L) + (90L..200L)).map { it * 40_000L })
        val samples = sound() + v.samples.map { K75MediaMovie.Sample(1, it.ptsUs, it.size, it.flags) }
        val u = written(K75MediaMovie(0, listOf(audio) + v.tracks, samples))
        assertEquals(1.08, roll(snap, u), 1e-6)
        assertEquals(0, K75MediaPlatform.openExtractors.get())
    }

    @Test fun preRollEstimateUsesTheMediaFpsWhenKnown() {
        val seq = snap.sequence!!
        val known = snap.copy(sequence = seq.copy(video = seq.video.take(1)))
        assertEquals("unknown", 0.28, roll(known.copy(media = known.media.map { it.copy(fps = 0.0) }), null), 1e-6)
        assertEquals("known", 0.16, roll(known, null), 1e-6)
        assertEquals("no slots", 0.14, roll(known.copy(fps = 0.0), src), 1e-6)
    }

    @Test fun previewWithoutASourceIsEstimated() {
        assertEquals(0.28, roll(snap, null, export = false), 1e-6)
        assertEquals(0, K75MediaPlatform.openExtractors.get())
    }

    @Test fun preRollStopsAtATrimmedInPoint() {
        val s = snapshot { clips(it, 0).getJSONObject(0).put("sourceIn", 1.0) }
        assertEquals("fixture key", 1.0, s.sequence!!.video[0].clips[0].sourceIn, 1e-9)
        val gap = film(((0L..25L) + (90L..200L)).map { it * 40_000L })
        // the frame at the in point is held at 2 s, so reading starts at the clip's start
        assertEquals(2.0, roll(s, gap), 1e-6)
        assertEquals(0, K75MediaPlatform.openExtractors.get())
    }

    @Test fun stillKeyWithoutASourceHasNoColourSuffix() {
        val k = RenderCache.stillKey(null, 1.0)
        assertTrue(k, k.startsWith("Snull"))
        assertTrue(k, k.endsWith(",h" + se.gendut.klipp.engine.FrameHolds.VERSION))
    }

    private val frames = List(25) { it * 40_000L }
    private fun piece(hash: String, a: Double, m: K75MediaMovie) =
        Chunk(a, a + 1.0, hash, heavy = true).also { File(dir, "$hash.mp4").writeBytes(m.bytes()) }
    @Test fun formatKeyFollowsFormatNotFrames() {
        val method = hidden("formatKey", File::class.java)
        val f = File(dir, "key.mp4")
        fun key(m: K75MediaMovie) = method.invoke(RenderCache, f.apply { writeBytes(m.bytes()) }) as String
        val base = K75MediaMovie.video(frames)
        assertEquals(key(base), key(K75MediaMovie.video(frames.take(5))))
        listOf(K75MediaMovie.video(frames, width = 640), K75MediaMovie.video(frames, height = 360),
            K75MediaMovie.video(frames, csd = 2), K75MediaMovie(90, base.tracks, base.samples))
            .forEach { assertNotEquals(key(base), key(it)) }
        f.delete()
    }
    @Test fun isReadyNeedsANonEmptyFile() {
        val c = Chunk(0.0, 1.0, "c900000001", heavy = true)
        assertFalse(RenderCache.isReady(c))
        val f = File(dir, "${c.hash}.mp4").apply { writeBytes(ByteArray(0)) }
        assertFalse(RenderCache.isReady(c))
        f.writeBytes(K75MediaMovie.video(frames).bytes())
        assertTrue(RenderCache.isReady(c))
    }
    @Test fun joinPicksVideoListedAfterAudio() {
        val v = K75MediaMovie.video(frames)
        val av = K75MediaMovie(0, listOf(K75MediaMovie.Track(android.media.MediaFormat.MIMETYPE_AUDIO_AAC)) + v.tracks,
            frames.map { K75MediaMovie.Sample(0, it + 1, 10, 0) } + v.samples.map { K75MediaMovie.Sample(1, it.ptsUs, it.size, it.flags) })
        val parts = listOf(piece("c900000002", 0.0, av), piece("c900000003", 1.0, av))
        RenderCache.joinRuns(parts)
        val joined = K75MediaMovie.of(RenderCache.diagFiles(parts).single { it.first == "join" }.third)
        assertEquals(listOf(android.media.MediaFormat.MIMETYPE_VIDEO_AVC), joined.tracks.map { it.mime })
        assertEquals(List(50) { it * 40_000L }, joined.times("video"))
    }
    @Test fun emptyVideoTracksAreDiscardedBeforeJoining() {
        val empty = K75MediaMovie.video(emptyList())
        val parts = listOf(piece("c900000004", 0.0, empty), piece("c900000005", 1.0, empty))
        RenderCache.joinRuns(parts)
        assertTrue(RenderCache.diagFiles(parts).isEmpty())
        assertTrue(parts.none { File(dir, "${it.hash}.mp4").exists() })
        assertEquals(emptyList<String>(), leftovers())
    }
}
