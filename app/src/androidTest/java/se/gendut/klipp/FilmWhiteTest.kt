package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import se.gendut.klipp.engine.*

class FilmWhiteTest {
    @Test fun highlights() = runBlocking {
        val ins = InstrumentationRegistry.getInstrumentation()
        val context = ins.targetContext
        HdrDevice.init(context)
        HdrDevice.assumeHdrExport(sdr = true)
        ins.runOnMainSync { Proxies.init(context) }
        Spektra.init(context)
        val dir = File(context.cacheDir, "signals").apply { mkdirs() }
        val mode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        val file = File(dir, "white.mp4")
        file.writeBytes(ins.context.assets.open("signals/white.mp4").use { it.readBytes() })
        val uri = Uri.fromFile(file)
        check(Perf.isHdr(context, uri) == false)
        val item = MediaInfo(8, "white", file.path, 1.0, true, false, 640, 512, 30.0, null, null)
        val clip = ClipSnap(1, 8, item.name, 0.0, 1.0, 0.0, 1.0, null)
        val track = TrackSnap(1, "V1", false, false, listOf(clip))
        val s = Snapshot(0.0, 30.0, false, false, listOf(item),
            SequenceSnap(640, 512, 1.0, listOf(track), emptyList()))
        val film = Film(grain = false, glare = false, halation = 0f)
        for (name in listOf("plain","film","full","log","apple","slog3","wide","mix","low","off")) {
            for (fmt in listOf("sdr","hlg","dv")) {
                val dv = fmt == "dv"
                if (dv && !EncoderCaps.dolbyVisionSupported) continue
                val settings = ExportSettings(codec = if (dv) MimeTypes.VIDEO_DOLBY_VISION else MimeTypes.VIDEO_H265,
                    bitrateMbps = 12f, hlg = fmt != "sdr", dolby = dv, audio = false, bitDepth = 10, wideFilm = name == "wide")
                val node = GradeNode(1, film = when (name) {
                    "full" -> Film()
                    "log" -> film.copy(input = OpenDrt.Input.VIVO.key)
                    "apple" -> film.copy(input = OpenDrt.Input.APPLE.key)
                    "slog3" -> film.copy(input = OpenDrt.Input.SLOG3.key)
                    else -> film
                },
                    mix = when (name) { "mix" -> .5f; "low" -> .01f; "off" -> 0f; else -> 1f })
                val grades = if (name == "plain") emptyMap() else mapOf(1L to ClipGrade(nodes = listOf(node)))
                val built = checkNotNull(CompositionBuilder.buildFull(s, { uri }, grades = grades, hdrMode = mode, output = settings))
                val out = File(dir, "white-$name-$fmt.mp4")
                out.delete()
                withTimeout(60_000) {
                    Exporter.transform(context, built.composition, out, settings, tenBit = true, expect = 640 to 512) {}.getOrThrow()
                }
                if (settings.hlg) HdrOutputCheck.verify(out, pq = false, dolby = dv)
            }
        }
        Unit
    }
}
