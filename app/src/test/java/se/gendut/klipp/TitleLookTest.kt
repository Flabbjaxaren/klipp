package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.TitleAnim
import se.gendut.klipp.engine.TitleLook
import se.gendut.klipp.engine.TitlePlate
import se.gendut.klipp.engine.TitleShadow
import se.gendut.klipp.engine.TitleTemplate

/** The title's look in the text layer's name: style and shadow saved and read back; older titles unchanged. */
class TitleLookTest {
    @Test fun olderTitlesKeepTheirLook() {
        val l = TitleLook.parse("klipp:mall=kapitel;in=studs;font=Serif")
        assertEquals(TitleTemplate.CHAPTER, l.template); assertEquals(TitleAnim.BOUNCE, l.anim); assertEquals("Serif", l.font)
        assertTrue(l.bold); assertTrue(!l.italic); assertTrue(!l.caps); assertNull(l.shadow)
        // the template's own shadow as before: soft under chapter text, none on the lower third's plate
        assertTrue(l.shadowOrDefault.on)
        assertTrue(!TitleLook(TitleTemplate.LOWER_THIRD).shadowOrDefault.on)
        // an unchanged look writes the same string as before
        assertEquals("klipp:mall=kapitel;in=studs;font=Serif", l.encode())
    }

    @Test fun styleAndShadowRoundTrip() {
        val sh = TitleShadow(true, 0x123456, 0.8f, 45f, 0.1f, 0.2f, 0.05f)
        val l = TitleLook(TitleTemplate.FREE, TitleAnim.FADE, "Playfair Display", bold = false, italic = true, caps = true, shadow = sh)
        val r = TitleLook.parse(l.encode())
        assertEquals(l.copy(shadow = null), r.copy(shadow = null))
        val s = r.shadow!!
        assertEquals(0x123456, s.color); assertEquals(0.8f, s.opacity, 1e-3f); assertEquals(45f, s.angle, 0.05f)
        assertEquals(0.1f, s.distance, 1e-4f); assertEquals(0.2f, s.blur, 1e-4f); assertEquals(0.05f, s.spread, 1e-4f)
        assertEquals(TitleShadow.OFF, TitleLook.parse(l.copy(shadow = TitleShadow.OFF).encode()).shadow)
    }

    @Test fun brokenShadowFallsBackToTheTemplate() {
        assertNull(TitleLook.parse("klipp:mall=fri;in=ingen;sh=1,zz").shadow)
    }

    @Test fun olderTitlesHaveNoOutline() {
        val l = TitleLook.parse("klipp:mall=fri;in=ingen")
        assertEquals(0f, l.stroke, 0f)
        assertEquals(0x000000, l.strokeColor)
        assertEquals(1f, l.opacity, 0f)
    }

    @Test fun brokenOutlineFallsBackPerPart() {
        fun check(st: String, width: Float, color: Int) {
            val l = TitleLook.parse("klipp:mall=fri;in=ingen;st=$st;i=1")
            assertEquals(st, width, l.stroke, 1e-6f)
            assertEquals(st, color, l.strokeColor)
            assertTrue(st, l.italic)
        }
        check("", 0f, 0x000000)
        check("0.02", 0.02f, 0x000000)
        check("0.02,", 0.02f, 0x000000)
        check("0.02,zz", 0.02f, 0x000000)
        check("zz,ff0000", 0f, 0xFF0000)
        check("-1,00ff00", 0f, 0x00FF00)
    }

    @Test fun opacityAndStyleRoundTripTogether() {
        val l = TitleLook(
            TitleTemplate.FREE, TitleAnim.FADE, "Serif",
            bold = false, italic = true, caps = true,
            opacity = 0.5f, stroke = 0.02f, strokeColor = 0x00FF00,
        )
        assertEquals(l, TitleLook.parse(l.encode()))
    }

    @Test fun brokenOrOutOfRangeOpacity() {
        fun opacity(op: String) = TitleLook.parse("klipp:mall=fri;op=$op").opacity
        assertEquals(1f, opacity("zz"), 0f)
        assertEquals(1f, opacity("2"), 0f)
        assertEquals(0f, opacity("-1"), 0f)
    }

