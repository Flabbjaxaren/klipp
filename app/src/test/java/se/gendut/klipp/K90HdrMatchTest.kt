package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.media3.transformer.Composition
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import se.gendut.klipp.engine.*
import java.nio.ByteBuffer
import kotlin.math.*

/** Reads a 12×12 picture whose light is [light] of (item, second) for the pattern's 0..1, as HLG or Rec.709 code values. */
@Implements(value = VideoStill::class, isInAndroidSdk = false)
class K90HdrStills {
    @Implementation fun grabFrame(context: Context, uri: Uri, sec: Double, box: Int, waitMs: Long, hdrMode: Int, hlg: Boolean, startUs: Long?, videoExpansion: Boolean): VideoStill.Frame? {
        reads++
        val f = light(uri.lastPathSegment!!.substringBeforeLast(".").toLong(), sec) ?: return null
        val hi = ByteBuffer.allocate(576); val lo = ByteBuffer.allocate(576)
        for (y in 0..11) for (x in 0..11) {
            val l = f((5 * x + 7 * y) % 12 / 11.0)
            val s = l.pow(1 / 1.2)
            val v = if (!hlg) l.pow(1 / 2.4) else if (s <= 1 / 12.0) sqrt(3 * s) else .17883277 * ln(12 * s - .28466892) + .55991073
            val code = ((v - HoldImage.LO) / (HoldImage.HI - HoldImage.LO) * 65535).roundToInt()
            for (c in 0..3) { val i = ((11 - y) * 12 + x) * 4 + c; hi.put(i, (code shr 8).toByte()); lo.put(i, code.toByte()) }
        }
        return VideoStill.Frame(12, 12, hi, lo)
    }
    companion object { var reads = 0; var light: (Long, Double) -> ((Double) -> Double)? = { _, _ -> null } }
}

