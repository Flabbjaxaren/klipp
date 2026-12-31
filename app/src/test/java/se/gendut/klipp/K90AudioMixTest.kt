package se.gendut.klipp

import android.media.MediaFormat
import android.net.Uri
import android.provider.DocumentsContract
import androidx.media3.common.*
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.audio.AudioSink
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import org.robolectric.shadows.*
import org.robolectric.shadows.util.DataSource
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.*
import java.io.File
import java.nio.*
import java.util.concurrent.*

/** The Rust side of the sound effects: what it was asked for, and what it answers. */
@Implements(value = Engine::class, isInAndroidSdk = false)
class K90AudioEngineShadow {
    class Asked(val chain: String, val rate: Int, val channels: Int, val pcm: FloatArray)
    companion object {
        @Volatile var version = 4; @Volatile var answer: String? = null; @Volatile var gate: CountDownLatch? = null; @Volatile var missing = false
        val asked = CopyOnWriteArrayList<Asked>(); val fx = CopyOnWriteArrayList<String>()
        fun reset() { version = 4; answer = null; gate = null; missing = false; asked.clear(); fx.clear() }
        private fun <T> said(what: String, v: T): T { if (missing) throw UnsatisfiedLinkError(what); fx += what; return v }
        @JvmStatic @Implementation fun nativeAfxVersion(): Int = version
        @JvmStatic @Implementation fun nativeAfxProgress(job: Long): Float = 0.5f
        @JvmStatic @Implementation fun nativeAfxRender(json: String, raw: String, rate: Int, channels: Int, out: String, job: Long): String? {
            val f = ByteBuffer.wrap(File(raw).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().let { b -> FloatArray(b.remaining()).also { b.get(it) } }
            asked += Asked(json, rate, channels, f)
            gate?.await(20, TimeUnit.SECONDS)
            speechCoverageWav(File(out), rate, f.size / channels, channels)
            return answer
        }
        @JvmStatic @Implementation fun nativeFxNew(json: String): Long = said("new", 9L)
        @JvmStatic @Implementation fun nativeFxFree(fx: Long) = said("free $fx", Unit)
        @JvmStatic @Implementation fun nativeFxSet(fx: Long, index: Int, param: String, value: Double): Boolean = said("set $fx $index $param $value", true)
        @JvmStatic @Implementation fun nativeFxLatency(fx: Long, rate: Int): Int = said("latency", 3)
        @JvmStatic @Implementation fun nativeFxReset(fx: Long) = said("reset", Unit)
        @JvmStatic @Implementation fun nativeFxProcess(fx: Long, data: FloatArray, len: Int, channels: Int, rate: Int) = said("process", Unit)
        @JvmStatic @Implementation fun nativeFxProcessDirect(fx: Long, buf: ByteBuffer, offset: Int, frames: Int, channels: Int, float: Boolean, rate: Int): Boolean = said("direct", true)
    }
}

/** Rendered effects from the source's samples to the clip's file, the meters at the sink, and streams the phone numbers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90AudioEngineShadow::class, SpeechCoverageDecoders::class])
class K90AudioMixTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val native = K90AudioEngineShadow
    private val denoise = AfxSnap(0, "denoise", true, mapOf("amount" to 40.0))
    private val clip = ClipSnap(5, 1, "Intervju", 0.0, 1.0, 0.0, 1.0, null, afx = listOf(denoise))
    private fun track(c: ClipSnap) = TrackSnap(20, "A1", false, false, listOf(c))
    private fun film(c: ClipSnap) = Snapshot(0.0, 25.0, false, false, emptyList(), SequenceSnap(1280, 720, 1.0, emptyList(), listOf(track(c))))

    /** The app's process begins anew: what is kept is on disk. */
    private fun restart() { AudioRenders.clearForTest(); ReflectionHelpers.setField(AudioRenders, "dir", null) }
    @Before fun fresh() { native.reset(); SpeechCoverageNative.reset(); speechCoverageForgetAudio(); restart() }
    @After fun forget() {
        native.gate?.countDown()
        MediaCoverageDngSeqTest.Docs.apply { files.remove("k90"); rows.remove("k90") }
        AudioRenders.ensure(ctx, film(clip.copy(afx = emptyList()))) { null }; fresh(); BackgroundWork.export(false); CutTrace.configure(false, 0); Meters.trace = null; Meters.traceLog = null }

