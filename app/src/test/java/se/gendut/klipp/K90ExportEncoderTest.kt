package se.gendut.klipp

import android.content.Context
import android.content.ContextWrapper
import android.graphics.SurfaceTexture
import android.media.*
import android.media.MediaCodecInfo.CodecProfileLevel
import android.opengl.*
import android.os.BatteryManager
import android.os.PowerManager
import android.view.Surface
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import se.gendut.klipp.engine.EncoderProbe
import se.gendut.klipp.engine.EncoderProbe.Spec
import java.time.Duration
import java.util.concurrent.*

/** A phone whose H.264 encoder answers with [encode] once every picture is drawn; [fail] names the EGL or GL step that fails. */
object K90ExportPhone {
    class Out(val us: Long, val size: Int = 100, val flags: Int = 0)

    @Volatile var fail = ""
    @Volatile var heat = 0
    @Volatile var encode: (List<Long>) -> List<Out> = { t -> t.map { Out(it) } }
    @Volatile var onSwap: (Int) -> Unit = {}
    @Volatile var onSignal: () -> Unit = {}
    @Volatile var onIdle: () -> Unit = {}
    /** The end of the stream comes out. */
    @Volatile var ends = true
    /** How far Android's clock goes at each empty answer, once the encoder has all its pictures or is stuck. */
    @Volatile var tickMs = 0L
    @Volatile var waiting = false
    @Volatile var gone = CountDownLatch(1)
    @Volatile var timeNs = 0L
    @Volatile var glChecks = 0
    val timesUs = CopyOnWriteArrayList<Long>()
    val pictures = CopyOnWriteArrayList<Int>()
    val outs = LinkedBlockingQueue<Out>()
    val configured = ConcurrentHashMap<String, MediaFormat>()
    val configureErrors = ConcurrentHashMap<String, RuntimeException>()
    @Volatile private var deadline = 0L

    fun reset() {
        fail = ""; heat = 0; encode = { t -> t.map { Out(it) } }; onSwap = {}; onSignal = {}; onIdle = {}; ends = true; tickMs = 0
        waiting = false; gone = CountDownLatch(1); glChecks = 0
        timesUs.clear(); pictures.clear(); outs.clear(); configured.clear(); configureErrors.clear(); ShadowMediaCodecList.reset()
        deadline = System.nanoTime() + 30_000_000_000L
    }

    fun idle() {
        check(System.nanoTime() < deadline) { "the drawing never ended" }
        if (waiting) { onIdle(); ShadowSystemClock.advanceBy(Duration.ofMillis(tickMs)) }
    }

    fun hang() { waiting = true; gone.await(20, TimeUnit.SECONDS) }

    fun codec(name: String, level: Int = CodecProfileLevel.AVCLevel51, profile: Int = CodecProfileLevel.AVCProfileHigh, modes: String = "VBR,CBR", encodes: Boolean = true) {
        val format = MediaFormat.createVideoFormat("video/avc", 1920, 1080).apply { setString("feature-bitrate-modes", modes) }
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder().setMediaFormat(format).setIsEncoder(encodes)
            .setProfileLevels(arrayOf(CodecProfileLevel().also { it.profile = profile; it.level = level }))
            .setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)).build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(encodes).setCapabilities(caps).build())
    }

    inline fun <reified T : Any> handle(id: Long = 1L): T = ReflectionHelpers.callConstructor(T::class.java, ClassParameter.from(Long::class.javaPrimitiveType, id))
}

@Implements(MediaCodec::class)
class K90ExportCodecShadow {
    private val p = K90ExportPhone
    private var codec = ""
    private var formatSaid = false
    private fun listed() = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
    private fun made(name: String, isType: Boolean) { codec = if (isType) listed().first { it.isEncoder && name in it.supportedTypes }.name else name }

    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean) = made(name, isType)
    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean, pid: Int, uid: Int) = made(name, isType)
    @Implementation fun getName(): String = codec
    @Implementation fun getCanonicalName(): String = codec
    @Implementation fun getCodecInfo(): MediaCodecInfo = listed().first { it.name == codec }
    @Implementation fun configure(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
        p.configureErrors[codec]?.let { throw it }
        p.configured[codec] = format!!
    }
    @Implementation fun createInputSurface(): Surface = Surface(SurfaceTexture(1))
    @Implementation fun start() = Unit
    @Implementation fun stop() = p.gone.countDown()
    @Implementation fun release() = p.gone.countDown()
    @Implementation fun signalEndOfInputStream() {
        try {
            p.onSignal()
            p.outs += p.encode(p.timesUs.toList())
            if (p.ends) p.outs += K90ExportPhone.Out(0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        } finally { p.waiting = true }
    }
    @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        if (!formatSaid) { formatSaid = true; return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED }
        val o = p.outs.poll(2, TimeUnit.MILLISECONDS)
        if (o == null) { p.idle(); return MediaCodec.INFO_TRY_AGAIN_LATER }
        info.set(0, o.size, o.us, o.flags)
        return 0
    }
    @Implementation fun releaseOutputBuffer(index: Int, render: Boolean) = Unit
    @Implementation fun getOutputFormat(): MediaFormat = MediaFormat.createVideoFormat("video/avc", 1920, 1080)
}

