package se.gendut.klipp.engine.mix

import android.net.Uri
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.AudioChannels
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.Snapshot
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * F68 step 5: the export's continuous order from a snapshot – on snapshot_audio.json's A1: clip 11 (0–3 s, from 1 s in
 * the file) and clip 14 (3–6 s, from 5 s), a constant-power dissolve 2.6–3.4 s between them and a fade-out 5–6 s; the
 * file is 10 s. The expected values are worked out by hand from that.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContinuousPlanTest {
    @Before fun checkedInTime() { AudioStreams.timingForTest = { AudioStreams.Timing.REGULAR } }
    @After fun noTimingHook() { AudioStreams.timingForTest = null }

    private val rate = 48000
    private fun snap(): Snapshot = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))
    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }

    private class Opened(val pick: AudioChannels.Pick, val start: Long, val speed: Double, val frames: Long)

    private fun plan(
        s: Snapshot = snap(), master: Float = 1f,
        resolve: (se.gendut.klipp.engine.AudioPiece) -> AudioChannels.Pick? = { CompositionBuilder.playedPick(it, uriOf, strict = true) },
        opened: MutableList<Opened>? = null,
        value: Float = 1f,
    ): ContinuousOrder = ContinuousPlanner.plan(
        s, rate, master, md = { 10.0 }, resolve = resolve,
        source = { pick, start, speed, frames, fmt ->
            opened?.add(Opened(pick, start, speed, frames))
            object : PcmSource {
                override fun read(at: Long, frames: Int, dest: FloatArray) { java.util.Arrays.fill(dest, 0, frames * fmt.channels, value) }
            }
        },
        chain = { _, _ -> null },
    )

    private fun ready(o: ContinuousOrder): MixPlan = (o as? ContinuousOrder.Ready)?.plan ?: error("not ready: ${(o as ContinuousOrder.Unsupported).reason}")

    @Test fun oneVoicePerClipFromItsFirstAudibleFrameToItsLast() {
        val p = ready(plan())
        assertEquals("the timeline's length, from its ticks", 6L * rate, p.totalFrames)
        val t = p.tracks.single()
        assertEquals(5L, t.key)
        val v = t.voices.associateBy { it.clipId }
        assertEquals(setOf(11L, 14L), v.keys)
        // clip 11: 0–3 s and its handle under the dissolve to 3.4 s; clip 14: its handle from 2.6 s, then 3–6 s
        assertEquals(0L, v[11]!!.startFrame); assertEquals((3.4 * rate).toLong(), v[11]!!.endFrame)
        assertEquals((2.6 * rate).toLong(), v[14]!!.startFrame); assertEquals(6L * rate, v[14]!!.endFrame)
    }

    @Test fun eachVoicePlaysItsClipsSourceTimeLineFromItsFirstFrame() {
        val opened = ArrayList<Opened>()
        val p = ready(plan(opened = opened))
        render(p)
        val byStart = opened.sortedBy { it.start }
        // clip 11 from 1 s in the file; clip 14's handle from 5 − 0.4 = 4.6 s
        assertEquals(1_000_000L, byStart[0].start); assertEquals((3.4 * rate).toLong(), byStart[0].frames)
        assertEquals(4_600_000L, byStart[1].start); assertEquals((3.4 * rate).toLong(), byStart[1].frames)
        assertTrue(opened.all { it.speed == 1.0 && it.pick.uri == Uri.parse("file:///m/1.mp4") })
    }

    /**
     * A seek's session opens a voice sounding at its target there: its source from the clip's source time at that frame
     * (clip 11 at 2 s: 1 s + 2 s into the file; clip 14's handle at 3 s: 5 s), for the rest of the voice.
     */
    @Test fun aVoiceOpenedInsideItReadsItsSourceFromThere() {
        val opened = ArrayList<Opened>()
        val p = ready(plan(opened = opened))
        val st = MixSession.open(p, at = 2L * rate)
        st.use { s -> val b = FloatArray(1024 * 2); s.render(2L * rate, 1024, b) }
        assertEquals(3_000_000L, opened.single().start)
        assertEquals((3.4 * rate).toLong() - 2L * rate, opened.single().frames)
        opened.clear()
        MixSession.open(p, at = 3L * rate).use { s -> val b = FloatArray(1024 * 2); s.render(3L * rate, 1024, b) }
        val byStart = opened.sortedBy { it.start }
        assertEquals("clip 11 in its handle", 3_000_000L + 1_000_000L, byStart[0].start)
        assertEquals("clip 14 inside its handle", 5_000_000L, byStart[1].start)
        assertEquals(6L * rate - 3L * rate, byStart[1].frames)
    }

    @Test fun theGainsAreTheOldPiecesRampsAndLevels() {
        val p = ready(plan())
        val v = p.tracks.single().voices.associateBy { it.clipId }
        fun g(id: Long, t: Double) = (v[id] as PlannedVoice).let { ContinuousPlanner.gainAt(piecesOf(id), t) }
        assertEquals(1f, g(11, 1.0), 1e-6f)
        assertEquals(cos(0.75 * PI / 2).toFloat(), g(11, 3.2), 1e-5f)          // in its handle, fading out
        assertEquals(sin(0.25 * PI / 2).toFloat(), g(14, 2.8), 1e-5f)          // in its handle, fading in
        assertEquals(cos(0.5 * PI / 2).toFloat(), g(14, 5.5), 1e-5f)           // the fade-out to nothing
        // and the mix of two voices of 1.0 is their gains summed, frame by frame
        val out = render(p)
        for (sec in listOf(1.0, 2.8, 3.0, 3.2, 4.0, 5.5)) {
            val f = (sec * rate).toInt()
            val want = ContinuousPlanner.gainAt(piecesOf(11), f.toDouble() / rate) + ContinuousPlanner.gainAt(piecesOf(14), f.toDouble() / rate)
            assertEquals("at $sec s", want, out[f * 2], 1e-5f)
        }
    }

    private fun piecesOf(id: Long): List<se.gendut.klipp.engine.AudioPiece> {
        val ap = se.gendut.klipp.engine.AudioPlanner.plan(snap().sequence!!.audio[0]) { 10.0 }
        return (ap.base + ap.over).filter { it.clip == id }.sortedBy { it.start }
    }

    @Test fun theTracksVolumeAndMasterComeAfterItsEffects() {
        val s = snap().let { s -> s.copy(sequence = s.sequence!!.copy(audio = s.sequence!!.audio.mapIndexed { i, t -> if (i == 0) t.copy(volumeDb = -6.0) else t })) }
        val p = ready(plan(s, master = 0.5f))
        assertEquals(CompositionBuilder.dbToGain(-6.0) * 0.5f, p.tracks.single().postGain(100), 1e-6f)
        // automation: the track's volume at the frame's time
        val a = s.copy(sequence = s.sequence!!.copy(audio = s.sequence!!.audio.mapIndexed { i, t -> if (i == 0) t.copy(volKf = listOf(0.0 to 0.0, 6.0 to -12.0)) else t }))
        val pa = ready(plan(a))
        assertEquals(CompositionBuilder.dbToGain(-6.0), pa.tracks.single().postGain(3L * rate), 1e-5f)
    }

    /** The resolver is asked once per voice, when planning – what a source opened later plays is frozen in the order. */
    @Test fun whatAVoicePlaysIsResolvedOnceAndFrozen() {
        var calls = 0
        var file = "a"
        val opened = ArrayList<Opened>()
        val p = ready(plan(resolve = { calls++; AudioChannels.Pick(Uri.parse("file:///$file.wav"), listOf(1)) }, opened = opened))
        assertEquals(2, calls)
        file = "b"
        render(p); render(p, at = 3L * rate)
        assertEquals(2, calls)
        assertTrue(opened.all { it.pick.uri == Uri.parse("file:///a.wav") && it.pick.picks == listOf(1) })
    }

    /** F90/F91: the export's strictness is the old path's – an unchecked file stops the plan, as it stopped the export. */
    @Test fun anUncheckedFileStopsThePlanAsItStoppedTheExport() {
        AudioStreams.timingForTest = { null }
        try { plan(); fail("planned with a file never checked") } catch (e: AudioStreams.MissingStreamsException) {}
        AudioStreams.timingForTest = { AudioStreams.Timing.UNCERTAIN }
        try { plan(); fail("planned with a file of uncertain timing") } catch (e: AudioStreams.TimingUncertainException) {}
    }

    /**
     * F97, way 1: a rendered-ahead effect (noise reduction, speech enhancement) as a track insert. Its clips' files hold
     * the track's effects up to it (AudioRenders.split), and the track's chain on the sum is only the effects after it; a
     * clip whose file isn't ready (being rendered, failed) plays that part live in its own chain, the track's effects
     * numbered after the clip's. (It used to send the whole project to the old path.)
     */
    @Test fun aRenderedAheadTrackInsertIsInTheClipsAndTheTrackPlaysTheRest() {
        val s = snap()
        val denoise = AfxSnap(0, "denoise", true, emptyMap())
        val delay = AfxSnap(1, "delay", true, emptyMap())
        // trackAfx per clip: what its pieces say of the track (null: its file isn't ready – the track's whole rack)
        fun withTrack(rest: (Long) -> List<AfxSnap>?) = s.copy(sequence = s.sequence!!.copy(audio = s.sequence!!.audio.mapIndexed { i, t ->
            if (i == 0) t.copy(afx = listOf(denoise, delay), clips = t.clips.map { it.copy(afx = emptyList(), trackAfx = rest(it.id)) }) else t
        }))
        fun chains(snap: Snapshot): Pair<List<String>, Map<Long, List<String>>> {
            val track = ArrayList<String>(); val clips = HashMap<Long, List<String>>()
            var clip = 0L
            val o = ContinuousPlanner.plan(
                snap, rate, 1f, md = { 10.0 }, resolve = { CompositionBuilder.playedPick(it, uriOf, strict = true) },
                source = { _, _, _, _, fmt -> object : PcmSource { override fun read(at: Long, frames: Int, dest: FloatArray) { java.util.Arrays.fill(dest, 0, frames * fmt.channels, 0f) } } },
                chain = { effects, _ -> object : Dsp { override fun process(samples: FloatArray, frames: Int) {} }.also { _ ->
                    val names = effects.map { "${it.id}@${it.index}" }
                    if (effects.any { it.id == "delay" && it.index == 1 }) track += names else clips[clip] = names
                } },
            )
            val p = ready(o)
            p.tracks.single().dsp?.invoke()
            for (v in p.tracks.single().voices) { clip = v.clipId; v.open(TrackFormat(rate, 2), LiveState(), 64, 0).close() }
            return track to clips
        }
        // rendered: the clips play their files as they are, the track only the delay after the noise reduction
        chains(withTrack { listOf(delay) }).let { (track, clips) ->
            assertEquals(listOf("delay@1"), track)
            assertTrue("no clip chain: $clips", clips.isEmpty())
        }
        // not rendered yet (or failed): each clip runs the noise reduction live, the track still only the delay
        chains(withTrack { null }).let { (track, clips) ->
            assertEquals(listOf("delay@1"), track)
            assertEquals(mapOf(11L to listOf("denoise@1000"), 14L to listOf("denoise@1000")), clips)
        }
        // one ready, one not: the same track chain, the one not ready with the noise reduction in its own
        chains(withTrack { if (it == 11L) listOf(delay) else null }).let { (track, clips) ->
            assertEquals(listOf("delay@1"), track)
            assertEquals(mapOf(14L to listOf("denoise@1000")), clips)
        }
        // a file that holds another part of the track's rack than the track has now: not mixed on the sum – the old path
        val o = plan(withTrack { listOf(AfxSnap(2, "eq", true, emptyMap())) })
        assertTrue(o is ContinuousOrder.Unsupported && o.reason.contains("another part"))
        // (one that is off doesn't count: the whole rack on the track)
        val off = s.copy(sequence = s.sequence!!.copy(audio = s.sequence!!.audio.mapIndexed { i, t -> if (i == 0) t.copy(afx = listOf(AfxSnap(0, "denoise", false, emptyMap()))) else t }))
        assertTrue(plan(off) is ContinuousOrder.Ready)
    }

    /** A reversed clip whose reversed file isn't there (reverse on, speed 1) is never planned as the forward sound. */
    @Test fun aReversedClipWithoutItsFileIsNotPlannedForwards() {
        val s = snap()
        val rev = s.copy(sequence = s.sequence!!.copy(audio = s.sequence!!.audio.mapIndexed { i, t -> if (i == 0) t.copy(clips = t.clips.map { it.copy(reverse = it.id == 14L, speed = 1.0) }) else t }))
        try { plan(rev); fail("planned forwards") } catch (e: PreparedSoundMissing) { assertTrue(e.message!!.contains("14")) }
    }

    /** Nothing playable – the old path then exports no sound: so does the order (no tracks). */
    @Test fun nothingToPlayIsAnOrderWithoutTracks() {
        assertTrue(ready(plan(resolve = { null })).tracks.isEmpty())
    }

    private fun render(p: MixPlan, at: Long = 0): FloatArray {
        val out = FloatArray(((p.totalFrames - at) * 2).toInt())
        MixSession.open(p, at).use { s ->
            val buf = FloatArray(1024 * 2); var f = at
            while (f < p.totalFrames) { val n = minOf(1024L, p.totalFrames - f).toInt(); s.render(f, n, buf); System.arraycopy(buf, 0, out, ((f - at) * 2).toInt(), n * 2); f += n }
        }
        return out
    }

    /**
     * The alpha.15 review's F06: a Mono project's mix is folded before the limiter and the measurement – what plays and is
     * exported is the mean of its two sides, and the loudness and Normalize measured the unfolded stereo (L and R in
     * opposite phase: silence on export, on target as measured).
     */
    @Test fun aMonoProjectsMixIsFoldedBeforeItIsMeasured() {
        fun opposite(mono: Boolean): FloatArray {
            val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText())
            o.getJSONObject("sequence").put("mix", if (mono) "Mono" else "Stereo")
            val p = ready(ContinuousPlanner.plan(
                Snapshot.parse(o), rate, 1f, md = { 10.0 }, resolve = { CompositionBuilder.playedPick(it, uriOf, strict = true) },
                source = { _, _, _, _, fmt -> object : PcmSource {
                    override fun read(at: Long, frames: Int, dest: FloatArray) { for (i in 0 until frames * fmt.channels) dest[i] = if (i % 2 == 0) 0.5f else -0.5f }
                } },
                chain = { _, _ -> null },
            ))
            return render(p)
        }
        val mid = rate * 3 / 2 * 2 // 1.5 s, left
        val stereo = opposite(false)
        assertTrue("stereo keeps its sides", stereo[mid] > 0.1f && stereo[mid + 1] < -0.1f)
        val mono = opposite(true)
        assertEquals("mono: the mean", 0f, mono[mid], 1e-6f); assertEquals(0f, mono[mid + 1], 1e-6f)
    }

    // ---------------------------------------------------------------- the WAV and the composition

    /**
     * F99: a mix too long for a 32-bit float WAV (over 4 GiB: ~3 h 6 min at 48 kHz stereo) is written in 16 bits, the
     * same sound; one too long for that too goes to the old path – the export isn't refused.
     */
    @Test fun aVeryLongMixIsWrittenIn16BitsOrLeftToTheOldPath() {
        val fmt = TrackFormat(48000, 2)
        fun planOf(frames: Long) = MixPlan(fmt, frames, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, frames, { _ ->
            object : PcmSource { override fun read(at: Long, frames: Int, dest: FloatArray) { for (k in 0 until frames * 2) dest[k] = 0.5f } } })), null, { 1f })))
        assertEquals(4, ContinuousExport.sampleBytes(planOf(48000L * 3600 * 3)))
        assertEquals(2, ContinuousExport.sampleBytes(planOf(48000L * 3600 * 4)))
        assertEquals(null, ContinuousExport.sampleBytes(planOf(48000L * 3600 * 7)))
        // the 16-bit file: a PCM header and the same sound
        val dir = File(System.getProperty("java.io.tmpdir"), "f99-${System.nanoTime()}").apply { mkdirs() }
        val out = File(dir, "m.wav")
        ContinuousExport.writeWav(planOf(1000), out, {}, bytesPerSample = 2)
        val b = ByteBuffer.wrap(out.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, b.getShort(20).toInt()); assertEquals(16, b.getShort(34).toInt())
        assertEquals(44L + 1000 * 2 * 2, out.length())
        assertEquals(16384.0, b.getShort(44).toDouble(), 1.0)
        val r = kotlinx.coroutines.runBlocking { ContinuousExport.renderPlanned(dir, 48000, {}, {}) { ContinuousOrder.Ready(planOf(48000L * 3600 * 7)) } }
        assertEquals("too long for a WAV: the old path", null, r)
    }

    @Test fun theMixIsWrittenWholeOrNotAtAll() {
        val dir = File(System.getProperty("java.io.tmpdir"), "f68wav-${System.nanoTime()}").apply { mkdirs() }
        try {
            val p = ready(plan(value = 0.25f))
            val out = File(dir, "mix.wav")
            ContinuousExport.writeWav(p, out, {})
            assertEquals(44 + p.totalFrames * 2 * 4, out.length())
            RandomAccessFile(out, "r").use { f ->
                val h = ByteArray(44); f.readFully(h)
                val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals(3, b.getShort(20).toInt()); assertEquals(2, b.getShort(22).toInt()); assertEquals(rate, b.getInt(24)); assertEquals(32, b.getShort(34).toInt())
                f.seek(44 + (rate * 1L) * 8); val x = ByteArray(4); f.readFully(x)
                assertEquals(0.25f, ByteBuffer.wrap(x).order(ByteOrder.LITTLE_ENDIAN).float, 1e-6f)
            }
            // cancelled halfway: no file, not even a part
            val gone = File(dir, "gone.wav")
            var n = 0
            try { ContinuousExport.writeWav(p, gone, { if (++n > 50) throw java.util.concurrent.CancellationException("stop") }); fail("not cancelled") } catch (e: java.util.concurrent.CancellationException) {}
            assertTrue("nothing left: ${dir.list()!!.toList()}", dir.list()!!.toList() == listOf("mix.wav"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun theExportPlaysTheMixAsItsOnlySound() {
        val s = snap()
        val wav = Uri.parse("file:///c/mix.wav")
        val comp = CompositionBuilder.build(s, uriOf, output = ExportSettings(), continuous = ContinuousExport.Mix(wav, null, 6L * rate, rate))!!
        val audio = comp.sequences.filter { seq -> seq.editedMediaItems.any { it.removeVideo } }
        assertEquals(1, audio.size)
        assertEquals(wav, audio.single().editedMediaItems.single().mediaItem.localConfiguration!!.uri)
        assertEquals(6_000_000L, audio.single().editedMediaItems.single().durationUs)
        val none = CompositionBuilder.build(s, uriOf, output = ExportSettings(), continuous = ContinuousExport.Mix(null, null, 0, rate))!!
        assertTrue("no sound to play: no sound", none.sequences.none { seq -> seq.editedMediaItems.any { it.removeVideo } })
        // (and without the mix, the old pieces as ever)
        val old = CompositionBuilder.build(s, uriOf, output = ExportSettings())!!
        assertTrue(old.sequences.count { seq -> seq.editedMediaItems.any { it.removeVideo } } >= 2)
    }

    // ---------------------------------------------------------------- the mix file's owner, room, sweep, progress

    /**
     * Cancelled after the file is whole but before the result is handed over (withContext then throws instead of
     * returning): render, still its owner, deletes it – nothing is left behind.
     */
    @Test fun aLateCancellationLeavesNoMixFile() {
        val dir = File(System.getProperty("java.io.tmpdir"), "f68late-${System.nanoTime()}").apply { mkdirs() }
        try {
            val p = ready(plan())
            var returned = false
            var failure: Throwable? = null
            kotlinx.coroutines.runBlocking {
                lateinit var job: kotlinx.coroutines.Job
                job = launch(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        ContinuousExport.renderPlanned(dir, rate, {}, {}, afterPublish = { job.cancel() }) { ContinuousOrder.Ready(p) }
                        returned = true
                    } catch (e: Throwable) { failure = e }
                }
                job.join()
            }
            assertTrue("no result handed over", !returned)
            assertTrue("cancelled: $failure", failure is kotlinx.coroutines.CancellationException)
            assertEquals("nothing left: ${dir.list()!!.toList()}", emptyList<String>(), dir.list()!!.toList())
        } finally { dir.deleteRecursively() }
    }

    @Test fun roomIsCheckedBeforeTheMixAndItsSizeCantOverflow() {
        val p = ready(plan())
        assertEquals(44L + 6L * rate * 2 * 4, ContinuousExport.wavBytes(p))
        try { ContinuousExport.checkRoom(File("."), ContinuousExport.wavBytes(p), usable = 10_000_000L); fail("no room checked") } catch (e: ContinuousExport.NoRoom) {
            assertTrue(e.message!!, e.message!!.contains("MB needed"))
        }
        ContinuousExport.checkRoom(File("."), ContinuousExport.wavBytes(p), usable = 1L shl 40)
        val huge = MixPlan(TrackFormat(rate, 2), Long.MAX_VALUE / 4, emptyList())
        try { ContinuousExport.wavBytes(huge); fail("overflowed") } catch (e: ArithmeticException) {}
    }

    /**
     * The sweep deletes mix files no one in the process has claimed (a dead process's), and never a claimed one – however
     * old: ten minutes untouched doesn't prove a file abandoned (a long render, a cache entry in use).
     */
    @Test fun onlyUnclaimedMixFilesAreSwept() {
        val dir = File(System.getProperty("java.io.tmpdir"), "f68sweep-${System.nanoTime()}").apply { mkdirs() }
        try {
            val dead = listOf("mix_1.wav", "mix_2.wav.part").map { File(dir, it).apply { writeText("x") } }
            val inUse = File(dir, "mix_3.wav").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 24 * 3_600_000L) }
            val writing = File(dir, "mix_4.wav.part").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 24 * 3_600_000L) }
            val other = File(dir, "keep.wav").apply { writeText("x") }
            MixFiles.claim(inUse); MixFiles.claim(File(dir, "mix_4.wav"))
            try {
                ContinuousExport.sweep(dir)
                assertTrue("unclaimed: swept", dead.none { it.exists() })
                assertTrue("claimed, a day old: kept", inUse.exists())
                assertTrue("a claimed file's part: kept", writing.exists())
                assertTrue("not a mix file", other.exists())
            } finally { MixFiles.release(inUse); MixFiles.release(File(dir, "mix_4.wav")) }
            ContinuousExport.sweep(dir)
            assertTrue("released: swept", !inUse.exists() && !writing.exists())
        } finally { dir.deleteRecursively() }
    }

    /** A render's file is claimed while the export has it and released when the export discards it. */
    @Test fun anExportsMixIsClaimedUntilDiscarded() {
        val dir = File(System.getProperty("java.io.tmpdir"), "f68claim-${System.nanoTime()}").apply { mkdirs() }
        try {
            val p = ready(plan())
            val mix = kotlinx.coroutines.runBlocking { ContinuousExport.renderPlanned(dir, rate, {}, {}) { ContinuousOrder.Ready(p) } }!!
            assertTrue(MixFiles.claimed(mix.file!!))
            ContinuousExport.sweep(dir)
            assertTrue("in use: not swept", mix.file!!.exists())
            ContinuousExport.discard(mix)
            assertTrue(!mix.file!!.exists() && !MixFiles.claimed(mix.file!!))
        } finally { dir.deleteRecursively() }
    }

    @Test fun theRenderReportsItsProgress() {
        val dir = File(System.getProperty("java.io.tmpdir"), "f68prog-${System.nanoTime()}").apply { mkdirs() }
        try {
            val seen = ArrayList<Float>()
            ContinuousExport.writeWav(ready(plan()), File(dir, "m.wav"), {}, progress = { seen += it })
            assertEquals(1f, seen.last(), 0f)
            assertTrue("rising", seen.zipWithNext().all { (a, b) -> b > a })
            assertTrue("in steps, not per block: ${seen.size}", seen.size in 50..101)
        } finally { dir.deleteRecursively() }
    }

    private val delay = AfxSnap(1, "delay", true, emptyMap())

    private fun bare(clip: List<AfxSnap> = emptyList(), track: List<AfxSnap> = emptyList()): Snapshot {
        val s = snap()
        val q = s.sequence!!
        return s.copy(sequence = q.copy(audio = q.audio.map { t ->
            t.copy(afx = track, clips = t.clips.map { it.copy(afx = clip, trackAfx = null) })
        }))
    }

    private fun planned(
        s: Snapshot, boost: Float = 0f, opened: () -> Unit = {},
        chain: (List<AfxSnap>, TrackFormat) -> Dsp? = { _, _ -> null },
    ): ContinuousOrder = ContinuousPlanner.plan(
        s, rate, 1f, md = { 10.0 },
        resolve = { CompositionBuilder.playedPick(it, uriOf, strict = true) },
        source = { _, _, _, _, fmt ->
            opened()
            object : PcmSource {
                override fun read(at: Long, frames: Int, dest: FloatArray) {
                    java.util.Arrays.fill(dest, 0, frames * fmt.channels, 0.4f)
                }
            }
        },
        chain = chain, boostDb = boost,
    )

    private fun inDir(block: (File) -> Unit) {
        val dir = File(System.getProperty("java.io.tmpdir"), "k90ar-${System.nanoTime()}").apply { mkdirs() }
        try { block(dir) } finally { dir.deleteRecursively() }
    }

    private fun render(dir: File, order: ContinuousOrder) = kotlinx.coroutines.runBlocking {
        ContinuousExport.renderPlanned(dir, rate, {}, {}) { order }
    }

    private fun refused(s: Snapshot, boost: Float, message: String) = inDir { dir ->
        var asked = 0
        var part: File? = null
        val order = planned(s, boost) { _, _ ->
            asked++
            part = dir.listFiles()!!.single { it.name.endsWith(".part") }
            assertTrue(MixFiles.claimed(part!!))
            null
        }
        try {
            render(dir, order)
            fail("rendered without its chain")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, message == e.message)
        }
        assertEquals(1, asked)
        assertTrue(!MixFiles.claimed(requireNotNull(part)))
        assertEquals(emptyList<String>(), dir.list().orEmpty().toList())
    }

    @Test fun aRefusedClipChainFailsAndLeavesNoFile() =
        refused(bare(clip = listOf(delay)), 0f, "clip 11: its effects made no chain")

    @Test fun aRefusedTrackChainFailsAndLeavesNoFile() =
        refused(bare(track = listOf(delay)), 0f, "track 5: its effects made no chain")

    @Test fun aRefusedLimiterFailsAndLeavesNoFile() =
        refused(bare(), 12f, "the mix's limiter made no chain")

    private fun sampleAt(dir: File, order: ContinuousOrder): Float {
        val mix = requireNotNull(render(dir, order))
        try {
            return RandomAccessFile(requireNotNull(mix.file), "r").use { wav ->
                wav.seek(44L + rate * 2 * 4)
                Float.fromBits(Integer.reverseBytes(wav.readInt()))
            }
        } finally {
            ContinuousExport.discard(mix)
        }
    }

    @Test fun theBoostedSumOfTheTracksGoesThroughOneLimiter() = inDir { dir ->
        val one = bare()
        val q = one.sequence!!
        val t = q.audio.first().copy(transitions = emptyList())
        val copy = t.copy(id = t.id + 100, clips = t.clips.map { it.copy(id = it.id + 100) })
        val two = one.copy(sequence = q.copy(audio = listOf(t, copy)))

        val single = sampleAt(dir, planned(one))
        val before = sampleAt(dir, planned(two))
        assertEquals(0.4f, single, 1e-5f)
        assertEquals(2 * single, before, 1e-4f)

        val ceiling = CompositionBuilder.dbToGain(ContinuousPlanner.LIMIT_CEILING_DB).toFloat()
        var made = 0
        var position = 0L
        var input = Float.NaN
        val order = planned(two, 12f) { effects, _ ->
            assertEquals(listOf(ContinuousPlanner.LIMITER), effects)
            made++
            object : Dsp {
                override fun process(samples: FloatArray, frames: Int) {
                    val k = rate - position
                    if (k >= 0 && k < frames) input = samples[k.toInt() * 2]
                    position += frames
                    for (i in 0 until frames * 2) samples[i] = samples[i].coerceIn(-ceiling, ceiling)
                }
            }
        }
        val after = sampleAt(dir, order)

        assertEquals(1, made)
        assertEquals(before * CompositionBuilder.dbToGain(12.0).toFloat(), input, 1e-3f)
        assertTrue("the boost must reach past the ceiling", input > ceiling)
        assertEquals(ceiling, after, 1e-4f)
    }

    @Test fun emptySilentAndUnsupportedMakeNoOutputAndOpenNothing() = inDir { dir ->
        var opened = 0
        val s = bare()
        val q = s.sequence!!

        val full = ready(planned(s, opened = { opened++ }))
        assertTrue(full.tracks.isNotEmpty())
        val empty = MixPlan(TrackFormat(rate, 2), 0, full.tracks)

        val quiet = s.copy(sequence = q.copy(audio = q.audio.map { it.copy(clips = emptyList(), transitions = emptyList()) }))
        val silent = ready(planned(quiet, opened = { opened++ }))
        assertTrue(silent.tracks.isEmpty())
        assertEquals(6L * rate, silent.totalFrames)

        for (p in listOf(empty, silent)) {
            val mix = render(dir, ContinuousOrder.Ready(p))
            assertTrue(mix != null && mix.file == null)
        }
        val unsupported = planned(s.copy(sequence = null), opened = { opened++ })
        assertTrue(unsupported is ContinuousOrder.Unsupported)
        assertTrue(render(dir, unsupported) == null)

        assertEquals(0, opened)
        assertEquals(emptyList<String>(), dir.list().orEmpty().toList())
    }
}
