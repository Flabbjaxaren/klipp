package se.gendut.klipp

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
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

    @After fun clear() { AudioStreams.clearForTest(); AudioStreams.deviceScanForTest = null; dir.deleteRecursively() }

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

    @Test fun bothExtractorsMustAgreeOnTheTimeBeingOffNeitherReadingItFails() {
        val ok = Result.success(report(AudioTiming.Verdict.REGULAR))
        val off = Result.success(report(AudioTiming.Verdict.IRREGULAR))
        val none = Result.failure<AudioTiming.Report>(AudioTiming.Unreadable("no audio"))
        assertEquals(Timing.REGULAR, AudioStreams.verdict(ok, ok).first)
        assertEquals(Timing.IRREGULAR, AudioStreams.verdict(off, off).first)
        // (the device's report has the priming block before 0, the player's starts at 0: the same file)
        val gapA = Result.success(AudioTiming.Report(AudioTiming.Verdict.IRREGULAR, -21_333, 3_500_000, 4_716_000, 95, 21333.3, "aac 1024"))
        val gapM = Result.success(AudioTiming.Report(AudioTiming.Verdict.IRREGULAR, 0, 3_500_000, 4_737_333, 95, 21333.3, "aac 1024"))
        assertEquals(Timing.IRREGULAR, AudioStreams.verdict(gapA, gapM).first)
        // the extractors disagree (one reads an edit list the other ignores): the stand-in, placed by the device's
        // times, could be no better than the file – the file plays as it always has
        val (t, why) = AudioStreams.verdict(ok, off)
        assertEquals(Timing.REGULAR, t)
        assertTrue(why, why.contains("disagree"))
        assertEquals(Timing.REGULAR, AudioStreams.verdict(off, ok).first)
        val lateA = Result.success(AudioTiming.Report(AudioTiming.Verdict.IRREGULAR, 0, 0, 0, 95, 21333.3, "aac 1024"))
        val lateM = Result.success(AudioTiming.Report(AudioTiming.Verdict.IRREGULAR, 1_978_667, 0, 0, 95, 21333.3, "aac 1024"))
        assertEquals(Timing.REGULAR, AudioStreams.verdict(lateA, lateM).first)
        // the device's extractor can't read 24-bit big-endian PCM, the player's can: no stand-in can be decoded, so the
        // file plays as it always has
        assertEquals(Timing.REGULAR, AudioStreams.verdict(none, ok).first)
        assertEquals(Timing.REGULAR, AudioStreams.verdict(none, off).first)
        // Media3's reading not needed (the device's found it in time) / the device's alone
        assertEquals(Timing.REGULAR, AudioStreams.verdict(ok, none).first)
        assertEquals(Timing.IRREGULAR, AudioStreams.verdict(off, none).first)
        // read by neither: never taken for in time
        assertEquals(Timing.FAILED, AudioStreams.verdict(none, none).first)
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
        while (AudioStreams.progress.keys.none { it.startsWith("$gap#0") } && System.currentTimeMillis() - tp < 5000) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue(AudioStreams.progress.toString(), AudioStreams.progress.keys.any { it.startsWith("$gap#0") })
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
