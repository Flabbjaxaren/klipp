package se.gendut.klipp

import android.content.Context
import android.media.MediaCodecInfo.CodecProfileLevel
import android.net.Uri
import android.os.Looper
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ListenerSet
import androidx.media3.effect.KlippPrecision
import androidx.media3.transformer.EncoderUtil
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.BackgroundWork
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.MediaProbe
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.VideoPipeline
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** The proxies as they are made: what is queued, what stops a job, what a failure leads to, and which file plays meanwhile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaTransformerShadow::class, K75MediaExtractorShadow::class])
class K90ProxyJobsTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val dir get() = File(ctx.filesDir, "proxies").apply { mkdirs() }
    private val made get() = K75MediaPlatform.transforms
    private val profiles get() = ReflectionHelpers.getStaticField<HashMap<String, Pair<Int, Int>?>>(VideoPipeline::class.java, "profileCache")
    private var depth = 8
    private val sig8 get() = Proxies.sig(1080, 1, 8)

    @Before fun setUp() {
        K75MediaPlatform.reset(); MediaProbe.clearForTest(); EncoderUtil.clearCachedEncoders(); profiles.clear()
        VideoPipeline.depthReader = { _, _ -> depth }
        restart()
        Proxies.ensure(ctx, emptyList()); Proxies.clear(ctx)
        Proxies.switchForSession(true); Proxies.setFormat(ctx, 1080, 1, 8); Proxies.hold(false)
    }

    @After fun tearDown() {
        BackgroundWork.export(true) // (a job under way is let go of before the queue is emptied)
        Proxies.scrub(false); Proxies.ensure(ctx, emptyList()); Proxies.clear(ctx)
        BackgroundWork.trying(false); BackgroundWork.export(false)
        Proxies.switchForSession(true); Proxies.setFormat(ctx, 1080, 1, 0); Proxies.hold(false)
        VideoPipeline.depthReader = null
        profiles.clear(); MediaProbe.clearForTest(); K75MediaPlatform.reset()
    }

    /** The app started anew: the settings and the index are read again (the listener it had is enough). */
    private fun restart() {
        val listeners = ReflectionHelpers.getStaticField<CopyOnWriteArrayList<*>>(BackgroundWork::class.java, "listeners")
        val n = listeners.size
        val app = Proxies::class.java.getDeclaredField("app").apply { isAccessible = true }
        val first = app.get(null) == null
        app.set(null, null)
        Proxies.init(ctx)
        if (!first) while (listeners.size > n) listeners.removeAt(listeners.size - 1)
    }

    private fun source(name: String, hdr: Boolean = false) = Uri.parse("file:///k90/$name-${System.nanoTime()}.mp4").also {
        Perf.hdrForTest(it, hdr); Perf.rememberCodec(it, Perf.Codec("video/avc", null, true))
    }
    private fun info(w: Int, h: Int, fps: Double = 25.0, video: Boolean = true, kind: String = "movie") =
        MediaInfo(1, "m", null, 10.0, video, true, w, h, fps, null, null, kind = kind)
    private fun key(u: Uri) = "$u|${SourceIds.tag(u)}"
    private fun file(u: Uri, sig: String, size: Int = 30) = File(dir, Proxies.fileName(key(u), sig)).apply { writeBytes(ByteArray(size)) }
    private fun make(t: K75MediaTransformerShadow) { t.path.writeBytes(ByteArray(64)); t.complete() }
    private fun until(what: String, done: () -> Boolean) = K75MediaPlatform.until(what, done)
    private fun sigOf(u: Uri) = Proxies.entryForTest(u)?.sig
    private fun begin(u: Uri) { val n = made.size; Proxies.request(ctx, u); until("the job has begun") { made.size > n } }
    private fun queue(u: Uri) { Proxies.request(ctx, u); until("it is queued") { Proxies.isPending(u) } }

    @Test fun aProxyIsMadeWhileTheOriginalPlaysAndThenTakesItsPlace() {
        val u = source("big")
        Proxies.ensure(ctx, listOf(u to info(3840, 2160)))
        until("the job has begun") { made.size == 1 }
        assertEquals("creating 50 %", Proxies.statusOf(u))
        assertTrue(Proxies.describe(), Proxies.describe().endsWith("0 ready, 1 in progress (50 %)\n"))
        assertEquals(u, Proxies.videoUri(u))
        val item = made[0].composition.sequences.single().editedMediaItems.single()
        assertEquals(u, item.mediaItem.localConfiguration!!.uri)
        assertTrue("the sound plays from the original", item.removeAudio)
        val before = Proxies.revision
        make(made[0])
        until("the proxy is there") { Proxies.hasProxy(u) }
        val f = Proxies.entryForTest(u)!!.file
        assertEquals(Uri.fromFile(f), Proxies.videoUri(u)); assertEquals(64L, f.length())
        assertEquals(before + 1, Proxies.revision)
        assertEquals(f.absolutePath, JSONObject(File(dir, "index.json").readText()).getJSONObject(key(u)).getString("f"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse("a late look at the progress doesn't bring the job back", Proxies.isPending(u))
        Proxies.setFormat(ctx, 1080, 1, 8) // (everything is looked at again)
        until("the probe is over") { Thread.getAllStackTraces().keys.none { it.name == "proxy-probe" } }
        assertEquals("the same format: nothing to make", 1, made.size)
    }

    @Test fun onlyFilesThatNeedAProxyAreQueuedInAFormatThePhoneCanMake() {
        Proxies.hold(true)
        val big = source("big"); val small = source("small"); val apv = source("apv"); val fast = source("fast"); val slow = source("slow")
        val still = source("still"); val sound = source("sound"); val gone = Uri.parse("file:///k90/gone-${System.nanoTime()}.mp4")
        Perf.rememberCodec(apv, Perf.Codec("video/apv", 200_000_000, true))
        MediaProbe.put(fast, MediaProbe.Info(10.0, 0.0, 60.0)); MediaProbe.put(slow, MediaProbe.Info(10.0, 0.0, 25.0))
        Proxies.setFormat(ctx, bits = 10)
        val media = listOf(big to info(3840, 2160), small to info(1280, 720), apv to info(0, 0), fast to info(1920, 1080, 25.0), slow to info(1920, 1080, 60.0),
            still to info(4000, 3000, kind = "still"), sound to info(0, 0, video = false), gone to info(3840, 2160))
        repeat(2) {
            Proxies.ensure(ctx, media)
            until("the files are looked at") { Proxies.isPending(gone) }
            assertEquals("the frames' own rate counts, not the stated one", setOf(big, apv, fast, gone), media.map { it.first }.filter { Proxies.isPending(it) }.toSet())
            assertEquals("10 bits asked for, but no encoder makes them", List(4) { sig8 }, Proxies.queuedSigs())
        }
        profiles[MimeTypes.VIDEO_H265] = CodecProfileLevel.HEVCProfileMain10 to CodecProfileLevel.HEVCMainTierLevel51
        Proxies.setFormat(ctx, bits = 10)
        until("the queue is made anew") { Proxies.queuedSigs() == List(4) { Proxies.sig(1080, 1, 10) } }
        assertTrue(made.isEmpty())
    }

    @Test fun anExportStopsTheJobAndItGoesFirstAfterwards() {
        val a = source("a"); val b = source("b")
        K75MediaPlatform.onTransform = { it.path.writeText("half") }
        begin(a); queue(b)
        BackgroundWork.export(true)
        assertTrue(made[0].cancelled); assertFalse("the half file goes", made[0].path.exists())
        assertEquals("queued; running none, place in queue 0 of 2, held by export true, preview false, RAW false", Proxies.waitForTest(a))
        K75MediaPlatform.onTransform = ::make
        BackgroundWork.export(false)
        until("both are made") { Proxies.hasProxy(a) && Proxies.hasProxy(b) }
        assertEquals("from its start again, before the other", made[0].path, made[1].path)
        assertEquals(3, made.size)
    }

    @Test fun aBlendTrialHoldsTheProbeForTenSecondsAtMostAndTheJobUntilItIsOver() {
        val u = source("big")
        BackgroundWork.trying(true)
        Proxies.ensure(ctx, listOf(u to info(3840, 2160)))
        until("the probe waits") { Thread.getAllStackTraces().keys.any { it.name == "proxy-probe" && it.state == Thread.State.TIMED_WAITING } }
        assertFalse(Proxies.isPending(u))
        until("its patience is over") { ShadowSystemClock.advanceBy(Duration.ofSeconds(11)); Proxies.isPending(u) }
        assertTrue(made.isEmpty()); assertEquals("queued", Proxies.statusOf(u))
        BackgroundWork.trying(false)
        assertEquals(1, made.size)
    }

    @Test fun anHdrSourceTriesTheOtherToneMappingAndThenEightBits() {
        depth = 10
        profiles[MimeTypes.VIDEO_H265] = CodecProfileLevel.HEVCProfileMain10 to CodecProfileLevel.HEVCMainTierLevel51
        Proxies.setFormat(ctx, bits = 0)
        val u = source("hdr", hdr = true)
        val asked = VideoPipeline.toneMapMode(true, false); val other = VideoPipeline.toneMapMode(true, true)
        K75MediaPlatform.onTransform = { if (made.size < 3) it.fail("no") else make(it) }
        Proxies.request(ctx, u)
        until("the third try is done") { Proxies.hasProxy(u) }
        assertEquals(listOf(asked, other, other), made.map { it.composition.hdrMode })
        assertEquals("the same file asked for twice, then the 8-bit one", listOf(10, 10, 8).map { Proxies.fileName(key(u), Proxies.sig(1080, 1, it, tone = asked)) + ".tmp" }, made.map { it.path.name })
        assertEquals(other, Proxies.entryForTest(u)!!.madeTone)
        assertTrue(Proxies.statusOf(u), Proxies.statusOf(u).endsWith("tone mapping (the asked one failed)"))
        assertFalse(made[0].path.exists())
    }

    @Test fun aSourceThatFailsIsLeftUntilItIsAskedForAgain() {
        val failures = listOf<(K75MediaTransformerShadow) -> Unit>({ it.fail("no") }, { it.complete() }, { throw IllegalStateException("start") })
        val sources = failures.mapIndexed { i, f ->
            source("f$i").also { u ->
                K75MediaPlatform.onTransform = f
                Proxies.request(ctx, u)
                until("it has failed") { Proxies.statusOf(u).startsWith("failed") }
                assertEquals(u, Proxies.videoUri(u))
            }
        }
        assertTrue(Proxies.describe(), Proxies.describe().endsWith("0 ready, 3 failed\n"))
        Proxies.ensure(ctx, sources.map { it to info(3840, 2160) })
        assertTrue("not tried again at every edit", Thread.getAllStackTraces().keys.none { it.name == "proxy-probe" })
        K75MediaPlatform.onTransform = ::make
        for (u in sources) { Proxies.request(ctx, u); until("made at last") { Proxies.hasProxy(u) } }
        assertFalse(Proxies.describe(), "failed" in Proxies.describe())
    }

    @Test fun aNewFormatStopsTheJobAndRemakesListedAndAskedForAlike() {
        val listed = source("listed"); val asked = source("asked")
        K75MediaPlatform.onTransform = { it.path.writeText("half") }
        Proxies.ensure(ctx, listOf(listed to info(3840, 2160)))
        until("the job has begun") { made.size == 1 }
        queue(asked)
        K75MediaPlatform.onTransform = ::make
        Proxies.setFormat(ctx, 720, 3, 8)
        assertTrue(made[0].cancelled); assertFalse(made[0].path.exists())
        until("both are made") { Proxies.hasProxy(listed) && Proxies.hasProxy(asked) }
        for (u in listOf(listed, asked)) { assertEquals(Proxies.sig(720, 3, 8), sigOf(u)); assertEquals(720, Proxies.proxyShort(u)) }
        assertEquals(3, made.size)
    }

    @Test fun aProxyFinishedDuringADragIsShownWhenTheFingerLifts() {
        val a = source("a"); val b = source("b")
        val old = file(a, "720-1-8"); Proxies.putReadyForTest(a, old, "720-1-8")
        K75MediaPlatform.onTransform = ::make
        Proxies.scrub(true)
        val before = Proxies.revision
        for (u in listOf(a, b)) { Proxies.request(ctx, u); until("it is made") { sigOf(u) == sig8 } }
        assertEquals(Uri.fromFile(old), Proxies.videoUri(a)); assertEquals(b, Proxies.videoUri(b))
        assertTrue(old.exists()); assertEquals("the players aren't disturbed", before, Proxies.revision)
        Proxies.scrub(false)
        assertFalse(old.exists()); assertEquals(before + 1, Proxies.revision)
        for (u in listOf(a, b)) assertEquals(Uri.fromFile(Proxies.entryForTest(u)!!.file), Proxies.videoUri(u))
        Proxies.scrub(true); Proxies.scrub(false)
        assertEquals("a drag with nothing new", before + 1, Proxies.revision)
    }

    @Test fun aReplacedFileStaysWhileAnotherSourcePlaysIt() {
        val a = source("a"); val b = source("b")
        val shared = file(a, "720-1-8")
        for (u in listOf(a, b)) Proxies.putReadyForTest(u, shared, "720-1-8")
        K75MediaPlatform.onTransform = ::make
        Proxies.request(ctx, a); until("a is made") { sigOf(a) == sig8 }
        assertTrue(shared.exists()); assertEquals(Uri.fromFile(shared), Proxies.videoUri(b))
        Proxies.request(ctx, b); until("b is made") { sigOf(b) == sig8 }
        assertFalse(shared.exists())
    }

    @Test fun clearingAProjectStopsItsJobAndTakesTheFilesOfADragToo() {
        val a = source("a"); val b = source("b"); val other = source("other")
        val old = file(a, "720-1-8"); Proxies.putReadyForTest(a, old, "720-1-8")
        K75MediaPlatform.onTransform = ::make
        Proxies.scrub(true)
        Proxies.request(ctx, a); until("a is made") { sigOf(a) == sig8 }
        K75MediaPlatform.onTransform = { it.path.writeText("half") }
        begin(b); queue(other)
        assertEquals(30L + 64L, runBlocking { Proxies.clearFor(ctx, setOf(a.toString(), b.toString())) })
        assertFalse(old.exists()); assertEquals("the original again, also in the drag", a, Proxies.videoUri(a))
        assertTrue(made[1].cancelled); assertFalse(made[1].path.exists()); assertFalse(Proxies.isPending(b))
        assertEquals("the other project's goes on", Proxies.fileName(key(other), sig8) + ".tmp", made[2].path.name)
        // one that can't be deleted keeps its entry: it still takes the space
        val stuck = File(dir, "p_stuck.mp4").apply { mkdirs(); File(this, "x").writeText("x") }
        Proxies.scrub(false); Proxies.putReadyForTest(a, stuck, sig8)
        assertEquals(0L, runBlocking { Proxies.clearFor(ctx, setOf(a.toString())) })
        assertEquals(stuck, Proxies.entryForTest(a)?.file)
        stuck.deleteRecursively()
    }

    @Test fun draftsAndPlaceholdersGetNoProxy() {
        val draft = Uri.fromFile(File(McrawStore.dir(ctx), "clip_draft_ab.mp4")); val stand = Uri.parse("file:///k90/clip_placeholder_f1.mp4"); val real = source("real")
        Proxies.hold(true)
        for (u in listOf(draft, stand, real)) { Perf.hdrForTest(u, false); queue(u) }
        assertTrue(made.isEmpty())
        Proxies.hold(false)
        until("the next real one has begun") { made.size == 1 }
        assertEquals(Proxies.fileName(key(real), sig8) + ".tmp", made[0].path.name)
        assertFalse(Proxies.isPending(draft) || Proxies.isPending(stand))
    }

    @Test fun superWhitesAreSqueezedInAndTheFileSaysSo() {
        val yuv = KlippPrecision.sdrYuv; val float = KlippPrecision.highPrecision
        try {
            val sizes = listOf(false, true).map { on ->
                KlippPrecision.sdrYuv = on; KlippPrecision.highPrecision = true
                val u = source("w$on")
                begin(u)
                make(made.last()); until("it is made") { Proxies.hasProxy(u) }
                assertEquals(on, Proxies.entryForTest(u)!!.file.name.endsWith(".h.mp4"))
                made.last().composition.sequences[0].editedMediaItems[0].effects.videoEffects.size
            }
            assertEquals("the range is squeezed after the scaling", listOf(1, 2), sizes)
        } finally { KlippPrecision.sdrYuv = yuv; KlippPrecision.highPrecision = float }
    }

    @Test fun aRestartFindsWhatIsWholeAndDropsWhatIsNot() {
        val index = File(dir, "index.json").apply { writeText("{\"cut sho") }
        restart()
        val (plain, blank, hdr, missing) = List(4) { source("i$it") }; val (empty, one, two) = List(3) { source("j$it") }
        val shared = file(one, "s"); val o = JSONObject().put(key(plain), file(plain, "p").path)
        fun put(u: Uri, f: File, sig: String) = JSONObject().put("f", f.path).put("s", sig).also { o.put(key(u), it) }
        put(blank, file(blank, "b"), ""); put(hdr, file(hdr, "h"), "720-1-10").put("t", 3); put(missing, File(dir, "none.mp4"), "720-1-8")
        put(empty, file(empty, "e", 0), "720-1-8"); put(one, shared, "720-1-8"); put(two, shared, "720-1-8")
        index.writeText(o.toString())
        val prefs = ctx.getSharedPreferences("klipp", Context.MODE_PRIVATE)
        for ((saved, used) in listOf(listOf(555, 9, 12) to listOf(1080, 3, 0), listOf(720, -1, 10) to listOf(720, 0, 10), listOf(1440, 2, 8) to listOf(1440, 2, 8))) {
            prefs.edit().putInt("proxyShort", saved[0]).putInt("proxyQuality", saved[1]).putInt("proxyBits", saved[2]).putBoolean("proxies", false).commit()
            restart()
            assertEquals(used, listOf(Proxies.shortSide, Proxies.quality, Proxies.bitDepth))
        }
        assertEquals("from before the formats", listOf("1080-1-8", "1080-1-8", "720-1-10"), listOf(plain, blank, hdr).map { sigOf(it) })
        assertEquals(listOf(null, null, 3), listOf(plain, blank, hdr).map { Proxies.entryForTest(it)!!.madeTone })
        for (u in listOf(missing, empty, one, two)) assertNull(sigOf(u))
        assertFalse("whose picture it holds can't be told", shared.exists())
        assertEquals("switched off before the restart", plain, Proxies.videoUri(plain))
    }

    private fun finishQueued(u: Uri, t: K75MediaTransformerShadow) {
        make(t)
        until("the finished proxy is indexed") { Proxies.hasProxy(u) }
        val e = Proxies.entryForTest(u)!!
        assertEquals(File(dir, Proxies.fileName(key(u), e.sig)), e.file)
        assertEquals(File(e.file.path + ".tmp"), t.path)
        assertTrue(e.file.isFile); assertEquals(64L, e.file.length()); assertFalse(t.path.exists())
    }

    @Test fun onlyForTestPutsTheStoppedJobBackFirstAndThenReturnsToAll() {
        val a = source("only-a"); val b = source("only-b"); val c = source("only-c")
        val free = "held by export false, preview false, RAW false"
        fun place(u: Uri, running: Uri?, at: Int, size: Int) = assertEquals(
            "queued; running ${running?.lastPathSegment ?: "none"}, place in queue $at of $size, $free",
            Proxies.waitForTest(u))
        try {
            begin(a)
            queue(b); until("b is second in line") { "place in queue 0 of 1," in Proxies.waitForTest(b) }
            queue(c); until("c is third in line") { "place in queue 1 of 2," in Proxies.waitForTest(c) }
            made[0].path.writeText("half")

            Proxies.onlyForTest(setOf(a, c))
            assertFalse(made[0].cancelled)
            Proxies.onlyForTest(setOf(c))
            until("c has begun") { made.size == 2 }
            assertTrue(made[0].cancelled); assertFalse(made[0].path.exists())
            assertTrue(Proxies.waitForTest(c).endsWith(
                "; running ${c.lastPathSegment}, place in queue -1 of 2, $free"))
            place(a, c, 0, 2); place(b, c, 1, 2)

            finishQueued(c, made[1])
            assertEquals("nothing outside the selection starts", 2, made.size)
            place(a, null, 0, 2); place(b, null, 1, 2)
            assertFalse(Proxies.hasProxy(a)); assertFalse(Proxies.hasProxy(b))

            Proxies.onlyForTest(null)
            until("a starts again") { made.size == 3 }
            assertEquals(made[0].path, made[2].path)
            place(b, a, 0, 1)
            finishQueued(a, made[2])
            until("b has begun") { made.size == 4 }
            finishQueued(b, made[3])
            assertEquals(4, made.size)
        } finally {
            Proxies.onlyForTest(null)
        }
    }

    @Test fun anEmptySelectionStopsEverythingUntilAllAreAllowedAgain() {
        val a = source("none-a"); val b = source("none-b"); val c = source("none-c")
        val free = "held by export false, preview false, RAW false"
        fun queued(u: Uri, at: Int, size: Int) = assertEquals(
            "queued; running none, place in queue $at of $size, $free", Proxies.waitForTest(u))
        try {
            begin(a)
            queue(b); until("b is in line") { "place in queue 0 of 1," in Proxies.waitForTest(b) }
            made[0].path.writeText("half")

            Proxies.onlyForTest(emptySet())
            assertTrue(made[0].cancelled); assertFalse(made[0].path.exists())
            queued(a, 0, 2); queued(b, 1, 2)

            queue(c); until("c is in line") { "place in queue 2 of 3," in Proxies.waitForTest(c) }
            queued(a, 0, 3); queued(b, 1, 3); queued(c, 2, 3)
            assertEquals(1, made.size)

            Proxies.onlyForTest(null)
            listOf(a, b, c).forEachIndexed { i, u ->
                until("the next job has begun") { made.size == i + 2 }
                val t = made[i + 1]
                assertTrue(Proxies.waitForTest(u).contains("; running ${u.lastPathSegment},"))
                finishQueued(u, t)
            }
            assertEquals(4, made.size)
        } finally {
            Proxies.onlyForTest(null)
        }
    }

    @Test fun needsRejectsWhatCannotHaveAProxy() {
        val pic = info(4000, 3000, kind = "still")
        assertTrue(pic.still)
        assertFalse(Proxies.needs(pic, heavy = true))
        assertFalse(Proxies.needs(info(3840, 2160, video = false), heavy = true))
        for ((w, h) in listOf(0 to 2160, 3840 to 0, -1 to -1)) assertFalse(Proxies.needs(info(w, h), hdr = true, short = 1080))
        assertTrue(Proxies.needs(info(0, 0), heavy = true))
    }

    @Test fun needsIgnoresAnImplausibleFrameRate() {
        val m = info(1920, 1080)
        for (f in listOf(Double.NaN, Double.POSITIVE_INFINITY, -60.0, 0.0, 100000.0)) assertFalse("$f", Proxies.needs(m, short = 1080, fps = f))
        assertTrue(Proxies.needs(m, short = 1080, fps = 60.0))
    }

    @Test fun aRestartKeepsAFaultySignatureButNotASharedFile() {
        val (bad, a, b, none) = List(4) { source("s$it") }
        val shared = file(a, "x")
        val o = JSONObject().put(key(bad), JSONObject().put("f", file(bad, "j").path).put("s", "junk"))
        for (u in listOf(a, b)) o.put(key(u), shared.path)
        File(dir, "index.json").writeText(o.toString())
        restart()
        assertEquals("junk", sigOf(bad))
        assertNull(Proxies.proxyShort(bad))
        assertNull(Proxies.proxyShort(none))
        assertNull(sigOf(a)); assertNull(sigOf(b))
        assertFalse(shared.exists())
    }

    @Test fun aDisabledProxyIsKeptButNotPlayed() {
        val u = source("off")
        File(dir, "index.json").writeText(JSONObject().put(key(u), JSONObject().put("f", file(u, sig8).path).put("s", sig8)).toString())
        restart()
        Proxies.switchForSession(false)
        assertEquals(u, Proxies.videoUri(u))
        assertEquals(1080, Proxies.proxyShort(u))
        assertTrue(Proxies.statusOf(u).startsWith("ready but disabled"))
        assertTrue(Proxies.describe().startsWith("proxy: off"))
    }

    @Test fun clearWhileRunningEmptiesTheQueue() {
        val a = source("run"); val b = source("wait")
        begin(a); queue(b)
        assertTrue(Proxies.describe(), Proxies.describe().contains("2 in progress"))
        val n = made.size
        Proxies.clear(ctx)
        until("the queue is empty") { !Proxies.isPending(a) && !Proxies.isPending(b) }
        assertNull(sigOf(a)); assertNull(sigOf(b))
        assertEquals(n, made.size)
        assertFalse(Proxies.describe().contains("in progress"))
    }

    private fun assertReleased() = listOf("running", "runningJob", "runningBoost").forEach {
        assertNull(it, ReflectionHelpers.getStaticField<Any?>(Proxies::class.java, it))
    }

    @Test fun clearReleasesTheRunningJob() {
        val a = source("clear-release")
        begin(a)
        Proxies.clear(ctx)
        assertTrue(made.last().cancelled)
        assertTrue(Proxies.waitForTest(a).contains("; running none,"))
        assertReleased()
    }

    @Test fun throwingStartReleasesTheJob() {
        val a = source("start-throws")
        val old = K75MediaPlatform.onTransform
        K75MediaPlatform.onTransform = { it.path.writeText("partial"); error("start failed") }
        try {
            begin(a)
            until("the failed job is gone") { !Proxies.isPending(a) }
            assertReleased()
            assertFalse(made.last().path.exists())
            assertTrue(made.last().cancelled)
        } finally {
            K75MediaPlatform.onTransform = old
        }
    }

    @Test fun lateCallbacksFromClearedJobLeaveNewRunAlone() {
        val a = source("late")
        begin(a); val old = made.last()
        Proxies.clear(ctx); until("cleared") { !Proxies.isPending(a) }
        begin(a); val new = made.last()
        assertTrue(old !== new); assertTrue(old.cancelled)
        new.path.writeText("new"); val n = made.size
        val result = ExportResult.Builder().build()
        val events = listOf<(Transformer.Listener) -> Unit>(
            { it.onCompleted(old.composition, result) },
            { it.onError(old.composition, result, ExportException.createForUnexpected(IllegalStateException("late"))) })
        for (event in events) {
            android.os.Handler(Looper.getMainLooper()).post {
                ReflectionHelpers.getField<ListenerSet<Transformer.Listener>>(old.real, "listeners").sendEvent(-1) { event(it) }
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("new", new.path.readText()); assertNull(sigOf(a))
            assertTrue(Proxies.isPending(a)); assertFalse(new.cancelled); assertEquals(n, made.size)
        }
        make(new); until("done") { !Proxies.isPending(a) }
        assertEquals(sig8, sigOf(a))
    }

    @Test fun oldProxyStaysInUseWhileQueuedAndCreating() {
        val u = source("previous"); val old = "old-sig"; val oldFile = file(u, old)
        Proxies.hold(true)
        try {
            Proxies.putReadyForTest(u, oldFile, old); queue(u)
            assertEquals("queued (previous in use: $old)", Proxies.statusOf(u))
            assertFalse(Proxies.describe().contains('%'))
            Proxies.setFormat(ctx, short = 720, bits = 8) // format change while everything is queued
            assertFalse(Proxies.isPending(u))
            until("requeued") { Proxies.statusOf(u).startsWith("queued") }
            assertTrue(Proxies.statusOf(u).contains("previous in use: $old"))
            assertFalse(Proxies.describe().contains('%'))
            assertTrue(oldFile.exists())
        } finally { Proxies.hold(false) }
        until("started") { made.isNotEmpty() }
        assertTrue(Proxies.statusOf(u).startsWith("creating "))
        assertTrue(Proxies.statusOf(u).contains("previous in use: $old"))
        make(made.last())
        until("replaced") { Proxies.statusOf(u).startsWith("in use") && !oldFile.exists() }
        assertEquals(Proxies.sig(720, 1, 8), sigOf(u))
    }

    @Test fun formatChangedBeforeRequestPostsUsesNewDepth() {
        val u = source("early-format")
        Proxies.setFormat(ctx, short = 1440, bits = 10)
        Proxies.hold(true)
        try {
            Proxies.request(ctx, u)
            Proxies.setFormat(ctx, short = 720, bits = 8) // main looper is paused: request has not posted yet
            until("queued") { Proxies.statusOf(u) == "queued" }
        } finally { Proxies.hold(false) }
        until("started") { made.isNotEmpty() }
        make(made.last())
        until("ready") { Proxies.statusOf(u).startsWith("in use") }
        assertEquals(Proxies.sig(720, 1, 8), sigOf(u))
    }

    @Test fun clearForKeepsSharedAndOutsideFiles() {
        val a = source("a"); val b = source("b"); val c = source("c")
        val shared = file(a, "s")
        val outside = File.createTempFile("k90-outside", ".mp4").apply { writeBytes(ByteArray(30)) }
        Proxies.putReadyForTest(a, shared, "s"); Proxies.putReadyForTest(b, shared, "s")
        Proxies.putReadyForTest(c, outside, "s")
        try {
            assertEquals(0L, runBlocking { Proxies.clearFor(ctx, setOf(a.toString(), c.toString())) })
            assertTrue(shared.exists()); assertTrue(outside.exists())
        } finally { outside.delete() }
        assertTrue(Proxies.statusOf(b).startsWith("in use"))
    }

    @Test fun unknownProxyShortKeepsProxy() {
        val u = source("unknown-short")
        Proxies.putReadyForTest(u, file(u, "unknown"), "unknown")
        assertNull(Proxies.proxyShort(u))
        assertTrue(u != Proxies.videoUri(u))
        assertEquals(Proxies.videoUri(u), se.gendut.klipp.engine.RenderCache.sourceOf(u, 0, 2160))
    }
}
