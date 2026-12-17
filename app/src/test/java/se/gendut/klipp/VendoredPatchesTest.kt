package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Patches in the vendored Media3 effect module (third_party/media3-effect, KLIPP.md) that a Media3 upgrade must carry
 * over: each is checked in the source, so an upgrade that drops one fails here instead of in a user's export.
 */
class VendoredPatchesTest {
    private fun src(name: String): String {
        val dir = listOf("../third_party/media3-effect/src/main/java/androidx/media3/effect", "third_party/media3-effect/src/main/java/androidx/media3/effect")
            .map(::File).first { it.isDirectory }
        return File(dir, name).readText()
    }

    /**
     * Texture unit 0 is made active again after every pass and every composite: the passes of a composition share one GL
     * context, and a unit left active by a LUT pass lost the next layer's frames from the export (2026-12-09).
     */
    @Test fun textureUnitZeroIsActiveAgainAfterEveryPass() {
        val base = src("BaseGlShaderProgram.java")
        val draw = base.indexOf("drawFrame(inputTexture.texId, presentationTimeUs);")
        assertTrue("BaseGlShaderProgram draws", draw > 0)
        val after = base.substring(draw, draw + 400)
        assertTrue("unit 0 after the pass", after.contains("KlippPrecision.restoreTextureUnit") && after.contains("glActiveTexture(GLES20.GL_TEXTURE0)"))
        val comp = src("DefaultCompositorGlProgram.java")
        val end = comp.indexOf("GLES20.glDisable(GLES20.GL_BLEND);\n    // Klipp: unit 0 active again")
        assertTrue("unit 0 after the composite", end > 0)
        assertTrue(src("KlippPrecision.java").contains("public static volatile boolean restoreTextureUnit = true;"))
    }

    /**
     * Titles and captions (SDR pictures, KlippSdrOverlay) are drawn on HDR video as text is, with their own matrix – taken
     * for Ultra HDR pictures they needed a gain map and stopped an export that keeps HDR (GitHub #25, 2026-12-16).
     */
    @Test fun sdrPictureOverlaysAreDrawnAsTextOnHdr() {
        val p = src("OverlayShaderProgram.java")
        assertTrue("typed as text", p.contains("if (overlay instanceof TextOverlay || overlay instanceof KlippSdrOverlay) {"))
        assertTrue("its own matrix", p.contains("luminanceMatrix = ((KlippSdrOverlay) overlay).sdrToHdrMatrix();"))
        assertTrue(src("KlippSdrOverlay.java").contains("float[] sdrToHdrMatrix();"))
    }

    /**
     * The compositor takes HDR input (an export that keeps HDR with clips on several layers; Media3 refused it), in
     * floating point – its output textures and a blend mode's copy of the image so far (2026-12-16).
     */
    @Test fun theCompositorTakesHdrInFloatingPoint() {
        val c = src("DefaultVideoCompositor.java")
        assertTrue("no refusal", !c.contains("\"HDR input is not supported.\""))
        assertTrue("float textures for HDR", c.contains("outputTexturePool.klippRequireHighPrecision();") && c.contains("compositorGlProgram.klippHdr = true;"))
        assertTrue(src("TexturePool.java").contains("public void klippRequireHighPrecision() {"))
        assertTrue(src("DefaultCompositorGlProgram.java").contains("GlUtil.createTexture(w, h, KlippPrecision.use(klippHdr))"))
    }

    /** PQ's linear light in full precision from the EOTF on: in mediump Adreno made everything under 0.6 cd/m² black (2026-12-16). */
    @Test fun hdrClipsGoStraightIntoTheHlgExport() {
        val dir = listOf("../third_party/media3-effect/src/main/java/androidx/media3/effect", "third_party/media3-effect/src/main/java/androidx/media3/effect").map(::File).first { it.isDirectory }
        assertTrue(File(dir, "KlippHlgPass.java").isFile)
        val sw = File(dir, "InputSwitcher.java").readText()
        assertTrue(sw.contains("KlippHlgPass.applies(klippHlgPass, inputColorInfo, outputColorInfo)") && sw.contains("KlippHlgPass.HLG_OUT"))
        val vfp = File(dir, "DefaultVideoFrameProcessor.java").readText()
        assertTrue(vfp.contains("inputSwitcher.setKlippHlgPass(KlippHlgPass.marked(inputStreamInfo.effects));"))
        assertTrue(vfp.contains("((KlippHlgPass) klippE).hlgSignal : ((KlippHlgPass) klippE).sdrToHlg") && vfp.contains("((KlippHlgPass.Aware) klippE).forHlgSignal()"))
    }

    /** A full-range HDR file's black is 0: upstream took the limited range's 0.0625 off it too – 64 codes too dark (2026-12-17). */
    @Test fun fullRangeHdrKeepsItsBlack() {
        val raw = listOf("../third_party/media3-effect/src/main/res/raw", "third_party/media3-effect/src/main/res/raw").map(::File).first { it.isDirectory }
        val sh = File(raw, "fragment_shader_transformation_external_yuv_es3.glsl").readText()
        assertTrue(sh.contains("vec3 yuvOffset = vec3(uKlippFullRange == 1 ? 0.0 : 0.0625, 0.5, 0.5);"))
        val dir = listOf("../third_party/media3-effect/src/main/java/androidx/media3/effect", "third_party/media3-effect/src/main/java/androidx/media3/effect").map(::File).first { it.isDirectory }
        assertTrue(File(dir, "DefaultShaderProgram.java").readText().contains("\"uKlippFullRange\", inputColorInfo.colorRange == C.COLOR_RANGE_FULL ? 1 : 0);"))
    }

