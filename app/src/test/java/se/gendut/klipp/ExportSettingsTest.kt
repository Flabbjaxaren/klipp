package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.MimeTypes
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportPresets
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.FrameRateEffect
import se.gendut.klipp.engine.Snapshot

/** Export choices: output format, frame rate, estimate, saving – and that the composition gets them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportSettingsTest {
    // (export compositions built here without the export's wait for each file's audio check: their files count as
    // checked and in time – AudioStreams.await is AudioTimingPlaybackTest's)
    @org.junit.Before fun checkedInTime() { se.gendut.klipp.engine.AudioStreams.timingForTest = { se.gendut.klipp.engine.AudioStreams.Timing.REGULAR } }
    @org.junit.After fun noTimingHook() { se.gendut.klipp.engine.AudioStreams.timingForTest = null }

    @Test fun outputSizeKeepsAspectAndEvenSides() {
        assertEquals(1920 to 1080, ExportSettings().outputSize(1920, 1080))
        assertEquals(1280 to 720, ExportSettings(height = 720).outputSize(1920, 1080))
        assertEquals(3840 to 2160, ExportSettings(height = 2160).outputSize(1920, 1080))
        // portrait: the short side is the width
        assertEquals(720 to 1280, ExportSettings(height = 720).outputSize(1080, 1920))
        // cinemascope 1920×804 at 720: even dimensions
        val (w, h) = ExportSettings(height = 720).outputSize(1920, 804)
        assertEquals(0, w % 2); assertEquals(0, h % 2); assertEquals(720, h)
    }

    @Test fun fpsNeverAboveProject() {
        assertEquals(25.0, ExportSettings().outputFps(25.0), 0.0)
        assertEquals(24.0, ExportSettings(fps = 24.0).outputFps(30.0), 0.0)
        assertEquals(30.0, ExportSettings(fps = 60.0).outputFps(30.0), 0.0)
    }

    @Test fun estimateAndPresets() {
        // 10 Mbit/s video + 192 kbit/s audio for 60 s ≈ 76 MB
        assertEquals(76.4, ExportSettings(bitrateMbps = 10f).estimateMb(1920, 1080, 30.0, 60.0), 0.2)
        assertEquals(75.0, ExportSettings(bitrateMbps = 10f, audio = false).estimateMb(1920, 1080, 30.0, 60.0), 0.01)
        val std = ExportPresets.mbps(ExportPresets.STANDARD, 1920, 1080, 30.0, MimeTypes.VIDEO_H264)
        assertTrue("$std", std in 8.0..16.0)
        assertTrue(ExportPresets.mbps(ExportPresets.STANDARD, 3840, 2160, 30.0, MimeTypes.VIDEO_H264) > std * 2.5)
        assertTrue(ExportPresets.mbps(ExportPresets.STANDARD, 1920, 1080, 30.0, MimeTypes.VIDEO_H265) < std)
        for (l in 0..2) assertTrue(ExportPresets.mbps(l, 1920, 1080, 30.0, MimeTypes.VIDEO_H264) < ExportPresets.mbps(l + 1, 1920, 1080, 30.0, MimeTypes.VIDEO_H264))
    }

    @Test fun jsonRoundTrip() {
        val s = ExportSettings(1440, 24.0, MimeTypes.VIDEO_H265, 35f, true, 2f, false, true, true, 320, 48_000, true)
        assertEquals(s, ExportSettings.fromJson(JSONObject(s.toJson().toString())))
        assertEquals(ExportSettings(), ExportSettings.fromJson(null))
        assertEquals(ExportSettings(), ExportSettings.fromJson(JSONObject()))
        for (codec in listOf("", "video/unknown", JSONObject.NULL))
            assertEquals(ExportSettings(), ExportSettings.fromJson(JSONObject().put("codec", codec).put("bits", 12)))
    }

    private val ctx get() = org.robolectric.RuntimeEnvironment.getApplication()
    private val auto = ExportSettings(bitDepth = 0)

    /** As saved before 8 bits became the default. */
    private fun savedBefore(key: String, s: ExportSettings) {
        ctx.getSharedPreferences("export", 0).edit().putString(key, s.toJson().toString()).commit()
    }

    /** The old default (H.264, Auto bits) was saved as the last used by every export: new projects get the new one. */
    @Test fun theOldDefaultIsNotInheritedByNewProjects() {
        savedBefore("last", auto.copy(height = 1080, audioKbps = 320))
        val want = ExportSettings(height = 1080, audioKbps = 320)
        assertEquals(want, ExportSettings.load(ctx, null))
        assertEquals(want, ExportSettings.load(ctx, "new"))
        // other choices are the user's: another codec with Auto, 10 bits, HDR and HLG
        val hevc = auto.copy(codec = MimeTypes.VIDEO_H265)
        for (s in listOf(hevc, auto.copy(codec = MimeTypes.VIDEO_AV1), ExportSettings(bitDepth = 10), hevc.copy(hdr = true), hevc.copy(hlg = true))) {
            savedBefore("last", s)
            assertEquals(s, ExportSettings.load(ctx, null))
        }
    }

    @Test fun legacyAutoWithAnHdrChoiceIsNotTheOldSdrDefault() {
        for (choice in listOf(auto.copy(hdr = true), auto.copy(hlg = true))) {
            savedBefore("last", choice)
            assertEquals(choice, ExportSettings.load(ctx, "fresh"))
        }
    }

    @Test fun savingWithoutAProjectOnlyUpdatesTheInheritableChoices() {
        val own = ExportSettings(height = 720, wideGrade = true)
        ExportSettings.save(ctx, "own", own)
        val global = auto.copy(height = 1080, audioKbps = 320)
        ExportSettings.save(ctx, null, global.copy(
            soundOnly = true, wideGrade = true, wideFilm = true, matchShots = true,
        ), last = false)
        assertEquals(global, ExportSettings.load(ctx, "fresh"))
        assertEquals(own, ExportSettings.load(ctx, "own"))
    }

    @Test fun audioPreflightLeavesAProjectWithoutASequenceIntact() {
        val empty = Snapshot(1.0, 24.0, true, false, emptyList(), null)
        assertEquals(empty, se.gendut.klipp.engine.soundExportSnapshot(empty, 0f))
    }

    /** An older project (and its copy) keeps Auto through its exports without making it the default again. */
    @Test fun anOlderProjectKeepsAutoAndDoesNotBringItBack() {
        savedBefore("p:old", auto)
        assertEquals(auto, ExportSettings.load(ctx, "old"))
        ExportSettings.copyOwn(ctx, "old", "copy")
        for (id in listOf("old", "old", "copy")) {
            ExportSettings.save(ctx, id, ExportSettings.load(ctx, id).copy(height = 720))
            assertEquals(auto.copy(height = 720), ExportSettings.load(ctx, id))
            assertEquals(ExportSettings(height = 720), ExportSettings.load(ctx, "new"))
        }
        // an imported project's likewise
        ExportSettings.save(ctx, "imported", auto, last = false)
        ExportSettings.save(ctx, "imported", ExportSettings.load(ctx, "imported"))
        assertEquals(auto, ExportSettings.load(ctx, "imported"))
        assertEquals(ExportSettings(), ExportSettings.load(ctx, "new"))
    }

    /** Auto chosen now, in the settings or in a project, is what new projects start from, like any other choice. */
    @Test fun autoChosenNowIsInherited() {
        ExportSettings.save(ctx, null, auto)
        assertEquals(auto, ExportSettings.load(ctx, "new"))
        ExportSettings.save(ctx, "mine", ExportSettings())
        assertEquals(ExportSettings(), ExportSettings.load(ctx, "new"))
        ExportSettings.save(ctx, "mine", auto)
        assertEquals(auto, ExportSettings.load(ctx, "mine"))
        assertEquals(auto, ExportSettings.load(ctx, "new"))
    }

    @Test fun compositionGetsOutputEffects() {
        val snap = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText()))
        val uriOf: (Long) -> Uri? = { Uri.parse("file:///media/$it.mp4") }
        val plain = CompositionBuilder.build(snap, uriOf, output = ExportSettings())!!
        // the project's frame rate always applies in the export (clips may have another)
        assertTrue(plain.effects.videoEffects.any { it is FrameRateEffect && kotlin.math.abs(it.fps - snap.fps) < 1e-9 })
        val c = CompositionBuilder.build(snap, uriOf, output = ExportSettings(height = 360, fps = 12.0, mono = true, sampleRate = 44_100))!!
        assertTrue("frame rate", c.effects.videoEffects.any { it is FrameRateEffect && it.fps == 12.0 })
        assertTrue("size", c.effects.videoEffects.last() is androidx.media3.effect.Presentation)
        assertEquals(2, c.effects.audioProcessors.size)
        // without audio: no audio sequences
        val silent = CompositionBuilder.build(snap, uriOf, output = ExportSettings(audio = false))!!
        assertTrue(silent.sequences.size < CompositionBuilder.build(snap, uriOf)!!.sequences.size)
    }

    @Test fun frameRateGridGivesEvenRate() {
        fun frames(fps: Double, sec: Double) = (0 until (fps * sec).toInt()).map { Math.round(it * 1_000_000.0 / fps) }
        // 25 → 24 and 30 → 24: exactly 24 frames per second, evenly spaced
        for (src in listOf(25.0, 30.0, 29.97, 60.0)) {
            val out = FrameRateEffect.keep(frames(src, 10.0), 24.0)
            assertTrue("$src → ${out.size}", out.size in 239..241)
            val steps = out.zipWithNext { a, b -> b - a }.toSet()
            assertTrue("$src: $steps", steps.all { it in 41_666L..41_667L })
        }
        // equal: nothing is dropped
        assertEquals(250, FrameRateEffect.keep(frames(25.0, 10.0), 25.0).size)
        // variable (25 and 30 mixed, like the test clip) → increasing, unique, no gaps under one frame
        val vfr = frames(25.0, 3.0) + frames(30.0, 3.0).map { it + 3_000_000 }
        val out = se.gendut.klipp.engine.FrameGrid.keep(vfr, 25.0, segStartUs = 0L, segEndUs = 6_000_000L)
        assertTrue(out.zipWithNext().all { (a, b) -> b - a == 40_000L })
        assertEquals(150, out.size)
    }

    @Test
    fun `a clip's first frame takes the slot of the cut`() {
        // a 30 fps clip in 25 fps whose first frame comes 30 ms after the cut: the cut's slot shows it (and the slot after,
        // 1.04 s, too: the next frame comes at 1.063 s – each slot the latest frame at or before it, see SourceSampler)
        val b = (0 until 30).map { 1_030_000L + it * 1_000_000L / 30 }
        val out = se.gendut.klipp.engine.FrameGrid.keep(b, 25.0, segStartUs = 1_000_000L).map { it / 40_000 }
        assertEquals(listOf(25L) + (27L until 26L + out.size).toList(), out)
        // a slower source keeps its own empty slots
        assertEquals(240, FrameRateEffect.keep((0 until 240).map { it * 1_000_000L / 24 }, 25.0).size)
    }

    // ---- NaN / Infinity / out-of-range numbers in saved export settings ----

    private fun parsed(fps: Any? = null, mbps: Any? = null, key: Any? = null): ExportSettings {
        val o = JSONObject()
        if (fps != null) o.put("fps", fps)
        if (mbps != null) o.put("mbps", mbps)
        if (key != null) o.put("key", key)
        return ExportSettings.fromJson(o)
    }

    private fun num(s: ExportSettings, name: String): Double = s.toJson().getDouble(name)

    private fun prefsRaw() = ctx.getSharedPreferences("export", 0)

    @Test fun nanFpsBecomesZero() {
        val s = parsed(fps = "NaN")
        assertEquals(0.0, num(s, "fps"), 0.0)
    }

    @Test fun nanBitrateBecomesZero() {
        val s = parsed(mbps = "NaN")
        assertEquals(0.0, num(s, "mbps"), 0.0)
    }

    @Test fun nanKeyIntervalBecomesZero() {
        val s = parsed(key = "NaN")
        assertEquals(0.0, num(s, "key"), 0.0)
    }

    @Test fun allNanTogetherRoundTrips() {
        val s = parsed(fps = "NaN", mbps = "NaN", key = "NaN")
        assertEquals(0.0, num(s, "fps"), 0.0)
        assertEquals(0.0, num(s, "mbps"), 0.0)
        assertEquals(0.0, num(s, "key"), 0.0)
        assertEquals(s, ExportSettings.fromJson(JSONObject(s.toJson().toString())))
    }

    @Test fun infinitiesAreClamped() {
        for (inf in listOf("Infinity", "1e400")) {
            val s = parsed(fps = inf, mbps = inf, key = inf)
            assertEquals(240.0, num(s, "fps"), 0.0)
            assertEquals(400.0, num(s, "mbps"), 0.0)
            assertEquals(10.0, num(s, "key"), 0.0)
        }
        val n = parsed(fps = "-Infinity", mbps = "-Infinity", key = "-Infinity")
        assertEquals(0.0, num(n, "fps"), 0.0)
        assertEquals(0.0, num(n, "mbps"), 0.0)
        assertEquals(0.0, num(n, "key"), 0.0)
    }

    @Test fun validStringsAndExponentsKept() {
        assertEquals(24.0, num(parsed(mbps = "24"), "mbps"), 0.0)
        assertEquals(24.0, num(parsed(mbps = "2.4E1"), "mbps"), 0.0001)
        assertEquals(15.0, num(parsed(mbps = "1.5e1"), "mbps"), 0.0001)
        assertEquals(2.0, num(parsed(key = "2"), "key"), 0.0)
    }

    @Test fun hugeFiniteNumbersClamp() {
        assertEquals(240.0, num(parsed(fps = 1e300), "fps"), 0.0)
        assertEquals(400.0, num(parsed(mbps = "1e39"), "mbps"), 0.0)
        assertEquals(10.0, num(parsed(key = 1e300), "key"), 0.0)
        val n = parsed(fps = -5.0, mbps = -5.0, key = -5.0)
        assertEquals(0.0, num(n, "fps"), 0.0)
        assertEquals(0.0, num(n, "mbps"), 0.0)
        assertEquals(0.0, num(n, "key"), 0.0)
    }

    @Test fun corruptSavedProjectPrefsLoadSaveLoad() {
        prefsRaw().edit().clear()
            .putString("p:x", """{"fps":"NaN","mbps":"NaN","key":"NaN"}""").commit()
        val first = ExportSettings.load(ctx, "x")
        ExportSettings.save(ctx, "x", first)
        val second = ExportSettings.load(ctx, "x")
        assertEquals(first, second)
        ExportSettings.save(ctx, "x", second)
        assertEquals(second, ExportSettings.load(ctx, "x"))
        assertEquals(ExportSettings(), second)
    }

    @Test fun brokenJsonFallsBackToDefaults() {
        for (bad in listOf("{trasig", "", "[]", "null")) {
            prefsRaw().edit().clear().putString("p:x", bad).putString("last", bad).commit()
            assertEquals("p:x=<$bad>", ExportSettings(), ExportSettings.load(ctx, "x"))
            assertEquals("last=<$bad>", ExportSettings(), ExportSettings.load(ctx, null))
        }
    }

    @Test fun missingDimensionsAndZeroFps() {
        val (w0, h0) = ExportSettings(height = 720).outputSize(0, 0)
        assertTrue(w0 >= 2 && h0 >= 2 && w0 % 2 == 0 && h0 % 2 == 0)
        val (w1, h1) = ExportSettings(height = 720).outputSize(1920, 0)
        assertTrue(w1 >= 2 && h1 >= 2 && w1 % 2 == 0 && h1 % 2 == 0)
        assertEquals(2 to 1080, ExportSettings(height = 720).outputSize(0, 1080))
        val v = ExportSettings(fps = 0.0).videoMbps(1920, 1080, 0.0)
        assertTrue(v.isFinite() && v > 0.0)
        val at30 = ExportSettings(fps = 30.0).videoMbps(1920, 1080, 30.0)
        assertEquals(at30, v, 0.0001)
    }

    @Test fun dolbyBitrateMatchesHevcScale() {
        val h264 = ExportPresets.mbps(ExportPresets.STANDARD, 1920, 1080, 30.0, MimeTypes.VIDEO_H264)
        val hevc = ExportPresets.mbps(ExportPresets.STANDARD, 1920, 1080, 30.0, MimeTypes.VIDEO_H265)
        val dolby = ExportPresets.mbps(ExportPresets.STANDARD, 1920, 1080, 30.0, MimeTypes.VIDEO_DOLBY_VISION)
        assertEquals(hevc, dolby, 0.0)
        assertEquals(0.6, hevc / h264, 0.08)
        assertEquals(0.6, dolby / h264, 0.08)
    }
}
