package se.gendut.klipp

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.HeardWords
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechSource
import se.gendut.klipp.engine.SpeechModel
import se.gendut.klipp.engine.WordAligner
import java.io.File

/**
 * F84: auto captions are one cancellable run. The lookup of the transcripts already there ran as a job nobody could
 * cancel: with every transcript there, Cancel during it still imported the captions, and [AutoCaptions.running] went
 * false before the import (a second tap started a second run).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class AutoCaptionsRunTest {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val clips = listOf(ClipSnap(1, 7, "a", 0.0, 4.0, 0.0, 1.0, null))
    private val heard = listOf(SpeechLine(0.5, 0.9, "hej"), SpeechLine(1.0, 1.4, "allihop"))

    /** A project whose transcripts all exist; [wordsGate]/[importGate] hold the lookup / the import until completed. */
    private inner class Project(val wordsGate: CompletableDeferred<Unit>? = null, val importGate: CompletableDeferred<Unit>? = null) : AutoCaptions.CaptionProject {
        var lookups = 0
        var imports = 0
        override fun sameLoad() = true
        override suspend fun heard(sound: SpeechSource): HeardWords? { lookups++; wordsGate?.await(); return HeardWords(heard) }
        override suspend fun import(srt: File): Boolean { importGate?.await(); imports++; return true }
        override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("all transcripts exist")
    }

    private fun pump(until: () -> Boolean = { false }) {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            if (until()) return
            Thread.sleep(5)
        }
    }

    @Test fun alignmentChoiceIsFrozenAtStart() {
        val previous = WordAligner.enabled(ctx)
        try {
            WordAligner.PARTS.forEach { part ->
                java.io.RandomAccessFile(File(WordAligner.dir(ctx), part.name), "rw").use { it.setLength(part.bytes) }
            }
            WordAligner.setEnabled(ctx, true)
            val active = AutoCaptions.CaptionSettings(ctx, SpeechModel.SV_SUB_SMALL, "sv")
            WordAligner.setEnabled(ctx, false)
            assertTrue(active.align)
            assertFalse(AutoCaptions.CaptionSettings(ctx, SpeechModel.SV_SUB_SMALL, "sv").align)
        } finally {
            WordAligner.setEnabled(ctx, previous)
            WordAligner.delete(ctx)
        }
    }

    @Test fun clipOrderIsStableForTiedStarts() {
        val read = mutableListOf<Long>()
        val ordered = listOf(ClipSnap(2, 8, "b", 5.0, 4.0, 0.0, 1.0, null), clips.single(), ClipSnap(3, 9, "c", 0.0, 4.0, 0.0, 1.0, null))
        AutoCaptions.captions(ctx, ordered, object : AutoCaptions.CaptionProject {
            override fun sameLoad() = true
            override suspend fun heard(sound: SpeechSource): HeardWords { read += sound.item; return HeardWords(heard) }
            override suspend fun import(srt: File) = true
            override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("cached")
        })
        pump { !AutoCaptions.running }
        assertEquals(listOf(7L, 9L, 8L), read)
    }

    @After
    fun tearDown() {
        AutoCaptions.cancel()
        pump { !AutoCaptions.running }
    }

    @Test
    fun cancelWhileTheTranscriptsAreReadImportsNoCaptions() {
        val gate = CompletableDeferred<Unit>()
        val p = Project(wordsGate = gate)
        AutoCaptions.captions(ctx, clips, p)
        pump { p.lookups > 0 }
        assertTrue("running while the transcripts are read", AutoCaptions.running)
        AutoCaptions.cancel()
        gate.complete(Unit)
        pump { !AutoCaptions.running && AutoCaptions.message != null }
        assertEquals("no captions track after Cancel", 0, p.imports)
        assertFalse(AutoCaptions.running)
        assertEquals(Str.t(R.string.transcribe_canceled), AutoCaptions.message)
    }

    @Test
    fun runningUntilTheImportIsDoneAndASecondTapStartsNothing() {
        val gate = CompletableDeferred<Unit>()
        val p = Project(importGate = gate)
        AutoCaptions.captions(ctx, clips, p)
        // (the lookup is done; the run waits in the import)
        pump()
        assertEquals(1, p.lookups)
        assertEquals(0, p.imports)
        assertTrue("running until the captions are imported", AutoCaptions.running)
        val second = Project()
        AutoCaptions.captions(ctx, clips, second)
        pump()
        assertEquals("a second tap starts no second run", 0, second.lookups)
        gate.complete(Unit)
        pump { !AutoCaptions.running }
        assertFalse(AutoCaptions.running)
        assertEquals(1, p.imports)
        assertEquals(0, second.imports)
    }

    /**
     * F84 follow-up: the import is several engine steps (the old captions deleted, the new ones imported, the snapshot
     * read again). Cancel inside it once deleted half the work: the old captions gone, no new track, an undo step
     * committed and "Canceled". Once the import has begun it finishes whole, and the message tells what was made.
     */
    @Test
    fun cancelInsideTheImportFinishesItWhole() {
        val gate = CompletableDeferred<Unit>()
        val steps = mutableListOf<String>()
        val p = object : AutoCaptions.CaptionProject {
            override fun sameLoad() = true
            override suspend fun heard(sound: SpeechSource) = HeardWords(heard)
            override suspend fun import(srt: File): Boolean {
                steps += "deleted old"
                gate.await()
                steps += "imported new"
                kotlinx.coroutines.yield()
                steps += "refreshed"
                return true
            }
            override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("all transcripts exist")
        }
        AutoCaptions.captions(ctx, clips, p)
        pump { steps.isNotEmpty() }
        assertEquals(listOf("deleted old"), steps)
        AutoCaptions.cancel()
        gate.complete(Unit)
        pump { !AutoCaptions.running }
        assertEquals("the import is all or nothing", listOf("deleted old", "imported new", "refreshed"), steps)
        assertFalse(AutoCaptions.running)
        assertTrue("the message tells the captions were made, not Canceled: ${AutoCaptions.message}",
            AutoCaptions.message != Str.t(R.string.transcribe_canceled) && AutoCaptions.message.orEmpty().startsWith("1 "))
    }

    /** A project whose clips are read again when the captions are made ([now]); the captions file it was given. */
    private open inner class Moving(var now: List<ClipSnap>) : AutoCaptions.CaptionProject {
        override fun fps() = 25.0
        var srt = ""
        override fun sameLoad() = true
        override fun clips() = now
        override suspend fun heard(sound: SpeechSource) = HeardWords(heard)
        override suspend fun import(srt: File): Boolean { this.srt = srt.readText(); return true }
        override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("all transcripts exist")
    }

    /**
     * The alpha.15 review's F09: a clip moved (or trimmed, or its speed changed) while it was listened to got its captions
     * at its old place – they were mapped with the clips as they were at the tap.
     */
    @Test
    fun theCaptionsFollowAClipMovedMeanwhile() {
        val p = Moving(clips)
        AutoCaptions.captions(ctx, clips, p.also { it.now = listOf(clips[0].copy(start = 10.0)) })
        pump { !AutoCaptions.running }
        assertTrue(p.srt, p.srt.contains("00:00:10,480"))
    }

    /** A clip of another file added to the track while the first was listened to: listened to as well, and captioned. */
    @Test
    fun aClipOfAnotherFileAddedMeanwhileIsCaptionedToo() {
        val stored = HashMap<Long, List<SpeechLine>>()
        var now = clips
        var srt = ""
        val asked = ArrayList<Long>()
        AutoCaptions.captions(ctx, clips, object : AutoCaptions.CaptionProject {
            override fun sameLoad() = true
            override fun clips() = now
            override suspend fun heard(sound: SpeechSource) = stored[sound.item]?.let { HeardWords(it) }
            override suspend fun import(srt0: File): Boolean { srt = srt0.readText(); return true }
            override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String {
                for (s in sounds) { asked += s.item; stored[s.item] = heard }
                now = clips + ClipSnap(2, 8, "b", 5.0, 4.0, 0.0, 1.0, null)
                return then()
            }
        })
        pump { !AutoCaptions.running }
        assertEquals(listOf(7L, 8L), asked)
        assertTrue(srt, srt.contains("00:00:00,480") && srt.contains("00:00:05,480"))
    }

    /** The app's own captions file is read by the engine, which knows only the digits 0–9. */
    @Test
    fun theCaptionsFileHasPlainDigitsInEveryLanguage() {
        val was = java.util.Locale.getDefault()
        try {
            for (l in listOf("ar-EG", "fa-IR", "sv-SE")) {
                java.util.Locale.setDefault(java.util.Locale.forLanguageTag("$l-u-nu-" + if (l == "sv-SE") "latn" else "arab"))
                assertTrue(l, "00:01:02,500 --> 00:01:03,000" in se.gendut.klipp.engine.SpeechText.srt(listOf(SpeechLine(62.5, 63.0, "x"))))
            }
        } finally { java.util.Locale.setDefault(was) }
    }

    /** F26: a disabled clip's speech is not captioned (the transcript's own choice of clips already left it out). */
    @Test
    fun aDisabledClipIsNotCaptioned() {
        val two = listOf(clips[0], ClipSnap(2, 8, "b", 5.0, 4.0, 0.0, 1.0, null, enabled = false))
        val p = Moving(two)
        AutoCaptions.captions(ctx, two, p)
        pump { !AutoCaptions.running }
        assertTrue(p.srt, p.srt.contains("00:00:00,480"))
        assertTrue("the disabled clip at 5 s has no captions: ${p.srt}", !p.srt.contains("00:00:05,"))
    }

    /**
     * The alpha.15 review's F05: an item's transcript is made of the sound its clip plays – a camera file's second
     * microphone (stream 1) on A2 – not the file's first stream; the captioned track's clip first, a turned-off one last.
     */
    @Test
    fun theTranscriptListensToTheSoundTheClipPlays() {
        fun clip(id: Long, stream: Int, on: Boolean) = ClipSnap(id, 7, "cam", 0.0, 4.0, 0.0, 1.0, null, enabled = on, audioStream = stream, sourceChannels = listOf(0))
        val a1 = se.gendut.klipp.engine.TrackSnap(1, "A1", false, false, listOf(clip(11, 0, false)))
        val a2 = se.gendut.klipp.engine.TrackSnap(2, "A2", false, false, listOf(clip(12, 1, true)))
        val q = se.gendut.klipp.engine.SequenceSnap(1920, 1080, 4.0, emptyList(), listOf(a1, a2))
        assertEquals("the clip that is on", listOf(SpeechSource(7, 1, listOf(0))), AutoCaptions.speechSoundsOf(q, 7))
        assertEquals("the captioned track's", listOf(SpeechSource(7, 1, listOf(0))), AutoCaptions.speechSoundsOf(q, 7, track = 2))
        assertEquals("only turned-off clips: theirs", listOf(SpeechSource(7, 0, listOf(0))), AutoCaptions.speechSoundsOf(q.copy(audio = listOf(a1)), 7))
        assertEquals("no clip: the item as the source view plays it", listOf(SpeechSource(8)), AutoCaptions.speechSoundsOf(q, 8))
    }

    /**
     * A15-F27: a camera file's two microphones on A1 and A2, both on – each sound gets a transcript of its own (they
     * shared the one of whichever clip was found first), and the captions of a track are made of its clips' own sound.
     */
    @Test
    fun eachSoundOfAFileHasItsOwnTranscriptAndCaptions() {
        fun clip(id: Long, stream: Int) = ClipSnap(id, 7, "cam", 0.0, 4.0, 0.0, 1.0, null, audioStream = stream)
        val a1 = se.gendut.klipp.engine.TrackSnap(1, "A1", false, false, listOf(clip(11, 0)))
        val a2 = se.gendut.klipp.engine.TrackSnap(2, "A2", false, false, listOf(clip(12, 1)))
        val q = se.gendut.klipp.engine.SequenceSnap(1920, 1080, 4.0, emptyList(), listOf(a1, a2))
        assertEquals(listOf(SpeechSource(7, 0), SpeechSource(7, 1)), AutoCaptions.speechSoundsOf(q, 7))
        assertEquals(listOf(SpeechSource(7, 1)), AutoCaptions.speechSoundsOf(q, 7, track = 2))
        // the captions of A2 read stream 1's words, not the file's first stream's
        val asked = mutableListOf<SpeechSource>()
        val p = object : AutoCaptions.CaptionProject {
            var srt = ""
            override fun sameLoad() = true
            override suspend fun heard(sound: SpeechSource): HeardWords? { asked += sound; return HeardWords(listOf(SpeechLine(0.5, 0.9, if (sound.stream == 1) "lavalier" else "camera"))) }
            override suspend fun import(srt: File): Boolean { this.srt = srt.readText(); return true }
            override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("all transcripts exist")
        }
        AutoCaptions.captions(ctx, a2.clips, p)
        pump { !AutoCaptions.running }
        assertEquals(listOf(SpeechSource(7, 1)), asked)
        assertTrue(p.srt, p.srt.contains("lavalier") && !p.srt.contains("camera"))
    }

    // ---- captions step 4–5: the run's own words, the report

    /** A project whose sounds were heard as [said]; [load] goes false when another project is opened. */
    private inner class Heard(val said: HeardWords, var load: Boolean = true, val gate: CompletableDeferred<Unit>? = null) : AutoCaptions.CaptionProject {
        var srt = ""
        var importing = false
        override fun sameLoad() = load
        override suspend fun heard(sound: SpeechSource) = said
        override suspend fun import(srt: File): Boolean { importing = true; gate?.await(); this.srt = srt.readText(); return true }
        override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("already heard")
    }

    /** Keep both the subtitle model output and a verbatim transcript intact. */
    @Test
    fun neitherModeLosesSpokenWords() {
        val said = HeardWords(listOf(SpeechLine(0.5, 0.8, "Hm"), SpeechLine(0.9, 1.2, "vi"), SpeechLine(1.3, 1.9, "väntar")))
        for (condensed in listOf(true, false)) {
            val p = Heard(said)
            AutoCaptions.captions(ctx, clips, p, condensed = condensed)
            pump { !AutoCaptions.running }
            assertEquals("condensed $condensed: ${p.srt}", true, p.srt.contains("Hm"))
            assertTrue(p.srt, p.srt.contains("väntar"))
        }
    }

    /** Silence heard earlier is an answer: it is not listened to again, and nothing is imported. */
    @Test
    fun aSoundHeardToBeSilentIsNotListenedToAgain() {
        val p = Heard(HeardWords(emptyList()))
        AutoCaptions.captions(ctx, clips, p)
        pump { !AutoCaptions.running }
        assertEquals(Str.t(R.string.transcribe_no_speech), AutoCaptions.message)
        assertFalse(p.importing)
    }

    @Test
    fun theReportIsOfTheOpenProjectOnly() {
        AutoCaptions.leave()
        AutoCaptions.captions(ctx, clips, Heard(HeardWords(heard)))
        pump { !AutoCaptions.running }
        assertTrue(AutoCaptions.report!!.lines.isNotEmpty())
        AutoCaptions.leave()
        assertEquals(null, AutoCaptions.report)
        // left while the captions were being imported: the report of the old project doesn't come after
        val gate = CompletableDeferred<Unit>()
        val p = Heard(HeardWords(heard), gate = gate)
        AutoCaptions.captions(ctx, clips, p)
        pump { p.importing }
        AutoCaptions.leave()
        gate.complete(Unit)
        pump { !AutoCaptions.running }
        assertEquals(null, AutoCaptions.report)
    }

    /** A run whose import goes into caption track 12 ([kept] false: turned away, the track changed meanwhile). */
    private inner class Into(val kept: Boolean = true, val gate: CompletableDeferred<Unit>? = null) : AutoCaptions.CaptionProject {
        var importing = false
        /** What was told, with the report's track as it was then. */
        val told = ArrayList<Pair<Long, Long?>>()
        override fun sameLoad() = true
        override suspend fun heard(sound: SpeechSource) = HeardWords(heard)
        override suspend fun import(srt: File): Boolean { importing = true; gate?.await(); return kept }
        override fun importedTrack() = 12L
        override fun onImported(track: Long) { assertTrue("the report is there", AutoCaptions.report != null); told += track to AutoCaptions.reportTrack }
        override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("already heard")
    }

    @Test
    fun theReportNamesTheTrackAndTheAppIsToldOnce() {
        val p = Into()
        AutoCaptions.captions(ctx, clips, p)
        pump { !AutoCaptions.running }
        assertEquals(listOf(12L to 12L), p.told.toList())
        assertEquals(12L, AutoCaptions.reportTrack)
        AutoCaptions.leave()
        assertEquals(null, AutoCaptions.reportTrack)
    }

    @Test
    fun aRunTurnedAwayOrLeftTellsOfNoTrack() {
        val refused = Into(kept = false)
        AutoCaptions.captions(ctx, clips, refused)
        pump { !AutoCaptions.running }
        assertTrue(refused.importing)
        assertTrue(refused.told.isEmpty())
        assertEquals(null, AutoCaptions.reportTrack)
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
        val gate = CompletableDeferred<Unit>()
        val left = Into(gate = gate)
        AutoCaptions.captions(ctx, clips, left)
        pump { left.importing }
        AutoCaptions.leave()
        gate.complete(Unit)
        pump { !AutoCaptions.running }
        assertTrue(left.told.isEmpty())
        assertEquals(null, AutoCaptions.reportTrack)
    }

    @Test
    fun wordsReadInAProjectThatWasLeftAreNotUsed() {
        val p = Heard(HeardWords(heard), load = false)
        AutoCaptions.captions(ctx, clips, p)
        pump { !AutoCaptions.running }
        assertFalse(p.importing)
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
    }

    @Test fun startUsesTheFrameContainingTheFirstWord() {
        for ((fps, expected) in listOf(25.0 to "480", 30.0 to "500")) {
            val p = object : Moving(clips.map { it.copy(start = 3.0) }) {
                override fun fps() = fps
            }
            AutoCaptions.captions(ctx, clips, p)
            pump { !AutoCaptions.running }
            assertTrue(p.srt, p.srt.contains("00:00:03,$expected"))
        }
    }

    @Test fun aRevisionChangeDuringSegmentationRefusesTheImport() {
        val p = object : Moving(clips) {
            var rev = 1
            override fun revision() = rev
            override fun fps(): Double { rev++; return 25.0 }
        }
        AutoCaptions.captions(ctx, clips, p)
        pump { !AutoCaptions.running }
        assertEquals("", p.srt)
        assertEquals(null, AutoCaptions.report)
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
    }

    @Test fun unavailableAlignmentKeepsTextAndFlagsIt() {
        val p = object : Moving(clips) {
            var marked: List<SpeechLine>? = null
            override fun alignmentUnavailable() = true
            override suspend fun importWords(srt: File, lines: List<SpeechLine>, revision: Int?): Boolean {
                marked = lines
                return import(srt)
            }
        }
        AutoCaptions.captions(ctx, clips, p)
        pump { !AutoCaptions.running }
        assertTrue(p.srt.contains("hej allihop"))
        assertEquals(emptyList<SpeechLine>(), p.marked)
        assertTrue(AutoCaptions.message.orEmpty().contains(Str.t(R.string.autocaps_alignment_fallback)))
        assertEquals(1, AutoCaptions.report!!.review.size)
    }
}