@Implements(EGL14::class)
class K90ExportEglShadow {
    companion object {
        private val p = K90ExportPhone
        private fun ok(step: String) = p.fail != step
        @JvmStatic @Implementation fun eglGetError(): Int = 0x3003
        @JvmStatic @Implementation fun eglGetDisplay(id: Int): EGLDisplay = p.handle()
        @JvmStatic @Implementation fun eglInitialize(d: EGLDisplay?, major: IntArray?, a: Int, minor: IntArray?, b: Int): Boolean = ok("eglInitialize")
        @JvmStatic @Implementation fun eglChooseConfig(d: EGLDisplay?, attrs: IntArray?, a: Int, configs: Array<EGLConfig?>?, c: Int, size: Int, num: IntArray?, n: Int): Boolean {
            configs!![c] = p.handle(); num!![n] = if (ok("noConfig")) 1 else 0
            return ok("eglChooseConfig")
        }
        @JvmStatic @Implementation fun eglCreateContext(d: EGLDisplay?, c: EGLConfig?, share: EGLContext?, attrs: IntArray?, a: Int): EGLContext = p.handle(if (ok("eglCreateContext")) 1 else 0)
        @JvmStatic @Implementation fun eglCreateWindowSurface(d: EGLDisplay?, c: EGLConfig?, win: Any?, attrs: IntArray?, a: Int): EGLSurface = p.handle(if (ok("eglCreateWindowSurface")) 1 else 0)
        @JvmStatic @Implementation fun eglMakeCurrent(d: EGLDisplay?, draw: EGLSurface?, read: EGLSurface?, c: EGLContext?): Boolean = ok("eglMakeCurrent")
        @JvmStatic @Implementation fun eglSwapBuffers(d: EGLDisplay?, s: EGLSurface?): Boolean {
            p.onSwap(p.timesUs.size)
            if (!ok("eglSwapBuffers") || p.gone.count == 0L) return false
            p.timesUs += p.timeNs / 1000
            return true
        }
    }
}

@Implements(EGLExt::class)
class K90ExportEglExtShadow {
    companion object {
        @JvmStatic @Implementation fun eglPresentationTimeANDROID(d: EGLDisplay?, s: EGLSurface?, time: Long): Boolean {
            K90ExportPhone.timeNs = time
            return K90ExportPhone.fail != "eglPresentationTimeANDROID"
        }
    }
}

@Implements(GLES20::class)
class K90ExportGlShadow {
    companion object {
        private val p = K90ExportPhone
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = if (p.fail == "shader") 0 else 1 }
        @JvmStatic @Implementation fun glGetShaderInfoLog(shader: Int): String = "bad line"
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) { out[at] = if (p.fail == "program") 0 else 1 }
        @JvmStatic @Implementation fun glGetProgramInfoLog(program: Int): String = "bad link"
        @JvmStatic @Implementation fun glUniform1i(location: Int, x: Int) { p.pictures += x }
        @JvmStatic @Implementation fun glGetError(): Int = if (p.fail == "gl${p.glChecks++}") 0x502 else 0
    }
}

@Implements(PowerManager::class)
class K90ExportHeatShadow { @Implementation fun getCurrentThermalStatus(): Int = K90ExportPhone.heat }

