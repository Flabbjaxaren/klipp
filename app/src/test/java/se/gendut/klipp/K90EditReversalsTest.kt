package se.gendut.klipp

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.K75MediaMovie.Sample
import se.gendut.klipp.K75MediaMovie.Track
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.MediaProbe
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SpeechCoverageDecoder
import se.gendut.klipp.engine.SpeechCoverageDecoders
import se.gendut.klipp.engine.SpeechCoverageNative
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch

/** Reversed files made from start to end – picture and sound – and what is said and kept when they can't be. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaTransformerShadow::class, K75MediaMuxerShadow::class, K75MediaExtractorShadow::class, SpeechCoverageDecoders::class])
class K90EditReversalsTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val folder = Reversals::class.java.getDeclaredField("dir").apply { isAccessible = true }
    private var oldFolder: Any? = null
    private var oldMessage: ((String) -> Unit)? = null
    private val said = mutableListOf<String>()
    private lateinit var dir: File
    private lateinit var file: File
    private val src: Uri get() = Uri.fromFile(file)

    private fun restart() { Reversals.clearForTest(); folder.set(null, null); Reversals.init(app); dir = folder.get(null) as File }

    @Before fun setUp() {
        K75MediaPlatform.reset(); SpeechCoverageNative.reset()
        oldFolder = folder.get(null); oldMessage = Reversals.onMessage
        restart()
        Reversals.onMessage = { said += it }
        file = File(app.cacheDir, "k90-${System.nanoTime()}.mp4")
        Perf.hdrForTest(src, false)
        MediaProbe.put(src, MediaProbe.Info(8.5, 0.0, 25.0))
    }

    @After fun tearDown() {
        // (a job left waiting would hold the jobs' thread for the next test)
        K75MediaPlatform.transforms.filter { it.running }.forEach { it.fail("the test is over") }
        shadowOf(Looper.getMainLooper()).idle()
        Perf.hdrForTest(src, null)
        Reversals.onMessage = oldMessage; Reversals.clearForTest(); folder.set(null, oldFolder)
        MediaProbe.clearForTest(); AudioStreams.clearForTest(); AudioStreams.probeForTest = null
        K75MediaPlatform.reset(); SpeechCoverageNative.reset()
        dir.deleteRecursively(); file.delete()
    }

    /** Source seconds 5–8 backwards on V1 and, with [stream], on A1: with the margin and the file's end, 4–8.5 s are reversed. */
    private fun snap(stream: Int? = null): Snapshot {
        val s = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText()))
        val q = s.sequence!!
        val c = q.video[0].clips[1].copy(item = 1, sourceIn = 5.0, duration = 3.0, speed = 1.0, reverse = true)
        val sound = listOfNotNull(stream?.let { c.copy(id = 14, audioStream = it) })
        return s.copy(sequence = q.copy(
            video = q.video.mapIndexed { i, t -> t.copy(clips = if (i == 0 && (stream ?: 0) == 0) listOf(c) else emptyList()) },
            audio = q.audio.mapIndexed { i, t -> t.copy(clips = if (i == 0) sound else emptyList()) },
        ))
    }

    private fun await(s: Snapshot) = K75MediaPlatform.offMain { runBlocking { Reversals.await(app, s) { src } } }
    private fun film(vararg tracks: Track, samples: List<Sample> = emptyList()) = file.writeBytes(K75MediaMovie(0, tracks.toList(), samples).bytes())
    private val picture = Track(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
    private val sound = Track(MediaFormat.MIMETYPE_AUDIO_AAC)
    private fun encode(t: K75MediaTransformerShadow, keyEvery: Int = 1, rotation: Int = 0) {
        val v = K75MediaMovie.video(listOf(0, 40_000, 100_000), keyEvery = keyEvery)
        t.path.writeBytes(K75MediaMovie(rotation, v.tracks, v.samples).bytes())
        t.complete()
    }
    private fun drained() = repeat(2) {
        val l = CountDownLatch(1)
        Reversals.runOnWorkerForTest { l.countDown() }
        K75MediaPlatform.until("the jobs' thread is free") { l.count == 0L }
    }

    @Test fun pictureAndSoundAreReversedOnceAndFoundAfterARestart() {
        film(picture, sound, samples = ((8..16).map { it * 500_000L } + 9_000_000L).map { Sample(1, it, 10, MediaCodec.BUFFER_FLAG_KEY_FRAME) })
        var block = 0
        SpeechCoverageNative.decoder = {
            SpeechCoverageDecoder(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, 1000, 1)) { _, _ ->
                block++
                ByteBuffer.allocate(1000).order(ByteOrder.nativeOrder()).also { b -> repeat(500) { b.putShort(block.toShort()) } }.array()
            }
        }
        // the encoder's first try has inter frames: made again with every frame as a keyframe
        K75MediaPlatform.onTransform = { encode(it, if (K75MediaPlatform.transforms.size == 1) 25 else 1, rotation = 90) }
        val before = Reversals.revision
        val s = snap(stream = 0)
        await(s)
        assertEquals(2, K75MediaPlatform.transforms.size)
        val item = K75MediaPlatform.transforms[1].composition.sequences[0].editedMediaItems[0]
        assertTrue(item.removeAudio)
        assertEquals(4000L to 8500L, item.mediaItem.clippingConfiguration.run { startPositionMs to endPositionMs })
        assertTrue(Reversals.revision > before)

        fun check(what: String) {
            val v = K75MediaMovie.of(File(Reversals.uriOf(-2)!!.path!!))
            assertEquals("$what: each frame from where the next one began, the first held from 0", listOf(0L, 4_340_000L, 4_400_000L, 4_460_000L), v.times("video"))
            assertEquals(90, v.rotation)
            val wav = File(Reversals.uriOf(-3)!!.path!!).readBytes()
            val pcm = ByteBuffer.wrap(wav, 44, wav.size - 44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            assertEquals("$what: the last half second first, nothing past the range", (9 downTo 1).flatMap { n -> List(500) { n } }, List(pcm.remaining()) { pcm.get(it).toInt() })
        }
        check("made")
        assertTrue("no work files left: ${dir.list()!!.toList()}", dir.list()!!.none { it.endsWith(".tmp") || it.endsWith(".raw") || it.endsWith(".intra.mp4") })
        assertEquals("every file closed", 0, K75MediaPlatform.openExtractors.get())
        restart()
        check("after a restart")
        await(s)
        assertEquals("nothing made again", 2, K75MediaPlatform.transforms.size)
        val c = s.sequence!!.video[0].clips[0]
        for ((audio, id) in listOf(false to -2L, true to -3L)) Reversals.rewrite(c, audio).let {
            assertEquals(id, it.item); assertEquals(0.5, it.sourceIn, 1e-9); assertFalse(it.reverse); assertEquals(1L, it.layoutItem)
        }
        assertEquals("file time 0.5 s is source time 8 s", 8.0, Reversals.originalTime(-2, 0.5), 1e-9)
    }

    @Test fun aFailedTranscodeIsSaidAndOnlyTheExportTriesAgain() {
        film(picture)
        val s = snap()
        K75MediaPlatform.onTransform = { it.fail("busy") }
        val e = assertThrows(IllegalStateException::class.java) { await(s) }
        assertTrue(e.message!!, e.message!!.startsWith("ERROR_CODE_FAILED_RUNTIME_CHECK"))
        assertEquals(listOf(Str.t(R.string.reversals_preparing), Str.t(R.string.reversals_failed, e.message!!)), said)
        assertEquals("nothing half made", emptyList<String>(), dir.list()!!.toList())
        Reversals.ensure(app, s) { src }
        drained()
        assertEquals("the preview doesn't ask over and over", 1, K75MediaPlatform.transforms.size)

        K75MediaPlatform.onTransform = { throw IllegalStateException("no encoder") }
        assertThrows(IllegalStateException::class.java) { await(s) }
        K75MediaPlatform.onTransform = { encode(it, keyEvery = 25) }
        assertEquals("the encoder does not produce keyframes only", assertThrows(IllegalStateException::class.java) { await(s) }.message)
        assertFalse(Reversals.any)
        K75MediaPlatform.onTransform = { encode(it) }
        await(s)
        assertEquals(-2L, Reversals.rewrite(s.sequence!!.video[0].clips[0], false).item)
        assertNull("a film without sound", Reversals.uriOf(-3))
    }

    @Test fun aFileWithoutTheAskedForTracksIsAnError() {
        film(Track("application/x-subrip"))
        assertEquals("no video or audio in the file", assertThrows(IllegalStateException::class.java) { await(snap()) }.message)
        film(sound)
        AudioStreams.probeForTest = { listOf(2) }
        // (never the first stream's sound in its place)
        assertEquals("the file has no audio stream 2 the phone can read", assertThrows(IllegalStateException::class.java) { await(snap(stream = 1)) }.message)
        assertFalse(Reversals.any)
        assertEquals(0, K75MediaPlatform.transforms.size)
    }

    @Test fun aCancelledExportLetsGoAndTheFileIsStillKept() {
        film(picture)
        val s = snap()
        val job = CoroutineScope(Dispatchers.Default).launch { Reversals.await(app, s) { src } }
        K75MediaPlatform.until("the transcode runs") { K75MediaPlatform.transforms.size == 1 }
        job.cancel()
        K75MediaPlatform.until("the export let go") { job.isCompleted }
        assertFalse(Reversals.any)
        encode(K75MediaPlatform.transforms[0])
        K75MediaPlatform.until("the file is there for the preview") { Reversals.any }
        drained()
        assertEquals(1, K75MediaPlatform.transforms.size)
    }

    @Test fun framesAreTurnedAroundWithinTheRange() {
        val out = File(app.cacheDir, "k90-out.mp4")
        fun turned(span: Double, vararg times: Long, tracks: List<Track> = listOf(picture)): List<Long> {
            file.writeBytes(K75MediaMovie(0, tracks, times.map { Sample(0, it, 10, MediaCodec.BUFFER_FLAG_KEY_FRAME) }).bytes())
            assertTrue(Reversals.remuxReversed(file, out, span))
            return K75MediaMovie.of(out).times("video")
        }
        fun refused(vararg times: Long, tracks: List<Track> = listOf(picture)) =
            assertThrows(IllegalStateException::class.java) { turned(1.0, *times, tracks = tracks) }.message
        assertEquals("an exact fit holds nothing", listOf(0L, 40_000L), turned(0.08, 0, 40_000))
        assertEquals("one frame: a thirtieth of a second at the end", listOf(0L, 946_667L), turned(1.0, 20_000))
        assertEquals("more frames than the range: still in order", listOf(0L, 1L, 2L), turned(0.04, 0, 40_000, 80_000))
        assertEquals("no video in the intermediate file", refused(tracks = listOf(sound)))
        assertEquals("the intermediate file is empty", refused())
        assertEquals("could not read the frame at 80 ms", refused(0, 80_000, 40_000))
        assertEquals(0, K75MediaPlatform.openExtractors.get())
        assertTrue(K75MediaPlatform.muxers.all { it.released })
    }
}
