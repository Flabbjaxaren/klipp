package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.Blur
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Curve
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.FilmEffect
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.GradeNodeEffect
import se.gendut.klipp.engine.HslCurve
import se.gendut.klipp.engine.HslCurves
import se.gendut.klipp.engine.HslKind
import se.gendut.klipp.engine.LiveGrades
import se.gendut.klipp.engine.LutStore
import se.gendut.klipp.engine.MotionBlur
import se.gendut.klipp.engine.MotionBlurEffect
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.Qualifier
import se.gendut.klipp.engine.Spektra
import se.gendut.klipp.engine.StabMatrix
import se.gendut.klipp.engine.Stabilization
import se.gendut.klipp.engine.Wheel
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTrack
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap

/** The grade without a panel: what is saved and read back, tracks put together, the effects it becomes, and its scopes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ColorCoverageGradeTest {
    companion object {
        @BeforeClass @JvmStatic fun data() {
            Spektra.open = { File("src/main/assets/spektrafilm/$it").inputStream() }
        }
    }

    private fun track(n: Int, t0: Double = 0.0, dt: Double = 0.1, dx: (Int) -> Float = { 0f }) =
        WindowTrack(t0, dt, FloatArray(n, dx), FloatArray(n), FloatArray(n) { 1f }, FloatArray(n) { 1f }, smooth = 0f)

    // ------------------------------------------------------------------ saved and read back

    /** Every setting of a node differs from its default: one left out of the file would come back as the default. */
    @Test fun everySettingOfANodeIsSaved() {
        val n = GradeNode(
            7, "Hud", enabled = false, lift = Wheel(0.1f, 0.2f, 0.3f), gamma = Wheel(0.2f, 0.1f, -0.1f), gain = Wheel(-0.1f, 0f, 0.2f), offset = Wheel(0f, 0.3f, 0.1f),
            contrast = 1.2f, pivot = 0.5f, sat = 0.8f, hue = 12f, temp = 0.3f, tint = -0.2f,
            curveY = Curve(listOf(0f to 0.1f, 1f to 0.9f)), curveR = Curve(listOf(0f to 0f, 0.4f to 0.5f, 1f to 1f)),
            curveG = Curve(listOf(0f to 0.05f, 1f to 1f)), curveB = Curve(listOf(0f to 0f, 1f to 0.8f)),
            hsl = HslKind.entries.foldIndexed(HslCurves()) { i, c, k -> c.with(k, HslCurve(listOf(0.1f * (i + 1) to 0.7f))) },
            mix = 0.7f, lut = LutStore.BLEACH, lutMix = 0.4f,
            qual = Qualifier(true, 120f, 40f, 0.1f, 0.9f, 0.2f, 0.8f, 0.05f, true),
            win = Window(2, 0.4f, 0.6f, 0.2f, 0.1f, 0.5f, true, track(3) { it * 0.25f }, 30f),
            blur = 0.3f, pixelate = 0.2f, drt = Drt(OpenDrt.Input.VLOG.key, 1, 1, 1, 0.5f, 12.5f, 1),
            film = Film(film = "kodak_vision3_500t", print = "kodak_2383", ev = 0.5f, halation = 3f, diffusion = "pro_mist", grain = false, effectsOnly = true),
            cache = true, denoise = 0.6f, density = 0.25f, logShadow = Wheel(master = 0.1f), logMid = Wheel(0.1f, 0f, 0f), logHi = Wheel(0f, 0.1f, 0f),
            logLow = 0.25f, logHigh = 0.75f, filmOff = Film(ev = 1f),
        )
        assertEquals(n, GradeNode.fromJson(JSONObject(n.toJson().toString())))
    }

    @Test fun anOldOrBrokenGradeIsReadAsFarAsItGoes() {
        assertEquals("nothing saved: the defaults", GradeNode(0), GradeNode.fromJson(JSONObject("{}")))
        assertEquals(ClipGrade(), ClipGrade.fromJson(null))
        val stab = Stabilization(track(4), 0.4f)
        val noNodes = ClipGrade.fromJson(ClipGrade(stab = stab).toJson().put("nodes", org.json.JSONArray()))
        assertEquals("always a node to grade in", ClipGrade(stab = stab), noNodes)
        val cut = JSONObject("""{"id":3,"lift":[0.1,0.2],"cY":[[0,0]],"lut":" "}""")
        assertEquals("a wheel, a curve and a LUT name cut short", GradeNode(3), GradeNode.fromJson(cut))
    }

    @Test fun savedStabilizationAndBlurStayWithinTheirLimits() {
        val far = JSONObject(Stabilization(track(4)).toJson().toString()).put("mode", 7).put("zmax", 9.0)
        Stabilization.fromJson(far)!!.let { assertEquals(1, it.mode); assertEquals(1.5f, it.maxZoom, 0f) }
        assertNull("no path and none asked for", Stabilization.fromJson(JSONObject("""{"str":0.5}""")))
        val again = Stabilization.fromJson(Stabilization(WindowTrack.EMPTY, 0.3f).toJson())!!
        assertTrue(again.needsAnalysis); assertEquals(0.3f, again.strength, 0f)

        val blur = JSONObject(MotionBlur(track(4), 180f, "f1").toJson().toString())
        assertEquals(MotionBlur(track(4), 180f, "f1"), MotionBlur.fromJson(blur))
        assertEquals(MotionBlur.MAX_SHUTTER, MotionBlur.fromJson(blur.put("shutter", 999))!!.shutter, 0f)
        assertEquals(MotionBlur.MIN_SHUTTER, MotionBlur(track(4)).withShutter(10f).shutter, 0f)
        assertNull(MotionBlur.fromJson(JSONObject()))
        assertTrue(MotionBlur.fromJson(MotionBlur(WindowTrack.EMPTY).toJson())!!.needsAnalysis)
        assertFalse("its own motion file is analysis enough", MotionBlur(WindowTrack.EMPTY, flow = "f1").needsAnalysis)
    }

    @Test fun aTrackFromBeforeConfidenceAndTurnIsRead() {
        val t = WindowTrack.fromJson(JSONObject("""{"t0":1.5,"dt":0.04,"x":[0,0.1],"y":[0,0.2],"s":[1,1.1],"q":[0.1]}"""))!!
        assertArrayEquals("confidence for every frame or for none", floatArrayOf(1f, 1f), t.q, 0f)
        assertArrayEquals(floatArrayOf(0f, 0f), t.r, 0f)
        assertEquals(0, t.weak)
        assertNull("a list cut short", WindowTrack.fromJson(JSONObject("""{"dt":0.04,"x":[0,0.1],"y":[0],"s":[1,1]}""")))
        assertNull(WindowTrack.fromJson(null))
        assertArrayEquals("no frames: no movement", floatArrayOf(0f, 0f, 1f, 0f), WindowTrack.EMPTY.at(3.0), 0f)
    }

    // ------------------------------------------------------------------ tracks

    /** A tracking continued at another frame rate: put on the first one's frames, from where the window was. */
    @Test fun aContinuedTrackIsResampledWhereItMeets() {
        val old = track(11) { it * 0.01f }
        val t = old.replaceFrom(track(11, t0 = 0.5, dt = 0.05) { it * 0.01f })
        assertEquals(11, t.size)
        assertEquals(0.1, t.dt, 0.0)
        for (i in 0..5) assertEquals("frame $i as before", i * 0.01f, t.dx[i], 1e-5f)
        for (i in 6..10) assertEquals("twice as fast from there", 0.05f + (i - 5) * 0.02f, t.dx[i], 1e-5f)
    }

    @Test fun aContinuedTrackAtTheEnds() {
        val old = track(5) { 0.3f }
        assertSame(old, old.replaceFrom(WindowTrack.EMPTY))
        assertSame(old, WindowTrack.EMPTY.replaceFrom(old))
        // from before the first frame: all of it is replaced
        val early = old.replaceFrom(track(3, t0 = -0.5) { it * 0.1f })
        assertEquals(-0.5, early.t0, 1e-9)
        assertEquals(3, early.size)
        assertEquals("starts where the window was placed", 0f, early.dx[0], 1e-6f)
        // from after the last frame: the gap holds the last place
        val late = old.replaceFrom(track(2, t0 = 0.7) { it * 0.1f })
        assertEquals(0.8, late.end, 1e-6)
        assertEquals(0.3f, late.at(0.6)[0], 1e-5f)
        assertEquals(0.4f, late.at(0.8)[0], 1e-5f)
    }

    /** An Undo that hands back analyses of a replaced file: those go, by identity – an equal path of another file stays. */
    @Test fun staleAnalysesGoAndSettingsStay() {
        val a = track(4) { 0.1f }; val b = track(4) { 0.2f }; val c = track(4) { 0.3f }
        val g = ClipGrade(listOf(GradeNode(1, win = Window(shape = 1, cx = 0.3f, track = a)), GradeNode(2, win = Window(shape = 2, track = c))),
            Stabilization(b, 0.8f, 1, 1.4f), mblur = MotionBlur(b, 90f, "f1"))
        fun stale(vararg t: WindowTrack): Set<Any> = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()).apply { addAll(t) }
        assertSame(g, g.withoutStale(emptySet()))
        assertSame("nothing of it is stale", g, g.withoutStale(stale(track(4) { 0.1f })))
        val out = g.withoutStale(stale(a, b))
        assertEquals(Window(shape = 1, cx = 0.3f), out.nodes[0].win)
        assertSame(c, out.nodes[1].win.track)
        assertEquals(Stabilization(WindowTrack.EMPTY, 0.8f, 1, 1.4f), out.stab)
        assertEquals(MotionBlur(WindowTrack.EMPTY, 90f), out.mblur)
        assertEquals(listOf<Any>(c), out.analyses())
    }

    // ------------------------------------------------------------------ pixels

    @Test fun redIsPickedAcrossTheHueAxisEnds() {
        val p = GradeNode(1, sat = 1.1f, qual = Qualifier.around(0.8f, 0.2f, 0.2f)).params()
        fun key(r: Float, g: Float, b: Float) = GradeNode.key(p, r, g, b, 0.5f, 0.5f)
        assertEquals(1f, key(0.8f, 0.2f, 0.2f), 1e-4f)
        assertEquals("just on the magenta side", 1f, key(0.8f, 0.2f, 0.3f), 1e-4f)
        assertEquals("just on the orange side", 1f, key(0.8f, 0.3f, 0.2f), 1e-4f)
        assertEquals(0f, key(0.2f, 0.8f, 0.2f), 1e-4f)
        assertEquals("gray has no red", 0f, key(0.5f, 0.5f, 0.5f), 1e-4f)
    }

    /** The key is shown for a node that doesn't color yet, and nothing after it is drawn over it. */
    @Test fun aKeyIsShownAlone() {
        val src = twoColorFrame()
        val left = Window(shape = 2, cx = 0.25f, rx = 0.25f, ry = 1f, soft = 0f)
        val g = ClipGrade(listOf(GradeNode(1, win = left), GradeNode(2, offset = Wheel(master = -1f))))
        val key = g.applyTo(src, keyOf = 1)
        assertEquals(Color.WHITE, key.getPixel(10, 18))
        assertEquals(Color.BLACK, key.getPixel(50, 18))
        // a node that is switched off has no key to show: the graded picture
        val off = g.copy(nodes = listOf(g.nodes[0].copy(enabled = false), g.nodes[1])).applyTo(src, keyOf = 1)
        assertEquals(g.applyTo(src).getPixel(50, 18), off.getPixel(50, 18))
        assertTrue(Color.green(off.getPixel(50, 18)) in 90..102) // (160 − a quarter of 255)
    }

    @Test fun pixelationAveragesItsBlocks() {
        fun gray(vararg v: Float) = FloatArray(v.size * 3) { v[it / 3] }
        val row = gray(0f, 1f, 0.2f, 0.6f, 1f)
        assertArrayEquals("the last block is what is left", gray(0.5f, 0.5f, 0.4f, 0.4f, 1f), Blur.apply(row, 5, 1, 0f, 2f), 1e-5f)
        val same = Blur.apply(row, 5, 1, 0.2f, 0.5f)
        assertArrayEquals("too small to see: as it was", row, same, 0f)
        assertNotSame("but never the caller's own", row, same)
    }

    @Test fun blurSpreadsEvenlyAndKeepsTheLight() {
        val n = 21
        val dot = FloatArray(n * n * 3).also { for (c in 0..2) it[(10 * n + 10) * 3 + c] = 1f }
        val out = Blur.apply(dot, n, n, 4f, 0f)
        fun at(x: Int, y: Int) = out[(y * n + x) * 3]
        assertEquals("the light is spread, not lost", 1f, (0 until n * n).map { out[it * 3] }.sum(), 1e-3f)
        assertTrue(at(10, 10) > at(12, 10) && at(12, 10) > at(15, 10))
        assertEquals(at(7, 10), at(13, 10), 1e-5f)
        assertEquals(at(10, 7), at(7, 10), 1e-5f)
        assertEquals(0f, at(0, 0), 1e-5f)
    }

    // ------------------------------------------------------------------ effects

    @Test fun theEffectsComeInTheGradesOrder() {
        val film = Film(grain = false)
        val g = ClipGrade(
            listOf(GradeNode(1, sat = 1.2f), GradeNode(2), GradeNode(3, film = film, mix = 0.5f, win = Window(shape = 1)), GradeNode(4, contrast = 1.2f, enabled = false)),
            Stabilization(track(4)), mblur = MotionBlur(track(4)),
        )
        val fx = g.effects(clip = 9L, main = true, filmRef = 1080, clock = { it / 1e6 })
        assertEquals(listOf(GradeNodeEffect::class, GradeNodeEffect::class, FilmEffect::class, StabMatrix::class, MotionBlurEffect::class), fx.map { it::class })
        val a = fx[0] as GradeNodeEffect; val b = fx[1] as GradeNodeEffect; val f = fx[2] as FilmEffect
        assertEquals(listOf(9L to 1, 9L to 3, 9L to 3), listOf(a.live, b.live, f.live))
        assertTrue("only the first counts the frames", a.main && !b.main)
        assertNull(a.link)
        assertTrue("the film is held by the node's window", b.link!!.keyed)
        assertSame(b.link, f.link)
        assertEquals(film, f.film); assertEquals(1080, f.refShort); assertEquals(0.5f, f.mix, 0f)
        // an export's values are fixed, and without the frames' time nothing can be steadied
        val fixed = g.effects()
        assertEquals(3, fixed.size)
        assertNull((fixed[0] as GradeNodeEffect).live)
        // a node that is switched off is no place to cache at
        assertEquals(0, g.copy(nodes = listOf(g.nodes[0].copy(cache = true), g.nodes[3].copy(cache = true))).cachePoint)
    }

    /** The player keeps a film pass whose settings are the same, and makes a new one for any that differ. */
    @Test fun filmPassesAreTheSameOnlyWithTheSameSettings() {
        val f = FilmEffect(Film(), 1L to 2, refShort = 1080)
        assertEquals(f, FilmEffect(Film(), 1L to 2, refShort = 1080))
        assertEquals(f.hashCode(), FilmEffect(Film(), 1L to 2, refShort = 1080).hashCode())
        for (o in listOf(FilmEffect(Film(ev = 1f), 1L to 2, refShort = 1080), FilmEffect(Film(), 1L to 3, refShort = 1080), FilmEffect(Film(), 1L to 2, refShort = 2160),
            FilmEffect(Film(), 1L to 2, refShort = 1080, mix = 0.5f), FilmEffect(Film(), 1L to 2, refShort = 1080, expandPrint = true))) assertNotEquals(f, o)
    }

    /** The stabilization on the GPU (y up, −1..1) moves a point where the pixel math (y down) moves it. */
    @Test fun theStabilizationsMatrixAgreesWithItsPixels() {
        val n = 40
        val st = Stabilization(WindowTrack(0.0, 0.04, FloatArray(n) { if (it % 2 == 0) 0.02f else -0.02f }, FloatArray(n) { if (it % 3 == 0) 0.02f else 0f }, FloatArray(n) { 1f }, FloatArray(n) { 1f },
            smooth = 0f, r = FloatArray(n) { if (it % 2 == 0) 0.03f else -0.03f }), 0.6f, 1, 1.4f)
        val m = StabMatrix(st) { us -> if (us < 0) null else us / 1e6 }
        assertEquals("the size is unchanged", androidx.media3.common.util.Size(1280, 720), m.configure(1280, 720))
        assertTrue("no time for the frame: left alone", m.getMatrix(-1).isIdentity)
        val p = floatArrayOf(0.5f, 0.25f)
        m.getMatrix(240_000).mapPoints(p)
        val q = st.transform(0.24, 1280f, 720f).map(0.5f * 640, -0.25f * 360)
        assertEquals(q[0] / 640, p[0], 1e-4f)
        assertEquals(-q[1] / 360, p[1], 1e-4f)
        assertTrue("it does move", kotlin.math.abs(p[0] - 0.5f) > 0.005f)
    }

    @Test fun liveValuesAndTheRebuildKey() {
        val id = 987_654L
        LiveGrades.put(id, GradeNode(1))
        assertNull("a neutral node has no pass to feed", LiveGrades.get(id to 1))
        val a = GradeNode(1, sat = 0.5f)
        LiveGrades.publish(mapOf(id to ClipGrade(listOf(a, GradeNode(2, contrast = 1.3f, enabled = false)))))
        assertSame(a.params(), LiveGrades.get(id to 1))
        assertNull(LiveGrades.get(id to 2))
        fun key(vararg n: GradeNode, stab: Stabilization? = null) = LiveGrades.structureOf(ClipGrade(n.toList(), stab))
        assertEquals("a value is fed live", key(a), key(a.copy(sat = 0.9f)))
        assertEquals("so are the film's", key(GradeNode(1, film = Film())), key(GradeNode(1, film = Film(ev = 1f))))
        assertNotEquals("a film is a pass more", key(a), key(a.copy(film = Film())))
        assertNotEquals("with or without its colors", key(GradeNode(1, film = Film())), key(GradeNode(1, film = Film(effectsOnly = true))))
        assertNotEquals("the steadying is fixed in its pass", key(a, stab = Stabilization(track(4), 0.2f)), key(a, stab = Stabilization(track(4), 0.3f)))
    }

    // ------------------------------------------------------------------ scopes and the clip at the playhead

    private fun flat(c: Int) = Bitmap.createBitmap(IntArray(16) { c }, 4, 4, Bitmap.Config.ARGB_8888)

    @Test fun theScopesPutAColorWhereItBelongs() {
        // red: full in the parade's first third, nothing in the other two
        val parade = ScopeMath.render(flat(Color.RED), 2)
        assertEquals(Color.RED, parade.getPixel(1, 0))
        assertEquals(Color.GREEN, parade.getPixel(5, 127))
        assertEquals(Color.BLUE, parade.getPixel(9, 127))
        assertEquals(Color.BLACK, parade.getPixel(5, 0))
        // the vectorscope: gray in the middle, red up and to the left
        val mid = ScopeMath.render(flat(Color.rgb(128, 128, 128)), 3)
        assertEquals(255, Color.green(mid.getPixel(64, 64)))
        val red = ScopeMath.render(flat(Color.RED), 3)
        assertEquals(0, Color.green(red.getPixel(64, 64)))
        assertEquals(255, Color.green(red.getPixel(50, 3)))
        // the waveform: middle gray halfway up, white at the top
        val wave = ScopeMath.render(flat(Color.rgb(128, 128, 128)), 1)
        assertEquals(255, (62..65).maxOf { Color.green(wave.getPixel(2, it)) })
        assertEquals(0, Color.green(wave.getPixel(2, 10)))
        assertEquals(255, (0..1).maxOf { Color.green(ScopeMath.render(flat(Color.WHITE), 1).getPixel(2, it)) })
    }

    @Test fun theSourceTimeUnderThePlayhead() {
        val c = ColorClip(1, "a", 10f, 14f, null, 5.0, 0, speed = 2.0)
        assertEquals(7.0, c.srcAt(11f), 1e-6)
        assertEquals("before the clip: its first frame", 5.0, c.srcAt(3f), 1e-6)
        assertEquals("after it: its end", 13.0, c.srcAt(99f), 1e-6)
        assertEquals("reversed at double speed", 11.0, c.copy(reverse = true).srcAt(11f), 1e-6)
        assertEquals("a freeze frame", 6.25, c.copy(hold = 6.25).srcAt(13f), 0.0)
    }

    @Test fun thePageWorksOnTheSelectedElseTheTopmostClip() {
        val low = ColorClip(1, "low", 0f, 10f, null, 0.0, 1); val top = ColorClip(2, "top", 4f, 6f, null, 0.0, 0); val last = ColorClip(3, "last", 10f, 12f, null, 0.0, 1)
        val clips = listOf(low, top, last)
        fun at(t: Float, sel: Long? = null) = currentColorClip(clips, EditorState().apply { playhead = t; selected = sel })
        assertSame(top, at(5f))
        assertSame("its end is the next one's", low, at(6f))
        assertSame(last, at(10f))
        assertSame("past everything: the first", low, at(50f))
        assertSame(last, at(5f, sel = 3))
        assertSame("a selection that is no picture", top, at(5f, sel = 77))
        assertNull(currentColorClip(emptyList(), EditorState()))
        assertNotNull(at(0f))
    }
}
