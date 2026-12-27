package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import androidx.media3.common.OverlaySettings
import androidx.media3.effect.KlippBlend
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.BlackFade
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.CaptionSnap
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.CaptionTrackSnap
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.CornerPin
import se.gendut.klipp.engine.Follow
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.KeyframedOpacity
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.Layer
import se.gendut.klipp.engine.LayerCompositor
import se.gendut.klipp.engine.LayerPlan
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.MotionMatrix
import se.gendut.klipp.engine.Overlay
import se.gendut.klipp.engine.OverlayItem
import se.gendut.klipp.engine.OverlayRenderer
import se.gendut.klipp.engine.Placement
import se.gendut.klipp.engine.Ramp
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.Stabilization
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TimeBase
import se.gendut.klipp.engine.TimedOverlay
import se.gendut.klipp.engine.TitleFollow
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTrack
import se.gendut.klipp.engine.mapPx
import se.gendut.klipp.engine.placementOf
import se.gendut.klipp.engine.stab
import se.gendut.klipp.engine.textPoint
import se.gendut.klipp.engine.titleBoxQuad
import se.gendut.klipp.engine.toFrame
import se.gendut.klipp.engine.toSettings

/** Whole pictures as the export and the preview put them together: layers, titles and captions at the frames' own times. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class K75PropsLayersTest {
    private val w = 640
    private val h = 360
    private val nothing = TitleFollow.Data()

    @After fun unpublish() = TitleFollow.publish(emptyMap(), emptyMap(), null)

    private fun us(t: Double) = Math.round(t * 1e6)
    private fun clip(id: Long, start: Double, dur: Double) = ClipSnap(id, id, "c$id", start, dur, 0.0, 1.0, null)
    private fun seg(c: ClipSnap, ramp: Ramp? = null, flat: Boolean = false) = Seg(c.start, c.duration, SegSrc.Media(c.item, c.sourceIn, 1.0), c, ramp, flat = flat)
    private fun titleClip(text: String, start: Double, dur: Double) =
        clip(42, start, dur).copy(text = TextSnap(text, 60.0, 320.0, 180.0, name = "klipp:mall=fri;in=ingen"))
    private fun title(c: ClipSnap, fadeIn: Ramp? = null) = OverlayItem(c.start, c.end, Overlay.Title(c.text!!), c, fadeIn)

    private fun Bitmap.ink(match: (Int) -> Boolean = { Color.alpha(it) > 128 }): RectF? {
        val r = RectF(1e9f, 1e9f, -1f, -1f)
        val px = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }
        for (i in px.indices) if (match(px[i])) {
            val x = (i % width).toFloat(); val y = (i / width).toFloat()
            r.set(minOf(r.left, x), minOf(r.top, y), maxOf(r.right, x + 1), maxOf(r.bottom, y + 1))
        }
        return r.takeIf { it.right >= 0 }
    }

    // ---------------------------------------------------------------- layers

    /** A small picture upper right over a film: 1–2 s as it is, 2–3 s fading out. */
    private val inset = clip(2, 1.0, 1.0).copy(x = 480.0, y = 90.0, scale = 50.0, opacity = 80.0)
    private val stacked = LayerPlan(w, h, 4.0, listOf(
        Layer("V2", listOf(seg(inset), Seg(2.0, 1.0, SegSrc.Media(2, 1.0, 1.0), inset.copy(start = 2.0), Ramp(2.0, 3.0, 1f, 0f)))),
        Layer("V1", listOf(seg(clip(1, 0.0, 4.0).copy(opacity = 50.0)))),
    ))

    private fun LayerCompositor.alpha(layer: Int, t: Double) = getOverlaySettings(layer, us(t)).alphaScale

    @Test fun anInsetComesAndGoesOverTheFilm() {
        val c = LayerCompositor(stacked)
        assertEquals(listOf(0f, 0.8f, 0.4f, 0f), listOf(0.5, 1.5, 2.5, 3.5).map { Math.round(c.alpha(0, it) * 1000) / 1000f })
        val o = c.getOverlaySettings(0, us(1.5))
        assertEquals(0.5f, o.backgroundFrameAnchor.first, 1e-5f)
        assertEquals("up is positive", 0.5f, o.backgroundFrameAnchor.second, 1e-5f)
        assertEquals(0.5f, o.scale.first, 1e-5f)
        assertEquals(0.5f, c.alpha(1, 1.5), 1e-5f)
        assertTrue(c.describe(), "0 V2: 5 frames, raw 1500 ms → 1500 ms, opacity 80 %" in c.describe())
    }

    @Test fun theLowestLayerNeverGoesBlackFromATimeNobodyUnderstands() {
        val c = LayerCompositor(stacked)
        assertEquals("past the last clip", 1f, c.alpha(1, 4.5), 0f)
        assertEquals(1f, c.alpha(1, 900.0), 0f)
        assertEquals("an upper one is left out instead", 0f, c.alpha(0, 900.0), 0f)
        assertEquals("a layer the plan doesn't have", 0f, c.alpha(7, 1.5), 0f)
        assertTrue(c.describe(), "raw 900000 ms → ?" in c.describe())
    }

    @Test fun aBlendModeKeepsTheInsetsPlaceAndIsLeftOffTheLowestLayer() {
        val plain = LayerCompositor(stacked).getOverlaySettings(0, us(1.5))
        val c = LayerCompositor(stacked, { BlendMode.MULTIPLY }, 320, 180)
        val o = c.getOverlaySettings(0, us(1.5))
        assertEquals(BlendMode.MULTIPLY.ordinal, (o as KlippBlend.Settings).blendMode)
        fun OverlaySettings.all() = listOf(alphaScale, backgroundFrameAnchor, overlayFrameAnchor, scale, rotationDegrees, hdrLuminanceMultiplier)
        assertEquals(plain.all(), o.all())
        assertFalse(c.getOverlaySettings(1, us(1.5)) is KlippBlend.Settings)
        assertEquals("the preview's size", listOf(320, 180), c.getOutputSize(mutableListOf()).let { listOf(it.width, it.height) })
        assertEquals("the film's own", listOf(w, h), LayerCompositor(stacked).getOutputSize(mutableListOf()).let { listOf(it.width, it.height) })
    }

    @Test fun aPictureAlreadyDrawnOnBlackOnlyDissolves() {
        val flat = stacked.copy(layers = listOf(Layer("V2 transitions", listOf(seg(inset, Ramp(1.0, 2.0, 0f, 1f), flat = true))), stacked.layers[1]))
        val o = LayerCompositor(flat).getOverlaySettings(0, us(1.25))
        assertEquals("its own opacity is in the picture", 0.25f, o.alphaScale, 1e-5f)
        assertEquals(1f, o.scale.first, 0f)
        val screen = LayerCompositor(flat, { BlendMode.SCREEN }).getOverlaySettings(0, us(1.25))
        assertEquals("blended: placed and weighed as any layer", 0.2f, screen.alphaScale, 1e-5f)
        assertEquals(0.5f, screen.scale.first, 1e-5f)
    }

    @Test fun aPieceOfTheFilmRunsOnItsOwnClock() {
        val part = LayerPlanner.slice(stacked, 1.5, 2.5)
        assertEquals(1.0, part.length, 1e-9)
        assertEquals(listOf(SegSrc.Media(2, 0.5, 1.0), SegSrc.Media(2, 1.0, 1.0)), part.layers[0].segs.map { it.src })
        val c = LayerCompositor(part)
        assertEquals(0.8f, c.alpha(0, 0.25), 1e-5f)
        assertEquals("2.25 s of the film", 0.6f, c.alpha(0, 0.75), 1e-5f)
        val late = LayerPlanner.slice(stacked, 3.2, 4.0)
        assertEquals("the inset has gone", listOf("V1"), late.layers.map { it.name })
        assertFalse(late.needsCompositor)
    }

    @Test fun whatIsHiddenOrEmptyIsNotInThePicture() {
        val frozen = clip(5, 0.0, 2.0).copy(hold = 1.5)
        val snap = Snapshot(0.0, 25.0, false, false, emptyList(), SequenceSnap(w, h, 4.0, listOf(
            TrackSnap(1, "V1", false, false, listOf(frozen, clip(6, 2.0, 2.0).copy(enabled = false))),
            TrackSnap(2, "V2", false, false, listOf(clip(7, 0.0, 4.0)), enabled = false),
        ), emptyList(), captions = listOf(CaptionSnap(8, 0.0, 1.0, "Hej", 9), CaptionSnap(10, 1.0, 1.0, "  ", 9), CaptionSnap(11, 2.0, 0.0, "Ingen tid", 9)),
            captionTracks = listOf(CaptionTrackSnap(9, "Text", true, 3, style = CaptionStyle(size = 40f)))))
        val plan = LayerPlanner.plan(snap) { 10.0 }!!
        assertEquals(listOf("V1"), plan.layers.map { it.name })
        assertEquals(listOf(5L), plan.layers[0].segs.map { it.clip!!.id })
        assertEquals(listOf(5L to 1.5), LayerPlanner.stillsOf(plan))
        assertEquals(listOf(Overlay.Caption("Hej", CaptionStyle(size = 40f))), plan.overlays.map { it.overlay })
        assertNull("nothing at all", LayerPlanner.plan(snap.copy(sequence = snap.sequence!!.copy(video = emptyList(), captions = emptyList()))) { 10.0 })
        assertNull(LayerPlanner.plan(Snapshot.EMPTY) { 10.0 })
        assertTrue(LayerPlanner.stillsOf(null).isEmpty())
    }

    // ---------------------------------------------------------------- one layer: fades, moves and time

    @Test fun aFilmFadesInOnceAndNotAgainWhereItWasRenderedAhead() {
        val f = BlackFade(listOf(Ramp(0.0, 1.0, 0f, 1f), Ramp(3.0, 4.0, 1f, 0f)), TimeBase(4.0), listOf(3.5..4.0))
        fun k(t: Double) = f.getMatrix(us(t), false).also { assertEquals(listOf(it[0], it[0], 1f), listOf(it[5], it[10], it[15])) }[0]
        assertEquals(0.25f, k(0.25), 1e-5f)
        assertEquals(1f, k(2.0), 0f)
        assertEquals(0.75f, k(3.25), 1e-5f)
        assertEquals("its fade is in the picture", 1f, k(3.75), 0f)
        assertEquals(1f, k(900.0), 0f)
    }

    @Test fun aZoomAndAFadeByKeysFollowTheFrames() {
        val c = clip(1, 0.0, 2.0).copy(kf = mapOf(
            KfKeys.SCALE to listOf(Kf(0, 0.0, listOf(100.0)), Kf(1, 2.0, listOf(200.0))),
            KfKeys.OPACITY to listOf(Kf(0, 0.0, listOf(100.0)), Kf(1, 2.0, listOf(0.0))),
        ))
        fun at(t: Double) = FloatArray(2).also { MotionMatrix(c, w, h, TimeBase(2.0)).getMatrix(us(t)).mapPoints(it, floatArrayOf(0.5f, -0.2f)) }
        assertArrayEquals(floatArrayOf(0.75f, -0.3f), at(1.0), 1e-4f)
        assertArrayEquals("a time nobody understands: the clip's own size", floatArrayOf(0.5f, -0.2f), at(900.0), 1e-4f)
        val o = KeyframedOpacity(c, TimeBase(2.0))
        assertEquals(0.25f, o.getMatrix(us(1.5), false)[0], 1e-4f)
        assertEquals(1f, o.getMatrix(us(900.0), false)[0], 0f)
    }

    @Test fun framesWithAnotherClockAreReadByThePlayersPosition() {
        val big = TimeBase(10.0, 100.0)
        assertEquals("the export's offset", 102.0, big.seconds(1_000_002_000_000L)!!, 1e-9)
        assertEquals("known from then on", 102.04, big.seconds(1_000_002_040_000L)!!, 1e-9)
        val odd = TimeBase(10.0)
        assertNull(odd.seconds(500_000_000_000L))
        odd.hintUs = 3_000_000
        assertEquals("nothing fits: the player's position", 3.0, odd.seconds(500_000_000_000L)!!, 1e-9)
        assertEquals("and the next frame a frame later", 3.04, odd.seconds(500_000_040_000L)!!, 1e-9)
        odd.hintUs = -1
        assertEquals(3.08, odd.seconds(500_000_080_000L)!!, 1e-9)
        odd.hintUs = 8_000_000
        assertEquals("after a seek to frames that say it themselves", 8.0, odd.seconds(8_000_000L)!!, 1e-9)
    }

    // ---------------------------------------------------------------- titles

    @Test fun aTitleShowsInItsTimeAndIsDrawnOnce() {
        val c = titleClip("Hav", 1.0, 2.0)
        val items = listOf(title(c, Ramp(1.0, 2.0, 0f, 1f)), OverlayItem(0.0, 4.0, Overlay.Caption("Texten")))
        val o = TimedOverlay(items, false, w, h, TimeBase(4.0))
        assertEquals("before it", listOf(1, 0f), listOf(o.getBitmap(us(0.5)).width, o.getOverlaySettings(us(0.5)).alphaScale))
        assertEquals(0.5f, o.getOverlaySettings(us(1.5)).alphaScale, 1e-4f)
        assertEquals(1f, o.getOverlaySettings(us(2.5)).alphaScale, 1e-4f)
        assertSame(o.getBitmap(us(1.5)), o.getBitmap(us(2.5)))
        assertNotNull("its letters", o.getBitmap(us(1.5)).ink())
        assertEquals("a time nobody understands", listOf(1, 0f), listOf(o.getBitmap(us(900.0)).width, o.getOverlaySettings(us(900.0)).alphaScale))
        assertEquals("the captions have their own", "Texten", (TimedOverlay(items, true, w, h, TimeBase(4.0)).at(1.5)!!.overlay as Overlay.Caption).text)
    }

    @Test fun aPinnedTitleLiesOnItsSurfaceAndLooksDimmerInHlg() {
        val item = title(titleClip("SKYLT", 0.0, 4.0), Ramp(0.0, 1.0, 0f, 1f))
        TitleFollow.publish(emptyMap(), emptyMap(), null, mapOf(42L to CornerPin(floatArrayOf(0.1f, 0.1f, 0.4f, 0.1f, 0.4f, 0.4f, 0.1f, 0.4f))))
        fun drawn(hlg: Boolean) = TimedOverlay(listOf(item), false, w, h, TimeBase(4.0), hlg).let { o ->
            val s = o.getOverlaySettings(us(0.5))
            assertEquals("only its fade: the place is in the picture", listOf(0.5f, 0f, 1f), listOf(s.alphaScale, s.backgroundFrameAnchor.first, s.scale.first))
            val b = o.getBitmap(us(1.0))
            assertSame("one picture used over again", b, o.getBitmap(us(2.0)))
            assertEquals(listOf(w, h), listOf(b.width, b.height))
            val ink = b.ink()!!
            assertTrue("$ink", ink.left > 0.07f * w && ink.right < 0.43f * w && ink.top > 0.07f * h && ink.bottom < 0.43f * h)
            assertTrue("fills it", ink.width() > 0.25f * w && ink.height() > 0.25f * h)
            IntArray(w * h).also { b.getPixels(it, 0, w, 0, 0, w, h) }.filter { Color.alpha(it) == 255 }.maxOf { Color.green(it) }
        }
        val sdr = drawn(false)
        assertEquals(255, sdr)
        assertTrue("SDR white below the signal's top", drawn(true) in 150..230)
    }

    @Test fun theBoxAroundATitleMovesGrowsAndTurnsWithIt() {
        val c = titleClip("Ram", 0.0, 4.0)
        val q = titleBoxQuad(c, 1.0, w, h)!!
        val moved = titleBoxQuad(c.copy(x = 384.0, y = 144.0), 1.0, w, h)!!
        for (i in 0 until 8) assertEquals(q[i] + if (i % 2 == 0) 0.1f else -0.1f, moved[i], 1e-4f)
        fun top(a: FloatArray) = kotlin.math.hypot((a[2] - a[0]) * w, (a[3] - a[1]) * h)
        assertEquals(2 * top(q), top(titleBoxQuad(c.copy(scale = 200.0), 1.0, w, h)!!), 0.1f)
        val turned = titleBoxQuad(c.copy(rotation = 90.0), 1.0, w, h)!!
        assertEquals(top(q), top(turned), 0.1f)
        assertEquals("the top edge runs down the right side", turned[0], turned[2], 1e-3f)
        assertTrue(turned[3] > turned[1])
        val pin = floatArrayOf(0.1f, 0.1f, 0.4f, 0.1f, 0.4f, 0.4f, 0.1f, 0.4f)
        TitleFollow.publish(emptyMap(), emptyMap(), null, mapOf(42L to CornerPin(pin)))
        assertArrayEquals(pin, titleBoxQuad(c, 1.0, w, h)!!, 0f)
        assertNull("a film clip has none", titleBoxQuad(clip(1, 0.0, 1.0), 0.5, w, h))
    }

    /** The object moves 0.01 of the width right and grows 1 % a frame, from 2 s in the file. */
    private val track = WindowTrack(2.0, 0.04, FloatArray(100) { it * 0.01f }, FloatArray(100), FloatArray(100) { 1f + it * 0.01f }, FloatArray(100) { 1f }, smooth = 0f)
    private val film = ClipSnap(7, 1, "A", 10.0, 4.0, 2.0, 1.0, null)

    @Test fun aNameStaysWithThePersonItFollows() {
        val item = title(titleClip("Namn", 10.4, 3.0))
        val grades = mapOf(7L to ClipGrade(listOf(GradeNode(1, win = Window(shape = 1, track = track)))))
        fun follow(f: Follow) = item.copy(follow = TitleFollow.Data(mapOf(42L to f), grades, mapOf(7L to film), w, h))
        val still = placementOf(item.copy(follow = nothing), 11.2, w, h)
        val along = placementOf(follow(Follow(7, 1)), 11.2, w, h)
        assertEquals("20 frames: a fifth of the width", still.bgX + 0.4f, along.bgX, 1e-4f)
        assertEquals(still.copy(bgX = along.bgX), along)
        val grown = placementOf(follow(Follow(7, 1, scale = true)), 11.2, w, h)
        assertEquals(1.3f / 1.1f, grown.scale / still.scale, 1e-4f)
        val (px, py) = textPoint(item.clip!!.text!!, w, h).let { (x, y) -> (x + 1f) / 2f * w to (1f - y) / 2f * h }
        assertArrayEquals("it grows around its own letters", along.mapPx(px, py, w, h), grown.mapPx(px, py, w, h), 0.05f)
        assertEquals("a clip that is gone moves nothing", still, placementOf(item.copy(follow = TitleFollow.Data(mapOf(42L to Follow(99, 1)), grades, mapOf(7L to film), w, h)), 11.2, w, h))
    }

    @Test fun aBoxDrawnOnThePictureIsFoundInTheClipsOwn() {
        val shake = WindowTrack(2.0, 0.04, FloatArray(100) { kotlin.math.sin(it * 0.9).toFloat() * 0.01f }, FloatArray(100), FloatArray(100) { 1f }, FloatArray(100) { 1f }, smooth = 0f)
        val st = Stabilization(shake, strength = 1f, mode = 1, maxZoom = 1.5f)
        val zoomed = film.copy(scale = 200.0)
        fun publish(g: ClipGrade) = TitleFollow.publish(emptyMap(), mapOf(7L to g),
            Snapshot(0.0, 25.0, false, false, emptyList(), SequenceSnap(1920, 1080, 14.0, listOf(TrackSnap(1, "V1", false, false, listOf(zoomed))), emptyList())))
        val before = TitleFollow.revision
        publish(ClipGrade())
        assertEquals(listOf(before + 1, 1920, 1080), listOf(TitleFollow.revision, TitleFollow.width, TitleFollow.height))
        assertArrayEquals(floatArrayOf(0.625f, 0.5f), TitleFollow.pointToClip(7, 11.0, 0.75f, 0.5f)!!, 1e-4f)
        assertArrayEquals(floatArrayOf(0.625f, 0.5f, 0.1f, 0.05f), TitleFollow.toClip(7, 11.0, 0.75f, 0.5f, 0.2f, 0.1f)!!, 1e-4f)
        publish(ClipGrade(stab = st))
        val p = TitleFollow.pointToClip(7, 11.0, 0.7f, 0.3f)!!
        val a = requireNotNull(st.transform(zoomed.sourceAt(11.0), 1920f, 1080f))
        val back = stab(a, p[0], p[1], 1920, 1080).let { zoomed.toFrame(it[0], it[1], 1920, 1080) }
        assertArrayEquals("through the stabilization and back", floatArrayOf(0.7f, 0.3f), back, 1e-3f)
        assertArrayEquals(p, TitleFollow.toClip(7, 11.0, 0.7f, 0.3f, 0.2f, 0.1f)!!.copyOf(2), 1e-6f)
        assertNull(TitleFollow.pointToClip(99, 11.0, 0.5f, 0.5f))
        assertNull(TitleFollow.toClip(99, 11.0, 0.5f, 0.5f, 0.1f, 0.1f))
        assertNull(TitleFollow.pieceAt(99, 11.0))
    }

    @Test fun aTurnedTitleHasItsAnchorTurnedForTheExport() {
        val o = Placement(-0.5f, 0f, 0.2f, 0.1f, 0f, 90f, 2f).toSettings(2f)
        assertEquals(0f, o.overlayFrameAnchor.first, 1e-5f)
        assertEquals(-1f, o.overlayFrameAnchor.second, 1e-5f)
        assertEquals("opacity within bounds, never no size at all", listOf(1f, 0.001f), listOf(o.alphaScale, o.scale.first))
        assertEquals(-0.5f, Placement(-0.5f, 0f, 0f, 0f, 1f, 0f, 1f).toSettings(2f).overlayFrameAnchor.first, 0f)
    }

    // ---------------------------------------------------------------- captions

    private fun caption(text: String, st: CaptionStyle, word: Int = -1, shift: Float = 0f) = OverlayRenderer.draw(Overlay.Caption(text, st, word, shift), w, h)

    @Test fun aCaptionIsDrawnInsideTheBoxTheScreenShowsForIt() {
        val base = CaptionStyle()
        val looks = listOf(base, base.copy(align = "left", anchor = "top"), base.copy(align = "right", anchor = "middle"),
            base.copy(background = false, outline = 6f), base.copy(background = false, outline = 4f, align = "left"),
            base.copy(centerY = 0.3f), base.copy(wordColor = Color.RED, wordZoom = 1.5f, align = "right"))
        for (st in looks) {
            val box = OverlayRenderer.captionBounds("Vi ses\nvid havet", st, w, h)!!
            val ink = caption("Vi ses\nvid havet", st, word = 1).ink()!!
            assertTrue("$st: $ink in $box", ink.left >= box.left - 2 && ink.top >= box.top - 2 && ink.right <= box.right + 2 && ink.bottom <= box.bottom + 2)
            assertTrue("$st: a box no larger than needed", ink.width() > box.width() * 0.6f && ink.height() > box.height() * 0.5f)
        }
        fun box(st: CaptionStyle, shift: Float = 0f) = OverlayRenderer.captionBounds("Hav", st, w, h, shift)!!
        assertTrue(box(base.copy(anchor = "top")).bottom < h * 0.25f && box(base).top > h * 0.75f)
        assertEquals(0.3f * h, box(base.copy(centerY = 0.3f)).centerY(), 4f)
        assertEquals("clear of another track's", box(base).top - 0.2f * h, box(base, -0.2f).top, 0.01f)
        assertTrue(box(base.copy(align = "left")).centerX() < w / 2 && box(base.copy(align = "right")).centerX() > w / 2)
    }

    @Test fun onlyTheWordBeingSpokenIsMarked() {
        val st = CaptionStyle(wordColor = Color.RED, wordZoom = 1.4f, outline = 3f)
        val text = "Vi ses\nvid havet"
        fun red(word: Int) = caption(text, st, word).ink { it == Color.RED }
        val middle = OverlayRenderer.captionBounds(text, st, w, h)!!
        assertTrue("on the first line", red(1)!!.bottom < middle.centerY() + 4)
        val third = red(2)!!
        assertTrue("the count goes on into the second", third.top > middle.centerY() - 4)
        assertTrue("left of the next word", third.centerX() < red(3)!!.centerX())
        assertNull("between words", red(-1))
        assertNull("a word that isn't there", red(9))
    }

    @Test fun longLinesWrapAndEmptyOnesDrawNothing() {
        val text = "en två tre fyra fem sex sju åtta"
        val wide = OverlayRenderer.captionBounds(text, CaptionStyle(), w, h)!!
        val narrow = OverlayRenderer.captionBounds(text, CaptionStyle(wrapWidth = 0.25f), w, h)!!
        val pad = OverlayRenderer.captionPad(CaptionStyle(), h)
        assertTrue("$narrow", narrow.width() <= 0.25f * w + 2 * pad + 1 && narrow.height() > wide.height())
        assertEquals("one word can't be broken", 1, listOf(CaptionStyle(background = false, wrapWidth = 0.2f)).map { st ->
            val one = OverlayRenderer.captionBounds("Midsommarstångsresning", st, w, h)!!
            assertTrue(one.width() > 0.2f * w)
            Math.round(one.height() / OverlayRenderer.captionBounds("Hav", st, w, h)!!.height())
        }.single())
        assertNull(OverlayRenderer.captionBounds("\n", CaptionStyle(), w, h))
        assertNull(caption("\n", CaptionStyle()).ink())
        assertEquals(listOf(5.4f, 2f, 0f), listOf(CaptionStyle(), CaptionStyle(background = false, outline = 6f), CaptionStyle(background = false)).map { OverlayRenderer.captionPad(it, h) })
    }
}