    @Test fun pqAndHlgMeetThroughTheHlgOotf() {
        val raw = listOf("../third_party/media3-effect/src/main/res/raw", "third_party/media3-effect/src/main/res/raw").map(::File).first { it.isDirectory }
        val sh = File(raw, "fragment_shader_transformation_external_yuv_es3.glsl").readText()
        assertTrue(sh.contains("uniform int uKlippOotf;") && sh.contains("vec4(klippOotf(scaleHdrLuminance(opticalColorBt2020)), 1.0)"))
        val dir = File(raw.parentFile.parentFile, "java/androidx/media3/effect")
        val dsp = File(dir, "DefaultShaderProgram.java").readText()
        assertTrue(dsp.contains("\"uKlippOotf\", klippOotf(inputColorInfo.colorTransfer, outputColorInfo, klippFinalTransfer)"))
        assertTrue(File(dir, "DefaultVideoFrameProcessor.java").readText().contains("inputSwitcher.setKlippFinalTransfer(outputColorInfo.colorTransfer);"))
        // the math: PQ's 203 cd/m² reference white lands at BT.2408's 75 % HLG through the inverse OOTF (70 % without)
        val a = 0.17883277; val b = 0.28466892; val c = 0.55991073
        fun hlg(x: Double) = if (x <= 1.0 / 12) Math.sqrt(3 * x) else a * kotlin.math.ln(12 * x - b) + c
        assertEquals(0.75, hlg(0.203 * Math.pow(0.203, 1 / 1.2 - 1)), 0.002)
        assertEquals(0.697, hlg(0.203), 0.002)
    }

    @Test fun pqToneMappingGoesByLuminance() {
        val raw = listOf("../third_party/media3-effect/src/main/res/raw", "third_party/media3-effect/src/main/res/raw").map(::File).first { it.isDirectory }
        for (name in listOf("fragment_shader_transformation_external_yuv_es3.glsl", "fragment_shader_transformation_hdr_internal_es3.glsl")) {
            val s = File(raw, name).readText()
            assertTrue(name, s.contains("highp float luminance = max(dot(linearRgbBt2020, vec3(0.2627, 0.6780, 0.0593)), 0.0);"))
            assertTrue(name, s.contains("linearRgbBt2020 = luminance > 0.0 ? linearRgbBt2020 * (nits / luminance) : vec3(0.0);"))
            assertTrue(name, !s.contains("float nits = linearRgbBt2020.y;"))
        }
        // the curve (a model of the shader's): no NaN for a pixel without green, black stays black, ordinary light unchanged
        fun curve(n: Double): Double {
            val maxIn = 1000.0; val maxOut = 500.0
            val x1 = maxOut * 0.75; val y1 = x1; val x2 = x1 + (maxIn - x1) / 2; val y2 = y1 + (maxOut - y1) * 0.75
            val h12 = x2 - x1; val h23 = maxIn - x2; val m1 = (y2 - y1) / h12; val m3 = (maxOut - y2) / h23; val m2 = (m1 + m3) / 2
            val v = n.coerceIn(0.0, maxIn)
            return when {
                v < x1 -> v
                v < x2 -> { val t = (v - x1) / h12; (y1 * (1 + 2 * t) + h12 * m1 * t) * (1 - t) * (1 - t) + (y2 * (3 - 2 * t) + h12 * m2 * (t - 1)) * t * t }
                else -> { val t = (v - x2) / h23; (y2 * (1 + 2 * t) + h23 * m2 * t) * (1 - t) * (1 - t) + (maxOut * (3 - 2 * t) + h23 * m3 * (t - 1)) * t * t }
            }
        }
        fun map(r: Double, g: Double, b: Double): DoubleArray {
            val y = maxOf(0.2627 * r + 0.678 * g + 0.0593 * b, 0.0)
            return if (y > 0) doubleArrayOf(r, g, b).map { it * curve(y) / y }.toDoubleArray() else doubleArrayOf(0.0, 0.0, 0.0)
        }
        val blue = map(0.0, 0.0, 10000.0)
        assertTrue(blue.none { it.isNaN() } && blue[2] > 0)
        assertTrue(map(0.0, 0.0, 0.0).all { it == 0.0 })
        val grey = map(100.0, 100.0, 100.0)
        assertTrue(grey.all { kotlin.math.abs(it - 100.0) < 1e-9 })
    }

    @Test fun hdrLightIsHighPrecisionFromTheEotf() {
        val dir = listOf("../third_party/media3-effect/src/main/res/raw", "third_party/media3-effect/src/main/res/raw").map(::File).first { it.isDirectory }
        for (name in listOf("fragment_shader_transformation_external_yuv_es3.glsl", "fragment_shader_transformation_hdr_internal_es3.glsl")) {
            val s = File(dir, name).readText()
            assertTrue(name, s.contains("highp vec3 scaleHdrLuminance(highp vec3 inputColor)"))
            assertTrue(name, s.contains("highp vec3 opticalColorBt2020 =") && s.contains("highp vec4 opticalColor =") &&
                s.contains("highp vec4 transformedColors =") && s.contains("highp vec3 clampedColors ="))
        }
    }
}
