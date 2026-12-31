package se.gendut.klipp

import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import se.gendut.klipp.engine.McrawConvert
import se.gendut.klipp.engine.McrawConvert.SoundLoss
import se.gendut.klipp.engine.McrawLib
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.RawJobs
import se.gendut.klipp.engine.videoEndUs
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** RAW develops from takes with odd or missing details, and what is left when a step on the way fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaMcrawShadow::class, K75MediaCodecShadow::class, K75MediaMuxerShadow::class, K75MediaEglShadow::class,
    K75MediaEglExtShadow::class, K75MediaGlShadow::class])
class K90SourcesConvertTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val take = K75MediaRawTake
    private val hevc = "k75.hevc"
    private val aac = "audio/mp4a-latm"
    private lateinit var dir: File
    private lateinit var src: Uri
    private lateinit var out: File

    @Before fun setUp() {
        K75MediaPlatform.reset(); take.reset(); RawJobs.resetForTest()
        dir = File(ctx.cacheDir, "k90-convert").apply { deleteRecursively(); mkdirs() }
        src = Uri.fromFile(File(ctx.cacheDir, "k90take.mcraw").apply { writeText("raw") })
        out = File(dir, "take.mp4")
    }

    @After fun tearDown() { RawJobs.resetForTest(); K75MediaPlatform.reset(); take.reset(); K90SourcesDocs.forget(); dir.deleteRecursively() }

    private fun develop(ei: Int = 800, from: Uri = src) = McrawConvert.convert(ctx, from, out, ei) {}

    private fun made(r: McrawConvert.Result): K75MediaMovie {
        assertEquals(r.summary + "\n" + r.log, Uri.fromFile(out), r.uri)
        assertEquals("open RAW handles", 0, take.open.get())
        return K75MediaMovie.of(out)
    }

    private fun sound(frames: Int, start: Long = take.T0) { take.rate = 48_000; take.sound = ShortArray(frames * 2) { 7 }; take.soundStart = start }

    // ------------------------------------------------------------------ the exposure

    @Test fun theExposureIsReadOffTheGreenSiteOfEachPattern() {
        take.container.put("blackLevel", JSONArray(listOf(64, 94, 64, 64)))
        take.value = 124
        // green second in the block (black 94): 30 over it; green first (black 64): 60 over it, a stop brighter
        val want = mapOf("RGGB" to 800, "bggr" to 800, "grbg" to 400, "gbrg" to 400)
        for ((cfa, ei) in want) {
            take.container.put("sensorArrangment", cfa)
            assertEquals(cfa, ei, McrawConvert.autoEi(ctx, src))
        }
        // the frame's own levels go before the file's
        take.frame.put("dynamicBlackLevel", JSONArray(listOf(94, 94, 94, 94)))
        assertEquals(800, McrawConvert.autoEi(ctx, src))
    }

    @Test fun aTakeWithoutLevelsOrWithPaddingIsStillMeasured() {
        take.container = JSONObject()
        take.value = 32
        assertEquals(800, McrawConvert.autoEi(ctx, src))
        take.emptyRows = 16
        assertEquals(800, McrawConvert.autoEi(ctx, src))
        take.unreadable = setOf(2)
        assertNull("the middle frame can't be read", McrawConvert.autoEi(ctx, src))
        assertEquals("closed after each", 0, take.open.get())
    }

    @Test fun anExposureThatCantBeMeasuredIsTakenAs800() {
        K75MediaPlatform.addHevc(hevc)
        take.times = List(20) { take.T0 + it * 40_000_000L }
        take.unreadable = setOf(10, 11)
        val r = develop(ei = 0)
        assertEquals(18, made(r).times("video").size)
        assertTrue(r.log, r.log.contains("auto EI: 800"))
        assertTrue(r.summary, r.summary.contains("2 unreadable frames left out"))
    }

    // ------------------------------------------------------------------ the file's details

    @Test fun aSinglePictureWithoutDetailsIsAThirtiethOfASecond() {
        K75MediaPlatform.addHevc(hevc)
        take.info = JSONObject().put("container", JSONObject()).put("frames", JSONArray(listOf(take.T0)))
            .put("firstFrame", JSONObject().put("width", take.W).put("height", take.H))
            .put("dng", JSONObject().put("missing", 1).put("bits", 12).put("frameRate", 24.0)).toString()
        val r = develop()
        val m = made(r)
        assertEquals(listOf(0L), m.times("video"))
        assertEquals(33_333L, m.endOf("video"))
        assertEquals("no orientation in the file", 0, m.rotation)
        assertTrue(r.log, r.log.contains("DNG folder: 1 of 1 frames missing"))
        val d = K75MediaPlatform.draws.single()
        assertEquals(listOf(0f, 0f, 0f, 0f), d.getValue("black"))
        assertEquals(listOf(1023f), d.getValue("white"))
    }

    @Test fun incompleteFrameDetailsFallBackToNeutral() {
        K75MediaPlatform.addHevc(hevc)
        take.container.put("blackLevel", JSONArray(listOf(64))).put("sensorArrangment", "BGGR")
        take.frame.put("asShotNeutral", JSONArray(listOf(0.5))).put("lensShadingMap", JSONArray(List(2) { JSONArray(listOf(1.5)) }))
        made(develop())
        val d = K75MediaPlatform.draws.first()
        assertEquals("one level for all sites", listOf(64f, 64f, 64f, 64f), d.getValue("black"))
        assertEquals(listOf(1f, 1f, 1f), d.getValue("wb"))
        assertEquals("a map without its four channels isn't used", listOf(0f), d.getValue("useShade"))
        assertEquals(listOf(2f, 1f, 1f, 0f), d.getValue("colorAt"))
        assertEquals(listOf(3f, 1f, 2f, 0f), d.getValue("shadeAt"))
    }

    @Test fun aShadingMapWhoseShapeDoesntAddUpGetsThePicturesShape() {
        K75MediaPlatform.addHevc(hevc)
        take.container.put("sensorArrangment", "grbg").put("forwardMatrix1", JSONArray(listOf(
            0.4360747, 0.3850649, 0.1430804, 0.2225045, 0.7168786, 0.0606169, 0.0139322, 0.0971045, 0.7141733)))
        take.frame.put("lensShadingMap", JSONArray(List(4) { JSONArray(List(12) { 1.2 }) })).put("lensShadingMapWidth", 5).put("lensShadingMapHeight", 3)
        val r = develop()
        made(r)
        val d = K75MediaPlatform.draws.first()
        assertEquals(listOf(4f, 3f), d.getValue("grid"))
        assertEquals("the map covers the frame itself", listOf(0f, 0f), d.getValue("shadeSpan"))
        assertEquals(listOf(1f, 0f, 2f, 1f), d.getValue("colorAt"))
        assertTrue(r.log, r.log.contains("sRGB placeholder"))
    }

    @Test fun theLogNamesTheTakeAsItsFolderDoes() {
        K75MediaPlatform.addHevc(hevc)
        Robolectric.setupContentProvider(K90SourcesDocs::class.java, K90SourcesDocs.AUTHORITY)
        K90SourcesDocs.add("primary:Raw", "Sommar.mcraw", file = File(src.path!!))
        val r = develop(from = K90SourcesDocs.uri("primary:Raw", "primary:Raw/Sommar.mcraw"))
        made(r)
        assertTrue(r.log, r.log.startsWith("convert: Sommar.mcraw "))
    }

    // ------------------------------------------------------------------ what goes wrong

    @Test fun aFormatWhoseReaderIsntThereIsNotTheFilesFault() {
        val rraw = Uri.fromFile(File(ctx.cacheDir, "take.rraw"))
        val r = develop(from = rraw)
        assertNull(r.uri)
        assertEquals("RAW library not loaded", r.summary)
        assertFalse(r.unreadable)
        assertNull(McrawConvert.autoEi(ctx, rraw))
    }

    @Test fun storageThatGoesAfterTheMeasuringGivesNoEmptyClip() {
        K75MediaPlatform.addHevc(hevc)
        sound(4800)
        take.onClosed = { take.opens = false }
        val r = develop(ei = 0)
        assertNull(r.uri)
        assertTrue(r.summary, r.unreadable && r.summary.contains("5 of 5 frames couldn't be read"))
        assertEquals(emptyList<String>(), dir.list()!!.toList())
        assertEquals(0, take.open.get())
    }

    @Test fun aDevelopThatCantTakeItsPlaceLeavesNoPart() {
        K75MediaPlatform.addHevc(hevc)
        out.mkdirs(); File(out, "other").writeText("kept")
        val r = develop()
        assertNull(r.uri)
        assertTrue(r.summary, r.summary.contains("could not write take.mp4"))
        assertFalse(r.unreadable)
        assertEquals(listOf("take.mp4"), dir.list()!!.toList())
        assertEquals("kept", File(out, "other").readText())
    }

    @Test fun theEncodersSettingsAreNoPicture() {
        K75MediaPlatform.addHevc(hevc)
        K75MediaPlatform.behaviour(hevc).csd = "buffer"
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L, 160_000L), made(develop()).times("video"))
    }

    @Test fun theLogIsCutWhenItHasGrown() {
        K75MediaPlatform.addHevc(hevc)
        val log = File(ctx.getExternalFilesDir(null), "mcraw_log.txt").apply { writeText("x".repeat(1_000_100)) }
        val r = develop()
        made(r)
        assertTrue("${log.length()}", log.length() in 500_000..600_000)
        assertTrue(log.readText().contains(r.summary))
    }

    // ------------------------------------------------------------------ the sound

    @Test fun soundThatEndedBeforeThePictureIsNoLoss() {
        K75MediaPlatform.addHevc(hevc)
        sound(4800, take.T0 - 1_000_000_000L)
        val r = develop()
        assertEquals(-1, made(r).track("audio"))
        assertNull(r.soundLost)
    }

    @Test fun aSoundEncoderThatGivesNothingIsSaid() {
        K75MediaPlatform.addHevc(hevc)
        sound(1000)
        K75MediaPlatform.behaviour(aac).loses = 0
        val r = develop()
        assertEquals(emptyList<Long>(), made(r).times("audio"))
        assertEquals(SoundLoss(SoundLoss.FAILED, "nothing came out of the sound encoder"), r.soundLost)
    }

    @Test fun whyTheSoundIsMissingFollowsHowItEnded() {
        assertNull(McrawConvert.soundLoss(muxed = true, done = false, failure = null, encoded = false, tracked = false))
        assertEquals(SoundLoss(SoundLoss.SLOW), McrawConvert.soundLoss(muxed = false, done = false, failure = null, encoded = false, tracked = true))
        assertEquals("an error without words is named", SoundLoss(SoundLoss.FAILED, "IllegalStateException"),
            McrawConvert.soundLoss(muxed = false, done = true, failure = IllegalStateException(), encoded = false, tracked = false))
        assertEquals(SoundLoss(SoundLoss.LATE), McrawConvert.soundLoss(muxed = false, done = true, failure = null, encoded = true, tracked = false))
        assertNull(McrawConvert.soundLoss(muxed = false, done = true, failure = null, encoded = false, tracked = false))
        assertTrue("not ready" in McrawConvert.soundText(false, SoundLoss(SoundLoss.SLOW)))
        assertNull(McrawConvert.soundFor(McrawLib, ctx, src, 48_000, 0, 0))
        assertNull(McrawConvert.soundFor(McrawLib, ctx, src, 0, 2, 0))
    }

    // ------------------------------------------------------------------ parts

    @Test fun aStopThatThrowsStillHasItsReleaseAndTheNextOneIsLetGo() {
        val calls = ArrayList<String>()
        val errors = McrawConvert.letGo(RawJobs.Job("k90", 1), listOf(
            McrawConvert.Open("encoder", { calls += "stop"; error("dead") }, { calls += "release" }),
            McrawConvert.Open("surface", null, { calls += "surface"; error("gone") }),
            McrawConvert.Open("muxer", null, { calls += "muxer" })))
        assertEquals(listOf("stop", "release", "surface", "muxer"), calls)
        assertEquals(listOf("encoder: stop()" to "dead", "surface: release()" to "gone"), errors.map { it.first to it.second.message })
        assertEquals(Str.t(R.string.mcraw_stuck_refused), McrawConvert.stuckResult(null).summary)
    }

    @Test fun onlyAHardwareTenBitHevcEncoderIsPicked() {
        K75MediaPlatform.addAac("aac")
        K75MediaPlatform.addHevc("hevc.8bit", tenBit = false)
        fun hevc(name: String, encoder: Boolean, software: Boolean) {
            val level = MediaCodecInfo.CodecProfileLevel().apply {
                profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10; level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
            }
            val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder().setIsEncoder(encoder)
                .setMediaFormat(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080))
                .setProfileLevels(arrayOf(level)).setColorFormats(intArrayOf(K75MediaPlatform.P010)).build()
            ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(encoder).setIsSoftwareOnly(software).setCapabilities(caps).build())
        }
        hevc("hevc.decoder", encoder = false, software = false)
        hevc("hevc.software", encoder = true, software = true)
        assertNull(McrawConvert.pickSize(1920, 1080, 25.0))
        org.robolectric.shadows.ShadowMediaCodecList.reset()
        K75MediaPlatform.addHevc("hevc.good")
        assertEquals(Triple(1920, 1080, "hevc.good"), McrawConvert.pickSize(1920, 1080, 25.0))
        assertNull(McrawConvert.pickSize(0, 1080, 25.0))
        assertNull(McrawConvert.pickSize(1920, 0, 25.0))
        // more than the encoder takes: smaller, in the same shape
        val (w, h) = McrawConvert.pickSize(16_384, 9_216, 25.0)!!
        assertTrue("$w×$h", w < 16_384 && w % 2 == 0 && h % 2 == 0)
        assertEquals(16 / 9.0, w / h.toDouble(), 0.03)
        assertEquals("a strip one line high has no size", emptyList<Any>(), McrawConvert.sizeCandidates(5000, 1))
    }

    @Test fun aVideoEndsAFrameAfterItsLastWhateverItsRate() {
        assertEquals(140_000L, videoEndUs(100_000, 25.0))
        for (odd in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.0, 0.5)) assertEquals("$odd", 40_000L, videoEndUs(0, odd))
    }

    @Test fun aCameraMatrixThatMakesNoLightIsNotUsed() {
        val xyz = OpenDrt.M.SGAMUT3CINE_TO_XYZ
        val none = McrawConvert.cameraToOut(null, null, null, xyz)
        fun diag(a: Float, b: Float, c: Float) = floatArrayOf(a, 0f, 0f, 0f, b, 0f, 0f, 0f, c)
        assertArrayEquals("a white without light", none, McrawConvert.cameraToOut(null, diag(1f, -1f, 1f), null, xyz), 0f)
        assertArrayEquals("a forward matrix cut short", none, McrawConvert.cameraToOut(FloatArray(6) { 1f }, null, null, xyz), 0f)
        assertFalse(McrawConvert.isPlaceholderForwardMatrix(FloatArray(6) { 1f }))
        assertFalse(McrawConvert.isPlaceholderForwardMatrix(FloatArray(9)))
        // (rows that don't add up to light can't be scaled to a neutral: left as they are, never divided by nothing)
        for (m in listOf(McrawConvert.cameraToOut(diag(-1f, -1f, -1f), null, null, xyz), McrawConvert.cameraToOut(null, diag(-1f, 1f, 1f), null, xyz)))
            assertTrue(m.all { it.isFinite() } && !m.contentEquals(none))
    }
}

