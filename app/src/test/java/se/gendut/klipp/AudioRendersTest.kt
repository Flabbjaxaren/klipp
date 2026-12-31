package se.gendut.klipp

import android.net.Uri
import se.gendut.klipp.engine.AudioStreams
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.TransitionSnap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.AudioPlanner
import se.gendut.klipp.engine.AudioRenders
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.playable
import java.io.File

/** Rendered sound effects: which part of a rack goes into the file, and that the clip then plays it with the rest live. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioRendersTest {
    @After fun clear() = AudioRenders.clearForTest()

    private fun fx(i: Int, id: String, on: Boolean = true) = AfxSnap(i, id, on, mapOf("amount" to 40.0))

    @Test fun theRackIsRenderedUpToTheLastRenderedEffect() {
        assertNull(AudioRenders.split(listOf(fx(0, "parametric_eq"), fx(1, "hard_limiter"))))
        assertNull(AudioRenders.split(listOf(fx(0, "denoise", on = false))))
        val (pre, rest) = AudioRenders.split(listOf(fx(0, "parametric_eq"), fx(1, "studio_reverb", on = false), fx(2, "denoise"), fx(3, "hard_limiter")))!!
        // the effects in front that are on go into the file with it; the ones after play live
        assertEquals(listOf(0, 2), pre.map { it.index })
        assertEquals(listOf(3), rest.map { it.index })
    }

    private fun snap(): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val c = o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0).getJSONArray("clips").getJSONObject(1)
        c.put("afx", JSONArray().put(JSONObject().put("i", 0).put("id", "denoise").put("on", true).put("p", JSONObject().put("amount", 40.0)))
            .put(JSONObject().put("i", 1).put("id", "hard_limiter").put("on", true).put("p", JSONObject())))
        return Snapshot.parse(o)
    }

    /** An echo in the file: one that starts before the clip would echo what was cut away; and its time is as set at any speed. */
    @Test fun aRenderedEchoHoldsNothingFromBeforeTheClipAndKeepsItsTime() {
        val echo = AfxSnap(0, "delay", true, mapOf("delay" to 0.7))
        assertEquals(1.4, AudioRenders.timed(listOf(echo), 2.0)[0].params["delay"]!!, 1e-9)
        assertEquals(0.35, AudioRenders.timed(listOf(echo), -0.5)[0].params["delay"]!!, 1e-9)
        assertEquals(2.0, AudioRenders.timed(listOf(echo.copy(params = emptyMap())), 4.0)[0].params["delay"]!!, 1e-9)
        assertSame(echo, AudioRenders.timed(listOf(echo), 1.0)[0])
        val s0 = snap(); val q = s0.sequence!!; val t = q.audio[0]
        val orig = t.clips[1].let { it.copy(afx = listOf(echo) + it.afx.map { e -> e.copy(index = e.index + 1) }) }
        val s = s0.copy(sequence = q.copy(audio = listOf(t.copy(clips = t.clips.map { if (it.id == orig.id) orig else it })) + q.audio.drop(1)))
        val chain = AfxSnap.chainJson(AudioRenders.timed(AudioRenders.split(orig.afx)!!.pre, orig.speed))
        val wav = File.createTempFile("afxr", ".wav").apply { deleteOnExit() }
        val end = orig.sourceIn + orig.duration * orig.speed + 1.0
        AudioRenders.putForTest(orig.item, "content://a", orig.sourceIn - 1.0, end, chain, wav)
        assertEquals("a file from before the clip isn't used", orig.item, s.playable().sequence!!.audio[0].clips[1].item)
        AudioRenders.clearForTest()
        val id = AudioRenders.putForTest(orig.item, "content://a", orig.sourceIn, end, chain, wav)
        assertEquals(id, s.playable().sequence!!.audio[0].clips[1].item)
    }

    @Test fun aClipPlaysItsRenderedFileWithTheRestOfItsEffectsLive() {
        val s = snap()
        val orig = s.sequence!!.audio[0].clips[1]
        // without a file: unchanged (the effects play live until it is ready)
        assertSame(s, s.playable())
        val (pre, _) = AudioRenders.split(orig.afx)!!
        val wav = File.createTempFile("afxr", ".wav").apply { deleteOnExit() }
        val id = AudioRenders.putForTest(orig.item, "content://a", orig.sourceIn - 1.0, orig.sourceIn + orig.duration + 1.0, AfxSnap.chainJson(pre), wav)
        val c = s.playable().sequence!!.audio[0].clips[1]
        assertEquals(id, c.item)
        assertEquals(1.0, c.sourceIn, 1e-9)
        assertEquals(listOf("hard_limiter"), c.afx.map { it.id })
        assertTrue(id < -(1L shl 40) + 1)
        // other settings than the file was made with: not used
        AudioRenders.clearForTest()
        AudioRenders.putForTest(orig.item, "content://a", orig.sourceIn - 1.0, orig.sourceIn + orig.duration + 1.0, AfxSnap.chainJson(pre.map { it.copy(params = mapOf("amount" to 90.0)) }), wav)
        assertEquals(orig.item, s.playable().sequence!!.audio[0].clips[1].item)
    }

    @Test fun aCrossfadeIsHeardFromTheFileToo() {
        val s = snap()
        val t = s.sequence!!.audio[0]
        val c = t.clips[1]
        fun with(end: Double) = t.copy(transitions = listOf(se.gendut.klipp.engine.TransitionSnap(1, "x", c.start + c.duration - 0.5, end + 0.5, c.id, 999)))
        val s1 = c.sourceIn + c.duration * c.speed
        assertEquals(c.sourceIn to s1, AudioRenders.heardOf(c, t.copy(transitions = emptyList()), 100.0))
        assertEquals(s1 + 0.8 * c.speed, AudioRenders.heardOf(c, with(0.8), 100.0).second, 1e-6)
        // as far as the file goes; and its length not known: the clip's own stretch
        assertEquals(s1 + 0.2, AudioRenders.heardOf(c, with(0.8), s1 + 0.2).second, 1e-6)
        assertEquals(s1, AudioRenders.heardOf(c, with(0.8), null).second, 1e-6)
    }

    @Test fun anotherProjectsNumbersAreNotTheseFiles() {
        val s = snap()
        val orig = s.sequence!!.audio[0].clips[1]
        val (pre, _) = AudioRenders.split(orig.afx)!!
        val wav = File.createTempFile("afxr", ".wav").apply { deleteOnExit() }
        AudioRenders.putForTest(orig.item, "content://a", orig.sourceIn - 1.0, orig.sourceIn + orig.duration + 1.0, AfxSnap.chainJson(pre), wav)
        AudioRenders.forgetProject()
        assertEquals(orig.item, s.playable().sequence!!.audio[0].clips[1].item)
    }

    @Test fun aFileBeingPlayedIsNotTheOneDeleted() {
        val orig = snap().sequence!!.audio[0].clips[1]
        val dir = java.nio.file.Files.createTempDirectory("afx").toFile()
        // the first (oldest) is on the timeline; those after it were for items no longer there
        val files = (0..65).map { File(dir, "$it.wav").apply { writeText("x") } }
        AudioRenders.putForTest(orig.item, "content://a", 0.0, 9.0, "[]", files[0])
        for (i in 1..65) { AudioRenders.putForTest(7777, "content://$i", 0.0, 9.0, "[]", files[i]) }
        AudioRenders.trimForTest(dir)
        assertTrue("the file being played was deleted", files[0].exists())
        assertEquals(60, files.count { it.exists() })
        dir.deleteRecursively()
    }

    @Test fun aTracksRenderedEffectGoesIntoEachClipsFile() {
        // the clip's effects that are on, then the track's up to its last rendered one (numbered after the clip's)
        val sp = AudioRenders.split(listOf(fx(0, "parametric_eq"), fx(1, "hard_limiter", on = false)),
            listOf(fx(0, "compressor"), fx(1, "denoise"), fx(2, "studio_reverb")))!!
        assertEquals(listOf("parametric_eq", "compressor", "denoise"), sp.pre.map { it.id })
        assertEquals(listOf(0, 1000, 1001), sp.pre.map { it.index })
        assertTrue(sp.rest.isEmpty())
        // the track's effects after it still play, live, after the file
        assertEquals(listOf("studio_reverb"), sp.trackRest!!.map { it.id })
        // a track without one: the clip's own split, the track's rack untouched
        assertNull(AudioRenders.split(listOf(fx(0, "denoise")), listOf(fx(0, "compressor")))!!.trackRest)
    }

    private fun trackSnap(): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0)
            .put("afx", JSONArray().put(JSONObject().put("i", 0).put("id", "speech_enhance").put("on", true).put("p", JSONObject().put("amount", 50.0)))
                .put(JSONObject().put("i", 1).put("id", "hard_limiter").put("on", true).put("p", JSONObject())))
        return Snapshot.parse(o)
    }

    @Test fun aClipPlaysItsTracksRenderedEffectFromItsFile() {
        val s = trackSnap()
        val t = s.sequence!!.audio[0]
        val orig = t.clips[1]
        assertTrue(AudioRenders.hasRendered(orig, t))
        // without a file: unchanged – the track's effects play live
        assertSame(s, s.playable())
        val pre = AudioRenders.split(orig.afx, t.afx)!!.pre
        val wav = File.createTempFile("afxt", ".wav").apply { deleteOnExit() }
        val id = AudioRenders.putForTest(orig.item, "content://a", orig.sourceIn - 1.0, orig.sourceIn + orig.duration + 1.0, AfxSnap.chainJson(pre), wav)
        val pt = s.playable().sequence!!.audio[0]
        val c = pt.clips[1]
        assertEquals(id, c.item)
        // played after the file: only the track's effects after the rendered one
        assertEquals(listOf("hard_limiter"), c.trackAfx!!.map { it.id })
        // the other clip has no file yet: it keeps the track's whole rack
        assertNull(pt.clips[0].trackAfx)
        // and the pieces carry it to the player
        val pieces = AudioPlanner.plan(pt) { 100.0 }.base
        assertEquals(listOf("hard_limiter"), pieces.first { it.clip == orig.id }.trackAfx!!.map { it.id })
        assertNull(pieces.first { it.clip == t.clips[0].id }.trackAfx)
    }

    /**
     * The alpha.15 review's F33: a render that failed (a file offline for a moment, storage full, a busy decoder) is tried
     * again by the next export – it was never tried again in the process, so the export kept the live (weaker) effect.
     */
    @Test fun aFailedRenderIsTriedAgainByTheNextExport() {
        val c = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val s = snap()
        val gone = android.net.Uri.fromFile(File(c.cacheDir, "not-there.wav"))
        val before = AudioRenders.attempts.get()
        assertEquals(false, kotlinx.coroutines.runBlocking { AudioRenders.await(c, s) { gone } })
        assertEquals("the first export tries it", before + 1, AudioRenders.attempts.get())
        assertEquals(false, kotlinx.coroutines.runBlocking { AudioRenders.await(c, s) { gone } })
        assertEquals("the next export tries it again", before + 2, AudioRenders.attempts.get())
    }

    @get:org.junit.Rule val renderedFiles = org.junit.rules.TemporaryFolder()

    private fun timedClip() = snap().sequence!!.audio[0].clips[1]
        .copy(start = 10.0, duration = 2.0, sourceIn = 5.0, speed = 2.0)

    private fun tr(start: Double, dur: Double, from: Long?, to: Long?) =
        TransitionSnap((from ?: to ?: 0L) * 10000 + (to ?: 0L), "constant_power", start, dur, from, to)

    private fun heard(c: ClipSnap, t: TrackSnap, a: Double, b: Double, len: Double = 100.0) {
        val r = AudioRenders.heardOf(c, t, len)
        assertEquals(a, r.first, 1e-6)
        assertEquals(b, r.second, 1e-6)
    }

    @Test fun crossfadesExtendTheSourceRangeAtDoubleAndNegativeSpeed() {
        val c = timedClip()
        val into = tr(9.5, 1.0, 999, c.id)
        val out = tr(11.5, 1.25, c.id, 998)
        val t = snap().sequence!!.audio[0].copy(transitions = listOf(into, out))
        heard(c, t, 4.0, 10.5)
        assertEquals(5.0 to 9.0, AudioRenders.heardOf(c, t, null))
        heard(c, t, 4.0, 9.5, len = 9.5)
        heard(c.copy(speed = -2.0), t, 4.0, 10.5)
        heard(c, t.copy(transitions = listOf(into)), 4.0, 9.0)
        heard(c, t.copy(transitions = listOf(out)), 5.0, 10.5)
        // a fade with only one clip is no crossfade
        heard(c, t.copy(transitions = listOf(tr(9.5, 1.0, null, c.id), tr(11.5, 1.25, c.id, null))), 5.0, 9.0)
        // the longest reach on each side counts, not the sum
        val more = listOf(into, tr(9.0, 1.5, 997, c.id), out, tr(11.5, 1.5, c.id, 996))
        heard(c, t.copy(transitions = more), 3.0, 11.0)
        heard(c, t.copy(transitions = more.reversed()), 3.0, 11.0)
    }

    @Test fun crossfadeExtensionStaysInsideTheSource() {
        val c = timedClip()
        val t = snap().sequence!!.audio[0].copy(
            transitions = listOf(tr(9.5, 1.0, 999, c.id), tr(11.5, 1.25, c.id, 998)))
        heard(c.copy(sourceIn = 0.5), t, 0.0, 6.0)
        // a short reported length never cuts the clip's own stretch
        heard(c, t, 4.0, 9.0, len = 8.0)
    }

    private fun rendered(): Pair<Snapshot, ClipSnap> {
        val s = snap(); val c = s.sequence!!.audio[0].clips[1]
        val (pre, _) = AudioRenders.split(c.afx)!!
        val wav = renderedFiles.newFile()
        AudioRenders.putForTest(c.item, "content://a", c.sourceIn - 1.0, c.sourceIn + c.duration + 1.0, AfxSnap.chainJson(pre), wav)
        return s to c.copy(audioStream = 0, sourceChannels = emptyList(), layoutItem = null)
    }

    private fun withClip(s: Snapshot, c: ClipSnap): Snapshot {
        val q = s.sequence!!; val t = q.audio[0]
        val nt = t.copy(clips = t.clips.map { if (it.id == c.id) c else it })
        return s.copy(sequence = q.copy(audio = listOf(nt) + q.audio.drop(1)))
    }

    @Test fun anotherStreamOrChannelIsNotTheDefaultRender() {
        val (s, def) = rendered(); val t = s.sequence!!.audio[0]
        for (v in listOf(
            def.copy(audioStream = 1),
            def.copy(sourceChannels = listOf(0)),
            def.copy(sourceChannels = listOf(1)),
            def.copy(audioStream = 1, sourceChannels = listOf(1)),
        )) assertSame(v, AudioRenders.rewrite(v, t))
    }

    @Test fun anotherClipIdOnTheSameItemIsNotRewrittenEither() {
        val (s, def) = rendered(); val t = s.sequence!!.audio[0]
        val other = def.copy(id = def.id + 1000, audioStream = 1)
        assertSame(other, AudioRenders.rewrite(other, t))
    }

    @Test fun neededStillListsStream1() {
        val (s, def) = rendered()
        val s1 = withClip(s, def.copy(audioStream = 1))
        val n = AudioStreams.needed(s1, { Uri.parse("content://a") })
        assertTrue(n.any { it.stream == 1 })
    }

    @Test fun backToDefaultIsRewrittenAgain() {
        val (s, def) = rendered(); val t = s.sequence!!.audio[0]
        val v = def.copy(audioStream = 1, sourceChannels = listOf(0))
        assertSame(v, AudioRenders.rewrite(v, t))
        val back = AudioRenders.rewrite(v.copy(audioStream = 0, sourceChannels = emptyList()), t)
        assertTrue(back.item != def.item)
        assertEquals(1.0, back.sourceIn, 1e-9)
    }

    @Test fun explicitFullStereoIsNotTheItemFallback() {
        val (s, def) = rendered()
        val v = def.copy(sourceChannels = listOf(0, 1))
        assertSame(v, AudioRenders.rewrite(v, s.sequence!!.audio[0]))
    }

    private fun reverbClip() = timedClip().copy(
        speed = 1.0, afx = listOf(fx(0, "studio_reverb"), fx(1, "denoise"), fx(2, "hard_limiter")))

    private fun put(c: ClipSnap, chain: List<AfxSnap> = AudioRenders.split(c.afx)!!.pre): Pair<Long, File> {
        val wav = renderedFiles.newFile()
        val id = AudioRenders.putForTest(c.item, "content://a", c.sourceIn,
            c.sourceIn + c.duration, AfxSnap.chainJson(chain), wav)
        return id to wav
    }

    @Test fun aReverbFileSurvivesATailTrimButNotAHeadTrim() {
        val c = reverbClip()
        val (id, _) = put(c)
        val tail = AudioRenders.rewrite(c.copy(duration = 1.0))
        assertEquals(id, tail.item)
        assertEquals(0.0, tail.sourceIn, 1e-9)
        assertEquals(listOf("hard_limiter"), tail.afx.map { it.id })
        val head = c.copy(sourceIn = c.sourceIn + 0.5, duration = 1.0)
        assertSame(head, AudioRenders.rewrite(head))
    }

    @Test fun aMissingFileOrAnIncompleteChainIsNotUsed() {
        val c = reverbClip()
        val (id, wav) = put(c)
        assertTrue(wav.delete())
        assertSame(c, AudioRenders.rewrite(c))
        assertNull(AudioRenders.uriOf(id))
        assertTrue(AudioRenders.hasRendered(c))
        AudioRenders.clearForTest()
        put(c, AudioRenders.split(c.afx)!!.pre.drop(1))
        assertSame(c, AudioRenders.rewrite(c))
    }

    @Test fun rewriteKeepsTheLayoutItem() {
        val c = reverbClip()
        val (id, _) = put(c)
        assertEquals(c.item, AudioRenders.rewrite(c.copy(layoutItem = null)).layoutItem)
        val out = AudioRenders.rewrite(c.copy(layoutItem = 4242L))
        assertEquals(id, out.item)
        assertEquals(4242L, out.layoutItem)
    }

    @Test fun holdTextAndReverseClipsAreLeftAlone() {
        val c = reverbClip()
        val (id, _) = put(c)
        assertEquals(id, AudioRenders.rewrite(c).item)
        listOf(c.copy(hold = 1.0), c.copy(text = TextSnap("t", 12.0, null, null)), c.copy(reverse = true))
            .forEach { assertSame(it, AudioRenders.rewrite(it)) }
    }

    @Test fun uriOfAndHasRenderedAnswerOnlyForWhatIsThere() {
        val c = reverbClip()
        val (id, wav) = put(c)
        assertEquals(android.net.Uri.fromFile(wav), AudioRenders.uriOf(id))
        assertNull(AudioRenders.uriOf(c.item))
        val bare = c.copy(afx = emptyList())
        val t = snap().sequence!!.audio[0]
        assertFalse(AudioRenders.hasRendered(bare))
        assertTrue(AudioRenders.hasRendered(bare, t.copy(afx = listOf(fx(0, "denoise")))))
        assertFalse(AudioRenders.hasRendered(bare, t.copy(afx = listOf(fx(0, "denoise", on = false)))))
        AudioRenders.clearForTest()
        assertNull(AudioRenders.uriOf(id))
    }
}
