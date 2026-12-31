package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.*
import se.gendut.klipp.engine.TitleArt as Art

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class K90hTitleArtTest {
    private val noShadow = TitleShadow(on = false)
    private val noPlate = TitlePlate(false, 0, 0f, 0f, 0f, false, 0)
    private val base = TitleLook(shadow = noShadow, plate = noPlate, align = "l")
    private val clear = listOf(1f, 1f, 1f, 0f)

    private fun title(
        text: String = "H", look: TitleLook = base,
        color: List<Float> = listOf(1f, 1f, 1f, 1f), size: Double = 40.0,
    ) = TextSnap(text, size, 40.0, 60.0, color, look.encode())

    private fun render(t: TextSnap) = Art.draw(t, 160, 96, 1f, null)

    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also {
        b.getPixels(it, 0, b.width, 0, 0, b.width, b.height)
    }

    private fun maxAlpha(b: Bitmap) = pixels(b).maxOf { Color.alpha(it) }
    private fun count(b: Bitmap, rgb: Int) = pixels(b).count { it == (0xFF000000.toInt() or rgb) }
    private fun reds(b: Bitmap) = pixels(b).count {
        Color.alpha(it) > 200 && Color.red(it) > 200 && Color.green(it) < 40 && Color.blue(it) < 40
    }

    private fun bounds(b: Bitmap): IntArray {
        val ink = pixels(b).withIndex().filter { Color.alpha(it.value) > 128 }.map { it.index }
        assertTrue("no visible text", ink.isNotEmpty())
        return intArrayOf(
            ink.minOf { it % b.width }, ink.minOf { it / b.width },
            ink.maxOf { it % b.width }, ink.maxOf { it / b.width },
        )
    }

    @Test fun textAndOpacityControlAlpha() {
        assertEquals(255, maxAlpha(render(title())))
        assertTrue(maxAlpha(render(title(color = listOf(1f, 1f, 1f, .5f)))) in 126..128)
        assertTrue(maxAlpha(render(title(look = base.copy(opacity = .5f)))) in 126..128)
        assertEquals(0, maxAlpha(render(title(look = base.copy(opacity = 0f)))))
        assertEquals(0, Color.alpha(render(title()).getPixel(159, 0)))
    }

    @Test fun lowerThirdPlateAndAccentAreIndependent() {
        fun draw(on: Boolean, accent: Boolean) = render(title(
            "MMM", base.copy(
                template = TitleTemplate.LOWER_THIRD,
                plate = TitlePlate(on, 0x0000FF, 1f, .5f, 0f, accent, 0x00FF00),
            ), clear, 20.0,
        ))
        val both = draw(true, true)
        assertTrue(count(both, 0x0000FF) > 100)
        assertTrue(count(both, 0x00FF00) > 0)
        assertEquals(0, count(draw(true, false), 0x00FF00))
        assertEquals(0, count(draw(false, true), 0x0000FF))
        assertTrue(count(draw(false, true), 0x00FF00) > 0)
        assertEquals(0, maxAlpha(draw(false, false)))
    }

    @Test fun chapterShadeFadesFromTheMiddle() {
        val b = render(title(look = base.copy(
            template = TitleTemplate.CHAPTER,
            plate = TitlePlate(true, 0, 1f, 0f, 0f, false, 0),
        ), color = clear))
        assertTrue(Color.alpha(b.getPixel(80, 48)) > Color.alpha(b.getPixel(80, 28)))
        assertEquals(0, Color.alpha(b.getPixel(80, 5)))
        assertEquals(0, Color.alpha(b.getPixel(80, 90)))
    }

    @Test fun shadowIsOnlyDrawnWhenOn() {
        val on = TitleShadow(true, 0xFF0000, 1f, 0f, 1f, 0f, 0f)
        val without = render(title("I"))
        val with = render(title("I", base.copy(shadow = on)))
        assertEquals(0, reds(without))
        assertTrue(reds(with) > 0)
        assertTrue(bounds(with)[2] > bounds(without)[2] + 30)
    }

    @Test fun capsMatchesUppercaseText() {
        val caps = render(title("abc", base.copy(caps = true)))
        assertTrue(caps.sameAs(render(title("ABC"))))
        assertFalse(caps.sameAs(render(title("abc"))))
    }

    @Test fun cropScaleEnlargesBitmapAndInk() {
        val t = title()
        val one = render(t)
        val two = Art.draw(t, 160, 96, 2f, RectF(0f, 0f, 160f, 96f))
        assertEquals(320, two.width)
        assertEquals(192, two.height)
        bounds(one).zip(bounds(two).toList()).forEach { (a, b) ->
            assertEquals(a * 2f, b.toFloat(), 3f)
        }
    }

    @Test fun invalidSizeHasDefaultRegionAndEmptyCropIsClamped() {
        for ((w, h) in listOf(0 to 96, 160 to 0, -1 to 96, 160 to -1)) {
            assertEquals(Art.Region.FRAME, Art.region(title(), w, h))
        }
        val b = Art.draw(title(), 160, 96, 1f, RectF())
        assertEquals(1, b.width)
        assertEquals(1, b.height)
    }

    @Test fun exportMatchesPreviewWhenTextFits() {
        val t = title(size = 24.0)
        val export = OverlayRenderer.draw(Overlay.Title(t), 160, 96)
        assertTrue(export.sameAs(render(t)))
    }

    @Test fun overflowRegionMatchesReportedSize() {
        val roll = base.copy(template = TitleTemplate.ROLL)
        for (t in listOf(title("M".repeat(20)), title(List(30) { "Namn" }.joinToString("\n"), roll))) {
            val r = Art.region(t, 160, 96)
            assertTrue(r.right > 1f || Art.sizeOf(t, r, 160, 96).second > 1f)
            val b = Art.drawRegion(t, 160, 96)
            val (sw, sh) = Art.sizeOf(t, r, 160, 96)
            assertEquals(sw * 160, b.width.toFloat(), 2f)
            assertEquals(sh * 96, b.height.toFloat(), 2f)
            assertTrue(maxAlpha(b) > 0)
        }
    }

    @Test fun regionCacheHoldsAtMost32() {
        val first = title("M".repeat(12) + "0")
        val original = Art.region(first, 160, 96)
        assertTrue(original.right > 1f)
        assertSame(original, Art.region(first, 160, 96))
        for (i in 1..32) Art.region(first.copy(text = "M".repeat(12) + i), 160, 96)
        val again = Art.region(first, 160, 96)
        assertEquals(original, again)
        assertNotSame(original, again)
        val image = Art.drawRegion(first, 160, 96)
        assertEquals(again, Art.regionOf(image))
    }

    @Test fun encodingRoundTrips() {
        val look = TitleLook(
            TitleTemplate.CHAPTER, bold = false, italic = true, caps = true,
            shadow = noShadow, plate = TitlePlate(true, 0x123456, .5f, 1f, .25f, true, 0x00FF00),
            opacity = .5f, stroke = .05f, strokeColor = 0xABCDEF,
            tracking = .1f, leading = 1.5f, align = "r",
        )
        assertEquals(look, TitleLook.parse(look.encode()))
        assertEquals("a_b_c", TitleLook.parse(TitleLook(font = "a;b=c").encode()).font)
    }

    @Test fun brokenOldEncodingFallsBack() {
        assertEquals(TitleLook(), TitleLook.parse("gammalt namn"))
        val p = TitleLook.parse("klipp:mall=?;in=?;sh=1,zz;pl=1,2;op=x;le=99;al=x;;=;b")
        assertEquals(TitleTemplate.FREE, p.template)
        assertEquals(TitleAnim.NONE, p.anim)
        assertNull(p.shadow)
        assertNull(p.plate)
        assertEquals(1f, p.opacity, 0f)
        assertEquals(3f, p.leading, 0f)
        assertEquals("c", p.align)
        assertNull(TitleShadow.parse("2,1,1,1,1,1,1"))
        assertNull(TitleShadow.parse("1,zz,1,0,0,0,0"))
        assertNull(TitlePlate.parse("1,zz,1,0,0,1,0"))
    }

    @Test fun multilinePlateFollowsAlignment() {
        val plate = TitlePlate(on = true, color = 0x00FF00, opacity = 1f, padding = .2f, radius = 0f)
        fun box(align: String) = bounds(render(TextSnap(
            "HHH\nI", 20.0, 80.0, 40.0, listOf(1f, 1f, 1f, 1f),
            base.copy(plate = plate, align = align).encode(),
        )))
        val l = box("l"); val c = box("c"); val r = box("r")
        assertTrue(l[0] > c[0] && c[0] > r[0])
        assertEquals(160f, (l[0] + r[2]).toFloat(), 2f)
        assertEquals(160f, (c[0] + c[2]).toFloat(), 2f)
        for (b in listOf(c, r)) {
            assertEquals((l[2] - l[0]).toFloat(), (b[2] - b[0]).toFloat(), 2f)
            assertEquals(l[1], b[1])
            assertEquals(l[3], b[3])
        }
    }

    @Test fun capsMatchesUppercaseInEveryTemplate() {
        for (template in TitleTemplate.entries) {
            val look = base.copy(template = template, plate = TitlePlate.default(template).copy(on = true))
            val caps = render(title("abc\ndef", look.copy(caps = true)))
            assertTrue(template.key, maxAlpha(caps) > 0)
            assertTrue(template.key, caps.sameAs(render(title("ABC\nDEF", look))))
        }
    }

    @Test fun spreadWidensShadow() {
        val shadow = TitleShadow(true, 0xFF0000, 1f, 0f, 1f, 0f, 0f)
        val thin = render(title("I", base.copy(shadow = shadow)))
        val wide = render(title("I", base.copy(shadow = shadow.copy(spread = .1f))))
        assertTrue(reds(wide) > reds(thin))
    }

    @Test fun strokeAddsColoredOutline() {
        val plain = render(title("I"))
        val stroked = render(title("I", base.copy(stroke = .08f, strokeColor = 0xFF0000)))
        assertEquals(0, reds(plain))
        assertTrue(reds(stroked) > 0)
        val p = bounds(plain); val s = bounds(stroked)
        assertTrue(s[0] < p[0])
        assertTrue(s[2] > p[2])
    }

    @Test fun brokenOldStyleRendersAsFallback() {
        fun draw(style: String) = render(TextSnap(
            "H\nI", 20.0, 80.0, 30.0, listOf(1f, 1f, 1f, 1f), style,
        ))
        val old = draw("gammalt namn")
        assertTrue(maxAlpha(old) > 0)
        assertTrue(old.sameAs(draw(TitleLook().encode())))
        assertEquals(TitleLook(), TitleLook.parse("klipp:st=x;le=x;tr=x;font= "))
        val partial = draw("klipp:mall=?;in=?;sh=1,zz;pl=1,2;op=x;le=99;al=x;st=bad,zzz;tr=x;font= ;b")
        assertTrue(partial.sameAs(draw(TitleLook(leading = 3f).encode())))
    }

    @Test fun projectWithoutVideoTracksCreatesTheFirst() {
        assertEquals(TitlePlace(0, true, null), titlePlace(emptyList(), emptyList(), 0, 10, 4))
        val tracks = listOf(emptyList<FrameSpan>(), emptyList())
        assertEquals(TitlePlace(1, false, null), titlePlace(tracks, listOf(true), 0, 10, 4))
    }

    @Test fun partlyBrokenStrokeKeepsTheUsableValue() {
        val noColor = TitleLook.parse("klipp:st=0.05")
        assertEquals(.05f, noColor.stroke, 0f)
        assertEquals(0, noColor.strokeColor)
        val negative = TitleLook.parse("klipp:st=-1,ff0000")
        assertEquals(0f, negative.stroke, 0f)
        assertEquals(0xFF0000, negative.strokeColor)
    }

    @Test fun fullyTransparentShadowAndPlateLeaveNoTrace() {
        val plain = render(title("I"))
        val shadow = TitleShadow(true, 0xFF0000, 1f, 0f, 1f, 0f, 0f).copy(opacity = 0f)
        assertTrue(plain.sameAs(render(title("I", base.copy(shadow = shadow)))))
        val plate = TitlePlate(true, 0x00FF00, 0f, .2f, 0f, false, 0)
        assertTrue(plain.sameAs(render(title("I", base.copy(plate = plate)))))
    }

    @Test fun disabledChapterPlateIsNotDrawn() {
        val plate = TitlePlate(false, 0x00FF00, 1f, 0f, 0f, false, 0)
        val look = base.copy(template = TitleTemplate.CHAPTER, plate = plate)
        assertEquals(0, maxAlpha(render(title(look = look, color = clear))))
    }

    @Test fun lowerThirdPlateFitsTheThirdLine() {
        val look = base.copy(
            template = TitleTemplate.LOWER_THIRD,
            plate = TitlePlate(true, 0x0000FF, 1f, .5f, 0f, false, 0),
        )
        val second = render(title("A\nMMMMMM\nC", look, size = 20.0))
        val third = render(title("A\nC\nMMMMMM", look, size = 20.0))
        assertArrayEquals(bounds(second), bounds(third))
    }

    @Test fun overflowLeftOrAboveNeedsItsOwnRegion() {
        fun snap(text: String, x: Double, y: Double, align: String) = TextSnap(
            text, 20.0, x, y, listOf(1f, 1f, 1f, 1f), base.copy(align = align).encode(),
        )
        for (t in listOf(snap("M".repeat(12), 120.0, 60.0, "r"), snap("H", 80.0, 0.0, "c"))) {
            assertNotEquals(Art.Region.FRAME, Art.region(t, 160, 96))
            assertTrue(maxAlpha(Art.drawRegion(t, 160, 96)) > 0)
        }
    }

    @Test fun fittingRegionMatchesPlainRender() {
        val t = title(size = 24.0)
        assertEquals(Art.Region.FRAME, Art.region(t, 160, 96))
        assertTrue(render(t).sameAs(Art.drawRegion(t, 160, 96)))
    }

    @Test fun scaleEntranceKeepsTheLowerThirdAnchoredThroughOvershootAndFade() {
        val look = base.copy(template = TitleTemplate.LOWER_THIRD, anim = TitleAnim.SCALE)
        fun pose(t: Double) = TitleMotion.pose(look, t, 3.0, 1080, 1920)
        val start = pose(0.0)
        assertEquals(.4f, start.scale, .00001f)
        assertEquals(0f, start.alpha, 0f)
        val overshoot = pose(TitleMotion.IN / 3)
        assertTrue(overshoot.scale > 1f)
        assertEquals(1f, overshoot.alpha, .00001f)
        val settled = pose(1.0)
        assertEquals(1f, settled.scale, .002f)
        assertEquals(.5f, pose(3.0 - TitleMotion.OUT / 2).alpha, .00001f)
        assertEquals(0f, pose(3.0).alpha, 0f)
        for (frame in listOf(start, overshoot, settled, pose(3.0))) {
            assertEquals(-.88f, frame.anchorX, .00001f)
            assertEquals(-.72f, frame.anchorY, .00001f)
            assertEquals(0f, frame.dx, 0f)
            assertEquals(0f, frame.dy, 0f)
        }
    }

    @Test fun aSecondLineBelowTheFrameSurvivesInTheTitleBitmap() {
        val t = TextSnap("H\nH", 20.0, 80.0, 91.0, name = base.copy(align = "c").encode())
        val region = Art.region(t, 160, 96)
        assertEquals(0f, region.top, 0f)
        assertEquals(1f, region.right, 0f)
        assertTrue(region.bottom > 1f)
        val bitmap = Art.drawRegion(t, 160, 96)
        assertTrue(bounds(bitmap)[3] > 96)
    }

    @Test fun plateMeasuresTheCapitalizedSecondLine() {
        val look = base.copy(plate = TitlePlate(on = true, color = 0x00FF00, opacity = 1f))
        val automatic = render(title("i\nwww", look.copy(caps = true), size = 18.0))
        val manual = render(title("I\nWWW", look, size = 18.0))
        assertTrue(count(manual, 0x00FF00) > 0)
        assertTrue(manual.sameAs(automatic))
    }

    @Test fun aLongRollFitsTheTextureLimitWithoutLosingEitherEnd() {
        // At 601 lines the unscaled height is 17328. Float multiplication can
        // round the scaled height just above 16000, before allocation rounds up.
        for (lines in listOf(600, 601)) {
            val t = title("H" + "\n".repeat(lines - 1) + "H", base.copy(template = TitleTemplate.ROLL), size = 19.2)
            val region = Art.region(t, 160, 96)
            assertTrue(region.k > 0f && region.k < 1f)
            val bitmap = Art.drawRegion(t, 160, 96)
            try {
                assertEquals(region, Art.regionOf(bitmap))
                assertTrue("$lines lines produced ${bitmap.height}px", bitmap.height in 15999..16000)
                fun hasInk(y: Int) = (y until y + 48).any { row ->
                    (0 until bitmap.width).any { x -> Color.alpha(bitmap.getPixel(x, row)) > 128 }
                }
                assertTrue(hasInk(0))
                assertTrue(hasInk(bitmap.height - 48))
            } finally {
                bitmap.recycle()
            }
        }
    }
}