/** A GPU that refuses at [refuses]. */
object K90SourcesEgl {
    @Volatile var refuses = ""
    val open = AtomicInteger()
}

@Implements(EGL14::class)
class K90SourcesEglShadow {
    companion object {
        private inline fun <reified T : Any> handle(): T = ReflectionHelpers.callConstructor(T::class.java, ClassParameter.from(Long::class.javaPrimitiveType, 1L))
        @JvmStatic @Implementation fun eglGetDisplay(id: Int): EGLDisplay = handle()
        @JvmStatic @Implementation fun eglInitialize(d: EGLDisplay?, major: IntArray?, a: Int, minor: IntArray?, b: Int): Boolean { K90SourcesEgl.open.incrementAndGet(); return true }
        @JvmStatic @Implementation fun eglChooseConfig(d: EGLDisplay?, attrs: IntArray?, a: Int, configs: Array<EGLConfig?>?, c: Int, size: Int, num: IntArray?, n: Int): Boolean {
            if (K90SourcesEgl.refuses == "choose") return false
            if (K90SourcesEgl.refuses == "none") { num!![n] = 0; return true }
            configs!![c] = handle(); num!![n] = 1; return true
        }
        @JvmStatic @Implementation fun eglCreateContext(d: EGLDisplay?, c: EGLConfig?, share: EGLContext?, attrs: IntArray?, a: Int): EGLContext = handle()
        @JvmStatic @Implementation fun eglCreateWindowSurface(d: EGLDisplay?, c: EGLConfig?, win: Any?, attrs: IntArray?, a: Int): EGLSurface = handle()
        @JvmStatic @Implementation fun eglMakeCurrent(d: EGLDisplay?, draw: EGLSurface?, read: EGLSurface?, c: EGLContext?): Boolean = K90SourcesEgl.refuses != "current"
        @JvmStatic @Implementation fun eglTerminate(d: EGLDisplay?): Boolean { K90SourcesEgl.open.decrementAndGet(); return true }
    }
}

