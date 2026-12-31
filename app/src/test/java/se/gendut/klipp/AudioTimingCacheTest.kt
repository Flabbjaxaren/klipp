package se.gendut.klipp

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioChannels
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.AudioStreams.Timing
import se.gendut.klipp.engine.AudioTiming
import se.gendut.klipp.engine.Snapshot
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Around the first stream's stand-in (F90/F91): which extractor's verdict counts, what plays while it is checked or
 * made, that nothing already put in time is put in time again, that a file replaced under its address is checked
 * again, and the cache's bounds – too long for a WAV, too little space, which stand-ins are removed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioTimingCacheTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val dir = File(System.getProperty("java.io.tmpdir"), "timing-cache-${System.nanoTime()}").apply { mkdirs() }

    /** (Robolectric's own extractor reads no real file: the device's reading is Media3's here) */
    @org.junit.Before fun deviceReads() { AudioStreams.deviceScanForTest = { c, u -> se.gendut.klipp.engine.AudioTiming.scan(c, u, 0, se.gendut.klipp.engine.AudioTiming.By.MEDIA3) } }

    @After fun clear() { AudioStreams.clearForTest(); AudioStreams.deviceScanForTest = null; AudioStreams.playerScanForTest = null; AudioStreams.probeForTest = null; dir.deleteRecursively() }

    private fun media(name: String, from: String = name): Uri {
        val f = File(dir, name)
        f.writeBytes(javaClass.classLoader!!.getResource("audio_timing/$from")!!.readBytes())
        return Uri.fromFile(f)
    }

    private fun snap() = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))

    private fun report(v: AudioTiming.Verdict) = AudioTiming.Report(v, 0, 0, 0, 10, 21333.3, "aac 1024")

    private fun waitForCheck(u: Uri): Timing {
        val t0 = System.currentTimeMillis()
        while (AudioStreams.timing(u) == null && System.currentTimeMillis() - t0 < 10_000) Thread.sleep(20)
        shadowOf(Looper.getMainLooper()).idle()
        return AudioStreams.timing(u)!!
    }

    private fun mediaIn(sub: String, name: String, from: String = name): Uri {
        val f = File(File(dir, sub).apply { mkdirs() }, name)
        f.writeBytes(javaClass.classLoader!!.getResource("audio_timing/$from")!!.readBytes())
        return Uri.fromFile(f)
    }

    /** Pairs of media id and reverse flag. */
    private fun timeline(clips: List<Pair<Long, Boolean>>, names: Map<Long, String>): Snapshot {
        val s = snap(); val q = s.sequence!!; val t = q.audio.first()
        val proto = t.clips.first(); val m = s.media.first()
        val list = names.map { (id, n) -> m.copy(id = id, name = n) }
        val track = t.copy(clips = clips.mapIndexed { i, (id, rev) ->
            proto.copy(id = proto.id + i, item = id, reverse = rev, start = i * proto.duration)
        })
        return s.copy(media = list, sequence = q.copy(audio = listOf(track) + q.audio.drop(1)))
    }

    private fun failure(s: Snapshot, uris: Map<Long, Uri>): Throwable? =
        runBlocking { runCatching { AudioStreams.await(ctx, s, { uris[it] }) } }.exceptionOrNull()

    private fun uncertain(e: Throwable?): List<Pair<String, String>> =
        (e as? AudioStreams.TimingUncertainException)?.files ?: throw AssertionError("expected TimingUncertainException, got $e")

    private fun missing(e: Throwable?): List<Triple<String, Int, String>> =
        (e as? AudioStreams.MissingStreamsException)?.missing ?: throw AssertionError("expected MissingStreamsException, got $e")

    /** Only the player sees the gap. */
    private fun readersDisagree() {
        AudioStreams.deviceScanForTest = { _, _ -> report(AudioTiming.Verdict.REGULAR) }
    }

    @Test fun sameSourcePlainAndReversedGivesNoIdenticalReports() {
        readersDisagree()
        val gap = media("gap.mp4")
        val e = failure(timeline(listOf(1L to false, 1L to true), mapOf(1L to "Take")), mapOf(1L to gap))
        val files = uncertain(e)
        assertEquals(Timing.UNCERTAIN, AudioStreams.timing(gap))
        assertEquals(2, files.size)
        assertTrue(files[1].second.endsWith(" – " + files[0].second))
        assertEquals("identical reports: $files", files.distinct(), files)
        assertTrue(files.all { it.first == "Take" })
    }

    @Test fun twoDifferentFilesWithTheSameNameAreBothKept() {
        readersDisagree()
        val a = mediaIn("a", "gap.mp4"); val b = mediaIn("b", "gap.mp4")
        val e = failure(timeline(listOf(1L to false, 2L to false), mapOf(1L to "Take", 2L to "Take")), mapOf(1L to a, 2L to b))
        val files = uncertain(e)
        assertEquals(Timing.UNCERTAIN, AudioStreams.timing(a))
        assertEquals(Timing.UNCERTAIN, AudioStreams.timing(b))
        assertEquals("merged by name: $files", 2, files.count { it.first == "Take" })
    }

    @Test fun mediaMissingFromListFallsBackToLastPathSegment() {
        readersDisagree()
        val gap = media("gap.mp4")
        val e = failure(timeline(listOf(1L to false), mapOf(99L to "Other")), mapOf(1L to gap))
        assertEquals("gap.mp4", uncertain(e).single().first)
    }

    @Test fun emptyNameFallsBackToLastPathSegment() {
        readersDisagree()
        val gap = media("gap.mp4")
        val e = failure(timeline(listOf(1L to false), mapOf(1L to "")), mapOf(1L to gap))
        assertEquals("gap.mp4", uncertain(e).single().first)
    }

    @Test fun uriWithoutLastSegmentFallsBackToTheUriString() {
        readersDisagree()
        AudioStreams.playerScanForTest = { _, _ -> throw java.io.IOException("gone") }
        val u = Uri.parse("content://authority")
        assertNull(u.lastPathSegment)
        val e = failure(timeline(listOf(1L to false), mapOf(1L to "")), mapOf(1L to u))
        assertEquals(u.toString(), missing(e).single().first)
    }

    @Test fun unreadableFilePlainAndReversedIsReportedOncePerSourceRound() {
        AudioStreams.deviceScanForTest = { _, _ -> throw java.io.IOException("removed") }
        val junk = File(dir, "junk.mp4").apply { writeBytes(ByteArray(16)) }.let { Uri.fromFile(it) }
        val e = failure(timeline(listOf(1L to false, 1L to true), mapOf(1L to "Junk")), mapOf(1L to junk))
        val m = missing(e)
        assertEquals("duplicates: $m", 1, m.size)
        assertEquals("Junk", m[0].first)
        assertEquals(-1, m[0].second)
    }

    @Test fun reversedOnlyIrregularMakesNoStandInAndIsNotMissing() {
        val gap = media("gap.mp4")
        val made = ArrayList<Int>()
        AudioStreams.decodeForTest = { _, _, k, out -> made += k; out.writeBytes(ByteArray(100)) }
        val e = failure(timeline(listOf(1L to true), mapOf(1L to "Take")), mapOf(1L to gap))
        assertTrue("a stand-in for a reversed-only file: $made", made.isEmpty())
        assertNull(e)
        assertEquals(Timing.IRREGULAR, AudioStreams.timing(gap))
        assertNull(AudioStreams.standIn(gap, 0))
    }

    @Test fun onlyWhatIsVerifiedCountsAsInTimeAConflictIsUncertain() {
        val ok = Result.success(report(AudioTiming.Verdict.REGULAR))
        val off = Result.success(report(AudioTiming.Verdict.IRREGULAR))
        val none = Result.failure<AudioTiming.Report>(AudioTiming.Unreadable("no audio"))
        fun r(v: AudioTiming.Verdict, first: Long, worst: Long, verified: Boolean = true) =
            Result.success(AudioTiming.Report(v, first, worst, 0, 95, 21333.3, "aac 1024", verified = verified))
        fun v(a: Result<AudioTiming.Report>, m: Result<AudioTiming.Report>, est: Boolean = false) = AudioStreams.verdict(a, m, est).let { it.timing to it.derivedOk }
        assertEquals(Timing.REGULAR to true, v(ok, ok))
        // (the device's report has the priming block before 0, the player's starts at 0: the same file)
        val gapA = r(AudioTiming.Verdict.IRREGULAR, -21_333, 3_500_000)
        val gapM = r(AudioTiming.Verdict.IRREGULAR, 0, 3_500_000)
        assertEquals(Timing.IRREGULAR to true, v(gapA, gapM))
        // a conflict – the device finds no gap, the player a 3.5 s one: uncertain, never in time
        val conflict = AudioStreams.verdict(r(AudioTiming.Verdict.REGULAR, 0, 0), gapM)
        assertEquals(Timing.UNCERTAIN to false, conflict.timing to conflict.derivedOk)
        assertTrue(conflict.why, conflict.why.contains(Str.t(R.string.audio_timing_why_disagree)))
        assertEquals(Timing.UNCERTAIN, v(r(AudioTiming.Verdict.IRREGULAR, 0, 0), r(AudioTiming.Verdict.IRREGULAR, 1_978_667, 0)).first)
        // readings that agree in their numbers but fall on either side of a threshold (a start 38 ms and 45 ms late):
        // they agree – off its time by either, and the stand-in placed by the times is right either way
        assertEquals(Timing.IRREGULAR to true, v(r(AudioTiming.Verdict.REGULAR, 38_000, 0), r(AudioTiming.Verdict.IRREGULAR, 45_000, 0)))
        // in time by the steps of a codec of several lengths only: not verified – uncertain
        assertEquals(Timing.UNCERTAIN, v(r(AudioTiming.Verdict.REGULAR, 0, 0, false), r(AudioTiming.Verdict.REGULAR, 0, 0, false)).first)
        assertEquals(Timing.REGULAR, v(r(AudioTiming.Verdict.REGULAR, 0, 0, false), r(AudioTiming.Verdict.REGULAR, 0, 0, true)).first)
        // only the player reads it (24-bit big-endian PCM): its verdict; verified or not
        assertEquals(Timing.REGULAR to true, v(none, ok))
        assertEquals(Timing.UNCERTAIN, v(none, r(AudioTiming.Verdict.REGULAR, 0, 0, false)).first)
        assertEquals(Timing.IRREGULAR to true, v(none, off))
        // only the device reads it: off – its stand-in puts it in time; in time – the player can't confirm it
        assertEquals(Timing.IRREGULAR to true, v(off, none))
        assertEquals(Timing.UNCERTAIN, v(ok, none).first)
        assertEquals(Timing.FAILED, v(none, none).first)
        // Android's Ogg reader estimates the times: no reading – the player's alone decides; reversed and rendered sound,
        // placed by the estimate, isn't verified
        assertEquals(Timing.REGULAR to false, v(r(AudioTiming.Verdict.IRREGULAR, 36_520, -81_562), ok, est = true))
        val ogg = File(dir, "voice.opus").apply { writeBytes("OggS".toByteArray() + ByteArray(60)) }
        assertTrue(AudioStreams.isOgg(ctx, Uri.fromFile(ogg)))
        assertTrue(!AudioStreams.isOgg(ctx, media("gap.mp4")))
    }

    @Test fun whatPlaysWhileTheFileIsCheckedAndItsStandInMade() {
        val gap = media("gap.mp4")
        // not checked yet: the file (the export always waits for the check)
        assertEquals(gap, AudioChannels.played(gap, gap, 0, emptyList())!!.uri)
        val release = CountDownLatch(1)
        AudioStreams.decodeForTest = { _, _, _, out -> release.await(10, TimeUnit.SECONDS); out.writeBytes(ByteArray(100)) }
        AudioStreams.ensure(ctx, snap()) { gap }
        assertEquals(Timing.IRREGULAR, waitForCheck(gap))
        // off its time and the stand-in being made: nothing – not the file's sound, known to be off – and the chip shows it
        assertNull(AudioChannels.played(gap, gap, 0, emptyList()))
        // (the chip's entry is posted from the worker: looked for until it is there)
        val tp = System.currentTimeMillis()
        while (AudioStreams.progress.keys.none { it.startsWith("$gap|") } && System.currentTimeMillis() - tp < 5000) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue(AudioStreams.progress.toString(), AudioStreams.progress.keys.any { it.startsWith("$gap|") })
        release.countDown()
        val t0 = System.currentTimeMillis()
        while (AudioStreams.standIn(gap, 0) == null && System.currentTimeMillis() - t0 < 10_000) Thread.sleep(20)
        assertEquals(AudioStreams.standIn(gap, 0), AudioChannels.played(gap, gap, 0, emptyList())!!.uri)
        // a file that can't be checked: nothing either
        val bad = Uri.fromFile(File(dir, "bad.mp4").apply { writeBytes(ByteArray(2048)) })
        AudioStreams.check(ctx, bad)
        assertEquals(Timing.FAILED, waitForCheck(bad))
        assertNull(AudioChannels.played(bad, bad, 0, emptyList()))
    }

    @Test fun nothingAlreadyInTimeIsPutInTimeAgain() {
        val gap = media("gap.mp4")
        AudioStreams.decodeForTest = { _, _, _, out -> out.writeBytes(ByteArray(100)) }
        AudioStreams.check(ctx, gap)
        assertEquals(Timing.IRREGULAR, waitForCheck(gap))
        // a reversed or rendered file of the stream (decoded by its times): played as it is
        val rendered = Uri.fromFile(File(dir, "rendered.wav").apply { writeBytes(ByteArray(100)) })
        assertEquals(rendered, AudioChannels.played(rendered, gap, 0, emptyList())!!.uri)
        // a stream ≥ 1 has its own stand-in (not the first stream's)
        AudioStreams.putForTest(gap, listOf(1, 1), mapOf(1 to File(dir, "s1.wav").apply { writeBytes(ByteArray(100)) }))
        assertEquals(Uri.fromFile(File(dir, "s1.wav")), AudioChannels.played(gap, gap, 1, emptyList())!!.uri)
        // the stand-in itself, were it ever a clip's file, is in time: checked, it is regular (a WAV from 0, no gaps)
        val r = runBlocking { runCatching { AudioStreams.await(ctx, snap(), { gap }) } }
        assertTrue(r.exceptionOrNull()?.toString(), r.isSuccess)
        val standIn = AudioStreams.standIn(gap, 0)!!
        assertEquals(standIn, AudioChannels.played(gap, gap, 0, emptyList())!!.uri)
        assertEquals("the stand-in's stand-in", standIn, AudioChannels.played(standIn, gap, 0, emptyList())!!.uri)
    }

    @Test fun aFileReplacedUnderItsAddressIsCheckedAgainByTheExport() {
        val u = media("cam.mp4", from = "regular.mp4")
        val made = ArrayList<Int>()
        AudioStreams.decodeForTest = { _, _, k, out -> made += k; out.writeBytes(ByteArray(100)) }
        assertTrue(runBlocking { runCatching { AudioStreams.await(ctx, snap(), { u }) } }.isSuccess)
        assertEquals(Timing.REGULAR, AudioStreams.timing(u))
        assertTrue(made.isEmpty())
        // the same address, another recording (with a gap)
        File(u.path!!).writeBytes(javaClass.classLoader!!.getResource("audio_timing/gap.mp4")!!.readBytes())
        assertTrue(runBlocking { runCatching { AudioStreams.await(ctx, snap(), { u }) } }.isSuccess)
        assertEquals(Timing.IRREGULAR, AudioStreams.timing(u))
        assertEquals(listOf(0), made)
        assertNotNull(AudioStreams.standIn(u, 0))
    }

    @Test fun aVerdictIsKeptForTheFileAsItWas() {
        // checked once (a project opened again isn't checked again): the verdict is kept by address, size and time
        val u = media("cam.mp4", from = "gap.mp4")
        AudioStreams.check(ctx, u)
        assertEquals(Timing.IRREGULAR, waitForCheck(u))
        assertEquals(1, AudioStreams.scansForTest.get())
        AudioStreams.clearForTest()
        // (the app starts again: the kept verdict, without reading the file)
        AudioStreams.check(ctx, u)
        assertEquals(Timing.IRREGULAR, waitForCheck(u))
        assertEquals("read again", 0, AudioStreams.scansForTest.get())
        // the file changed (another size): read again
        AudioStreams.clearForTest()
        File(u.path!!).writeBytes(javaClass.classLoader!!.getResource("audio_timing/regular.mp4")!!.readBytes())
        AudioStreams.check(ctx, u)
        assertEquals(Timing.REGULAR, waitForCheck(u))
        assertEquals(1, AudioStreams.scansForTest.get())
    }

    @Test fun aFileOnlyInTheMediaListGetsNoStandInUntilAClipOfItIsPlaced() {
        // (an import of camera files: each is checked; only what the timeline plays is decoded into the cache)
        val gap = media("gap.mp4")
        val made = ArrayList<Int>()
        AudioStreams.decodeForTest = { _, _, k, out -> made += k; out.writeBytes(ByteArray(100)) }
        AudioStreams.check(ctx, gap, name = "gap.mp4")
        assertEquals(Timing.IRREGULAR, waitForCheck(gap))
        Thread.sleep(200)
        assertTrue("a stand-in for a file no clip plays: $made", made.isEmpty())
        // a clip of it placed: the timeline asks for it
        AudioStreams.ensure(ctx, snap()) { gap }
        val t0 = System.currentTimeMillis()
        while (AudioStreams.standIn(gap, 0) == null && System.currentTimeMillis() - t0 < 10_000) Thread.sleep(20)
        assertEquals(listOf(0), made)
    }

    @Test fun soundThePlayerCantConfirmStopsTheExportAndPlaysAsItIsInThePreview() {
        // the player can't read the file's sound, the device reads it as in time: nothing confirms the playback
        AudioStreams.playerScanForTest = { _, _ -> throw AudioTiming.Unreadable("no stream the player reads") }
        AudioStreams.deviceScanForTest = { _, _ -> report(AudioTiming.Verdict.REGULAR) }
        val gap = media("gap.mp4")
        val made = ArrayList<Int>()
        AudioStreams.decodeForTest = { _, _, k, out -> made += k; out.writeBytes(ByteArray(100)) }
        val r = runBlocking { runCatching { AudioStreams.await(ctx, snap(), { gap }) } }
        val e = r.exceptionOrNull()
        assertTrue("the export went on with sound whose timing isn't sure: $e", e is AudioStreams.TimingUncertainException)
        assertTrue(e!!.message!!, e.message!!.contains("klipp_a.mp4") && e.message!!.contains(Str.t(R.string.audio_timing_why_player_unreadable)))
        assertEquals(Timing.UNCERTAIN, AudioStreams.timing(gap))
        assertTrue("no stand-in for an uncertain file: $made", made.isEmpty())
        // the preview plays it as it is (with the warning)
        assertEquals(gap, AudioChannels.played(gap, gap, 0, emptyList())!!.uri)
        // the clip's sound muted (its track), or an export without sound: it goes through
        val muted = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()).also {
            it.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0).put("muted", true) })
        assertTrue(runBlocking { runCatching { AudioStreams.await(ctx, muted, { gap }) } }.isSuccess)
        assertTrue(runBlocking { runCatching { AudioStreams.await(ctx, snap(), { gap }, audio = false) } }.isSuccess)
        AudioStreams.playerScanForTest = null
    }

    @Test fun readingsThatDisagreeStopTheExportPlayedAsItIsOrReversedAndThePreviewWarns() {
        // the device reads gap.mp4 as in time, the player finds the 1.5 s gap: a conflict
        AudioStreams.deviceScanForTest = { _, _ -> report(AudioTiming.Verdict.REGULAR) }
        val gap = media("gap.mp4")
        val made = ArrayList<Int>()
        AudioStreams.decodeForTest = { _, _, k, out -> made += k; out.writeBytes(ByteArray(100)) }
        val plain = runBlocking { runCatching { AudioStreams.await(ctx, snap(), { gap }) } }
        assertTrue("the export went on with a conflict: ${plain.exceptionOrNull()}", plain.exceptionOrNull() is AudioStreams.TimingUncertainException)
        assertEquals(Timing.UNCERTAIN, AudioStreams.timing(gap))
        assertTrue(!AudioStreams.derivedOk(gap))
        assertTrue("a stand-in for a file whose timing isn't sure: $made", made.isEmpty())
        val reversed = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()).also { o ->
            val c = o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0).getJSONArray("clips")
            for (i in 0 until c.length()) c.getJSONObject(i).put("reverse", true)
        })
        val r = runBlocking { runCatching { AudioStreams.await(ctx, reversed, { gap }) } }
        assertTrue("a reversed clip of it went through: ${r.exceptionOrNull()}", r.exceptionOrNull() is AudioStreams.TimingUncertainException)
        // the preview: said once (for the file as it plays, and for its reversed clips)
        val said = ArrayList<String>()
        AudioStreams.onMessage = { said += it }
        AudioStreams.ensure(ctx, reversed) { gap }
        AudioStreams.ensure(ctx, reversed) { gap }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(said.toString(), 1, said.count { it.startsWith(Str.t(R.string.audio_timing_uncertain_derived, "klipp_a.mp4", "").substringBefore("(")) })
        AudioStreams.onMessage = null
        // played as it is in the preview (with the warning)
        assertEquals(gap, AudioChannels.played(gap, gap, 0, emptyList())!!.uri)
    }

    @Test fun anOggFileIsVerifiedByItsPagesNotByItsPacketTimesAlone() {
        // Media3 times an Ogg file's packets by adding their lengths: verified only when they end where the last page
        // says the sound ends. Android's Ogg reading (an estimate) doesn't count.
        AudioStreams.deviceScanForTest = { _, _ -> report(AudioTiming.Verdict.IRREGULAR) }
        val ogg = media("voice.ogg")
        AudioStreams.check(ctx, ogg)
        assertEquals(Timing.REGULAR, waitForCheck(ogg))
        assertTrue(!AudioStreams.derivedOk(ogg))
        // the same file with its last page's granule a second further on (a gap the packet times can't show)
        val bytes = javaClass.classLoader!!.getResource("audio_timing/voice.ogg")!!.readBytes()
        var i = bytes.size - 27
        while (i >= 0 && !(bytes[i] == 'O'.code.toByte() && bytes[i + 1] == 'g'.code.toByte() && bytes[i + 2] == 'g'.code.toByte() && bytes[i + 3] == 'S'.code.toByte())) i--
        val g = java.nio.ByteBuffer.wrap(bytes, i + 6, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).long + 48_000
        java.nio.ByteBuffer.wrap(bytes, i + 6, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(g)
        val gap = Uri.fromFile(File(dir, "voice_gap.ogg").apply { writeBytes(bytes) })
        AudioStreams.check(ctx, gap)
        assertEquals(Timing.UNCERTAIN, waitForCheck(gap))
        // the last packet trimmed (Ogg's end trim: the last page 10 ms short of the packets' end) – normal
        java.nio.ByteBuffer.wrap(bytes, i + 6, 8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(g - 48_000 - 480)
        val trimmed = Uri.fromFile(File(dir, "voice_trim.ogg").apply { writeBytes(bytes) })
        AudioStreams.check(ctx, trimmed)
        assertEquals(Timing.REGULAR, waitForCheck(trimmed))
    }

    @Test fun soundNoStandInCanBeDecodedFromIsUncertainNotOffItsTime() {
        // only the player reads it (big-endian 24-bit PCM) and finds it off: the stand-in can't be decoded on the device
        val none = Result.failure<AudioTiming.Report>(AudioTiming.Unreadable("no stream"))
        val be = Result.success(report(AudioTiming.Verdict.IRREGULAR).copy(decodable = false))
        val v = AudioStreams.verdict(none, be)
        assertEquals(Timing.UNCERTAIN, v.timing)
        assertTrue(v.why, v.why.contains(Str.t(R.string.audio_timing_why_player_only)))
        // the device can decode it: correctable
        assertEquals(Timing.IRREGULAR, AudioStreams.verdict(Result.success(report(AudioTiming.Verdict.IRREGULAR)), be).timing)
    }

    @Test fun theExportsLastCheckLeavesRenderedFilesAlone() {
        // a clip whose rendered effect plays from a file of picked channels: the piece's item is the render (negative
        // id), whose file has no verdict of its own – it must not stop the export
        val render = File(dir, "render.wav").apply { writeBytes(AudioStreams.PcmPlacer.wavHeader(48_000, 2, 48_000) + ByteArray(4 * 48_000)) }
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText())
        val c = o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0).getJSONArray("clips")
        for (k in 0 until c.length()) c.getJSONObject(k).put("item", -(1L shl 40) - 5).put("sourceIn", 0.0)
        val comp = runCatching { se.gendut.klipp.engine.CompositionBuilder.build(Snapshot.parse(o), { Uri.fromFile(render) }, output = se.gendut.klipp.engine.ExportSettings()) }
        assertTrue(comp.exceptionOrNull()?.toString(), comp.isSuccess)
    }

    /** The fixture's timeline with A1's clips given denoise (rendered ahead – not yet made here). */
    private fun denoised() = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()).also { o ->
        val c = o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0).getJSONArray("clips")
        for (i in 0 until c.length()) c.getJSONObject(i).put("afx", org.json.JSONArray().put(JSONObject().put("i", 0).put("id", "denoise").put("on", true).put("p", JSONObject().put("amount", 40.0))))
    })

    @Test fun aClipWhoseRenderIsntMadeYetCountsAsRenderedForTheCheck() {
        // an Ogg voice note with denoise: the render isn't made when the export checks (it is made right after, from
        // the device's estimated times) – the clip is a rendered one all the same, and its sound isn't verified
        val ogg = media("voice.ogg")
        AudioStreams.decodeForTest = { _, _, _, out -> out.writeBytes(ByteArray(100)) }
        val r = runBlocking { runCatching { AudioStreams.await(ctx, denoised(), { ogg }) } }
        assertTrue("a not yet rendered clip of an Ogg file went through: ${r.exceptionOrNull()}", r.exceptionOrNull() is AudioStreams.TimingUncertainException)
        assertTrue(r.exceptionOrNull()!!.message!!, r.exceptionOrNull()!!.message!!.contains(Str.t(R.string.audio_timing_why_derived)))
        assertEquals(Timing.REGULAR, AudioStreams.timing(ogg))
        assertTrue(!AudioStreams.derivedOk(ogg))
        // without the effect: the file's own playback, verified by its pages – it goes through
        assertTrue(runBlocking { runCatching { AudioStreams.await(ctx, snap(), { ogg }) } }.isSuccess)
        // the preview warns for it too
        val said = ArrayList<String>()
        AudioStreams.onMessage = { said += it }
        AudioStreams.ensure(ctx, denoised()) { ogg }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(said.toString(), 1, said.count { it.startsWith(Str.t(R.string.audio_timing_uncertain_derived, "klipp_a.mp4", "").substringBefore("(")) })
        AudioStreams.onMessage = null
    }

    @Test fun aVerdictNotKeptIsReadAgainInTheSameRun() {
        // the device's reader couldn't open the file: the verdict isn't kept – not on disk, and not in memory either: the
        // next check in the same run reads the file again (no clearForTest)
        AudioStreams.deviceScanForTest = { _, _ -> throw AudioTiming.CantOpen("not yet") }
        val gap = media("gap.mp4")
        AudioStreams.check(ctx, gap)
        assertEquals(Timing.IRREGULAR, waitForCheck(gap))
        assertEquals(1, AudioStreams.scansForTest.get())
        AudioStreams.deviceScanForTest = { c, u -> AudioTiming.scan(c, u, 0, AudioTiming.By.MEDIA3) }
        assertEquals(Timing.IRREGULAR, runBlocking { AudioStreams.awaitTiming(ctx, gap) })
        assertEquals("the verdict not kept was used again", 2, AudioStreams.scansForTest.get())
        // now kept: the next check reads nothing
        assertEquals(Timing.IRREGULAR, runBlocking { AudioStreams.awaitTiming(ctx, gap) })
        assertEquals(2, AudioStreams.scansForTest.get())
    }

    @Test fun theExportsLastCheckStopsAnOriginalWithNoVerdict() {
        // an original media file the export finds no verdict for (as the comment says: never played as if in time)
        val gap = media("gap.mp4")
        val r = runCatching { se.gendut.klipp.engine.CompositionBuilder.build(snap(), { gap }, output = se.gendut.klipp.engine.ExportSettings()) }
        assertTrue("an original with no verdict was exported: ${r.exceptionOrNull()}", r.exceptionOrNull() is AudioStreams.MissingStreamsException)
        // with its verdict: built
        AudioStreams.check(ctx, gap)
        waitForCheck(gap)
        AudioStreams.decodeForTest = { _, _, _, out -> out.writeBytes(ByteArray(100)) }
        assertTrue(runBlocking { runCatching { AudioStreams.await(ctx, snap(), { gap }) } }.isSuccess)
        assertTrue(runCatching { se.gendut.klipp.engine.CompositionBuilder.build(snap(), { gap }, output = se.gendut.klipp.engine.ExportSettings()) }.isSuccess)
    }

    @Test fun readingsThatEndFarApartAreNoVerdict() {
        // an I/O error mid-read is taken for the end by the extractors: the device's reading stops 3 s in, the player's
        // reads on – one stopped short: no verdict now (not kept, read again), never a judgement of half the stream
        AudioStreams.deviceScanForTest = { c, u -> AudioTiming.scan(c, u, 0, AudioTiming.By.MEDIA3).copy(lastUs = 3_000_000) }
        val gap = media("gap.mp4")
        AudioStreams.check(ctx, gap)
        assertEquals(Timing.FAILED, waitForCheck(gap))
        AudioStreams.deviceScanForTest = { c, u -> AudioTiming.scan(c, u, 0, AudioTiming.By.MEDIA3) }
        AudioStreams.check(ctx, gap, again = true)
        val t0 = System.currentTimeMillis()
        while (AudioStreams.timing(gap) == Timing.FAILED && System.currentTimeMillis() - t0 < 10_000) Thread.sleep(20)
        assertEquals(Timing.IRREGULAR, AudioStreams.timing(gap))
    }

    @Test fun aFileOneReaderCouldntOpenGetsAVerdictThatIsntKept() {
        // (a provider still fetching the file: the device's reader couldn't open it – the player's verdict is used now,
        // and the file is read again next time instead of a one-sided verdict kept for good)
        AudioStreams.deviceScanForTest = { _, _ -> throw AudioTiming.CantOpen("not yet") }
        val gap = media("gap.mp4")
        AudioStreams.check(ctx, gap)
        assertEquals(Timing.IRREGULAR, waitForCheck(gap))
        AudioStreams.clearForTest()
        AudioStreams.deviceScanForTest = { c, u -> AudioTiming.scan(c, u, 0, AudioTiming.By.MEDIA3) }
        AudioStreams.check(ctx, gap)
        assertEquals(Timing.IRREGULAR, waitForCheck(gap))
        assertEquals("the one-sided verdict was kept", 1, AudioStreams.scansForTest.get())
    }

    @Test fun speechAnalysisWaitsForTheVerdictInsteadOfGuessingTheTimeBase() {
        // the check takes a while: the decode's time base must not be chosen from the verdict not being there yet
        val release = CountDownLatch(1)
        AudioStreams.deviceScanForTest = { c, u -> release.await(10, TimeUnit.SECONDS); AudioTiming.scan(c, u, 0, AudioTiming.By.MEDIA3) }
        val gap = media("gap.mp4")
        val r = runBlocking {
            val job = async(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.SpeechAudio.byTime(ctx, gap) }
            kotlinx.coroutines.delay(300)
            assertTrue("decided before the verdict", job.isActive)
            release.countDown()
            job.await()
        }
        assertTrue("a file off its time is read by its times", r)
        assertTrue(!runBlocking { se.gendut.klipp.engine.SpeechAudio.byTime(ctx, media("regular.mp4")) })
        // cancellable
        val slow = CountDownLatch(1)
        AudioStreams.deviceScanForTest = { c, u -> slow.await(10, TimeUnit.SECONDS); AudioTiming.scan(c, u, 0, AudioTiming.By.MEDIA3) }
        val late = media("late.mp4")
        val cancelled = runBlocking {
            val job = async(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.SpeechAudio.byTime(ctx, late) }
            kotlinx.coroutines.delay(200); job.cancel(); runCatching { job.await() }.exceptionOrNull()
        }
        slow.countDown()
        assertTrue("$cancelled", cancelled is kotlinx.coroutines.CancellationException)
        // a file that can't be read: an error, not a guess
        val bad = Uri.fromFile(File(dir, "bad.mp4").apply { writeBytes(ByteArray(2048)) })
        AudioStreams.deviceScanForTest = null
        assertTrue(runBlocking { runCatching { se.gendut.klipp.engine.SpeechAudio.byTime(ctx, bad) } }.isFailure)
    }

    @Test fun aFileUsedOnlyForASecondStreamIsCheckedForChangeAndItsStandInMadeAgain() {
        // a camera file whose clips use only its second microphone track; the file is replaced under its address
        val cam = media("cam.mp4", from = "regular.mp4")
        AudioStreams.probeForTest = { listOf(1, 1) }
        val made = ArrayList<String>()
        AudioStreams.decodeForTest = { _, _, k, out -> made += out.name; out.writeBytes(ByteArray(100 + made.size)) }
        val second = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()).also { o ->
            val c = o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0).getJSONArray("clips")
            for (i in 0 until c.length()) c.getJSONObject(i).put("audioStream", 1)
        })
        assertTrue(runBlocking { runCatching { AudioStreams.await(ctx, second, { cam }) } }.isSuccess)
        val first = AudioStreams.standIn(cam, 1)
        assertEquals(1, made.size)
        File(cam.path!!).writeBytes(javaClass.classLoader!!.getResource("audio_timing/gap.mp4")!!.readBytes())
        val again = runBlocking { runCatching { AudioStreams.await(ctx, second, { cam }) } }
        assertTrue(again.exceptionOrNull()?.toString(), again.isSuccess)
        assertEquals("the earlier file's stand-in was played for the new file", 2, made.size)
        assertTrue(AudioStreams.standIn(cam, 1) != first)
    }

    @Test fun retriesDuringPublicationOfAFailureAreCoalesced() {
        val gap = media("gap.mp4")
        AudioStreams.deviceScanForTest = { _, _ -> throw java.io.IOException("read error") }
        AudioStreams.publishedForTest = { uri ->
            if (uri == gap && AudioStreams.timing(uri) == Timing.FAILED) {
                AudioStreams.publishedForTest = null
                AudioStreams.deviceScanForTest = { c, u -> AudioTiming.scan(c, u, 0, AudioTiming.By.MEDIA3) }
                repeat(2) { AudioStreams.check(ctx, uri, again = true) }
            }
        }
        AudioStreams.check(ctx, gap)
        val start = System.nanoTime()
        while (AudioStreams.timing(gap) != Timing.IRREGULAR && System.nanoTime() - start < 10_000_000_000L) Thread.sleep(10)
        assertEquals(Timing.IRREGULAR, AudioStreams.timing(gap))
        assertEquals(2, AudioStreams.scansForTest.get())
    }

    @Test fun aReadingThatBrokeOffIsNoVerdictAndIsReadAgain() {
        // the device's reading fails half way (an I/O error): not "uncertain" kept for good – no verdict, read again
        AudioStreams.deviceScanForTest = { _, _ -> throw java.io.IOException("read error") }
        val gap = media("gap.mp4")
        AudioStreams.check(ctx, gap)
        assertEquals(Timing.FAILED, waitForCheck(gap))
        AudioStreams.deviceScanForTest = { c, u -> AudioTiming.scan(c, u, 0, AudioTiming.By.MEDIA3) }
        AudioStreams.check(ctx, gap, again = true)
        val t0 = System.currentTimeMillis()
        while (AudioStreams.timing(gap) == Timing.FAILED && System.currentTimeMillis() - t0 < 10_000) Thread.sleep(20)
        assertEquals(Timing.IRREGULAR, AudioStreams.timing(gap))
        // a deterministic "this extractor can't read the stream" (24-bit big-endian PCM on the device) is a verdict
        assertEquals(Timing.REGULAR, AudioStreams.verdict(Result.failure(AudioTiming.Unreadable("no stream")), Result.success(report(AudioTiming.Verdict.REGULAR))).timing)
    }

    @Test fun speechAnalysisOfAFileWithoutSoundIsEmptyNotAnError() {
        // (no sound: no speech – the verdict isn't waited for, and a file that has none is no failed check)
        val pcm = runBlocking { runCatching { se.gendut.klipp.engine.SpeechAudio.decode(ctx, media("noaudio.mp4"), 0.0, 3.0) } }
        assertTrue(pcm.exceptionOrNull()?.toString(), pcm.isSuccess)
        assertEquals(0, pcm.getOrThrow().size)
    }

    @Test fun tooLongForAWavOrTooLittleSpaceIsSaidBeforeAnythingIsWritten() {
        assertNull(AudioStreams.room(100_000_000, 10_000_000_000, 6.2))
        val long = AudioStreams.room(AudioStreams.PcmPlacer.MAX_DATA + 1, Long.MAX_VALUE, 6.2)!!
        assertTrue(long, long == Str.t(R.string.audio_standin_too_long, "%.1f".format(6.2)))
        val space = AudioStreams.room(700_000_000, 500_000_000, 6.2)!!
        assertEquals(Str.t(R.string.audio_standin_no_space, 764, 500), space)
    }

    @Test fun theCacheKeepsWhatIsUsedAndRemovesTheOldAndTheLeastUsedPastTheBudget() {
        val now = 100L * 24 * 3600 * 1000
        val day = 24L * 3600 * 1000
        val a = File("a.wav"); val b = File("b.wav"); val c = File("c.wav"); val d = File("d.wav")
        val files = listOf(Triple(a, 3L, now - 40 * day), Triple(b, 3L, now - 2 * day), Triple(c, 3L, now - day), Triple(d, 3L, now - 50 * day))
        // not used in 30 days: a and d – unless the timeline uses it now (d)
        assertEquals(listOf(a), AudioStreams.chooseToRemove(files, setOf(d), now, keepMs = 30 * day, budget = 100))
        // past the budget (12 bytes > 7): the least recently used that aren't in use, until under it
        assertEquals(listOf(a, b), AudioStreams.chooseToRemove(files, setOf(d), now, keepMs = 1000 * day, budget = 7))
        // everything in use: nothing goes, whatever the budget
        assertTrue(AudioStreams.chooseToRemove(files, setOf(a, b, c, d), now, keepMs = 1, budget = 0).isEmpty())
    }

    @Test fun theStandInReachesTheFilesEnd() {
        // a stream that stops before the picture does: silence on to the file's end (a clip there has its part)
        val sink = ByteArrayOutputStream()
        val p = AudioStreams.PcmPlacer(sink)
        p.put(0, 48_000, 2, ByteArray(2 * 480) { 1 })
        p.padTo(48_000, 2)
        assertEquals(48_000L, p.written)
        assertEquals(2 * 48_000, sink.size())
        // never shortened
        p.padTo(100, 2)
        assertEquals(48_000L, p.written)
    }
}
