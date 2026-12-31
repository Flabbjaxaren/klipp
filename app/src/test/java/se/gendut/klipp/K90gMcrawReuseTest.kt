package se.gendut.klipp

import android.net.Uri
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.*
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaMcrawShadow::class, K75MediaCodecShadow::class, K75MediaMuxerShadow::class,
    K75MediaEglShadow::class, K75MediaEglExtShadow::class, K75MediaGlShadow::class, K75MediaExtractorShadow::class])
class K90gMcrawReuseTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val out = OpenDrt.Input.SLOG3.key
    private val name = "take.mcraw"
    private val oldBytes = K75MediaMovie.video(listOf(0L, 40_000L)).bytes()
    private lateinit var source: File
    private lateinit var src: Uri
    private lateinit var current: File

    @Before fun setUp() {
        K75MediaPlatform.reset(); K75MediaRawTake.reset(); RawJobs.resetForTest()
        K75MediaPlatform.addHevc("k75.hevc")
        source = File.createTempFile("k90g", ".mcraw", ctx.cacheDir).apply { writeText("raw") }
        src = Uri.fromFile(source)
        current = McrawStore.fileFor(ctx, src, name, 800, out)
    }

    @After fun tearDown() {
        McrawStore.importing = false
        try { settle() } finally { McrawStore.relink = savedRelink }
        McrawStore.clearAll(ctx); CameraLog.clearForTest()
        source.delete()
        RawJobs.resetForTest(); K75MediaPlatform.reset()
    }

    private fun develop() = McrawStore.develop(ctx, src, name, 800, out) {}

    private fun note(f: File, from: Uri = src, lost: String? = null) {
        val sound = lost?.let { McrawConvert.SoundLoss(it, "why") }
        assertTrue(McrawStore.record(ctx, f, from, name, 800, out, auto = false, soundLost = sound))
    }

    private fun legacy(): File = McrawStore::class.java.getDeclaredMethod(
        "legacyFileFor", android.content.Context::class.java, Uri::class.java, String::class.java,
        Int::class.javaPrimitiveType, String::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType
    ).apply { isAccessible = true }.invoke(McrawStore, ctx, src, name, 800, out, false, false) as File

    private fun emptyVideo() = K75MediaMovie(0, K75MediaMovie.video(emptyList()).tracks,
        listOf(K75MediaMovie.Sample(0, 0L, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM))).bytes()

    private fun zeroLength(f: File) {
        f.writeBytes(emptyVideo())
        assertTrue(McrawStore.saysNoLength(f))
    }

    /** Runs develop and checks whether it reused [expected] or made a new develop. */
    private fun check(expected: File, developed: Boolean): McrawConvert.Result {
        val revision = McrawStore.revision
        val closed = K75MediaRawTake.closed.size
        val result = develop()
        assertEquals(Uri.fromFile(expected), result.uri)
        assertEquals(revision + if (developed) 1 else 0, McrawStore.revision)
        assertEquals(developed, K75MediaRawTake.closed.size > closed)
        if (developed) {
            assertEquals(K75MediaRawTake.times.size, K75MediaMovie.of(expected).times("video").size)
            assertFalse(McrawStore.saysNoLength(expected))
        }
        assertEquals(0, K75MediaRawTake.open.get())
        return result
    }

    private fun currentReused(lost: String?, noted: Boolean) {
        current.writeBytes(oldBytes)
        if (noted) note(current, lost = lost)
        val result = check(current, developed = false)
        assertEquals(lost?.let { McrawConvert.SoundLoss(it, "why") }, result.soundLost)
        assertArrayEquals(oldBytes, current.readBytes())
        assertEquals(src, McrawStore.infoOf(ctx, result.uri)?.source)
    }

    @Test fun currentWithNote() = currentReused(null, true)
    @Test fun currentWithSoundLost() = currentReused(McrawConvert.SoundLoss.FAILED, true)
    @Test fun currentWithoutNote() = currentReused(null, false)

    @Test fun anotherSourcesFileIsNotOverwritten() {
        current.writeBytes(oldBytes)
        note(current, Uri.parse("file:///other.mcraw"))
        val revision = McrawStore.revision
        assertNull(develop().uri)
        assertEquals(revision, McrawStore.revision)
        assertArrayEquals(oldBytes, current.readBytes())
    }

    @Test fun currentZeroSecondsIsDevelopedAgain() {
        current.writeBytes(oldBytes)
        zeroLength(current)
        note(current)
        check(current, developed = true)
    }

    private fun legacyCase(noteFrom: Uri?, bytes: ByteArray = oldBytes, zero: Boolean = false, reused: Boolean = false) {
        val old = legacy()
        assertNotEquals(current, old)
        old.writeBytes(bytes)
        if (zero) zeroLength(old)
        if (noteFrom != null) note(old, noteFrom)
        check(if (reused) old else current, developed = !reused)
        assertArrayEquals(if (zero) emptyVideo() else bytes, old.readBytes())
        assertEquals(!reused, current.exists())
    }

    @Test fun legacySameSource() = legacyCase(src, reused = true)
    @Test fun legacyOtherSource() = legacyCase(Uri.parse("file:///other.mcraw"))
    @Test fun legacyWithoutNote() = legacyCase(null)
    @Test fun legacyEmpty() = legacyCase(src, bytes = ByteArray(0))
    @Test fun legacyZeroSeconds() = legacyCase(src, zero = true)

    private val savedRelink = McrawStore.relink
    private val links = mutableListOf<Pair<Uri, Uri>>()
    private fun spy() { McrawStore.relink = { a, b -> links += a to b } }
    private fun settle() = K75MediaPlatform.until("jobs done") { McrawStore.drafts == 0 && McrawStore.working == null }

    private fun holder(noted: Boolean = true): Uri {
        val f = File(McrawStore.dir(ctx), "t${System.nanoTime()}_placeholder_f1.mp4").apply { writeBytes(oldBytes) }
        if (noted) note(f)
        return Uri.fromFile(f)
    }
    private fun redo(ei: Int, here: Boolean): Pair<Uri, Uri> {
        spy(); current.writeBytes(oldBytes); note(current)
        val old = Uri.fromFile(current)
        var got: Pair<McrawConvert.Result, Boolean>? = null
        var onMain = false
        McrawStore.redevelop(ctx, old, McrawStore.infoOf(ctx, old)!!, ei, out,
            stillHere = { onMain = Looper.myLooper() == Looper.getMainLooper(); here }) { r, h -> got = r to h }
        K75MediaPlatform.until("redeveloped") { got != null }
        val (result, applied) = requireNotNull(got)
        assertTrue(onMain); assertEquals(here, applied)
        return old to requireNotNull(result.uri) { result.log }
    }
    @Test fun redevelopSameFile() { val (old, new) = redo(800, true); assertEquals(old, new); assertTrue(links.isEmpty()) }
    @Test fun redevelopNewFile() { val (old, new) = redo(1600, true); assertNotEquals(old, new); assertEquals(listOf(old to new), links) }
    @Test fun redevelopAfterProjectChanged() { val (old, new) = redo(1600, false); assertNotEquals(old, new); assertTrue(links.isEmpty()) }

    private fun finishReusing(vararg extra: Uri) {
        spy(); current.writeBytes(oldBytes); note(current)
        val u = holder()
        val closed = K75MediaRawTake.closed.size
        McrawStore.finishDrafts(ctx, listOf(u, u) + extra)
        assertEquals(1 + extra.size, McrawStore.drafts)
        settle()
        assertEquals(listOf(u to Uri.fromFile(current)), links)
        assertEquals(closed, K75MediaRawTake.closed.size)
    }
    @Test fun duplicateIsQueuedOnceAndReusesFullFile() = finishReusing()
    @Test fun oneWithoutInfoDoesNotStopTheOthers() = finishReusing(holder(noted = false))

    @Test fun placeholderWithoutInfoIsTriedTwice() {
        spy(); val u = holder(noted = false)
        for (queued in listOf(1, 1, 0)) {
            McrawStore.finishDrafts(ctx, listOf(u))
            assertEquals(queued, McrawStore.drafts)
            settle()
        }
        assertTrue(links.isEmpty())
    }
    @Test fun placeholderIsLeftAloneDuringImport() {
        val u = holder(noted = false)
        McrawStore.importing = true
        repeat(3) { McrawStore.finishDrafts(ctx, listOf(u)); assertEquals(0, McrawStore.drafts) }
        McrawStore.importing = false
        McrawStore.finishDrafts(ctx, listOf(u))
        assertEquals(1, McrawStore.drafts) // the import did not use up a try
    }

    private val rgb = listOf(0f, 1f, 1f, 2f)
    private val rggb = listOf(0f, 1f, 2f, 3f)
    private val gains = listOf(2f, 1f, 1.25f)

    private fun check(cfa: String = "rggb", color: List<Float> = rgb, shade: List<Float> = rggb,
                      neutral: List<Any> = listOf(0.5, 1.0, 0.8), wb: List<Float> = gains, grid: List<Float>? = null) {
        K75MediaRawTake.container.put("sensorArrangment", cfa)
        K75MediaRawTake.frame.put("asShotNeutral", JSONArray(neutral))
        val r = develop()
        assertNotNull(r.log, r.uri)
        val draws = K75MediaPlatform.draws
        assertEquals(5, draws.size)
        draws.forEachIndexed { i, u ->
            assertEquals("colorAt $i", color, u["colorAt"])
            assertEquals("shadeAt $i", shade, u["shadeAt"])
            assertEquals("wb $i", wb, u["wb"])
            assertEquals("useShade $i", listOf(if (grid == null) 0f else 1f), u["useShade"])
            assertEquals("grid $i", grid, u["grid"])
        }
    }

    private fun map(channels: Int = 4, w: Int = 4, h: Int = 3) {
        K75MediaRawTake.frame.put("lensShadingMap", JSONArray(List(channels) { JSONArray(List(12) { 1.5 }) }))
            .put("lensShadingMapWidth", w).put("lensShadingMapHeight", h)
    }

    @Test fun bggrReachesEveryPicture() = check("bggr", listOf(2f, 1f, 1f, 0f), listOf(3f, 1f, 2f, 0f))

    @Test fun grbgReachesEveryPicture() = check("grbg", listOf(1f, 0f, 2f, 1f), listOf(1f, 0f, 3f, 2f))

    @Test fun gbrgReachesEveryPicture() = check("gbrg", listOf(1f, 2f, 0f, 1f), listOf(1f, 3f, 0f, 2f))

    @Test fun aShortNeutralIsIgnored() = check(neutral = listOf(0.5, 1.0), wb = listOf(1f, 1f, 1f))


    @Test fun noBlackLevelMeansZero() {
        K75MediaRawTake.container.remove("blackLevel")
        check()
        K75MediaPlatform.draws.forEach { assertEquals(listOf(0f, 0f, 0f, 0f), it["black"]) }
    }

    @Test fun declaredMapSizeIsUsed() { map(w = 6, h = 2); check(grid = listOf(6f, 2f)) }

    @Test fun mismatchedMapSizeIsGuessed() { map(w = 5, h = 5); check(grid = listOf(4f, 3f)) }

    @Test fun negativeMapSizeIsGuessed() { map(w = -4, h = -3); check(grid = listOf(4f, 3f)) }

    @Test fun threeChannelsMeanNoShading() { map(channels = 3); check() }

    @Test fun fiveChannelsMeanNoShading() { map(channels = 5); check() }
    private fun bad(v: Any) = check(neutral = listOf(v, 1.0, 0.8), wb = listOf(1f, 1f, 1f))
    @Test fun negativeNeutralIsIgnored() = bad(-1.0)
    @Test fun zeroGreenDoesNotBlackOutThePicture() = check(neutral = listOf(0.5, 0.0, 0.8), wb = listOf(1f, 1f, 1f))
    @Test fun aZeroNeutralIsIgnored() = bad(0.0)
    @Test fun aMissingChannelIsIgnored() = bad(JSONObject.NULL)
    @Test fun aTextNeutralIsIgnored() = bad("x")
    @Test fun aNanNeutralIsIgnored() = bad("NaN")
    @Test fun anOverflowingNeutralIsIgnored() = bad(1e39)

    private fun ch(n: Int) = JSONArray(List(n) { 1.5 })
    private fun unshaded(vararg c: Any) {
        K75MediaRawTake.frame.put("lensShadingMap", JSONArray(c.toList()))
        check()
    }
    @Test fun emptyChannelsMeanNoShading() = unshaded(ch(0), ch(0), ch(0), ch(0))
    @Test fun unevenChannelsMeanNoShading() = unshaded(ch(12), ch(12), ch(12), ch(11))
    @Test fun aMissingArrayMeansNoShading() = unshaded(ch(12), ch(12), ch(12), JSONObject.NULL)

    // 4 * 1073741827 wraps to 12 in 32-bit arithmetic.
    @Test fun overflowingMapSizeIsGuessed() { map(w = 1073741827, h = 4); check(grid = listOf(4f, 3f)) }

    private fun dev(ei: Int = 800, draft: Boolean = false, high: Boolean = false) =
        McrawStore.develop(ctx, src, name, ei, out, draft = draft, high = high) {}
    private fun info(f: File = current) = McrawStore.infoOf(ctx, Uri.fromFile(f))

    private fun index(): File {
        current.writeBytes(oldBytes); note(current)
        return File(McrawStore.dir(ctx), "index.json")
    }
    private fun entry(o: JSONObject) = index().writeText(JSONObject().put(current.name, o).toString())

    @Test fun autoRecordsMeteredEi() {
        val metered = McrawConvert.autoEi(ctx, src)!!
        val made = File(dev(ei = 0).uri!!.path!!)
        assertEquals(McrawStore.fileFor(ctx, src, name, metered, out), made)
        assertEquals(metered, info(made)!!.ei)
        assertTrue(info(made)!!.auto)
    }

    @Test fun failedMeterReusesEi800AndKeepsNote() {
        current.writeBytes(oldBytes); note(current)
        K75MediaRawTake.opens = false
        assertEquals(Uri.fromFile(current), dev(ei = 0).uri)
        assertFalse(info()!!.auto)
    }

    private fun flagsKept(draft: Boolean, high: Boolean) {
        val f = McrawStore.fileFor(ctx, src, name, 800, out, draft, high).apply { writeBytes(oldBytes) }
        assertTrue(McrawStore.record(ctx, f, src, name, 800, out, auto = true, high = high))
        assertEquals(Uri.fromFile(f), dev(draft = draft, high = high).uri)
        assertTrue(info(f)!!.auto)
        assertEquals(high, info(f)!!.high)
    }
    @Test fun highNoteKept() = flagsKept(draft = false, high = true)
    @Test fun draftNoteKept() = flagsKept(draft = true, high = false)

    @Test fun noteWithoutSourceIsIgnored() {
        entry(JSONObject()); assertNull(info())
        entry(JSONObject().put("source", "")); assertNull(info())
        index().writeText(""); assertNull(info())
    }

    @Test fun soundLostWithoutDetail() {
        entry(JSONObject().put("source", src.toString()).put("soundLost", "lost"))
        assertEquals(McrawConvert.SoundLoss("lost", null), info()!!.soundLost)
    }

    @Test fun readingLogsDoesNotReplaceABrokenIndex() {
        val f = index().apply { writeText("{broken") }
        McrawStore.rememberLogs(ctx, listOf(src, Uri.fromFile(current)))
        assertNull(info())
        assertEquals("{broken", f.readText())
    }

    @Test fun autoWithoutBlackLevelAssumesZero() {
        K75MediaRawTake.container.remove("blackLevel")
        val result = dev(ei = 0)
        val note = McrawStore.infoOf(ctx, result.uri)!!
        // The simulated green sites are 94 out of 1023. Nearest third-stop to EI 272 is 250.
        assertEquals(250, note.ei)
        assertTrue(note.auto)
    }

    @Test fun emptyFileIsDevelopedAgain() {
        current.writeBytes(ByteArray(0)); note(current)
        check(current, developed = true)
    }

    @Test fun bytesSkipsDirectoriesAndIndex() {
        index()
        val folder = File(McrawStore.dir(ctx), "folder.mp4").apply { mkdirs() }
        try {
            File(folder, "inside").writeText("x")
            assertEquals(oldBytes.size.toLong(), McrawStore.bytes(ctx))
        } finally { folder.deleteRecursively() }
    }

    @Test fun failedRedevelopReportsButDoesNotRelink() {
        spy(); current.writeBytes(oldBytes); note(current)
        val noted = info()!!
        source.delete(); K75MediaRawTake.opens = false
        var got: McrawConvert.Result? = null
        McrawStore.redevelop(ctx, Uri.fromFile(current), noted, 1600, out) { r, _ -> got = r }
        K75MediaPlatform.until("failed") { got != null }
        assertNull(got!!.uri)
        assertTrue(links.isEmpty())
        assertArrayEquals(oldBytes, current.readBytes())
    }

    private fun idleMain() = org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

    private fun aged(name: String, hours: Long = 2) = File(McrawStore.dir(ctx), name).apply {
        writeBytes(oldBytes)
        assertTrue(setLastModified(System.currentTimeMillis() - hours * 60 * 60 * 1000L))
    }

    private fun projects() =
        File(ctx.cacheDir, "k90g-projects-${System.nanoTime()}").apply { assertTrue(mkdirs()) }

    @Test fun savedPlaceholderSurvivesMissingSourceAndRecovers() {
        spy()
        val u = holder()
        val file = File(u.path!!)
        assertTrue(source.delete())
        K75MediaRawTake.opens = false

        McrawStore.finishDrafts(ctx, listOf(u))
        assertEquals(1, McrawStore.drafts)
        settle()
        assertArrayEquals(oldBytes, file.readBytes())
        assertNotNull(McrawStore.infoOf(ctx, u))
        assertTrue(links.isEmpty())

        source.writeText("raw")
        K75MediaRawTake.opens = true
        McrawStore.finishDrafts(ctx, listOf(u))
        settle()
        assertEquals(u, links.single().first)
        assertNotEquals(u, links.single().second)
    }

    @Test fun queuedPlaceholderWaitsForActiveImport() {
        spy()
        current.writeBytes(oldBytes)
        note(current)
        val u = holder()

        McrawStore.finishDrafts(ctx, listOf(u))
        McrawStore.importing = true
        Thread.sleep(2_500) // past the initial 1500 ms delay and a wait cycle
        idleMain()
        assertEquals(1, McrawStore.drafts)
        assertNull(McrawStore.working)
        assertTrue(links.isEmpty())

        McrawStore.importing = false
        settle()
        assertEquals(listOf(u to Uri.fromFile(current)), links)
    }

    @Test fun cleanRemovesOnlyStalePartsAndUnusedDevelops() {
        val stale = aged("stale.part")
        val fresh = aged("fresh.part", hours = 0)
        val used = aged("used.mp4")
        val unused = aged("unused.mp4")
        val projects = projects()
        note(used); note(unused)
        File(projects, "a.fcproj").writeText("{}")
        File(projects, "a.media.json.rescued-1").writeText(used.name)
        File(projects, "gone.media.json.rescued-1").writeText(unused.name)
        val version = McrawStore.revision

        McrawStore.clean(ctx, projects)

        assertFalse(stale.exists())
        assertTrue(fresh.exists())
        assertTrue(used.exists())
        assertFalse(unused.exists())
        assertEquals(version + 1, McrawStore.revision)
        assertNotNull(McrawStore.infoOf(ctx, Uri.fromFile(used)))
        assertNull(McrawStore.infoOf(ctx, Uri.fromFile(unused)))
    }

    @Test fun brokenIndexKeepsEverything() {
        val files = listOf(aged("stale.part"), aged("unused.mp4"))
        val index = File(McrawStore.dir(ctx), "index.json").apply { writeText("{broken") }

        McrawStore.clean(ctx, projects())

        files.forEach { assertArrayEquals(oldBytes, it.readBytes()) }
        assertEquals("{broken", index.readText())
    }

    @Test fun foreignOrPathlessFilesCannotBorrowAnEntry() {
        current.writeBytes(oldBytes)
        note(current)
        val version = McrawStore.revision
        val foreign = Uri.fromFile(File(ctx.cacheDir, current.name))
        val opaque = Uri.parse("file:unavailable")
        for (u in listOf(foreign, opaque, src)) {
            assertFalse(McrawStore.isMine(ctx, u))
            assertFalse(McrawStore.isDraft(ctx, u))
            assertNull(McrawStore.infoOf(ctx, u))
            assertFalse(McrawStore.notePlaceholder(ctx, u, src, name, 800, out))
        }
        assertFalse(McrawStore.isDraft(ctx, null))
        McrawStore.rememberLogs(ctx, listOf(foreign, opaque, src))
        assertNull(CameraLog.of(foreign))
        assertEquals(version, McrawStore.revision)
        assertEquals(src, info()!!.source)
    }
}
