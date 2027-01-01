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

    /** HDR samples are taken to P010's scale before the matrix: a GPU that reads code / 1020 turned grays magenta (2026-12-24). */
    @Test fun hdrSamplesAreTakenToP010sScale() {
        val raw = listOf("../third_party/media3-effect/src/main/res/raw", "third_party/media3-effect/src/main/res/raw").map(::File).first { it.isDirectory }
        val sh = File(raw, "fragment_shader_transformation_external_yuv_es3.glsl").readText()
        assertTrue(sh.contains("uniform float uKlippYuvScale;") && sh.contains("texture(uTexSampler, vTexSamplingCoord).xyz * uKlippYuvScale;"))
        assertTrue(src("DefaultShaderProgram.java").contains("setFloatUniform(\"uKlippYuvScale\", KlippYuv.hdrSampleScale(inputColorInfo));"))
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

    @Test fun hdrSamplersUseTheSameDisplayTransform() {
        val raw = listOf("../third_party/media3-effect/src/main/res/raw", "third_party/media3-effect/src/main/res/raw").map(::File).first { it.isDirectory }
        for (name in listOf("fragment_shader_transformation_external_yuv_es3.glsl", "fragment_shader_transformation_hdr_internal_es3.glsl")) {
            val s = File(raw, name).readText()
            assertTrue(name, s.contains("// KLIPP_VIDEO_COLOR"))
            assertTrue(name, s.contains("videoSdr(display)"))
        }
        val shader = androidx.media3.effect.KlippVideoColor.GLSL
        assertTrue(shader.contains("if (y <= 0.0) return vec3(0.0)"))
        assertTrue(shader.contains("dot(rgb, videoLuma)"))
        assertTrue(src("DefaultShaderProgram.java").contains("KlippVideoColor.GLSL"))
    }

    @Test fun hdrLightIsHighPrecisionFromTheEotf() {
        val dir = listOf("../third_party/media3-effect/src/main/res/raw", "third_party/media3-effect/src/main/res/raw").map(::File).first { it.isDirectory }
        for (name in listOf("fragment_shader_transformation_external_yuv_es3.glsl", "fragment_shader_transformation_hdr_internal_es3.glsl")) {
            val s = File(dir, name).readText()
            assertTrue(name, s.contains("highp vec3 scaleHdrLuminance(highp vec3 inputColor)"))
            assertTrue(name, s.contains("highp vec3 opticalColorBt2020 =") && s.contains("highp vec4 opticalColor =") &&
                s.contains("highp vec4 transformedColors =") && s.contains("highp vec3 clampedColors ="))
            // (nothing mediump goes into the EOTF either, see pqNeedsFullPrecision)
            assertTrue(name, s.contains("\nprecision highp float;") && !s.contains("precision mediump float;"))
        }
    }

    /**
     * Why the HDR samplers are highp: the test chart's 100 cd/m² PQ patch (Y 509, neutral chroma) through the shader's own
     * steps, its red channel. With the EOTF's first power rounded to half precision it is the 142 the Galaxy S21 Ultra
     * showed (2026-12-24); in full precision it is within a code of the 137 HlgMonitorTest expects.
     */
    @Test fun pqNeedsFullPrecision() {
        fun shown(half: Boolean): Double {
            val signal = 1.1689 * (509 / 1023.0 - 0.0625) + 1.6853 * (512 / 1023.0 - 0.5)
            var t = Math.pow(signal, 4096.0 / (2523 * 128))
            if (half) t = Math.round(t * 2048) / 2048.0 // (half precision's step from 0.5 to 1)
            val light = 10 * Math.pow((t - 3424 / 4096.0) / (2413 / 128.0 - 2392 / 128.0 * t), 16384 / 2610.0)
            // KlippVideoColor.videoSdr for a neutral colour
            val rh = 1 + 32 * Math.pow(0.1, 1 / 2.4)
            val rs = 1 + 32 * Math.pow(0.01, 1 / 2.4)
            val p = kotlin.math.ln(1 + (rh - 1) * Math.pow(light, 1 / 2.4)) / kotlin.math.ln(rh)
            return 255 * (Math.pow(rs, 1.0770 * p) - 1) / (rs - 1)
        }
        assertEquals(137.4, shown(half = false), 1.0)
        assertEquals(142.0, shown(half = true), 0.5)
    }

    /**
     * Two effect changes in a row locked a paused layer player's playback thread (2026-12-28): a waiting stream is replaced
     * before the wait, in the layer players only – an export must configure every stream. The behavior: WaitingStreamTest.
     */
    @Test fun onlyTheLayerPlayersReplaceAWaitingStream() {
        fun file(path: String) = listOf("../$path", path).map(::File).first { it.exists() }
        val p = src("DefaultVideoFrameProcessor.java")
        val replaced = p.indexOf("if (klippReplaceWaitingStream) {")
        assertTrue("replaced before the wait", replaced > 0 && replaced < p.indexOf("inputStreamRegisteredCondition.block();"))
        assertTrue("off by default", !p.contains("klippReplaceWaitingStream = true"))
        val renderer = file("third_party/media3-exoplayer/src/main/java/androidx/media3/exoplayer/video/MediaCodecVideoRenderer.java").readText()
        assertTrue("the renderer asks for its factory", renderer.contains("videoGraphFactory = klippVideoGraphFactory();"))
        val users = listOf("app/src/main/java", "third_party/media3-exoplayer/src/main/java", "third_party/media3-transformer/src/main/java")
            .flatMap { d -> file(d).walkTopDown().filter { it.isFile && "setKlippReplaceWaitingStream(true)" in it.readText() }.map { it.name } }
        assertEquals(listOf("UpperLayers.kt"), users)
    }

    /**
     * The player gets a turn when a stream's effects are ready (a clip's first frame waited for the next scheduled one):
     * the renderer's end of it, which needs a whole player to run. The sink's end: KlippInputReadyTest.
     */
    @Test fun theRendererWakesThePlayerWhenTheEffectsAreReady() {
        val path = "third_party/media3-exoplayer/src/main/java/androidx/media3/exoplayer/video/MediaCodecVideoRenderer.java"
        val renderer = listOf("../$path", path).map(::File).first { it.exists() }.readText()
        val ready = renderer.substringAfter("public void klippOnInputReady() {", "").substringBefore("@Override")
        assertTrue("wakes the player", ready.contains("getWakeupListener()") && ready.contains("wakeupListener.onWakeup();"))
    }
}
