package se.gendut.klipp

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.AudioStreams.MissingStreamsException
import se.gendut.klipp.engine.AudioStreams.Timing
import se.gendut.klipp.engine.AudioTiming
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.ExportPlan
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SpeechCoverageDecoder
import se.gendut.klipp.engine.SpeechCoverageDecoders
import se.gendut.klipp.engine.SpeechCoverageNative
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.speechCoverageForgetAudio
import se.gendut.klipp.engine.speechCoverageTiming
import se.gendut.klipp.engine.speechCoverageWav
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList

/** A file's sound put in time for the export, decoded for real above the phone's decoder – and what is said when it can't be. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SpeechCoverageDecoders::class])
class K75SoundStreamsTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val dir get() = File(ctx.filesDir, "k75").apply { mkdirs() }
    private val said = CopyOnWriteArrayList<String>()
    private val before = AudioStreams.onMessage

    @Before fun listen() { SpeechCoverageNative.reset(); speechCoverageForgetAudio(); AudioStreams.onMessage = { said += it } }
    @After fun forget() { speechCoverageForgetAudio(); SpeechCoverageNative.reset(); AudioStreams.onMessage = before }

    private fun film(muted: Boolean = false, enabled: Boolean = true) = Snapshot(
        0.0, 25.0, false, false, listOf(MediaInfo(1, "Intervju", null, 1.0, false, true, 0, 0, 25.0, null, null)),
        SequenceSnap(1280, 720, 1.0, emptyList(), listOf(TrackSnap(20, "A1", false, muted, listOf(ClipSnap(5, 1, "Intervju", 0.0, 1.0, 0.0, 1.0, null, enabled = enabled))))),
    )

    private fun export(uri: Uri, s: Snapshot = film(), master: Float = 1f, audio: Boolean = true): Throwable? =
        runBlocking { runCatching { AudioStreams.await(ctx, s, { uri }, master, audio) } }.exceptionOrNull()

    private fun messages(): List<String> { shadowOf(Looper.getMainLooper()).idle(); return said.toList() }

    private fun wav(name: String, channels: Int = 2, bits: Int = 16) =
        speechCoverageWav(File(dir, name), 48_000, 48_000, channels, bits) { i, c -> if (c == 0) (i % 100) / 200f else -0.25f }

    private fun shorts(f: File): List<Int> = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).let { b -> List((f.length().toInt() - 44) / 2) { b.getShort(44 + 2 * it).toInt() } }

    @Test fun soundOffItsTimeIsDecodedOnceAndKept() {
        speechCoverageTiming(AudioTiming.Verdict.IRREGULAR)
        val f = wav("late.wav")
        val uri = Uri.fromFile(f)
        assertNull(export(uri))
        val made = File(AudioStreams.standIn(uri, 0)!!.path!!)
        val data = f.readBytes()
        assertArrayEquals("every sample as it was", data.copyOfRange(44, data.size), made.readBytes().copyOfRange(44, data.size))
        assertEquals(2 to 48_000, ByteBuffer.wrap(made.readBytes()).order(ByteOrder.LITTLE_ENDIAN).let { it.getShort(22).toInt() to it.getInt(24) })
        assertTrue(Str.t(R.string.audio_timing_preparing, "Intervju") in messages())
        assertTrue("nothing is still being prepared", AudioStreams.progress.isEmpty())
        val decoded = SpeechCoverageNative.decoders.get()
        assertNull(export(uri))
        assertEquals("not made again", decoded, SpeechCoverageNative.decoders.get())
        // the system emptied the cache: made anew
        assertTrue(made.delete())
        assertNull(AudioStreams.standIn(uri, 0))
        assertNull(export(uri))
        assertTrue(made.isFile && SpeechCoverageNative.decoders.get() > decoded)

        AudioStreams.sourceChanged(uri)
        assertNull("another file under the address: nothing known of it", AudioStreams.timing(uri))
        assertNull(AudioStreams.standIn(uri, 0))
        assertEquals("", AudioStreams.whyOf(uri))
    }

    @Test fun aDecoderThatGivesFloatsBecomes16Bit() {
        speechCoverageTiming(AudioTiming.Verdict.IRREGULAR)
        val f = File(dir, "aac.mp4").apply { writeBytes(K75SoundStreamsTest::class.java.classLoader!!.getResource("audio_timing/regular.mp4")!!.readBytes()) }
        val format = MediaFormat.createAudioFormat("audio/raw", 48_000, 1).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT) }
        val block = ByteBuffer.allocate(1024 * 4).order(ByteOrder.nativeOrder()).also { b -> repeat(1024) { i -> b.putFloat(if (i % 2 == 0) 0.5f else -7f) } }.array()
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder(format) { _, _ -> block } }
        assertNull(export(Uri.fromFile(f)))
        val v = shorts(File(AudioStreams.standIn(Uri.fromFile(f), 0)!!.path!!)).toSet()
        assertTrue("half, and past full scale held there: $v", 16_383 in v && -32_767 in v)
        assertTrue("nothing else but silence: $v", (v - setOf(0, 16_383, -32_767)).isEmpty())
    }

    @Test fun aDecoderThatStopsIsSaidByNameAndLeavesNothing() {
        speechCoverageTiming(AudioTiming.Verdict.IRREGULAR)
        val uri = Uri.fromFile(wav("stops.wav"))
        val stuck = object : SpeechCoverageDecoder() { override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int = MediaCodec.INFO_TRY_AGAIN_LATER }
        SpeechCoverageNative.decoder = { stuck }
        val e = export(uri) as MissingStreamsException
        assertEquals(listOf(Triple("Intervju", 0, "the decoder stopped")), e.missing)
        assertEquals(Str.t(R.string.audio_streams_missing, Str.t(R.string.audio_timing_item, "Intervju", "the decoder stopped")), e.message)
        assertTrue(stuck.released.get() > 0)
        assertTrue(File(ctx.cacheDir, "streams").list()!!.none { it.endsWith(".tmp") })
        assertTrue(Str.t(R.string.audio_timing_prep_failed, "Intervju", "the decoder stopped") in messages())
        // the next export tries again
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder() }
        assertNull(export(uri))
    }

    @Test fun aCodecThePhoneHasNoDecoderForSaysToConvertTheFile() {
        speechCoverageTiming(AudioTiming.Verdict.IRREGULAR)
        SpeechCoverageNative.decoder = { throw IOException("no codec") }
        val e = export(Uri.fromFile(wav("odd.wav"))) as MissingStreamsException
        val why = Str.t(R.string.audio_stream_unreadable)
        assertEquals(Str.t(R.string.audio_streams_missing_read, Str.t(R.string.audio_timing_item, "Intervju", why)), e.message)
    }

    @Test fun onlySoundTheExportPlaysCanStopIt() {
        AudioStreams.deviceScanForTest = { _, _ -> AudioTiming.Report(AudioTiming.Verdict.REGULAR, 0, 0, 0, 10, 100_000.0, "test") }
        AudioStreams.playerScanForTest = { _, _ -> throw AudioTiming.Unreadable("no such stream") }
        val uri = Uri.fromFile(wav("unsure.wav"))
        assertTrue(export(uri) is AudioStreams.TimingUncertainException)
        assertEquals(Timing.UNCERTAIN, AudioStreams.timing(uri))
        assertTrue(AudioStreams.whyOf(uri), AudioStreams.whyOf(uri).startsWith(Str.t(R.string.audio_timing_why_player_unreadable)))
        assertTrue(AudioStreams.derivedOk(uri))
        for ((what, e) in listOf("muted" to export(uri, film(muted = true)), "off" to export(uri, film(enabled = false)),
            "master down" to export(uri, master = 0f), "without sound" to export(uri, audio = false))) assertNull(what, e)
        // (the preview, prepared by those exports too, warns of it once)
        assertEquals(1, messages().count { it == Str.t(R.string.audio_timing_uncertain, "Intervju", AudioStreams.whyOf(uri)) })
    }

    @Test fun aFileThatIsGoneIsNeverTakenForInTime() {
        val uri = Uri.fromFile(File(dir, "gone.wav"))
        assertEquals(Timing.FAILED, runBlocking { AudioStreams.awaitTiming(ctx, uri) })
        assertEquals(Str.t(R.string.audio_timing_unreadable), AudioStreams.whyOf(uri))
        assertEquals("gone.wav", AudioStreams.nameOf(uri))
        val e = export(uri) as MissingStreamsException
        assertEquals(Str.t(R.string.audio_unreadable_export, ExportPlan.clipList(listOf("Intervju"))), e.message)
        assertEquals("named as in the film from now on", "Intervju", AudioStreams.nameOf(uri))
        assertTrue(AudioStreams.identity(ctx, uri).startsWith("-1:-1:"))
    }

    @Test fun aReadingThatBreaksOffIsNoVerdict() {
        val ok = AudioTiming.Report(AudioTiming.Verdict.REGULAR, 0, 0, 0, 10, 100_000.0, "test", lastUs = 900_000)
        AudioStreams.deviceScanForTest = { _, _ -> ok }
        AudioStreams.playerScanForTest = { _, _ -> throw IOException("the card went away") }
        val uri = Uri.fromFile(wav("card.wav"))
        assertEquals(Timing.FAILED, runBlocking { AudioStreams.awaitTiming(ctx, uri) })
        assertTrue(AudioStreams.whyOf(uri), "the card went away" in AudioStreams.whyOf(uri))
        // one that stopped more than a second before the other
        AudioStreams.playerScanForTest = { _, _ -> ok.copy(lastUs = 5_000_000) }
        assertEquals(Timing.FAILED, runBlocking { AudioStreams.awaitTiming(ctx, uri) })
        AudioStreams.playerScanForTest = { _, _ -> ok }
        assertEquals("back again", Timing.REGULAR, runBlocking { AudioStreams.awaitTiming(ctx, uri) })
        // one reader couldn't open it: used, not kept – read again next time
        AudioStreams.sourceChanged(uri)
        val other = Uri.fromFile(wav("grant.wav"))
        AudioStreams.deviceScanForTest = { _, _ -> throw AudioTiming.CantOpen("no grant") }
        assertEquals(Timing.REGULAR, runBlocking { AudioStreams.awaitTiming(ctx, other) })
        val scans = AudioStreams.scansForTest.get()
        runBlocking { AudioStreams.awaitTiming(ctx, other) }
        assertEquals(scans + 1, AudioStreams.scansForTest.get())
    }

    // ---- the words for what went wrong

    @Test fun whyASoundCouldntBePreparedIsSaidInTheUsersWords() {
        assertEquals("said already", AudioStreams.whyNot(AudioStreams.StandInException("said already")))
        assertEquals(Str.t(R.string.audio_standin_full), AudioStreams.whyNot(IllegalStateException("write failed", IOException("ENOSPC (No space left on device)"))))
        assertEquals(Str.t(R.string.audio_stream_unreadable), AudioStreams.whyNot(AudioStreams.NoStream("no audio stream 3")))
        assertEquals("the decoder stopped", AudioStreams.whyNot(IllegalStateException("the decoder stopped")))
        assertEquals("IllegalStateException", AudioStreams.whyNot(IllegalStateException()))
        val tooLong = AudioStreams.whyNot(IllegalStateException(AudioStreams.PcmPlacer.TOO_LONG))
        val around = Str.t(R.string.audio_standin_too_long, "|").split('|')
        assertTrue(tooLong, tooLong.startsWith(around[0]) && tooLong.endsWith(around[1]) && tooLong.any { it.isDigit() })
    }

    @Test fun theExportsMessageSaysWhatHelps() {
        val unreadable = Str.t(R.string.audio_timing_unreadable)
        val noTrack = Str.t(R.string.audio_stream_unreadable)
        fun said(vararg m: Triple<String, Int, String>) = MissingStreamsException(m.toList()).message
        assertEquals("each file once", Str.t(R.string.audio_unreadable_export, ExportPlan.clipList(listOf("a", "b"))),
            said(Triple("a", -1, unreadable), Triple("a", -1, unreadable), Triple("b", -1, unreadable)))
        assertEquals(Str.t(R.string.audio_streams_missing_read, Str.t(R.string.audio_stream_missing_item, 2, "a", noTrack)), said(Triple("a", 1, noTrack)))
        assertEquals(Str.t(R.string.audio_streams_missing, listOf(Str.t(R.string.audio_timing_unchecked_item, "a", "offline"),
            Str.t(R.string.audio_timing_item, "b", "full"), Str.t(R.string.audio_stream_missing_item, 3, "c", noTrack)).joinToString("; ")),
            said(Triple("a", -1, "offline"), Triple("b", 0, "full"), Triple("c", 2, noTrack)))
    }

    @Test fun soundOffItsTimeThatCantBeDecodedIsUncertain() {
        fun r(v: AudioTiming.Verdict, decodable: Boolean) = Result.success(AudioTiming.Report(v, 0, 3_000_000, 0, 10, 100_000.0, "pcm", decodable = decodable))
        val none = Result.failure<AudioTiming.Report>(AudioTiming.Unreadable("no stream"))
        val off = AudioTiming.Verdict.IRREGULAR
        for ((device, player) in listOf(r(off, false) to none, r(off, false) to r(off, false))) {
            val v = AudioStreams.verdict(device, player)
            assertEquals(Timing.UNCERTAIN to true, v.timing to v.derivedOk)
            assertTrue(v.why, v.why.startsWith(Str.t(R.string.audio_timing_why_player_only)))
        }
        assertEquals("one reading it can be decoded from is enough", Timing.IRREGULAR, AudioStreams.verdict(r(off, true), r(off, false)).timing)
        val estimate = AudioStreams.verdict(r(off, true), none, deviceEstimates = true)
        assertEquals("the device's estimate alone is no reading", Timing.FAILED to false, estimate.timing to estimate.derivedOk)
    }

    @Test fun aStreamIsOnlyOpenedFromTheListItWasNumberedBy() {
        assertEquals(listOf(null, true, false, false, true), listOf(null to null, null to 1, 1 to null, 2 to 2, 1 to 2).map { (d, p) -> AudioStreams.numberedByPlayer(d, p) })
        val uri = Uri.fromFile(wav("two.wav"))
        fun problem(stream: Int) = runCatching { AudioStreams.openStream(ctx, uri, stream).release() }.exceptionOrNull()?.message
        AudioStreams.probeForTest = { null }
        assertEquals("the file's audio can't be read", problem(1))
        AudioStreams.probeForTest = { listOf(1, 2) }
        assertEquals("the file has no audio stream 3 the phone can read", problem(2))
        assertEquals(listOf(1, 2), AudioStreams.cached(uri))
    }
}
