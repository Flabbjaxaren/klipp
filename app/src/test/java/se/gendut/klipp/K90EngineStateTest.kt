package se.gendut.klipp

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.CaptionSnap
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.CpuFeatures
import se.gendut.klipp.engine.Engine
import se.gendut.klipp.engine.EngineException
import se.gendut.klipp.engine.FrameTime
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.PropWrites
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.TICKS_PER_SECOND
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.TransitionSnap
import se.gendut.klipp.engine.TypingSteps
import se.gendut.klipp.engine.ZoomPreset
import se.gendut.klipp.engine.captionAddTiming
import se.gendut.klipp.engine.fpsOf
import se.gendut.klipp.engine.playable
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The Rust side's raw answers, as text: also ones the in-memory project engine never gives. */
object K90EngineBridge {
    @Volatile var handle = 1L
    @Volatile var execute: (String) -> String = { "{}" }
    @Volatile var snapshot = "{}"
    @Volatile var freed = CountDownLatch(1)
    @Volatile var frees = 0
    fun reset() { handle = 1L; execute = { "{}" }; snapshot = "{}"; freed = CountDownLatch(1); frees = 0 }
}

@Implements(value = Engine::class, isInAndroidSdk = false)
class K90EngineNativeShadow {
    @Implementation fun nativeNew(): Long = K90EngineBridge.handle
    @Implementation fun nativeFree(h: Long) { K90EngineBridge.frees++; K90EngineBridge.freed.countDown() }
    @Implementation fun nativeExecute(h: Long, id: String, params: String): String = K90EngineBridge.execute(id)
    @Implementation fun nativeSnapshot(h: Long): String = K90EngineBridge.snapshot
}