    @Test fun titleAtExactLimitDoesNotFadeOut() {
        val motion = se.gendut.klipp.engine.TitleMotion
        val dur = motion.IN + motion.OUT
        val look = TitleLook(anim = TitleAnim.FADE)
        for (t in listOf(dur - motion.OUT / 2, dur)) {
            assertEquals(1f, motion.pose(look, t, dur, 1920, 1080).alpha, 0f)
        }
    }

    @Test fun titleJustOverLimitFadesOut() {
        val motion = se.gendut.klipp.engine.TitleMotion
        val dur = motion.IN + motion.OUT + 0.001
        val look = TitleLook(anim = TitleAnim.FADE)
        fun alpha(t: Double) = motion.pose(look, t, dur, 1920, 1080).alpha
        assertEquals(1f, alpha(dur - motion.OUT), 1e-5f)
        assertEquals(0.5f, alpha(dur - motion.OUT / 2), 1e-5f)
        assertEquals(0f, alpha(dur), 1e-5f)
    }

    @Test fun titleWithoutAnimationNeverFadesOut() {
        val motion = se.gendut.klipp.engine.TitleMotion
        val dur = motion.IN + motion.OUT + 0.001
        val pose = motion.pose(TitleLook(anim = TitleAnim.NONE), dur, dur, 1920, 1080)
        assertEquals(1f, pose.alpha, 0f)
    }

    @Test fun nonFiniteShadowFieldRejectsShadow() {
        val valid = "1,112233,0.500,45.0,0.1000,0.2000,0.3000".split(',')
        for (i in 2..6) for (v in listOf("NaN", "Infinity", "-Infinity", "1e99")) {
            val s = valid.toMutableList().also { it[i] = v }.joinToString(",")
            assertNull(s, TitleShadow.parse(s))
            assertNull(s, TitleLook.parse("klipp:mall=kapitel;sh=$s").shadow)
        }
    }

    @Test fun nonFinitePlateFieldRejectsPlate() {
        val valid = "1,112233,0.500,0.250,0.750,1,445566".split(',')
        for (i in 2..4) for (v in listOf("NaN", "Infinity", "-Infinity", "1e99")) {
            val s = valid.toMutableList().also { it[i] = v }.joinToString(",")
            assertNull(s, TitlePlate.parse(s))
            assertNull(s, TitleLook.parse("klipp:mall=kapitel;pl=$s").plate)
        }
    }

    @Test fun nonFiniteLookFieldsUseDefaults() {
        for (v in listOf("NaN", "Infinity", "-Infinity", "1e99")) {
            val l = TitleLook.parse("klipp:op=$v;st=$v,ff0000;tr=$v;le=$v")
            assertEquals(v, 1f, l.opacity, 0f)
            assertEquals(v, 0f, l.stroke, 0f)
            assertEquals(v, 0f, l.tracking, 0f)
            assertEquals(v, 1f, l.leading, 0f)
            assertEquals(v, 0xff0000, l.strokeColor)
        }
    }

    @Test fun finiteStyleIsUnchanged() {
        val shadow = TitleShadow(true, 0x112233, 0.5f, 45f, 0.1f, 0.2f, 0.3f)
        val plate = TitlePlate(true, 0x112233, 0.5f, 0.25f, 0.75f, true, 0x445566)
        val l = TitleLook.parse("klipp:sh=${shadow.encode()};pl=${plate.encode()};op=0.5;st=0.1,ff0000;tr=-0.2;le=1.5")
        assertEquals(shadow, l.shadow)
        assertEquals(plate, l.plate)
        assertEquals(0.5f, l.opacity, 0f)
        assertEquals(0.1f, l.stroke, 0f)
        assertEquals(-0.2f, l.tracking, 0f)
        assertEquals(1.5f, l.leading, 0f)

        val clamped = TitleLook.parse("klipp:op=2;st=-1;le=9")
        assertEquals(1f, clamped.opacity, 0f)
        assertEquals(0f, clamped.stroke, 0f)
        assertEquals(3f, clamped.leading, 0f)
    }
}
