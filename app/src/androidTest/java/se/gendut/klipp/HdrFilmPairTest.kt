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

/** Compare a camera chart with its own SDR render, using the same film on both. */
class HdrFilmPairTest {
    @Test fun filmPair() = runBlocking {
        val ins = InstrumentationRegistry.getInstrumentation()
        val context = ins.targetContext
        HdrDevice.init(context)
        HdrDevice.assumeHdrExport(sdr = true)
        ins.runOnMainSync { Proxies.init(context) }
        Spektra.init(context)
        val dir = File(context.cacheDir,"signals").apply { mkdirs() }
        val mode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        for (src in listOf("hlg","pq")) {
            val original = File(dir, "$src.mp4")
            original.writeBytes(ins.context.assets.open("signals/$src.mp4").use { it.readBytes() })
            val uri = Uri.fromFile(original)
            check(Perf.isHdr(context, uri) == true)
            val item = MediaInfo(8, src, original.path, 1.0, true, false, 640, 512, 30.0, null, null)
            val single = TrackSnap(1, "V1", false, false, listOf(ClipSnap(1, 8, src, 0.0, 1.0, 0.0, 1.0, null)))
            val chart = Snapshot(0.0, 30.0, false, false, listOf(item),
                SequenceSnap(640, 512, 1.0, listOf(single), emptyList()))
            val settings = ExportSettings(codec = MimeTypes.VIDEO_H265, bitrateMbps = 12f, audio = false, bitDepth = 10)
            val render = checkNotNull(CompositionBuilder.buildFull(chart, { uri }, hdrMode = mode, output = settings))
            val ref = File(dir, "$src-pair-reference.mp4")
            ref.delete()
            withTimeout(60_000) {
                Exporter.transform(context, render.composition, ref, settings, tenBit = true, expect = 640 to 512) {}.getOrThrow()
            }
            val media = listOf("$src-pair-reference",src).mapIndexed { i,name ->
                val f = File(dir,"$name.mp4")
                check(Perf.isHdr(context,Uri.fromFile(f)) == (i==1))
                MediaInfo(i+8L,name,f.path,1.0,true,false,640,512,30.0,null,null)
            }
            val track = TrackSnap(1,"V1",false,false,listOf(ClipSnap(1,8,"sdr",0.0,1.0,0.0,1.0,null),ClipSnap(2,9,src,1.0,1.0,0.0,1.0,null)))
            val s = Snapshot(0.0,30.0,false,false,media,SequenceSnap(640,512,2.0,listOf(track),emptyList()))
            val uriOf: (Long)->Uri? = { key -> Uri.fromFile(File(media[(key-8).toInt()].path)) }
            for (name in listOf("film","full","wide","match","sdr")) {
                val film = if (name=="full") Film(grain=true,glare=true,halation=1f) else Film(grain=false,glare=false,halation=0f)
                val g = ClipGrade(nodes=listOf(GradeNode(1,film=film)))
                val grades = mapOf(1L to g,2L to g)
                val st = ExportSettings(codec=MimeTypes.VIDEO_H265,bitrateMbps=12f,hlg=name!="sdr",wideFilm=name=="wide",matchShots=name=="match",audio=false,bitDepth=10)
                val notes = HlgBuildNotes(HlgMatch.analyze(context,s,uriOf,grades,st,mode))
                val built = checkNotNull(CompositionBuilder.buildFull(s,uriOf,grades=grades,hdrMode=mode,output=st,hlgNotes=notes))
                val out = File(dir,"$src-pair-$name.mp4")
                out.delete()
                withTimeout(90000) { Exporter.transform(context,built.composition,out,st,tenBit=true,expect=640 to 512){}.getOrThrow() }
            }
        }
        Unit
    }
}
