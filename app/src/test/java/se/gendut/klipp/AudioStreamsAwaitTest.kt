package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioChannels
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.Snapshot
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The export waits for the stand-ins of the audio streams ≥ 1 it plays: one that can't be made (a full disk, a codec
 * error) fails the export with the file and stream named – it no longer made a file with that sound silently missing –
 * and an export after the cause is gone makes it again (a failure used to stick for as long as the app ran).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AudioStreamsAwaitTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val dir = File(System.getProperty("java.io.tmpdir"), "streams-await-${System.nanoTime()}").apply { mkdirs() }
    private val cam = Uri.fromFile(File(dir, "cam.mp4"))
    private val uriOf: (Long) -> Uri? = { cam }

    @After fun clear() { AudioStreams.clearForTest(); dir.deleteRecursively() }

    /** The fixture's timeline with A1's clips on stream 1 (the file's second audio stream, a second microphone). */
    private fun snapJson(): JSONObject {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText())
        val clips = o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0).getJSONArray("clips")
        for (i in 0 until clips.length()) clips.getJSONObject(i).put("audioStream", 1)
        return o
    }

    private fun a1(o: JSONObject) = o.getJSONObject("sequence").getJSONArray("audio").getJSONObject(0)

    private fun noSpace(calls: AtomicInteger) { AudioStreams.decodeForTest = { _, _, _, _ -> calls.incrementAndGet(); throw IOException("No space left on device") } }

    @Test fun aStreamThatCantBeMadeFailsTheExportWithItsFileAndStreamNamed() {
        AudioStreams.putForTest(cam, listOf(2, 1))
        val calls = AtomicInteger()
        noSpace(calls)
        val r = runBlocking { runCatching { AudioStreams.await(ctx, Snapshot.parse(snapJson()), uriOf) } }
        assertTrue("the export went on without the stream", r.isFailure)
        val expected = Str.t(R.string.audio_streams_missing, Str.t(R.string.audio_stream_missing_item, 2, "klipp_a.mp4", "No space left on device"))
        assertEquals(expected, r.exceptionOrNull()!!.message)
        // tried once (both clips use the one stand-in), not over and over
        assertEquals(1, calls.get())
        assertNull(AudioStreams.standIn(cam, 1))
    }

    @Test fun anExportAfterAFailureTriesAgainAndPlaysTheStream() {
        AudioStreams.putForTest(cam, listOf(2, 1))
        val calls = AtomicInteger()
        AudioStreams.decodeForTest = { _, _, _, out ->
            if (calls.incrementAndGet() == 1) throw IOException("No space left on device")
            out.writeBytes(ByteArray(100))
        }
        val s = Snapshot.parse(snapJson())
        // the first export (or the preview's attempt) fails …
        runBlocking { runCatching { AudioStreams.await(ctx, s, uriOf) } }
        assertNull(AudioStreams.standIn(cam, 1))
        // … space is freed, and the next export makes the stand-in and plays it
        val again = runBlocking { runCatching { AudioStreams.await(ctx, s, uriOf) } }
        assertEquals(2, calls.get())
        assertTrue(again.exceptionOrNull()?.toString(), again.isSuccess)
        val standIn = AudioStreams.standIn(cam, 1)
        assertNotNull(standIn)
        assertEquals(standIn, AudioChannels.resolve(cam, cam, 1, emptyList())!!.uri)
    }

    @Test fun aFailureTheExportDoesntPlayDoesntFailIt() {
        AudioStreams.putForTest(cam, listOf(2, 1))
        noSpace(AtomicInteger())
        fun exports(s: Snapshot, master: Float = 1f, audio: Boolean = true) =
            runBlocking { runCatching { AudioStreams.await(ctx, s, uriOf, master, audio) } }.isSuccess
        // an export without sound
        assertTrue(exports(Snapshot.parse(snapJson()), audio = false))
        // the master turned down to nothing
        assertTrue(exports(Snapshot.parse(snapJson()), master = 0f))
        // the clips disabled
        assertTrue(exports(Snapshot.parse(snapJson().also { o -> val c = a1(o).getJSONArray("clips"); for (i in 0 until c.length()) c.getJSONObject(i).put("enabled", false) })))
        // their track muted, or another one soloed
        assertTrue(exports(Snapshot.parse(snapJson().also { a1(it).put("muted", true) })))
        assertTrue(exports(Snapshot.parse(snapJson().also { it.getJSONObject("sequence").getJSONArray("audio").getJSONObject(1).put("solo", true) })))
        // reversed: they play their stream's reversed file, not the stand-in
        assertTrue(exports(Snapshot.parse(snapJson().also { o -> val c = a1(o).getJSONArray("clips"); for (i in 0 until c.length()) c.getJSONObject(i).put("reverse", true) })))
        // … and the same timeline with the stream heard does fail
        assertTrue(!exports(Snapshot.parse(snapJson())))
        assertTrue(AudioStreams.needed(Snapshot.parse(snapJson()), uriOf, audio = false).isEmpty())
        assertEquals(listOf(AudioStreams.Need(cam, 1, "klipp_a.mp4")), AudioStreams.needed(Snapshot.parse(snapJson()), uriOf))
    }

    @Test fun thePreviewsFailedAttemptIsTriedAgainByTheExport() {
        AudioStreams.putForTest(cam, listOf(2, 1))
        val calls = AtomicInteger()
        val previewDone = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        AudioStreams.decodeForTest = { _, _, _, out ->
            if (calls.incrementAndGet() == 1) {
                // the preview's attempt: still running when the export starts, then fails
                previewDone.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                throw IOException("No space left on device")
            }
            out.writeBytes(ByteArray(100))
        }
        val s = Snapshot.parse(snapJson())
        AudioStreams.ensure(ctx, s, uriOf)
        assertTrue(previewDone.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val r = runBlocking {
            val job = async(Dispatchers.IO) { runCatching { AudioStreams.await(ctx, s, uriOf) } }
            delay(300)
            release.countDown()
            job.await()
        }
        assertTrue(r.exceptionOrNull()?.toString(), r.isSuccess)
        assertEquals(2, calls.get())
        assertNotNull(AudioStreams.standIn(cam, 1))
    }

    @Test fun aStandInMadeWithTheOneFrameToleranceIsMadeAgainAndItsFileRemoved() {
        // version 2's stand-ins padded millisecond-stamped streams with stray silence: one already made for this stream
        // (named as version 2 named it) must not be played again, and is removed with the other old ones
        AudioStreams.clearForTest()
        AudioStreams.putForTest(cam, listOf(2, 1))
        val h = java.security.MessageDigest.getInstance("SHA-1").digest("$cam|-1|1|v2".toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
        val old = File(File(ctx.cacheDir, "streams").apply { mkdirs() }, "v2-$h.wav").apply { writeBytes(ByteArray(100)) }
        val calls = AtomicInteger()
        AudioStreams.decodeForTest = { _, _, _, out -> calls.incrementAndGet(); out.writeBytes(ByteArray(100)) }
        val r = runBlocking { runCatching { AudioStreams.await(ctx, Snapshot.parse(snapJson()), uriOf) } }
        assertTrue(r.exceptionOrNull()?.toString(), r.isSuccess)
        assertEquals("the stand-in made with the one-frame tolerance was played again", 1, calls.get())
        val standIn = AudioStreams.standIn(cam, 1)!!.lastPathSegment!!
        assertTrue(standIn, standIn.startsWith("v${AudioStreams.VERSION}-"))
        assertTrue("the old version's stand-in is still there", !old.exists())
    }

    @Test fun theExportWaitsForTheStandInsAndFailsOnAMissingOne() {
        // Exporter.exportWith: the step's failure ends the export (as the freeze frames' and reversals' do)
        val src = File("src/main/java/se/gendut/klipp/engine/Playback.kt").readText()
        val line = src.lines().single { "AudioStreams.await(" in it }
        assertTrue(line, line.trim().endsWith(".onFailure { return Result.failure(it) }"))
        assertTrue(line, "settings.audio" in line)
    }

    @Test fun oneFailingStreamIsNamedAndTheOtherIsKept() {
        AudioStreams.putForTest(cam, listOf(2, 1, 1))
        val o = snapJson()
        a1(o).getJSONArray("clips").getJSONObject(1).put("audioStream", 2)
        AudioStreams.decodeForTest = { _, _, stream, out ->
            if (stream == 2) throw IOException("codec error")
            out.writeBytes(ByteArray(100))
        }
        val r = runBlocking { runCatching { AudioStreams.await(ctx, Snapshot.parse(o), uriOf) } }
        val expected = Str.t(R.string.audio_streams_missing, Str.t(R.string.audio_stream_missing_item, 3, "klipp_a.mp4", "codec error"))
        assertEquals(expected, r.exceptionOrNull()?.message)
        val kept = requireNotNull(AudioStreams.standIn(cam, 1))
        assertEquals(kept, AudioChannels.resolve(cam, cam, 1, emptyList())?.uri)
        assertNull(AudioStreams.standIn(cam, 2))
    }

    @Test fun anUnnamedItemIsCalledByItsFileName() {
        val o = snapJson()
        o.getJSONArray("media").getJSONObject(0).put("name", "")
        assertEquals(listOf(AudioStreams.Need(cam, 1, "cam.mp4")), AudioStreams.needed(Snapshot.parse(o), uriOf))
        o.put("media", org.json.JSONArray())
        val pathless = Uri.parse("content://recorder")
        val s = Snapshot.parse(o)
        assertEquals(listOf(AudioStreams.Need(pathless, 1, pathless.toString())), AudioStreams.needed(s, { pathless }))
        assertTrue(AudioStreams.needed(s, { null }).isEmpty())
    }

    @Test fun placeholdersNeverRequestAStreamFromTheMediaLibrary() {
        val o = snapJson()
        o.put("media", org.json.JSONArray())
        val clips = a1(o).getJSONArray("clips")
        for (i in 0 until clips.length()) clips.getJSONObject(i).put("item", -1).put("audioStream", i)
        val s = Snapshot.parse(o)
        val requested = mutableListOf<Long>()
        AudioStreams.ensure(ctx, s) { requested += it; null }
        assertTrue(AudioStreams.needed(s, { requested += it; null }).isEmpty())
        assertEquals(emptyList<Long>(), requested)
    }

    @Test fun aCancelledExportsStandInIsAwaitedByTheNext() {
        AudioStreams.putForTest(cam, listOf(2, 1))
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        AudioStreams.decodeForTest = { _, _, _, out ->
            calls.incrementAndGet()
            entered.countDown()
            check(release.await(15, TimeUnit.SECONDS))
            out.writeBytes(ByteArray(100))
        }
        val s = Snapshot.parse(snapJson())
        runBlocking {
            val resolving = CountDownLatch(1)
            val first = async(Dispatchers.IO) { AudioStreams.await(ctx, s, uriOf) }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                withTimeout(5000) { first.cancelAndJoin() }
                val next = async(Dispatchers.IO) {
                    AudioStreams.await(ctx, s, { resolving.countDown(); cam })
                    true
                }
                assertTrue(resolving.await(5, TimeUnit.SECONDS))
                assertNull("export finished before decoding", withTimeoutOrNull(300) { next.await() })
                release.countDown()
                withTimeout(5000) { next.await() }
            } finally {
                release.countDown()
            }
        }
        assertEquals(1, calls.get())
        assertNotNull(AudioStreams.standIn(cam, 1))
    }

    @Test fun onlyACompleteStandInIsReusedAndAClearedOneIsMadeAgain() {
        AudioStreams.putForTest(cam, listOf(2, 1))
        val calls = AtomicInteger()
        AudioStreams.decodeForTest = { _, _, _, out ->
            if (calls.incrementAndGet() == 1) {
                out.writeBytes(ByteArray(60))
                throw IOException("decoder stopped")
            }
            out.writeBytes(ByteArray(100))
        }
        val s = Snapshot.parse(snapJson())
        fun export() = runBlocking { AudioStreams.await(ctx, s, uriOf) }
        assertTrue(runCatching { export() }.isFailure)
        export()
        export()
        assertEquals(2, calls.get())
        val file = File(AudioStreams.standIn(cam, 1)!!.path!!)
        assertEquals(100L, file.length())
        assertTrue(file.delete()) // the system cleared the cache
        export()
        assertEquals(3, calls.get())
        assertTrue(file.isFile)
    }
}