/** The probe's run itself, behind the test-build gate: what it counts, and that every fault ends it, named and let go. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90ExportCodecShadow::class, K90ExportEglShadow::class, K90ExportEglExtShadow::class, K90ExportGlShadow::class, K90ExportHeatShadow::class])
class K90ExportEncoderTest {
    private val c: Context = RuntimeEnvironment.getApplication()
    private val p = K90ExportPhone
    private val battery get() = shadowOf(c.getSystemService(BatteryManager::class.java))
    private val none = EGL14.EGL_NO_CONTEXT to EGL14.EGL_NO_SURFACE

    @Before fun setUp() {
        phone()
        EGL14.EGL_NO_CONTEXT = p.handle(0); EGL14.EGL_NO_SURFACE = p.handle(0)
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 80)
    }

    @After fun tearDown() { p.reset(); EGL14.EGL_NO_CONTEXT = none.first; EGL14.EGL_NO_SURFACE = none.second }

    private fun phone() { p.reset(); p.codec(EncoderProbe.QTI) }

    /** The private run (the public door is shut outside the test build), marked as going on the way the door does it. */
    private fun run(spec: Spec, context: Context = c): JSONObject {
        val type = EncoderProbe::class.java.declaredClasses.single { it.simpleName == "Run" }
        val run = type.getDeclaredConstructor(Spec::class.java).apply { isAccessible = true }.newInstance(spec)
        ReflectionHelpers.setStaticField(EncoderProbe::class.java, "run", run)
        try {
            return EncoderProbe::class.java.getDeclaredMethod("encode", Context::class.java, type).apply { isAccessible = true }.invoke(EncoderProbe, context, run) as JSONObject
        } finally { ReflectionHelpers.setStaticField(EncoderProbe::class.java, "run", null) }
    }

    @Test fun aWholeFilmIsCountedInAnyOutputOrder() {
        p.encode = { t -> listOf(K90ExportPhone.Out(0, 12, MediaCodec.BUFFER_FLAG_CODEC_CONFIG), K90ExportPhone.Out(t[0], 1000, MediaCodec.BUFFER_FLAG_KEY_FRAME),
            K90ExportPhone.Out(t[2], 300), K90ExportPhone.Out(t[1], 200), K90ExportPhone.Out(0, 0), K90ExportPhone.Out(t[3], 500)) }
        val o = run(Spec(frames = 4, startUs = 1000, mbps = 8.0, gopSec = 2f))
        assertTrue("$o", o.getBoolean("ok") && o.getBoolean("released") && o.getBoolean("eos_out") && o.isNull("stopped"))
        val want = mapOf("frames_out" to 4, "frames_drawn" to 4, "bytes" to 2000, "config_bytes" to 12, "empty_buffers" to 1, "keyframes" to 1,
            "pts_backward" to 1, "missing" to 0, "gap_runs" to 0, "first_pts_us" to 1000, "last_pts_us" to 121_000, "past_2g_at_output" to -1)
        assertEquals(want, want.mapValues { o.getInt(it.key) })
        assertEquals("2000 bytes in 4 pictures at 25 a second", 0.1, o.getDouble("mbps"), 1e-9)
        assertEquals(listOf(1000L, 41_000L, 81_000L, 121_000L), p.timesUs.toList())
        assertEquals(listOf(0, 1, 2, 3), p.pictures.toList())
        val f = p.configured.getValue(EncoderProbe.QTI)
        assertEquals(listOf(8_000_000, 25, CodecProfileLevel.AVCProfileHigh, CodecProfileLevel.AVCLevel51),
            listOf(MediaFormat.KEY_BIT_RATE, MediaFormat.KEY_FRAME_RATE, MediaFormat.KEY_PROFILE, MediaFormat.KEY_LEVEL).map(f::getInteger))
        assertTrue("a rate the encoder lists", f.getInteger(MediaFormat.KEY_OPERATING_RATE) in 25..1000)
    }

    @Test fun lostDoubledAndForeignPicturesAreNamed() {
        p.encode = { t -> listOf(K90ExportPhone.Out(t[1], 100, MediaCodec.BUFFER_FLAG_PARTIAL_FRAME), K90ExportPhone.Out(t[1], 50), K90ExportPhone.Out(t[2]),
            K90ExportPhone.Out(t[5]), K90ExportPhone.Out(t[5]), K90ExportPhone.Out(t[6] + 7)) }
        val o = run(Spec(frames = 8))
        assertFalse(o.getBoolean("ok"))
        val gaps = o.getJSONArray("gaps").let { a -> List(a.length()) { a.getJSONObject(it) } }
        assertEquals(listOf(0 to 1, 3 to 2, 6 to 2), gaps.map { it.getInt("frame") to it.getInt("count") })
        assertTrue(gaps.first().isNull("before") && gaps.last().isNull("after"))
        assertEquals("both parts of the picture", 150, gaps.first().getJSONObject("after").getInt("size"))
        assertEquals(listOf(2, 5), listOf("before", "after").map { gaps[1].getJSONObject(it).getInt("frame") })
        assertEquals("[200000,240007]", o.getJSONArray("odd_pts").toString())
        assertEquals(listOf(5, 1, 1, 1), listOf("missing", "duplicates", "foreign_pts", "partial_buffers").map(o::getInt))
    }

    @Test fun longListsAreCutButTheCountsAreWhole() {
        p.encode = { t -> t.filterIndexed { i, _ -> i % 2 == 0 }.let { e -> (e + e + e.map { it + 1 }).map { K90ExportPhone.Out(it) } } }
        val o = run(Spec(frames = 220))
        assertEquals(listOf(110, 110, 110), listOf("gap_runs", "duplicates", "foreign_pts").map(o::getInt))
        assertEquals(listOf(100, 100), listOf("gaps", "odd_pts").map { o.getJSONArray(it).length() })
    }

    @Test fun thePictureThatPassesTwoGigabytesIsNoted() {
        p.encode = { t -> t.map { K90ExportPhone.Out(it, 1_500_000_000) } }
        val o = run(Spec(frames = 3))
        assertEquals(4_500_000_000L, o.getLong("bytes"))
        assertEquals(1, o.getInt("past_2g_at_output"))
    }

    @Test fun everyFailedDrawingStepIsNamedAndTheStreamStillEnds() {
        val egl = listOf("eglInitialize", "eglChooseConfig", "eglCreateContext", "eglCreateWindowSurface", "eglMakeCurrent").associateWith { "$it: EGL error 0x3003" }
        val steps = egl + mapOf("noConfig" to "eglChooseConfig: EGL error 0x3003", "shader" to "shader: bad line", "program" to "program: bad link",
            "gl0" to "picture 0: GL error 0x502", "eglPresentationTimeANDROID" to "eglPresentationTimeANDROID, picture 0: EGL error 0x3003",
            "eglSwapBuffers" to "eglSwapBuffers, picture 0: EGL error 0x3003", "gl1" to "the last picture: GL error 0x502")
        for ((step, said) in steps) {
            phone(); p.fail = step
            val o = run(Spec(frames = 1))
            assertEquals(step, said, o.getString("draw_error"))
            assertEquals(step, if (step == "gl1") 1 else 0, o.getInt("frames_out"))
            assertTrue(step, !o.getBoolean("ok") && o.getBoolean("eos_out") && o.getBoolean("released"))
        }
        phone(); p.onSwap = { throw IllegalArgumentException() }
        assertEquals("IllegalArgumentException", run(Spec(frames = 1)).getString("draw_error"))
    }

    @Test fun anEndThatCantBeSignalledStallsAndKeepsTheFirstError() {
        for ((step, said) in listOf("" to "signalEndOfInputStream: no surface", "gl1" to "the last picture: GL error 0x502")) {
            phone(); p.fail = step; p.tickMs = 1000; p.onSignal = { error("no surface") }
            val o = run(Spec(frames = 1, stallSec = 1))
            assertEquals(said, o.getString("draw_error"))
            assertEquals("stalled: nothing in or out for 1 s (end of stream sent: false)", o.getString("stopped"))
            assertTrue(o.getBoolean("released"))
        }
    }

    /** A swap or an end that waits for the encoder comes loose when the encoder goes: no drawing error of its own. */
    @Test fun aStuckEncoderIsLetGo() {
        for (stuck in listOf("swap", "signal")) {
            phone(); p.tickMs = 1000
            if (stuck == "swap") p.onSwap = { if (it == 1) p.hang() } else p.onSignal = { p.hang(); error("released") }
            val o = run(Spec(frames = 3, stallSec = 1))
            assertEquals(stuck, if (stuck == "swap") 1 else 3, o.getInt("frames_drawn"))
            assertTrue(stuck, o.getString("stopped").startsWith("stalled") && o.isNull("draw_error") && o.getBoolean("released") && !o.getBoolean("eos_sent"))
        }
    }

    @Test fun timeAndHeatEndARunThatGoesOn() {
        p.ends = false; p.tickMs = 1000
        val late = run(Spec(frames = 2, timeoutSec = 1, stallSec = 120))
        assertEquals("timeout after 1 s", late.getString("stopped"))
        assertTrue("every picture came, the end didn't", late.getInt("missing") == 0 && !late.getBoolean("ok") && late.getLong("ms") > 1000)
        phone(); p.ends = false; p.tickMs = 5000
        var idles = 0
        p.onIdle = { if (++idles == 3) p.heat = PowerManager.THERMAL_STATUS_SEVERE }
        assertEquals("too hot (thermal status 3)", run(Spec(frames = 2, stallSec = 120)).getString("stopped"))
    }

    @Test fun aRunIsSeenAndCancelledFromOutside() {
        var seen: JSONObject? = null
        p.onSwap = { if (it == 2) { seen = EncoderProbe.status().getJSONObject("running"); assertTrue(EncoderProbe.cancel()) }; Thread.sleep(1) }
        val o = run(Spec(frames = 5000))
        assertEquals(listOf(5000, 2), listOf("frames", "drawn").map { seen!!.getInt(it) })
        assertEquals("cancelled", o.getString("stopped"))
        assertTrue(o.getInt("frames_drawn") < 5000 && o.isNull("draw_error") && o.getBoolean("released"))
        assertTrue("nothing left to cancel", EncoderProbe.status().isNull("running") && !EncoderProbe.cancel())
        if (!BuildConfig.TEST_HOOKS) assertEquals("test builds only", assertThrows(IllegalStateException::class.java) { EncoderProbe.encode(c, Spec()) }.message)
    }

    @Test fun aFlatOrHotPhoneStartsNoEncoder() {
        battery.setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 5)
        val flat = run(Spec(frames = 1))
        assertEquals("IllegalStateException: battery at 5 %", flat.getString("stopped"))
        assertTrue(p.configured.isEmpty() && flat.getInt("frames_drawn") == 0 && flat.getBoolean("released"))
        battery.setIsCharging(true)
        assertTrue("charging", run(Spec(frames = 1)).getBoolean("ok"))
        phone(); p.heat = PowerManager.THERMAL_STATUS_SEVERE
        assertEquals("IllegalStateException: too hot (thermal status 3)", run(Spec(frames = 1)).getString("stopped"))
        val bare = object : ContextWrapper(c) {
            override fun getSystemService(name: String): Any? = if (name == Context.BATTERY_SERVICE || name == Context.POWER_SERVICE) null else super.getSystemService(name)
        }
        assertTrue("a phone that says neither", run(Spec(frames = 1), bare).getBoolean("ok"))
    }

    @Test fun theEncoderIsTheOneAskedForAndMustListHighAndVbr() {
        p.reset()
        p.codec(EncoderProbe.QTI, encodes = false); p.codec("first", level = CodecProfileLevel.AVCLevel31); p.codec("main", profile = CodecProfileLevel.AVCProfileMain); p.codec("cbr", modes = "CBR")
        fun stopped(name: String) = run(Spec(frames = 1, codec = name)).getString("stopped")
        assertEquals("a decoder of that name is none", "first", run(Spec(frames = 1)).getString("codec"))
        assertEquals("1080p not listed: as fast as possible", Int.MAX_VALUE, p.configured.getValue("first").getInteger(MediaFormat.KEY_OPERATING_RATE))
        assertEquals("IllegalStateException: main doesn't list H.264 High", stopped("main"))
        assertEquals("IllegalStateException: cbr doesn't list VBR", stopped("cbr"))
        assertEquals("IllegalStateException: ${EncoderProbe.QTI} doesn't list VBR", stopped(EncoderProbe.QTI))
        phone(); run(Spec(frames = 1, operatingRate = 0))
        assertFalse(p.configured.getValue(EncoderProbe.QTI).containsKey(MediaFormat.KEY_OPERATING_RATE))
        phone(); run(Spec(frames = 1, operatingRate = 333))
        assertEquals(333, p.configured.getValue(EncoderProbe.QTI).getInteger(MediaFormat.KEY_OPERATING_RATE))
        val int = Int::class.javaPrimitiveType
        val busy = ReflectionHelpers.callConstructor(MediaCodec.CodecException::class.java, ClassParameter.from(int, -1010), ClassParameter.from(int, 0), ClassParameter.from(String::class.java, "busy"))
        p.configureErrors[EncoderProbe.QTI] = busy
        assertEquals("CodecException: busy (${busy.diagnosticInfo})", stopped(""))
    }
}