    /** A second of sound at 8 kHz, channel c at (c + 1) / 16. */
    private fun wav(name: String, channels: Int = 1) = Uri.fromFile(speechCoverageWav(File(ctx.filesDir, name), 8000, 8000, channels) { _, c -> (c + 1) / 16f })
    private fun render(c: ClipSnap, uri: Uri?) = runBlocking { AudioRenders.await(ctx, film(c)) { uri } }

    @Test fun theRendererGetsTheClipsOwnChannelsAndRange() {
        val stereo = wav("stereo.wav", 2); val six = wav("six.wav", 6); val mono = wav("mono.wav")
        AudioStreams.putForTest(six, listOf(6))
        val fold = Downmix.toStereo(FloatArray(6) { (it + 1) / 16f }, 6, 0, 1).toList()
        val half = clip.copy(sourceIn = 0.5, duration = 0.5)
        val echo = AfxSnap(1, "delay", true, mapOf("delay" to 0.3))
        for ((c, uri, want) in listOf(Triple(clip, mono, listOf(1 / 16f)), Triple(half, mono, listOf(1 / 16f)), Triple(clip.copy(sourceChannels = listOf(1)), stereo, listOf(2 / 16f)),
            Triple(clip, stereo, listOf(1 / 16f, 2 / 16f)), Triple(clip, six, fold), Triple(half.copy(afx = listOf(echo, denoise)), mono, listOf(1 / 16f)))) {
            val count = native.asked.size
            assertTrue(render(c, uri))
            if (c == half) assertEquals("reuse the full render", count, native.asked.size)
            val a = native.asked.last()
            assertEquals("$uri ${c.sourceChannels} ${c.sourceIn}", 8000 to want.size, a.rate to a.channels)
            for ((k, v) in want.withIndex()) assertEquals(v, a.pcm[k], 1e-5f)
            val heard = AudioRenders.rewrite(c, track(c))
            assertTrue(File(AudioRenders.uriOf(heard.item)!!.path!!).isFile && heard.afx.isEmpty() && heard.sourceChannels.isEmpty())
            assertEquals("a file with an echo starts where the clip does", if (echo in c.afx) 4000 else 8000, a.pcm.size / a.channels)
        }
        // nothing to render: no file for the item, a still, a reversed clip whose file isn't made
        val before = AudioRenders.attempts.get()
        assertTrue(render(clip, null) && listOf(clip.copy(hold = 0.0), clip.copy(reverse = true), clip.copy(enabled = false)).all { render(it, mono) } && render(clip, mono))
        assertEquals(before, AudioRenders.attempts.get())
    }

    @Test fun aLateChannelRenderDoesNotBindToTheNextProjectsClipNumber() {
        val stereo = wav("old-project.wav", 2)
        AudioStreams.putForTest(stereo, listOf(2))
        val right = clip.copy(sourceChannels = listOf(1))
        val release = CountDownLatch(1)
        native.gate = release
        val done = CountDownLatch(1)
        AudioRenders.ensure(ctx, film(right)) { stereo }
        try {
            speechCoverageUntil("old channel render entered") { native.asked.isNotEmpty() }
            speechCoverageUntil("old clip has a card") { AudioRenders.statusOf(right.id) != null }
            AudioRenders.forgetProject()
        } finally {
            release.countDown()
        }
        AudioRenders.runOnWorkerForTest(Runnable { done.countDown() })
        assertTrue(done.await(10, TimeUnit.SECONDS))
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertSame(right, AudioRenders.rewrite(right))
        assertNull(AudioRenders.statusOf(right.id))
        val requests = native.asked.size
        assertTrue(render(right, wav("new-project.wav", 2)))
        assertEquals(requests + 1, native.asked.size)
        assertNotEquals(right.item, AudioRenders.rewrite(right).item)
    }

    private fun stand(name: String, v: Float) =
        speechCoverageWav(File(ctx.filesDir, name), 8000, 8000, 1) { _, _ -> v }
    private fun needs(c: ClipSnap, uri: Uri) = AudioStreams.needed(film(c), { uri }).map { it.uri to it.stream }