/** Neighbouring SDR and HDR shots of one scene in the HLG export: the SDR one gets the power that brings it to the other. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90HdrStills::class])
class K90HdrMatchTest {
    private val uris = (1L..8L).associateWith { Uri.parse("file:///media/$it.mp4") } + (9L to Uri.parse("file:///media/9.png"))
    private val gl = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    private val on = ExportSettings(hlg = true, matchShots = true)
    private val film = GradeNode(1, film = Film())
    private val sdr = clip(11, 1, 0.0); private val hdr = clip(12, 2, 2.0)

    private fun clip(id: Long, item: Long, start: Double) = ClipSnap(id, item, "c$id", start, 2.0, 1.0, 1.0, null)
    private fun scene(power: Double): (Double) -> Double = { p -> (.006 * 50.0.pow(p)).pow(power) }
    private fun powers(of: (Long, Double) -> Double?) { K90HdrStills.light = { item, sec -> of(item, sec)?.let(::scene) } }

    /** Odd items are SDR, even ones HDR; 7 and 8 can't be read. */
    @Before fun setUp() { (1L..6L).forEach { Perf.hdrForTest(uris[it]!!, it % 2 == 0L) }; K90HdrStills.reads = 0; powers { i, _ -> if (i % 2 == 0L) .9 else 1.0 } }
    @After fun tearDown() { (1L..6L).forEach { Perf.hdrForTest(uris[it]!!, null) }; K90HdrStills.light = { _, _ -> null } }

    private fun match(vararg clips: ClipSnap, grades: Map<Long, ClipGrade> = emptyMap(), settings: ExportSettings = on, mode: Int = gl, seen: Boolean = true, uriOf: (Long) -> Uri? = { uris[it] }) = runBlocking {
        val track = TrackSnap(3, "V1", false, false, clips.toList(), enabled = seen)
        HlgMatch.analyze(RuntimeEnvironment.getApplication(), Snapshot(0.0, 25.0, false, false, emptyList(), SequenceSnap(1920, 1080, 8.0, listOf(track), emptyList())), uriOf, grades, settings, mode)
    }
    private fun only(id: Long, power: Double, got: Map<Long, Float>) { assertEquals(setOf(id), got.keys); assertEquals(power, got[id]!!.toDouble(), 2e-3) }

    @Test fun theSdrShotFollowsItsHdrNeighbourOnEitherSide() {
        only(11, .9, match(hdr, sdr, clip(13, 3, 1.0).copy(enabled = false)))
        assertEquals("both shots at both ends", 4, K90HdrStills.reads)
        only(11, .9, match(hdr.copy(start = 0.0), sdr.copy(start = 2.0)))
        val both = arrayOf(hdr.copy(start = 0.0), sdr.copy(start = 2.0), clip(14, 4, 4.0))
        powers { i, _ -> when (i) { 2L -> .9; 4L -> .92; else -> 1.0 } }
        only(11, .91, match(*both))
        powers { i, _ -> when (i) { 2L -> .9; 4L -> .96; else -> 1.0 } }
        assertEquals("the neighbours disagree", emptyMap<Long, Float>(), match(*both))
    }

    @Test fun aSharedFilmLookIsMatchedInItsOwnLightAndLeftWhenAlreadyRight() {
        val look = mapOf(11L to ClipGrade(listOf(film)), 12L to ClipGrade(listOf(film)))
        only(11, .9, match(sdr, hdr, grades = look))
        powers { _, _ -> 1.0 }
        assertEquals(emptyMap<Long, Float>(), match(sdr, hdr, grades = look))
        only(11, 1.0, match(sdr, hdr))
    }

    @Test fun shotsThatCannotBeComparedAreNotEvenRead() {
        val none = emptyMap<Long, Float>()
        val text = TextSnap("T", 100.0, null, null)
        for (b in listOf(hdr.copy(start = 2.1), hdr.copy(item = 1), hdr.copy(text = text), hdr.copy(hold = 1.0), hdr.copy(duration = .4), hdr.copy(reverse = true),
            hdr.copy(speed = 2.0), hdr.copy(item = 3), hdr.copy(item = 8), hdr.copy(item = 9), hdr.copy(item = 99))) assertEquals("$b", none, match(sdr, b))
        for (item in listOf(7L, 9L, 99L)) assertEquals("$item", none, match(sdr.copy(item = item), hdr))
        assertEquals(none, match(sdr, hdr, grades = mapOf(11L to ClipGrade(listOf(film)))))
        assertEquals("hidden track", none, match(sdr, hdr, seen = false))
        for (s in listOf(on.copy(hlg = false), on.copy(matchShots = false))) assertEquals(none, match(sdr, hdr, settings = s))
        assertEquals(none, match(sdr, hdr, mode = Composition.HDR_MODE_KEEP_HDR))
        assertEquals(0, K90HdrStills.reads)
    }

    @Test fun shotsThatChangeOrCannotBeReadGetNoPower() {
        val none = emptyMap<Long, Float>()
        for (missing in listOf(1L, 2L)) { powers { i, _ -> if (i == missing) null else 1.0 }; assertEquals("item $missing", none, match(sdr, hdr)) }
        // (the ends are read at 1.4 and 2.6 s in the file)
        powers { i, sec -> if (i == 1L) 1.0 else if (sec > 2) .95 else .982 }
        assertEquals("the ends give different powers", none, match(sdr, hdr))
        for (changing in listOf(1L, 2L)) {
            powers { i, sec -> if (i == changing && sec > 2) .9 else 1.0 }
            assertEquals("the light changes in $changing", none, match(sdr, hdr))
        }
        powers { i, _ -> if (i == 1L) 1.0 else .7 }
        assertEquals("more than a stop apart", none, match(sdr, hdr))
        K90HdrStills.light = { i, _ -> if (i == 1L) scene(1.0) else { p -> scene(1.0)(1 - p) } }
        assertEquals("another picture", none, match(sdr, hdr))
    }

    @Test fun localOrMovingLooksKeepTheEditorsDecision() {
        val one = ClipGrade(listOf(film)); val path = WindowTrack.EMPTY
        assertTrue(HlgMatch.compatible(null, ClipGrade()))
        assertTrue("a node that does nothing", HlgMatch.compatible(one, ClipGrade(listOf(film, GradeNode(2)))))
        assertFalse(HlgMatch.compatible(null, one))
        for (g in listOf(one.copy(stab = Stabilization(path)), one.copy(mblur = MotionBlur(path)), one.copy(layer = LayerFx()), ClipGrade(listOf(film, GradeNode(2, sat = .5f))),
            ClipGrade(listOf(film.copy(qual = Qualifier(on = true)))), ClipGrade(listOf(film.copy(win = Window(shape = 1)))),
            ClipGrade(listOf(film.copy(film = Film(input = "apple")))), ClipGrade(listOf(GradeNode(1, sat = .5f))))) assertFalse("$g", HlgMatch.compatible(g, g))
    }
}