/** A GPU that can't draw ten bits: said, and everything opened before it is let go. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaMcrawShadow::class, K75MediaCodecShadow::class, K75MediaMuxerShadow::class, K90SourcesEglShadow::class,
    K75MediaEglExtShadow::class, K75MediaGlShadow::class])
class K90SourcesGpuTest {
    @After fun tearDown() { K90SourcesEgl.refuses = ""; K90SourcesEgl.open.set(0); K75MediaPlatform.reset(); RawJobs.resetForTest() }

    @Test fun aGpuThatRefusesLeavesNothingOpen() {
        val ctx = RuntimeEnvironment.getApplication()
        K75MediaPlatform.reset(); K75MediaRawTake.reset(); RawJobs.resetForTest()
        K75MediaPlatform.addHevc("k75.hevc")
        val src = Uri.fromFile(File(ctx.cacheDir, "k90gpu.mcraw").apply { writeText("raw") })
        // (made first: a folder that isn't there has no room)
        val dir = File(ctx.cacheDir, "k90-gpu").apply { deleteRecursively(); mkdirs() }
        val out = File(dir, "take.mp4")
        for ((refuses, words) in listOf("choose" to "no 10-bit EGL config", "none" to "no 10-bit EGL config", "current" to "eglMakeCurrent failed")) {
            K90SourcesEgl.refuses = refuses
            val r = McrawConvert.convert(ctx, src, out, 800) {}
            assertNull(r.uri)
            assertTrue(r.summary, r.summary.contains(words))
            assertFalse("not the file's fault", r.unreadable)
            assertEquals("EGL displays", 0, K90SourcesEgl.open.get())
            assertEquals("RAW handles", 0, K75MediaRawTake.open.get())
            assertTrue(K75MediaPlatform.codecs.all { it.released } && K75MediaPlatform.muxers.all { it.released })
            assertEquals("files left", emptyList<String>(), dir.list()!!.toList())
        }
    }
}
