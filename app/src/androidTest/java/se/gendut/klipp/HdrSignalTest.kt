package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.media3.transformer.KlippHdrOutput
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import se.gendut.klipp.engine.*

/** Run on an HDR HEVC editing device. tools/hdr_signal.py compares the encoded pixels on the host. */
class HdrSignalTest {
    @Test fun exportPatches() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dir = File(context.cacheDir, "signals").apply { mkdirs() }
        // Optional three-process test on an isolated gpuTest install. Preserve files across launches.
        val filmWide = InstrumentationRegistry.getArguments().getString("wideFilm") == "true"
        val wide = InstrumentationRegistry.getArguments().getString("wideGrade") == "true"
        HdrDevice.init(context)
        HdrDevice.assumeHdrExport(pq = true)
        instrumentation.runOnMainSync { Proxies.init(context) }
        FrameHolds.init(context)
        Spektra.init(context)
        LutStore.init(context)
        check(VideoPipeline.highPrecision)
        val curve = HslCurve(listOf(0f to .5f, .3f to .8f, 1f to .5f))
        // A mathematically neutral LUT exercises the same SDR path as a creative LUT.
        val identity = File.createTempFile("signal", ".cube", File(context.filesDir, "luts"))
        identity.writeText(buildString {
            appendLine("LUT_3D_SIZE 2")
            for (b in 0..1) for (g in 0..1) for (r in 0..1) appendLine("$r $g $b")
        })
        val lutName = identity.nameWithoutExtension
        try { checkNotNull(LutStore.get(lutName)) } finally { identity.delete() }
        val variants = mapOf(
            "identity" to GradeNode(1, lut = lutName),
            "sat" to GradeNode(1, sat = 1.05f),
            "lut" to GradeNode(1, lut = LutStore.TEAL_ORANGE),
            "hsl" to GradeNode(1, hsl = HslCurves().with(HslKind.HUE_SAT, curve)),
            "drt" to GradeNode(1, drt = Drt(input = OpenDrt.Input.REC709.key)),
            "film" to GradeNode(1, film = Film(grain = false, glare = false, halation = 0f))
        )
        val sources = listOf("hlg", "pq")
        for (src in sources) {
            val file = File(dir, "$src.mp4")
            val bytes = instrumentation.context.assets.open("signals/$src.mp4").use { it.readBytes() }
            if (!file.exists() || !file.readBytes().contentEquals(bytes)) file.writeBytes(bytes)
            val uri = Uri.fromFile(file)
            val pq = src == "pq"
            check(Perf.hdrKind(context, uri) == (if (pq) VideoHdr.Kind.PQ else VideoHdr.Kind.HLG))
        }
        for (src in sources) {
            val file = File(dir, "$src.mp4")
            val pq = src == "pq"
            val other = if (pq) "hlg" else "pq"
            val nextFile = File(dir, "$other.mp4")
            val media = MediaInfo(8, src, file.path, 1.0, true, false, 640, 512, 30.0, null, null)
            val clip = ClipSnap(1, 8, src, 0.0, 1.0, 0.0, 1.0, null)
            for (route in listOf("keep", "hlg", "mixed", "freeze") + variants.keys) {
                val grade = variants[route]?.let { ClipGrade(nodes = listOf(it)) }
                val freeze = route == "freeze" || grade != null
                val keep = route == "keep" || route == "mixed"
                val mixed = route == "mixed"
                val clips = when {
                    mixed -> listOf(clip, clip.copy(id = 2L, item = 9L, start = 1.0, name = other))
                    freeze -> listOf(clip, clip.copy(id = 2L, start = 1.0, hold = 0.5))
                    else -> listOf(clip)
                }
                val items = if (mixed) listOf(media, media.copy(id = 9L, name = other, path = nextFile.path)) else listOf(media)
                val track = TrackSnap(1, "V1", false, false, clips)
                val s = Snapshot(0.0, 30.0, false, false, items,
                    SequenceSnap(640, 512, clips.size.toDouble(), listOf(track), emptyList()))
                val uriOf: (Long) -> Uri? = { id -> items.find { it.id == id }?.path?.let { Uri.fromFile(File(it)) } }
                val st = ExportSettings(codec = MimeTypes.VIDEO_H265, bitrateMbps = 12f, hdr = keep,
                    hlg = !keep, wideGrade = wide, wideFilm = filmWide, audio = false, bitDepth = 10)
                val mode = if (keep) Composition.HDR_MODE_KEEP_HDR else Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
                val hdrKeep = if (keep) HdrKeep.forExport(context, s, uriOf, 30.0) else null
                val notes = HlgBuildNotes()
                if (freeze) {
                    val holds = FrameHolds.holdsOf(s, uriOf)
                    check(holds.isNotEmpty())
                    FrameHolds.await(context, holds, mode)
                    FrameHolds.await(context, holds, FrameHolds.HLG)
                }
                val grades = if (grade == null) emptyMap() else clips.associate { it.id to grade }
                val built = checkNotNull(CompositionBuilder.buildFull(s, uriOf, hdrMode = mode,
                    grades = grades, output = st, hdrKeep = hdrKeep, hlgNotes = notes))
                if (freeze) check(notes.holdPictures.isNotEmpty() && notes.grabbed() == 0)
                val mapped = (!filmWide && route == "film") || (!wide && route in listOf("lut", "hsl", "identity"))
                check(notes.toneMapped == (if (mapped) setOf(1L, 2L) else emptySet<Long>())) { "$src $route ${notes.toneMapped}" }
                check(notes.hdrBeforeDrt == (route == "drt")) { "$src $route OpenDRT input warning" }
                val out = File(dir, "$src-$route.mp4")
                out.delete()
                if (hdrKeep != null) KlippHdrOutput.set(out.path, if (hdrKeep.pq) C.COLOR_TRANSFER_ST2084 else C.COLOR_TRANSFER_HLG)
                try {
                    withTimeout(60_000) {
                        Exporter.transform(context, built.composition, out, st, tenBit = true, expect = 640 to 512) {}.getOrThrow()
                    }
                    check(out.length() > 0) { out.name }
                    HdrOutputCheck.verify(out, pq = keep && pq, dolby = false)
                } finally { KlippHdrOutput.clear(out.path) }
            }
        }
    }
}