    @Test fun aMicSwitchRendersTheSecondStreamFromItsStandIn() {
        val src = wav("two.wav")                              // stream 0: 1/16
        AudioStreams.putForTest(src, listOf(1, 1), mapOf(1 to stand("two.s1.wav", 4 / 16f)))
        try {
            val plain0 = clip.copy(afx = emptyList()); val plain1 = plain0.copy(audioStream = 1)
            // needed: before the switch nothing, after it the second stream; the second microphone needs its file until rendered
            assertTrue(needs(plain0, src).isEmpty())
            assertEquals(listOf(src to 1), needs(plain1, src))
            assertEquals(listOf(src to 1), needs(clip.copy(audioStream = 1), src))

            val s0 = clip; val s1 = clip.copy(audioStream = 1)
            assertTrue(render(s0, src))
            assertEquals(1 / 16f, native.asked.last().pcm[0], 1e-5f)
            val n = native.asked.size
            val heard0 = AudioRenders.uriOf(AudioRenders.rewrite(s0, track(s0)).item)
            assertNotNull(heard0)
            assertEquals(listOf(src to 1), needs(s1, src))
            assertTrue(render(s1, src))
            assertTrue(needs(s1, src).isEmpty())
            assertEquals("the switch re-renders", n + 1, native.asked.size)
            assertEquals(4 / 16f, native.asked.last().pcm[0], 1e-5f)
            val heard1 = AudioRenders.uriOf(AudioRenders.rewrite(s1, track(s1)).item)
            assertNotNull(heard1)
            assertNotEquals(heard0, heard1)

            // a shallow change (moving the clip), in a fresh process: same file, no new render, same needs
            restart()
            val moved = s1.copy(start = 3.0)
            assertTrue(render(moved, src))
            assertEquals(n + 1, native.asked.size)
            assertEquals(heard1, AudioRenders.uriOf(AudioRenders.rewrite(moved, track(moved)).item))
            assertEquals(needs(plain1, src), needs(plain1.copy(start = 3.0), src))
        } finally { AudioStreams.clearForTest() }
    }

    @Test fun aProResStereoOfTwoMonoStreamsRendersEachItsOwnChannel() {
        val inter = wav("pr.wav", 2)                          // ch0 = 1/16, ch1 = 2/16
        val orig = Uri.parse("content://media/external/video/media/7")
        try {
            ProRes.putForTest(orig, File(inter.path!!), audio = listOf(ProResPlan.Slot(0, 1), ProResPlan.Slot(1, 1)))
            val decodes = java.util.concurrent.atomic.AtomicInteger()
            AudioStreams.decodeForTest = { _, _, _, _ -> decodes.incrementAndGet(); error("unexpected stand-in") }
            for ((k, want) in listOf(0 to 1 / 16f, 1 to 2 / 16f)) {
                val c = clip.copy(audioStream = k)
                assertTrue(needs(c, inter).isEmpty())
                AudioStreams.ensure(ctx, film(c)) { inter }
                runBlocking { AudioStreams.await(ctx, film(c), { inter }) }
                assertTrue(render(c, inter))                  // export
                assertEquals("stream $k", want, native.asked.last().pcm[0], 1e-5f)
                assertEquals(1, native.asked.last().channels)
            }
            assertEquals("one render per stream, none repeated", 2, native.asked.size)
            assertNull(AudioStreams.standIn(inter, 1))
            assertEquals(0, decodes.get())

            // moving the clip: still no new render
            val moved = clip.copy(audioStream = 1, start = 3.0)
            assertTrue(render(moved, inter))
            assertEquals(2, native.asked.size)
        } finally { ProRes.clearForTest(); AudioStreams.clearForTest() }
    }

    @Test fun removingTheLastEffectInvalidatesAnOlderPreviewScan() {
        val src = wav("removed-before-planning.wav")
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val drained = CountDownLatch(1)
        AudioRenders.ensure(ctx, film(clip)) {
            entered.countDown()
            proceed.await(10, TimeUnit.SECONDS)
            src
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            AudioRenders.ensure(ctx, film(clip.copy(afx = emptyList()))) { src }
        } finally {
            proceed.countDown()
        }
        // The scan may enqueue the render itself. Pass both positions on the single worker.
        AudioRenders.runOnWorkerForTest(Runnable {
            AudioRenders.runOnWorkerForTest(Runnable { drained.countDown() })
        })
        assertTrue(drained.await(10, TimeUnit.SECONDS))
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNull(AudioRenders.statusOf(clip.id))
        assertTrue(native.asked.isEmpty())
    }

