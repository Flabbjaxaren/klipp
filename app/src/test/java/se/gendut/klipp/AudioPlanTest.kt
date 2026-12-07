package se.gendut.klipp

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioPlanner
import se.gendut.klipp.engine.AudioRamp
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.GainRampProcessor
import se.gendut.klipp.engine.Snapshot
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** Audio fades: a cross dissolve between two clips and a fade-out, from a real engine snapshot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioPlanTest {
    private fun snap() = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))

    @Test
    fun crossfadeOverlapsAndKeepsConstantPower() {
        val s = snap()
        val a1 = s.sequence!!.audio[0]
        val plan = AudioPlanner.plan(a1) { 30.0 }
        // the cross dissolve 2.6–3.4 s: the outgoing end and the incoming start play at the same time
        assertEquals(2, plan.over.size)
        assertEquals(2.6, plan.over[0].start, 1e-6)
        // at every point in the cross dissolve: the sum of the powers (g²) = 1
        for (t in listOf(2.65, 2.9, 3.0, 3.2, 3.35)) {
            val pieces = (plan.base + plan.over).filter { t >= it.start && t < it.end }
            assertEquals("two pieces play at $t", 2, pieces.size)
            val power = pieces.sumOf { (it.gain(t) * it.gain(t)).toDouble() }
            assertEquals("constant power at $t", 1.0, power, 1e-3)
        }
        // the fade-out at the end: 5.0–6.0 s
        val last = plan.base.last()
        assertEquals(0f, last.gain(last.end - 1e-9), 0.01f)
        val comp = CompositionBuilder.build(s, { android.net.Uri.parse("file:///m/$it.mp4") })!!
        // V1 + A1 + A1's cross dissolve pieces (+ V1's bottom layer) – at least one audio sequence with a ramp
        assertTrue(comp.sequences.flatMap { it.editedMediaItems }.any { e -> e.effects.audioProcessors.any { it is GainRampProcessor } })
    }

    @Test
    fun outgoingFileEndingAtTheCutFadesOutByTheCut() {
        val s = snap()
        val a1 = s.sequence!!.audio[0]
        val x = a1.transitions.first()
        val from = a1.clips.first { it.id == x.from }
        val to = a1.clips.first { it.id == x.to }
        // the outgoing clip's file ends where the clip does: no sound after the cut
        val end = from.sourceIn + from.duration * from.speed
        val plan = AudioPlanner.plan(a1) { item -> if (item == from.item) end else 30.0 }
        val cut = to.start
        val out = plan.base.last { it.clip == from.id }
        // it reaches silence at the cut (it stood at 70 % and stopped dead there)
        assertEquals(0f, out.gain(cut - 1e-6), 0.02f)
        assertTrue("halfway down before the cut", out.gain((x.start + cut) / 2) in 0.5f..0.9f)
        // and no outgoing piece plays past the cut
        assertTrue(plan.over.none { it.clip == from.id && it.end > cut + 1e-6 })
        // the incoming side keeps the whole dissolve
        assertEquals(x.end, plan.base.first { it.clip == to.id }.ramps.first { it.fadeIn }.t1, 1e-9)
    }

    /**
     * F68: a fade doesn't cut its clip into pieces – each piece was an item of its own with fresh effect chains, so an
     * echo, a compressor or a pitch shift started over where a fade began or ended inside the clip.
     */
    @Test
    fun aFadeDoesNotSplitAClip() {
        val s = snap()
        val a1 = s.sequence!!.audio[0]
        val plan = AudioPlanner.plan(a1) { 30.0 }
        // clip 11 (0–3 s) fades out in the dissolve 2.6–3.4; clip 14 (3–6 s) fades in there and out to nothing 5–6 s
        assertEquals(1, plan.base.count { it.clip == 11L })
        assertEquals(1, plan.base.count { it.clip == 14L })
        val p11 = plan.base.single { it.clip == 11L }
        val p14 = plan.base.single { it.clip == 14L }
        assertEquals(0.0, p11.start, 1e-9); assertEquals(3.0, p11.dur, 1e-9); assertEquals(1.0, p11.srcIn, 1e-9)
        assertEquals(3.0, p14.start, 1e-9); assertEquals(3.0, p14.dur, 1e-9); assertEquals(5.0, p14.srcIn, 1e-9)
        // the same volume as the pieces had, all the way through
        fun s(p: Double) = kotlin.math.sin(p * Math.PI / 2).toFloat()
        fun c(p: Double) = kotlin.math.cos(p * Math.PI / 2).toFloat()
        assertEquals(1f, p11.gain(0.1), 1e-6f)
        assertEquals(c(0.3 / 0.8), p11.gain(2.9), 1e-5f)
        assertEquals(s(0.6 / 0.8), p14.gain(3.2), 1e-5f)
        assertEquals(1f, p14.gain(3.5), 1e-6f)
        assertEquals(c(0.5), p14.gain(5.5), 1e-5f)
        assertEquals(c(0.999), p14.gain(5.999), 1e-5f)
    }

    private fun track(transitions: String) = Snapshot.parse(JSONObject("""{"playhead":0,"fps":25,"canUndo":true,"canRedo":false,
          "media":[{"id":1,"name":"a","duration":20,"hasVideo":false,"hasAudio":true}],
          "sequence":{"width":1920,"height":1080,"duration":6,"video":[],"audio":[
            {"id":5,"name":"A1","locked":false,"muted":false,"volumeDb":0,
             "clips":[{"id":12,"item":1,"name":"a","start":0,"duration":6,"sourceIn":2,"speed":1,"link":null,"levelDb":0}],
             "transitions":$transitions}]}}""")).sequence!!.audio[0]

    /** F68: a fade-out of no length (it has no ramp to play) leaves its clip at full volume, as the pieces did. */
    @Test
    fun zeroLengthFadeOutDoesNotSilenceTheClip() {
        val plan = AudioPlanner.plan(track("""[{"id":20,"effect":"constant_power","start":6,"duration":0,"from":12,"to":null}]""")) { 30.0 }
        val p = plan.base.single()
        assertEquals(1f, p.gain(3.0), 1e-6f)
        assertEquals(1f, p.gain(5.99), 1e-6f)
    }

    /**
     * F68: a fade that doesn't reach its clip's edge (the engine keeps fades on the edges, but a project made elsewhere
     * needn't) still sounds as before – full volume after a fade-out that ends inside the clip, not silence. (The planner
     * serves both paths: the old path's pieces and the continuous mix's voice gains, ContinuousPlanTest.theGainsAreTheOldPiecesRampsAndLevels.)
     */
    @Test
    fun aFadeEndingInsideItsClipKeepsTheRestOfTheClip() {
        val plan = AudioPlanner.plan(track("""[{"id":20,"effect":"constant_power","start":2,"duration":1,"from":12,"to":null}]""")) { 30.0 }
        val at = { t: Double -> plan.base.filter { t >= it.start && t < it.end }.single().gain(t) }
        assertEquals(1f, at(1.0), 1e-6f)
        assertEquals(kotlin.math.cos(0.5 * Math.PI / 2).toFloat(), at(2.5), 1e-5f)
        assertEquals(1f, at(4.0), 1e-6f)
    }

    @Test
    fun gainRampProcessorScalesPcmOverThePiece() {
        val piece = se.gendut.klipp.engine.AudioPiece(0.0, 1.0, 1, 0.0, 1.0, 0.0, listOf(AudioRamp(0.0, 1.0, true)))
        val p = GainRampProcessor(piece, 1f)
        p.configure(AudioProcessor.AudioFormat(1000, 1, C.ENCODING_PCM_16BIT))
        p.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val input = ByteBuffer.allocateDirect(2000).order(ByteOrder.nativeOrder())
        repeat(1000) { input.putShort(10000) }
        input.flip()
        p.queueInput(input)
        val out = p.output.order(ByteOrder.nativeOrder())
        val first = out.getShort(0).toInt()
        val mid = out.getShort(500 * 2).toInt()
        val end = out.getShort(999 * 2).toInt()
        assertEquals(0, first)
        assertEquals((10000 * sqrt(0.5)).toInt().toDouble(), mid.toDouble(), 30.0)
        assertTrue(abs(end - 10000) < 30)
    }

    /** F32: a dragged clip's volume is heard on that clip alone – raising too – not on the whole mix. */
    @Test fun aDraggedLevelChangesItsClipOnly() {
        val one = se.gendut.klipp.engine.AudioPiece(0.0, 4.0, 1, 0.0, 1.0, 0.0, clip = 1)
        val two = se.gendut.klipp.engine.AudioPiece(0.0, 4.0, 2, 0.0, 1.0, 0.0, clip = 2)
        val preview = se.gendut.klipp.engine.LiveLevel.provider { "p1" }
        val g1 = se.gendut.klipp.engine.GainRampProcessor(one, 1f, live = preview)
        val g2 = se.gendut.klipp.engine.GainRampProcessor(two, 1f, live = preview)
        try {
            se.gendut.klipp.engine.LiveLevel.set("p1", 1L, 6f)
            assertEquals(1.995f, g1.gainAt(1.0), 0.01f)
            assertEquals(1f, g2.gainAt(1.0), 1e-6f)
        } finally {
            se.gendut.klipp.engine.LiveLevel.clear()
        }
        assertEquals(1f, g1.gainAt(1.0), 1e-6f)
    }
}