/** The engine's Kotlin side: errors and closing, the project state's odd and missing values, and the pure time and value rules. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90EngineNativeShadow::class])
class K90EngineStateTest {
    private val bridge = K90EngineBridge

    @Before fun setUp() = bridge.reset()

    private fun <T> withEngine(block: suspend (Engine) -> T): T {
        val e = Engine()
        return try { runBlocking { block(e) } } finally { e.close() }
    }

    // ---------------------------------------------------------------- the bridge

    @Test fun anEngineThatDoesNotStartIsSaidAtOnce() {
        bridge.handle = 0
        assertEquals("engine could not be started", assertThrows(EngineException::class.java) { Engine() }.message)
        assertTrue(Engine.nativeLoaded())
    }

    @Test fun answersAreUnwrappedAndErrorsThrown() = withEngine { e ->
        bridge.execute = { id -> when (id) {
            "object" -> """{"ok":true,"result":{"clip":7}}"""
            "number" -> """{"ok":true,"result":42}"""
            "nothing" -> """{"ok":true}"""
            "refused" -> """{"ok":false,"error":"track is locked"}"""
            else -> "{}"
        } }
        assertEquals(7, e.exec("object").getInt("clip"))
        assertEquals("a bare value is wrapped", 42, e.exec("number").getInt("value"))
        assertEquals(0, e.exec("nothing").length())
        assertEquals("track is locked", e.tryExec("refused").exceptionOrNull()!!.message)
        assertEquals("unknown error in odd", e.tryExec("odd").exceptionOrNull()!!.message)
        assertTrue(e.tryExec("object").isSuccess)
    }

    @Test fun aStateThatIsOnlyAnErrorIsNeverAnEmptyTimeline() = withEngine { e ->
        bridge.snapshot = """{"error":"poisoned"}"""
        val x = try { e.snapshot(); null } catch (x: EngineException) { x }
        assertEquals("poisoned", x?.message)
        assertEquals("as it came", bridge.snapshot, e.snapshotJson())
        // a warning beside a state is still a state
        bridge.snapshot = """{"error":"slow disk","media":[]}"""
        assertNull(e.snapshot().sequence)
        bridge.snapshot = """{"error":"slow disk","sequence":{"width":1280,"height":720}}"""
        assertEquals(1280, e.snapshot().sequence!!.width)
    }

    @Test fun closingDuringALongCallFreesTheEngineAfterItAndRefusesWhatWaited() = runBlocking {
        val gate = CountDownLatch(1)
        val started = CountDownLatch(1)
        bridge.execute = { started.countDown(); check(gate.await(30, TimeUnit.SECONDS)); """{"ok":true,"result":{}}""" }
        val e = Engine()
        val long = async(start = CoroutineStart.UNDISPATCHED) { e.tryExec("render") }
        if (!started.await(15, TimeUnit.SECONDS)) { gate.countDown(); e.close(); error("the render never started") }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { e.tryExec("next") }
        try {
            e.close() // (gives up waiting after two seconds)
            assertEquals("never freed under a running call", 0, bridge.frees)
        } finally { gate.countDown() }
        assertTrue(long.await().isSuccess)
        assertEquals("engine is closed", waiting.await().exceptionOrNull()!!.message)
        assertTrue(bridge.freed.await(20, TimeUnit.SECONDS))
        e.close()
        assertEquals("freed once", 1, bridge.frees)
        val late = try { async { e.tryExec("late") }.await(); null } catch (x: CancellationException) { x }
        assertTrue("a call after the end is cancelled, not answered", late != null)
    }

    // ---------------------------------------------------------------- the state

    @Test fun mediaWithMissingAndNullFields() {
        val s = Snapshot.parse(JSONObject("""{"playhead":1.5,"undoIds":[3,4],"editSerial":9,
            "bins":[{"id":5,"name":"Top","parent":null},{"id":6,"name":"In","parent":5}],
            "media":[{"id":1,"hasVideo":true,"duration":"NaN","path":null,"codec":null,"container":null,"audioCodec":null,"fileSize":null,"bitrate":null},
                     {"id":2,"kind":"still","path":"/a.png","fps":50,"bin":6,"codec":"png","container":"png","audioCodec":"aac","fileSize":12,"bitrate":34,"markIn":0.5},
                     {"id":3,"codec":"","fps":"NaN"}]}"""))
        val (a, b, c) = s.media
        assertEquals(listOf("movie", null, null, null, null, null, null), listOf(a.kind, a.path, a.codec, a.container, a.audioCodec, a.fileSize, a.bitrate))
        assertEquals(0.0 to 25.0, a.duration to a.fps)
        assertEquals(listOf("still", "/a.png", "png", "png", "aac", 12L, 34L, 6L, 0.5), listOf(b.kind, b.path, b.codec, b.container, b.audioCodec, b.fileSize, b.bitrate, b.bin, b.markIn))
        assertEquals(listOf("audio", null, null), listOf(c.kind, c.codec, c.markOut))
        assertEquals(listOf(null, 5L), s.bins.map { it.parent })
        assertEquals(listOf(3L, 4L) to emptyList<Long>(), s.undoIds to s.redoIds)
        assertEquals(25.0, s.fps, 0.0)
        val odd = s.copy(media = listOf(b, c.copy(fps = Double.NaN)))
        assertEquals(listOf(50.0, 0.0, 0.0), listOf(2L, 3L, 99L).map { odd.fpsOf(it) })
    }

    @Test fun aSequenceWithDamagedAndMissingValues() {
        val q = Snapshot.parse(JSONObject("""{"sequence":{"width":1920,"height":1080,"duration":4,"mix":"","videoTarget":10,"audioTarget":null,"targeted":[10,20],
            "video":[{"id":10,"name":"V1","volumeDb":"NaN","volKf":[[2,-6],5,[0,"NaN"],["NaN",1],[1,-3]],
              "clips":[{"id":1,"item":2,"start":0,"duration":4,"sourceIn":0,"link":null,"group":null,"label":" ","sourceChannels":[1,0],
                        "kf":{"scale":[{"mt":9,"t":2,"v":[50]},{"mt":1,"t":1}]},"text":{"text":"Hi","color":[1,0,0]}},
                       {"id":2,"item":2,"start":4,"duration":1,"sourceIn":0,"link":3,"group":8,"label":"Iris","hold":0.25,
                        "text":{"text":"Yo","size":40,"x":5,"color":[0,0.5,1,"x"]}}],
              "transitions":[{"id":7,"effect":"cross","start":3,"duration":1,"from":1,"to":null},{"id":8,"from":null,"to":2,"reverse":true}]}],
            "captionTracks":[{"id":40,"name":"Subs","captionIds":[1,2],"locked":true}],
            "words":[{"start":0,"end":1,"text":"hi"}]}}""")).sequence!!
        assertEquals(listOf("Stereo", 10L, null, setOf(10L, 20L)), listOf(q.mix, q.videoTarget, q.audioTarget, q.targeted))
        assertFalse(q.mono)
        val t = q.video.single()
        assertEquals(0.0, t.volumeDb, 0.0)
        assertEquals("damaged points left out, the rest in order", listOf(1.0 to -3.0, 2.0 to -6.0), t.volKf)
        val (a, b) = t.clips
        assertEquals(listOf(null, null, null, listOf(1, 0)), listOf(a.link, a.group, a.label, a.sourceChannels))
        assertEquals(listOf(emptyList(), listOf(50.0)), a.kf.getValue("scale").map { it.v })
        assertEquals("three numbers are no color", listOf(1f, 1f, 1f, 1f), a.text!!.color)
        assertEquals(100.0 to null, a.text!!.size to a.text!!.x)
        assertEquals(listOf(3L, 8L, "Iris", 0.25), listOf(b.link, b.group, b.label, b.hold))
        assertEquals("an unreadable part is full", listOf(0f, 0.5f, 1f, 1f), b.text!!.color)
        assertEquals(listOf(1L to null, null to 2L), t.transitions.map { it.from to it.to })
        assertTrue(q.audio.isEmpty() && q.markers.isEmpty())
        assertEquals(listOf(1L, 2L), q.captionTracks.single().captionIds)
        assertFalse(q.captionTracks.single().cutByExtract)
        assertEquals("hi", q.words.single().text)
    }

    @Test fun effectsSkipWhatIsNoEffectAndValuesThatAreNoNumbers() {
        assertEquals(emptyList<AfxSnap>(), AfxSnap.listOf(null))
        val fx = AfxSnap.listOf(JSONArray("""[5,{"i":1,"id":"eq"},{"i":2,"id":"comp","on":false,"p":{"ratio":1.5,"knee":"soft"}}]"""))
        assertEquals(listOf(AfxSnap(1, "eq", true, emptyMap()), AfxSnap(2, "comp", false, mapOf("ratio" to 1.5))), fx)
        assertEquals("back through the bridge's text", fx, AfxSnap.listOf(JSONArray(AfxSnap.chainJson(fx))))
    }

    private fun clip(id: Long, enabled: Boolean = true) = ClipSnap(id, 1, "c$id", id.toDouble(), 1.0, 0.0, 1.0, null, enabled = enabled)

    @Test fun transitionsOfADisabledClipGoWithIt() {
        val x = listOf(1L to 2L, 2L to 3L, 3L to 1L, null to 2L, 3L to null).mapIndexed { i, (from, to) -> TransitionSnap(i.toLong(), "cross", 2.0, 0.4, from, to) }
        val t = TrackSnap(20, "A1", false, false, listOf(clip(1, enabled = false), clip(2), clip(3)), transitions = x)
        val p = Snapshot(0.0, 25.0, false, false, emptyList(), SequenceSnap(1920, 1080, 4.0, emptyList(), listOf(t))).playable().sequence!!.audio.single()
        assertEquals(listOf(2L, 3L), p.clips.map { it.id })
        assertEquals(listOf(1L, 3L, 4L), p.transitions.map { it.id })
    }

    @Test fun motionIsWhatDiffersFromTheCentredPicture() {
        val c = clip(1)
        fun ClipSnap.moves() = hasMotion(1920, 1080)
        assertFalse(c.moves())
        assertFalse("the engine's centre, within half a pixel", c.copy(x = 960.4, y = 539.6).moves())
        for (m in listOf(c.copy(x = 961.0), c.copy(y = 541.0), c.copy(scale = 99.0), c.copy(rotation = -1.0))) assertTrue("$m", m.moves())
        for (k in listOf(KfKeys.POSITION, KfKeys.SCALE, KfKeys.ROTATION)) assertTrue(k, c.copy(kf = mapOf(k to listOf(Kf(0, 0.0, listOf(1.0))))).moves())
        val fades = c.copy(kf = mapOf(KfKeys.OPACITY to listOf(Kf(0, 0.0, listOf(1.0)))))
        assertFalse(fades.moves())
        assertEquals(listOf(false, true, true), listOf(c, fades, c.copy(opacity = 50.0)).map { it.hasOpacity })
    }

    @Test fun wordsOfACaptionMovedToTheFramesStayInsideIt() {
        val own = CaptionSnap(1, 0.98, 1.0, "a b")
        val shown = own.copy(start = 1.0, duration = 0.96, own = own)
        val words = listOf(SpeechLine(0.9, 0.95, "before"), SpeechLine(0.97, 1.2, "a"), SpeechLine(1.8, 2.1, "b"), SpeechLine(1.95, 2.4, "after"))
        val got = SequenceSnap(1920, 1080, 4.0, emptyList(), emptyList(), words = words).wordsFor(shown)
        assertEquals(listOf(SpeechLine(1.0, 1.2, "a"), SpeechLine(1.8, shown.end, "b")), got)
    }

    // ---------------------------------------------------------------- caption settings kept in the name

    @Test fun captionSettingsInATrackNameAreHeldToTheirLimits() {
        val d = CaptionStyle()
        val wild = d.withWordsOf("Subs;klipp:word=#ff0000;n=-3;zoom=9;y=2;ww=0.01;c=")
        assertEquals(d.copy(wordColor = 0xFFFF0000.toInt(), wordCount = 0, wordZoom = 2f, centerY = 0.95f, wrapWidth = 0.2f), wild)
        assertEquals("unreadable: as not set", d.copy(wordColor = 0xFFFFD400.toInt()), d.withWordsOf("Subs;klipp:word=red;n=x;zoom=x;y=x;ww=x"))
        assertEquals(d, d.withWordsOf("Subs"))
        assertEquals("Subs", CaptionStyle.shownName("Subs;klipp:word=;n=2"))
    }

    @Test fun eachSettingAloneIsKeptInTheName() {
        val d = CaptionStyle()
        val cases = mapOf(
            CaptionStyle.klippTag("#00ff00", 0, 1f) to d.copy(wordColor = 0xFF00FF00.toInt()),
            CaptionStyle.klippTag("", 2, 1f) to d.copy(wordCount = 2),
            CaptionStyle.klippTag("", 0, 1.5f) to d.copy(wordZoom = 1.5f),
            CaptionStyle.klippTag("", 0, 1f, centerY = 0.5f) to d.copy(centerY = 0.5f),
            CaptionStyle.klippTag("", 0, 1f, savedLook = "abc") to d.copy(savedLook = "abc"),
            CaptionStyle.klippTag("", 0, 1f, wrapWidth = 0.5f) to d.copy(wrapWidth = 0.5f),
        )
        assertEquals("six different names", 6, cases.size)
        for ((tag, want) in cases) assertEquals(tag, want, d.withWordsOf("Subs$tag"))
    }

    @Test fun colorsThatAreNoneGiveTheDefault() {
        for (bad in listOf(null, "", "#zzzzzz", "#12345")) assertEquals("$bad", 7, CaptionStyle.parseColor(bad, 7))
        assertEquals("alpha last in the text, first in the number", 0x10804020, CaptionStyle.parseColor("#80402010", 7))
        assertEquals("#80402010", CaptionStyle.hex(0x10804020))
    }

    // ---------------------------------------------------------------- times and values

    @Test fun ratesThatAreNoRatesFallBack() {
        val bad = listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.0, 0.5)
        val sec = TICKS_PER_SECOND
        for (r in bad) {
            assertEquals("$r", 25L to 1L, FrameTime.rate(r))
            assertEquals("a mark on the project's frames", sec / 25, FrameTime.markTicks(0.05, r, 25.0))
            assertEquals(sec / 25 to sec, FrameTime.sourceMarkTicks(0.05, 1.01, r, 120.0, 25.0))
            assertEquals("the engine's rate unknown: the monitor's frames", sec * 101 / 100, FrameTime.sourceMarkTicks(null, 1.01, 100.0, r, 25.0).second)
            assertEquals(1.23, FrameTime.shownMarkOut(1.23, r, 100.0), 0.0)
            assertEquals(1.23, FrameTime.shownMarkOut(1.23, 100.0, r), 0.0)
            assertEquals(1.0 to 2.96, FrameTime.copyMarks(1.0, 2.0, -1.0, r, 25.0))
            val (at, length) = captionAddTiming(1f, 1.0, r)
            assertEquals(sec, at)
            assertEquals(1.0, length, 1e-5)
        }
        assertEquals("a rate of its own", 12_500L to 1000L, FrameTime.rate(12.5))
        assertEquals("never before In", 1.0 to 1.0, FrameTime.copyMarks(1.0, 0.01, 1.0, 25.0, 25.0))
    }

    @Test fun aHalfGivenPositionKeepsTheOtherAxis() {
        fun of(c: ClipSnap, x: Float? = null, y: Float? = null, opacity: Float? = null, level: Float? = null) = PropWrites.of(c, 1920, 1080, x, y, null, null, opacity, level)
        assertEquals("[100,540]", of(clip(1), x = 100f).single().value.toString())
        assertEquals("[300,20]", of(clip(1).copy(x = 300.0, y = 10.0), y = 20f).single().value.toString())
        assertTrue("the centre it has", of(clip(1), y = 540f).isEmpty())
        assertTrue("over full is full", of(clip(1), opacity = 150f).isEmpty())
        assertEquals(-60.0, of(clip(1), level = -100f).single().value)
        assertEquals(15.0, of(clip(1), level = 40f).single().value)
    }

    @Test fun stepsAndZoomsWithNothingToGoBy() {
        val session = Any()
        assertFalse("nothing to undo any more", TypingSteps.replaces(Triple(session, 7L, 41L), session, 7L, null))
        assertEquals("a curve from nothing is no zoom", 0.0, ZoomPreset.base(listOf(0.0, 115.0), 100.0), 0.0)
        assertEquals(80.0, ZoomPreset.base(listOf(92.0, 80.0), 100.0), 1e-9)
    }

    // ---------------------------------------------------------------- the processor

    @Test fun speechIsOnlyRefusedOnEvidence() {
        val files = listOf("/proc/self/auxv", "/proc/cpuinfo").map(::File)
        if (files.none { it.canRead() }) assertTrue("nothing to read: as before the check", CpuFeatures.speech)
        else {
            val said = files[0].takeIf { it.canRead() }?.let { CpuFeatures.hwcapOf(it.readBytes()) }?.let(CpuFeatures::speechOk)
                ?: files[1].takeIf { it.canRead() }?.let { CpuFeatures.speechOkFromCpuinfo(it.readText()) }
            assertEquals(said ?: true, CpuFeatures.speech)
        }
        assertNull("cut off in the middle of the entry", CpuFeatures.hwcapOf(ByteArray(15) { if (it == 0) 16 else 0 }))
        assertEquals("tabs, order and other features don't matter", true, CpuFeatures.speechOkFromCpuinfo("  Features\t:  sve asimddp\tfphp atomics  asimdhp\n"))
    }
}
