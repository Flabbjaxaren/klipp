package se.gendut.klipp.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The auto captions' own word times: apart from the transcript, and only for the caption they were made for. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CaptionWordTimesTest {
    private val words = listOf(SpeechLine(1.2, 1.5, "Hej"), SpeechLine(1.6, 2.0, "på"), SpeechLine(2.5, 3.0, "dig."))
    private val cap = CaptionSnap(7, 1.0, 2.5, "Hej på dig.", track = 3)
    private val times = CaptionWordTimes.EMPTY.withTrack(3, listOf(cap), words)

    @Test fun duplicateShiftsOffsetsAndLeavesTheOriginalAvailableForUndo() {
        val copy = cap.copy(id = 12L, start = cap.end)
        val both = times.duplicated(cap, copy)
        near(listOf(3.7, 4.1, 5.0), starts(both, copy))
        near(listOf(1.2, 1.6, 2.5), starts(both, cap))
        assertSame(times, times.duplicated(cap, copy.copy(text = "Ändrad")))
    }

    @Test fun smallTimestampReversalsKeepTheWrittenOrder() {
        val placed = CaptionWordTimes.EMPTY.withTrack(3, listOf(cap), words.take(2) + words.last().copy(start = 1.4))
        near(listOf(1.2, 1.6, 1.6), starts(placed, cap))
    }

    @Test fun aLargeJumpBeforeAnotherCaptionDoesNotLoseItsWords() {
        val first = cap.copy(start = 9.0, duration = 1.5, text = "Vi går.")
        val next = cap.copy(id = 8, start = 10.6, text = "Hej där.")
        val said = listOf(SpeechLine(9.0, 9.2, "Vi"), SpeechLine(10.3, 10.4, "går."),
            SpeechLine(2.0, 2.2, "Hej"), SpeechLine(2.3, 2.6, "där."))
        val placed = CaptionWordTimes.EMPTY.withTrack(3, listOf(first, next), said)
        near(listOf(10.6, 10.6), starts(placed, next))
    }

    private fun near(expected: List<Double>, got: List<Double>?) {
        assertNotNull(got)
        assertEquals(expected.size, got!!.size)
        expected.zip(got).forEach { (e, g) -> assertEquals(e, g, 2e-3) }
    }

    private fun starts(t: CaptionWordTimes, c: CaptionSnap) = t.at(c)?.map { it.start }

    @Test fun theWordsFollowAMovedCaption() {
        near(listOf(1.2, 1.6, 2.5), starts(times, cap))
        near(listOf(11.2, 11.6, 12.5), starts(times, cap.copy(start = 11.0)))
    }

    @Test fun anotherCaptionThanTheOneTheyWereMadeForHasNone() {
        assertNull(times.at(cap.copy(text = "Hej på er.")))
        assertNull(times.at(cap.copy(duration = 2.46)))
        assertNull(times.at(cap.copy(track = 4)))
        assertNull(times.at(cap.copy(id = 8)))
        // (the edit undone: the caption is as it was)
        assertNotNull(times.at(cap.copy()))
    }

    @Test fun withoutOwnTimesTheTranscriptMarks() {
        val transcript = listOf(SpeechLine(1.0, 1.4, "Hej"))
        val q = SequenceSnap(1920, 1080, 10.0, emptyList(), emptyList(), captions = listOf(cap), words = transcript, captionWords = times)
        near(listOf(1.2, 1.6, 2.5), q.wordsFor(cap).map { it.start })
        assertSame(transcript, q.wordsFor(cap.copy(text = "Hej då.")))
        assertSame(transcript, q.copy(captionWords = CaptionWordTimes.EMPTY).wordsFor(cap))
        // (text-based editing's words are never touched)
        assertSame(transcript, Snapshot.EMPTY.copy(sequence = q).withCaptionWords(CaptionWordTimes.EMPTY).sequence!!.words)
    }

    @Test fun aCaptionShownAfterItsWordsStillMarksEveryOne() {
        val late = CaptionSnap(1, 1.7, 2.0, "Ja, vi kan", track = 3)
        val t = CaptionWordTimes.EMPTY.withTrack(3, listOf(late), listOf(SpeechLine(1.02, 1.08, "Ja,"), SpeechLine(1.1, 1.3, "vi"), SpeechLine(1.3, 1.6, "kan")))
        near(listOf(1.7, 1.7, 1.7), starts(t, late))
        val spans = CaptionWords.spans(late.text, late.start, late.end, t.at(late)!!)
        near(listOf(1.7, 1.75, 1.8), spans.map { it.first })
    }

    @Test fun repeatedWordsAreTakenInOrderAndAnUnknownLineIsSkipped() {
        val said = listOf(SpeechLine(1.0, 1.3, "ja"), SpeechLine(2.0, 2.3, "ja"), SpeechLine(3.0, 3.3, "nej"))
        val lines = listOf(CaptionSnap(1, 1.0, 0.5, "ja", 3), CaptionSnap(2, 1.9, 0.6, "ja", 3), CaptionSnap(3, 2.6, 0.3, "nu", 3), CaptionSnap(4, 3.0, 0.5, "nej", 3))
        val t = CaptionWordTimes.EMPTY.withTrack(3, lines, said)
        near(listOf(1.0), starts(t, lines[0]))
        near(listOf(2.0), starts(t, lines[1]))
        assertNull(t.at(lines[2]))
        near(listOf(3.0), starts(t, lines[3]))
    }

    /** The lines as the auto captions make them: every one finds its words. */
    @Test fun theLinesOfARunAllFindTheirWords() {
        var at = 0.5
        val said = "Ja. Nej. Vi går en lång promenad längs stranden i kväll, och sedan äter vi middag tillsammans hemma. Jo. Det blir bra."
            .split(" ").map { w -> val d = 0.05 * w.length + 0.05; SpeechLine(at, at + d, w).also { at += d + 0.02 } }
        val lines = SpeechText.tidy(SpeechText.group(said)).mapIndexed { i, l -> CaptionSnap(i + 1L, l.start, l.end - l.start, l.text, 3) }
        val t = CaptionWordTimes.EMPTY.withTrack(3, lines, said)
        for (l in lines) assertEquals(l.text, l.text.split(" "), t.at(l)?.map { it.text })
    }

    @Test fun aTrackIdUsedAgainForgetsTheUndoneImport() {
        val t = times.withTrack(3, listOf(cap.copy(id = 9)), words)
        assertNull(t.at(cap))
        assertNotNull(t.at(cap.copy(id = 9)))
        // (another run's track: the one it replaced is kept, for Undo)
        assertNotNull(times.withTrack(5, listOf(cap.copy(id = 9, track = 5)), words).at(cap))
    }

    @Test fun captionsReplacedInPlaceKeepTheirTimesForUndo() {
        val new = cap.copy(id = 9)
        val t = times.withTrack(3, listOf(new), words, inPlace = true)
        assertNotNull(t.at(new))
        assertNotNull("the replaced caption, back after Undo", t.at(cap))
        // (the id used again after the Undo, for words that aren't these: nothing of the undone run is left under it)
        assertNull(t.withTrack(3, listOf(new), listOf(SpeechLine(1.0, 1.2, "annat")), inPlace = true).at(new))
    }

    @Test fun theSideFileKeepsWhatStillFits() {
        val edited = cap.copy(id = 9, text = "dig.", start = 2.5, duration = 1.0)
        val both = CaptionWordTimes.EMPTY.withTrack(3, listOf(cap), words).withTrack(4, listOf(edited.copy(track = 4)), words)
        val saved = both.toJson(listOf(cap.copy(start = 5.0), edited.copy(track = 4, text = "er.")))
        assertEquals(1, saved!!.length())
        val read = CaptionWordTimes.fromJson(JSONArray(saved.toString()))
        near(listOf(5.2, 5.6, 6.5), starts(read, cap.copy(start = 5.0)))
        assertNull(CaptionWordTimes.EMPTY.toJson(listOf(cap)))
    }

    private val left = cap.copy(duration = 1.3, text = "Hej på")
    private val right = cap.copy(id = 8, start = 2.3, duration = 1.2, text = "dig.")

    @Test fun aSplitLeavesEachPartItsWordsAndAnUndoAllOfThem() {
        val t = times.carried(listOf(cap), listOf(left, right))
        near(listOf(1.2, 1.6), starts(t, left))
        near(listOf(2.5), starts(t, right))
        near(listOf(1.2, 1.6, 2.5), starts(t, cap))
        // joined again
        val joined = cap.copy(text = "Hej på\ndig.")
        near(listOf(1.2, 1.6, 2.5), starts(t.carried(listOf(left, right), listOf(joined)), joined))
    }

    @Test fun aSingleWordInBothPartsIsMarkedInBoth() {
        val one = CaptionSnap(7, 1.0, 2.0, "Hallå!", track = 3)
        val parts = listOf(one.copy(duration = 1.0), one.copy(id = 8, start = 2.0, duration = 1.0))
        val t = CaptionWordTimes.EMPTY.withTrack(3, listOf(one), listOf(SpeechLine(1.3, 1.8, "Hallå!"))).carried(listOf(one), parts)
        near(listOf(1.3), starts(t, parts[0]))
        near(listOf(2.0), starts(t, parts[1]))
    }

    @Test fun aTrimmedCaptionsWordsStayWhereTheyAreSpoken() {
        val short = cap.copy(start = 1.5, duration = 2.0)
        val t = times.carried(listOf(cap), listOf(short))
        // (the first word began before the caption does now)
        near(listOf(1.5, 1.6, 2.5), starts(t, short))
        near(listOf(1.2, 1.6, 2.5), starts(t, cap))
        // pulled out again, a little: the word is where it is spoken, not where the edge was
        val wider = cap.copy(start = 1.1, duration = 2.4)
        near(listOf(1.2, 1.6, 2.5), starts(t.carried(listOf(short), listOf(wider)), wider))
    }

    /** Both edges trimmed as much: as long as it was, but later – the words don't come along. */
    @Test fun aCaptionOfTheSameLengthElsewhereKeepsItsOwnTimes() {
        val short = cap.copy(start = 2.0, duration = 1.5)
        val later = cap.copy(start = 2.0)
        val t = times.carried(listOf(cap), listOf(short)).carried(listOf(short), listOf(later))
        near(listOf(2.0, 2.0, 2.5), starts(t, later))
        near(listOf(1.2, 1.6, 2.5), starts(t, cap))
    }

    @Test fun swappedTextsHaveNoWordTimesUntilTheyAreBack() {
        val other = CaptionSnap(8, 4.0, 1.0, "Vi ses.", track = 3)
        val t = CaptionWordTimes.EMPTY.withTrack(3, listOf(cap, other), words + SpeechLine(4.1, 4.3, "Vi") + SpeechLine(4.4, 4.8, "ses."))
        assertNull(t.at(cap.copy(text = other.text)))
        assertNull(t.at(other.copy(text = cap.text)))
        assertNotNull(t.at(cap)); assertNotNull(t.at(other))
    }

    @Test fun nothingIsCarriedToOtherWords() {
        assertSame(times, times.carried(listOf(cap), listOf(left.copy(text = "Hej du"), right)))
        assertSame(times, times.carried(listOf(cap.copy(text = "Annat")), listOf(left)))
    }

    @Test fun aTrimmedCaptionsTimesAreSavedInsideIt() {
        val short = cap.copy(start = 1.5, duration = 2.0)
        val saved = times.carried(listOf(cap), listOf(short)).toJson(listOf(short))
        near(listOf(1.5, 1.6, 2.5), starts(CaptionWordTimes.fromJson(JSONArray(saved.toString())), short))
    }

    @Test fun oldAndDamagedSideFilesFallBack() {
        assertSame(CaptionWordTimes.EMPTY, CaptionWordTimes.fromJson(null))
        fun entry(at: String) = JSONArray().put(JSONObject().put("caption", 7).put("track", 3).put("duration", 2.5).put("line", cap.text).put("at", at))
        for (at in listOf("", "0,x,5", "5,3,9", "-1,2,3", "0,10")) assertNull(at, CaptionWordTimes.fromJson(entry(at)).at(cap))
        assertNull(CaptionWordTimes.fromJson(JSONArray().put("junk").put(JSONObject())).at(cap))
        assertNotNull(CaptionWordTimes.fromJson(entry("200,600,1500")).at(cap))
    }

    @Test fun theExportPlanMarksByTheCaptionsOwnWords() {
        val track = CaptionTrackSnap(3, "Auto", true, 1, listOf(7), CaptionStyle(wordColor = -1))
        val q = SequenceSnap(1920, 1080, 10.0, emptyList(), emptyList(), captions = listOf(cap), captionTracks = listOf(track),
            words = listOf(SpeechLine(1.0, 1.1, "Hej"), SpeechLine(1.2, 1.3, "på"), SpeechLine(1.4, 1.5, "dig.")), captionWords = times)
        val plan = LayerPlanner.plan(Snapshot.EMPTY.copy(sequence = q)) { null }!!
        near(listOf(1.0, 1.6, 2.5), plan.overlays.map { it.start })
        assertEquals(listOf(0, 1, 2), plan.overlays.map { (it.overlay as Overlay.Caption).word })
    }
}
