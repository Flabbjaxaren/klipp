package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import androidx.media3.transformer.Composition
import kotlinx.coroutines.*
import kotlin.math.*

/** Compare ungraded shots in the same display-light space used by the HLG encoder. */
internal object HlgMatch {
    private const val GRID = 12
    data class Sample(val tiles: DoubleArray, val median: Double)

    // Compare spatial structure independently of exposure. Flat frames carry no evidence of a match.
    fun estimate(sdr: Sample, hdr: Sample): Double? {
        if (sdr.median !in 0.003..0.4 || hdr.median !in 0.003..0.4) return null
        val x = sdr.tiles
        val y = hdr.tiles
        val mx = x.average()
        val my = y.average()
        var xx = 0.0
        var yy = 0.0
        var xy = 0.0
        for (i in x.indices) {
            val a = x[i] - mx
            val b = y[i] - my
            xx += a*a
            yy += b*b
            xy += a*b
        }
        if (min(xx, yy) < x.size * 0.09 || xy < 0.96 * sqrt(xx*yy)) return null
        // Constrain the exposure difference to one stop. Leave ambiguous pairs untouched.
        if (hdr.median / sdr.median !in 0.5..2.0) return null
        return ln(hdr.median) / ln(sdr.median)
    }

    private fun stable(a: Sample, b: Sample): Boolean =
        b.median / a.median in 0.9..1.1 && estimate(a,b) != null

    // Only a shared, full-frame Rec.709 film treatment may follow automatic matching.
    // Different looks, explicit corrections and masks preserve the editor's decisions.
    internal fun compatible(a: ClipGrade?, b: ClipGrade?): Boolean {
        if (a?.isNeutral != false && b?.isNeutral != false) return true
        fun print(g: ClipGrade?): Film? {
            if (g == null || g.stab != null || g.mblur != null || g.layer != null) return null
            val n = g.chain.singleOrNull { !it.isNeutral } ?: return null
            if (n.hasKey || n.mix != 1f || !n.copy(film = null).isNeutral) return null
            return n.film?.takeIf { it.input == OpenDrt.Input.REC709.key && !it.effectsOnly }
        }
        val film = print(a) ?: return false
        return print(b) == film
    }

    private fun sample(frame: VideoStill.Frame, film: Boolean): Sample {
        val tiles = DoubleArray(GRID*GRID)
        val light = DoubleArray(tiles.size * 64)
        fun scene(x: Int, y: Int, channel: Int): Double {
            val v = (HoldImage.LO + frame.sample(x,y,channel) * (HoldImage.HI-HoldImage.LO)/65535.0).coerceIn(0.0,1.0)
            if (film) return v.pow(2.4)
            return if (v <= .5) v*v/3 else (exp((v-.55991073)/.17883277)+.28466892)/12
        }
        for (i in light.indices) {
            val tile = i / 64
            val x = ((tile % GRID * 8 + i % 8 + 0.5) * frame.width / (GRID*8)).toInt()
            val y = ((tile / GRID * 8 + i / 8 % 8 + 0.5) * frame.height / (GRID*8)).toInt()
            val l = if (film) .2126*scene(x,y,0) + .7152*scene(x,y,1) + .0722*scene(x,y,2)
                else (.2627*scene(x,y,0) + .678*scene(x,y,1) + .0593*scene(x,y,2)).pow(1.2)
            light[i] = l
            tiles[tile] += l / 64
        }
        light.sort()
        return Sample(DoubleArray(tiles.size) { ln1p(1000*tiles[it]) }, light[light.size/2])
    }

    suspend fun analyze(context: Context, s: Snapshot, uriOf: (Long) -> Uri?, grades: Map<Long, ClipGrade>,
                        settings: ExportSettings, mode: Int): Map<Long, Float> {
        if (!settings.hlg || !settings.matchShots || mode != Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            return emptyMap()
        return withContext(Dispatchers.IO) {
            val matches = mutableMapOf<Long, MutableList<Double>>()
            for (track in s.sequence?.seenVideo().orEmpty()) {
                val clips = track.clips.filter { it.enabled }.sortedBy { it.start }
                for ((a,b) in clips.zipWithNext()) {
                    if (abs(a.start+a.duration-b.start) > 0.5/s.fps || a.item == b.item) continue
                    if (listOf(a,b).any { it.text != null || it.hold != null || it.duration < .5 ||
                            it.reverse || it.speed != 1.0 }) continue
                    if (!compatible(grades[a.id], grades[b.id])) continue
                    val film = grades[a.id]?.isNeutral == false
                    val u = uriOf(a.item) ?: continue
                    val v = uriOf(b.item) ?: continue
                    if (Stills.isStillFile(u) || Stills.isStillFile(v)) continue
                    val firstHdr = Perf.isHdr(context,u) ?: continue
                    val secondHdr = Perf.isHdr(context,v) ?: continue
                    if (firstHdr == secondHdr) continue
                    fun read(c: ClipSnap, uri: Uri, fraction: Double): Sample? {
                        ensureActive()
                        val frame = VideoStill.grabFrame(context, uri, c.sourceIn + fraction*c.duration, 256,
                            hdrMode = mode, hlg = !film, videoExpansion = !film) ?: return null
                        return sample(frame, film)
                    }
                    // Require agreement at both ends. One power for the full clip avoids pumping.
                    val estimates = mutableListOf<Double>()
                    var previous: Pair<Sample, Sample>? = null
                    for (f in listOf(.2, .8)) {
                        val left = read(a,u,f) ?: break
                        val right = read(b,v,1-f) ?: break
                        previous?.let { (l,r) ->
                            if (!stable(l,left) || !stable(r,right)) estimates.clear()
                        }
                        previous = left to right
                        estimates += (if (firstHdr) estimate(right,left) else estimate(left,right)) ?: break
                    }
                    if (estimates.size == 2 && abs(estimates[0]-estimates[1]) <= .03 &&
                        (!film || abs(estimates.average()-1.0) > .005))
                        matches.getOrPut(if (firstHdr) b.id else a.id) { mutableListOf() }.add(estimates.average())
                }
            }
            matches.filterValues { it.max()-it.min() <= .03 }.mapValues { it.value.average().toFloat() }
        }
    }
}