    @Test fun changingTheMicrophoneCannotReuseThePreviousChannels() {
        val stereo = wav("different-mics.wav", 2)
        AudioStreams.putForTest(stereo, listOf(2))
        val right = clip.copy(sourceChannels = listOf(1))
        val left = clip.copy(sourceChannels = listOf(0))
        assertTrue(render(right, stereo))
        val first = AudioRenders.rewrite(right).item
        assertNotEquals(right.item, first)
        assertEquals(2 / 16f, native.asked.last().pcm[0], 1e-5f)
        for (change in listOf(left, right.copy(item = 2L), right.copy(layoutItem = 9L), right.copy(audioStream = 1), clip)) {
            assertSame(change, AudioRenders.rewrite(change))
        }
        assertTrue(render(left, stereo))
        assertEquals(1 / 16f, native.asked.last().pcm[0], 1e-5f)
        val second = AudioRenders.rewrite(left).item
        assertNotEquals(left.item, second)
        assertNotEquals(first, second)
        assertSame(right, AudioRenders.rewrite(right))
        val requests = native.asked.size
        assertTrue(render(right, stereo))
        assertEquals(first, AudioRenders.rewrite(right).item)
        assertEquals(requests, native.asked.size)
    }

    @Test fun returningToStereoImmediatelyReusesOnlyTheWholeFile() {
        val stereo = wav("back-to-stereo.wav", 2)
        AudioStreams.putForTest(stereo, listOf(2))
        assertTrue(render(clip, stereo))
        val full = AudioRenders.rewrite(clip)
        assertNotEquals(clip.item, full.item)
        val left = clip.copy(sourceChannels = listOf(0))
        assertTrue(render(left, stereo))
        assertNotEquals(full.item, AudioRenders.rewrite(left).item)
        assertEquals(full, AudioRenders.rewrite(clip))
    }

    @Test fun explicitStereoIsPlayableAfterTheChannelsWereResolved() {
        val stereo = wav("full-stereo.wav", 2)
        AudioStreams.putForTest(stereo, listOf(2))
        val both = clip.copy(sourceChannels = listOf(0, 1))
        assertTrue(render(both, stereo))
        assertEquals(2, native.asked.last().channels)
        assertNotEquals(both.item, AudioRenders.rewrite(both).item)
        val right = clip.copy(sourceChannels = listOf(1))
        assertSame(right, AudioRenders.rewrite(right))
    }

    @Test fun aFailedRenderIsSaidOnItsCardAndTriedAgainAfterAMinute() {
        val uri = wav("card.wav"); val s = film(clip)
        native.version = 3
        assertFalse("an older bridge would read the floats as noise", render(clip, uri)); assertEquals(0, native.asked.size)
        restart(); native.version = 4; native.answer = "out of memory"
        assertFalse(render(clip, uri))
        val tries = AudioRenders.attempts.get()
        AudioRenders.ensure(ctx, s) { uri }
        speechCoverageUntil("the card says it failed") { AudioRenders.statusOf(5) == AudioRenders.FAILED }
        assertEquals(AudioRenders.FAILED, AudioRenders.statusOfTrack(track(clip))); assertEquals(tries, AudioRenders.attempts.get())
        assertNull(AudioRenders.statusOfTrack(track(clip.copy(id = 6))))
        native.answer = null; native.gate = CountDownLatch(1)
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(61))
        AudioRenders.ensure(ctx, s) { uri }
        speechCoverageUntil("halfway") { (AudioRenders.statusOf(5) ?: 0f) in 0.55f..0.65f }
        native.gate!!.countDown()
        speechCoverageUntil("ready") { AudioRenders.statusOf(5) == 1f }
        val kept = AudioRenders.rewrite(clip).item
        assertTrue(render(clip, wav("gone.wav")))
        val gone = AudioRenders.rewrite(clip).item
        File(AudioRenders.uriOf(gone)!!.path!!).delete()
        val old = File(ctx.filesDir, "afx-v3-d4").apply { mkdirs() }
        val left = File(ctx.filesDir, "afx-v4-d5/half.raw").apply { writeText("x") }
        restart(); AudioRenders.init(ctx)
        CountDownLatch(1).let { l -> AudioRenders.runOnWorkerForTest { l.countDown() }; assertTrue(l.await(20, TimeUnit.SECONDS)) }
        assertTrue("the file is found again", AudioRenders.uriOf(kept) != null && AudioRenders.uriOf(gone) == null)
        assertFalse(old.exists() || left.exists())
    }

    @Test fun theMeterReadsWhatTheSinkTookAtThePlayersVolume() {
        var takes = 1000; var at = AudioSink.CURRENT_POSITION_NOT_SET
        val under = java.lang.reflect.Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, m, a -> when (m.name) {
            "handleBuffer" -> (a[0] as ByteBuffer).let { b -> b.position(minOf(b.limit(), b.position() + takes)); !b.hasRemaining() }
            "getCurrentPositionUs" -> at
            "getPlaybackParameters" -> PlaybackParameters.DEFAULT
            else -> null
        } } as AudioSink
        val sink = MeterSink(under)
        fun play(encoding: Int, channels: Int, bytes: ByteBuffer): List<Pair<Long, Float>> {
            Meters.clear(); Meters.trace = ArrayList()
            sink.configure(AudioSink.AudioSinkConfig.Builder(Format.Builder().setSampleMimeType("audio/raw").setPcmEncoding(encoding).setChannelCount(channels).setSampleRate(1000).build()).build())
            sink.handleBuffer(bytes, 5000, 1)
            return Meters.trace!!.toList()
        }
        fun shorts() = ByteBuffer.allocateDirect(80).order(ByteOrder.nativeOrder()).also { b -> repeat(20) { b.putShort(16384).putShort(-8192) }; b.flip() }
        sink.setVolume(0.5f)
        assertEquals(listOf(5000L to 0.25f, 15_000L to 0.25f), play(C.ENCODING_PCM_16BIT, 2, shorts()))
        assertEquals("left and right", 0.25f to 0.125f, Meters.master(20_000))
        takes = 40; assertEquals("only what it took", listOf(5000L to 0.25f), play(C.ENCODING_PCM_16BIT, 2, shorts()))
        val f = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).putFloat(-1.5f).putFloat(0.1f).also { it.flip() }
        play(C.ENCODING_PCM_FLOAT, 1, f); assertEquals("one channel on both sides, past full scale", 0.75f to 0.75f, Meters.master(5000))
        assertEquals(emptyList<Any>(), play(C.ENCODING_PCM_24BIT, 2, shorts()) + play(C.ENCODING_PCM_16BIT, Format.NO_VALUE, shorts()))

        CutTrace.configure(true, 0); Meters.traceLog = ArrayList()
        sink.play(); assertEquals(at, sink.getCurrentPositionUs(false))
        at = 1000; sink.getCurrentPositionUs(false); at = 9000; assertEquals(9000, sink.getCurrentPositionUs(false))
        assertTrue("position runs" in CutTrace.drain() && Meters.heardUs()!! >= 9000)
        assertNull("not asked for long", Meters.heardUs(System.nanoTime() + 400_000_000))
        sink.pause(); assertNull(Meters.heardUs()); assertEquals(0f to 0f, Meters.master()); sink.flush(); sink.reset()
        assertEquals(listOf(Meters.TRACE_PLAY, 1, 1, Meters.TRACE_PAUSE, Meters.TRACE_FLUSH), Meters.traceLog!!.map { it[1].toInt() })

        // the faded piece's own lines, floats kept past full scale, and formats no processor takes
        val p = GainRampProcessor(AudioPiece(2.0, 1.0, 1, 0.0, 1.0, 6.0206, listOf(AudioRamp(2.0, 2.1, true))), 1f, meter = 0)
        for (q in listOf(p, LengthCap(1_000_000), FxProcessor(1, FakeFx()))) assertTrue(runCatching { q.configure(AudioProcessor.AudioFormat(1000, 1, C.ENCODING_PCM_24BIT)) }.exceptionOrNull() is AudioProcessor.UnhandledAudioFormatException)
        p.configure(AudioProcessor.AudioFormat(1000, 1, C.ENCODING_PCM_FLOAT)); p.flush(AudioProcessor.StreamMetadata(500_000))
        p.queueInput(ByteBuffer.allocateDirect(400).order(ByteOrder.nativeOrder()).also { b -> repeat(100) { b.putFloat(0.9f) }; b.flip() })
        assertEquals(1.8f, p.output.order(ByteOrder.nativeOrder()).getFloat(0), 1e-3f); assertEquals(1.8f, Meters.read(0, 2_500_000), 1e-3f)
        assertEquals("every 50 ms", 2, CutTrace.drain().lines().count { " afade " in it && "g=1.8" !in it })
    }

    @Test fun effectChainsFollowTheirClipAndTrackAndAMissingLibraryIsSilent() {
        val r = FxRegistry(); val t = track(clip).copy(afx = listOf(AfxSnap(2, "eq", true, mapOf("gain" to 3.0))))
        assertEquals(9L to 9L, r.create(5, clip.afx) to r.create(FxRegistry.trackKey(20), t.afx))
        r.sync(listOf(clip, clip.copy(id = 77)), listOf(t, t.copy(id = 78)))
        assertEquals(listOf("set 9 0 amount 40.0", "set 9 2 gain 3.0"), native.fx.filter { it.startsWith("set") })
        val old = r.takeAllByClip(); r.create(5, clip.afx)
        assertEquals("the chains made since", listOf(9L), r.swapBack(old)); assertEquals(2, r.takeAll().size)
        val direct = ByteBuffer.allocateDirect(8)
        fun all() = listOf(EngineFx.create("[]"), EngineFx.set(1, 0, "a", 1.0), EngineFx.latency(1, 8000), EngineFx.processDirect(1, direct, 0, 1, 2, true, 8000), EngineFx.processDirect(1, ByteBuffer.allocate(8), 0, 1, 2, true, 8000))
        assertEquals(listOf<Any>(9L, true, 3, true, false), all())
        native.missing = true
        assertEquals(listOf<Any>(0L, false, 0, false, false), all()); EngineFx.reset(1); EngineFx.process(1, FloatArray(2), 2, 1, 8000); r.free(listOf(9))
        assertEquals("no chain, nothing registered", 0L, r.create(5, clip.afx)); assertTrue(r.takeAll().isEmpty())
    }

    @Test fun aSecondStreamIsReadByTheListThatNumberedItAndMadeAgainWhenTheFileChanges() {
        val f = File(ctx.filesDir, "camera.mov").apply { writeText("not a film Media3 reads") }; val uri = Uri.fromFile(f)
        val sound = ByteArray(400) { it.toByte() }
        fun holds(mime: MediaFormat, data: ByteArray) = ShadowMediaExtractor.addTrack(DataSource.toDataSource(ctx, uri), mime, data)
        holds(MediaFormat.createVideoFormat("video/avc", 64, 64), ByteArray(9)); holds(MediaFormat.createAudioFormat("audio/mp4a-latm", 1000, 2), ByteArray(8)); holds(MediaFormat.createAudioFormat("audio/mp4a-latm", 1000, 1), sound)
        val s = film(clip.copy(afx = emptyList(), audioStream = 1))
        fun export() = runBlocking { runCatching { AudioStreams.await(ctx, s, { uri }) } }.exceptionOrNull()?.message
        val dir = File(ctx.cacheDir, "streams").apply { mkdirs() }
        val earlier = File(dir, "v1-old.wav").apply { writeText("x") }; val aged = File(dir, "v5-aged.wav").apply { writeText("x"); setLastModified(1_000_000) }
        BackgroundWork.export(true); assertEquals(listOf(2, 1), AudioStreams.probe(ctx, uri)); assertNull(export())
        val made = File(AudioStreams.standIn(uri, 1)!!.path!!)
        assertArrayEquals(sound, made.readBytes().drop(44).toByteArray())
        assertTrue("an export may be reading it", aged.exists() && !earlier.exists())
        BackgroundWork.export(false); f.appendText("!"); assertNull(export())
        assertFalse("another file, another stand-in", made.path == AudioStreams.standIn(uri, 1)!!.path || aged.exists())
        AudioStreams.openStream(ctx, uri, 1).release()
        f.appendText("!!"); AudioStreams.clearForTest(); AudioStreams.putForTest(uri, listOf(2, 1, 1))
        val changed = AudioStreams.streamsChanged(3, 2)
        assertEquals(changed, runCatching { AudioStreams.openStream(ctx, uri, 1) }.exceptionOrNull()?.message); assertTrue(changed in export()!!)
        Robolectric.setupContentProvider(MediaCoverageDngSeqTest.Docs::class.java, "klipp.k90")
        val doc = DocumentsContract.buildDocumentUri("klipp.k90", "k90"); val docs = MediaCoverageDngSeqTest.Docs
        docs.files["k90"] = f
        for ((size, want) in listOf(77L to 77L, null to f.length())) { docs.rows["k90"] = mutableListOf(arrayOf("k90", "a", "video/mp4", size)); assertEquals("$want:-1:g1", AudioStreams.identity(ctx, doc)) }
        docs.rows.clear(); docs.files.clear(); assertTrue(AudioStreams.identity(ctx, doc).startsWith("-1:-1:"))
    }
}
