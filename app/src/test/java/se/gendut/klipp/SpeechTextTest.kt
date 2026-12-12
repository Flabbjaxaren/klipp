package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechText

/** From the speech recognizer's response to captions: timing, junk in silence, overlaps and SRT. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechTextTest {
    @Test fun parseMapsSourceTimeToTimeline() {
        val json = """[{"t0":0,"t1":2000,"text":" Hej och välkommen."},{"t0":2000,"t1":5200,"text":"  Det här  är ett test. "}]"""
        // the piece starts 10 s into the file; the clip sits at 4 s with source start 9 s and half speed
        val l = SpeechText.parse(json, 10.0) { src -> 4.0 + (src - 9.0) / 0.5 }
        assertEquals(2, l.size)
        assertEquals(6.0, l[0].start, 1e-9)
        assertEquals(10.0, l[0].end, 1e-9)
        assertEquals("Det här är ett test.", l[1].text)
    }

    @Test fun dropsSilenceHallucinationsAndSoundTags() {
        val json = """[{"t0":0,"t1":1000,"text":" Svensktextning.nu"},{"t0":1000,"t1":2000,"text":" [MUSIK]"},
            {"t0":2000,"t1":3000,"text":" ..."},{"t0":3000,"t1":4000,"text":" Riktig mening."}]"""
        val l = SpeechText.parse(json, 0.0) { it }
        assertEquals(listOf("Riktig mening."), l.map { it.text })
    }

    @Test fun tidyRemovesOverlapAndKeepsShortLinesReadable() {
        val l = SpeechText.tidy(listOf(SpeechLine(5.0, 5.2, "Ja."), SpeechLine(1.0, 3.5, "Först."), SpeechLine(3.0, 4.0, "Sedan.")))
        assertEquals(listOf("Först.", "Sedan.", "Ja."), l.map { it.text })
        // ends three frames (25 fps) before the next one starts
        assertEquals(3.0 - 3 / 25.0, l[0].end, 1e-9)
        // a short block gets 1.5 s when there is room
        assertEquals(6.5, l[2].end, 1e-9)
    }

    @Test fun srtFormat() {
        val s = SpeechText.srt(listOf(SpeechLine(1.5, 3.25, "Hej"), SpeechLine(3661.0, 3662.0, "Sent")))
        assertTrue(s, s.startsWith("1\n00:00:01,500 --> 00:00:03,250\nHej\n\n2\n01:01:01,000 --> 01:01:02,000\nSent\n"))
    }

    private fun w(s: Double, e: Double, t: String) = SpeechLine(s, e, t)

    /** Captions from the word transcript: a clip's words land where the clip plays them, cut to what it plays. */
    @Test fun transcriptWordsOnTheTimeline() {
        val words = listOf(w(8.0, 8.4, "före"), w(9.1, 9.5, "Hej"), w(9.6, 10.0, "där."), w(12.9, 13.3, "efter"))
        // the clip plays 9..13 s of the file at half speed from 4 s on the timeline (8 s long)
        val l = SpeechText.onTimeline(words, start = 4.0, sourceIn = 9.0, duration = 8.0, speed = 0.5)
        assertEquals(listOf("Hej", "där."), l.map { it.text })
        assertEquals(4.2, l[0].start, 1e-9)
        assertEquals(6.0, l[1].end, 1e-9)
        assertTrue(SpeechText.onTimeline(words, 4.0, 9.0, 8.0, 0.5, reverse = true).isEmpty())
    }

    @Test fun wordsGroupIntoLinesAtSentencesPausesAndLength() {
        val words = listOf(
            w(0.0, 0.3, "Hej"), w(0.35, 0.6, "och"), w(0.65, 1.0, "välkommen."),
            w(1.1, 1.4, "Idag"), w(1.45, 1.7, "ska"), w(1.75, 2.0, "vi"),
            w(3.0, 3.3, "fiska"), // after a pause of a second
        )
        // the sentence goes on after the pause: three dots each side
        assertEquals(listOf("Hej och välkommen.", "Idag ska vi…", "…fiska"), SpeechText.group(words).map { it.text })
        assertEquals(1.1, SpeechText.group(words)[1].start, 1e-9)
        assertEquals(2.0, SpeechText.group(words)[1].end, 1e-9)
        // a long run without pauses is split before 42 characters
        val long = (0 until 20).map { i -> w(i * 0.3, i * 0.3 + 0.25, "ordet$i") }
        val lines = SpeechText.group(long)
        assertTrue(lines.size > 1)
        assertTrue(lines.joinToString { it.text }, lines.all { it.text.trim('–').length <= 42 })
        assertEquals(long.joinToString(" ") { it.text }, lines.joinToString(" ") { it.text.trim('–') })
        // a sentence that goes on without a pause: a dash at the end and one at the start, no spaces
        assertTrue(lines.joinToString { it.text }, lines.dropLast(1).all { it.text.endsWith("–") } && lines.drop(1).all { it.text.startsWith("–") })
    }

    private fun say(text: String, t0: Double = 0.0): List<SpeechLine> {
        var t = t0
        return text.split(" ").map { x -> val d = 0.08 * x.length + 0.1; SpeechLine(t, t + d, x).also { t += d + 0.03 } }
    }

    @Test fun aSentenceThatFitsStaysWhole() {
        assertEquals(listOf("Vi åkte till Sicilien i somras."), SpeechText.group(say("Vi åkte till Sicilien i somras.")).map { it.text })
    }

    @Test fun sentencesNeverShareALine() {
        assertEquals(listOf("Det var kul.", "Ja."), SpeechText.group(say("Det var kul. Ja.")).map { it.text })
    }

    @Test fun aLongSentenceBreaksAtTheCommaAndKeepsWordsTogether() {
        val lines = SpeechText.group(say("När vi kom fram till byn vid havet, så gick vi direkt ner till stranden och badade hela dagen.")).map { it.text }
        assertTrue(lines.toString(), lines.all { it.trim('–').length <= 42 })
        // broken at the comma, which gives way to the continuation dash
        assertEquals(lines.toString(), "När vi kom fram till byn vid havet–", lines[0])
        val tied = setOf("en", "den", "till", "vid", "och", "att", "på", "jag", "har")
        assertTrue(lines.toString(), lines.dropLast(1).none { it.substringAfterLast(' ').trimEnd(',', '–') in tied })
    }

    @Test fun noOrphanWordAtTheEndOfASentence() {
        val lines = SpeechText.group(say("Jag tycker verkligen att det här är det bästa vi någonsin har gjort tillsammans.")).map { it.text }
        assertTrue(lines.toString(), lines.none { ' ' !in it })
        assertTrue(lines.toString(), lines.none { it.endsWith(" har") || it.endsWith(" att") || it.endsWith(" jag") })
    }

    @Test fun fillersAndRepeatsLeaveTheCaptionsOnly() {
        val w = say("Jag jag gick eh, hem öh.")
        assertEquals("Jag gick hem.", SpeechText.clean(w).joinToString(" ") { it.text })
        // digits may really be repeated, and a sentence end separates
        assertEquals(2, SpeechText.clean(say("10 10")).size)
        assertEquals(2, SpeechText.clean(say("Nej. Nej")).size)
    }

    @Test fun aFirstWordStretchedOverSilenceStartsWhenItIsSaid() {
        val l = SpeechText.group(listOf(w(1.0, 5.0, "Hej"), w(5.05, 5.4, "alla.")))
        assertEquals(5.0 - 0.65, l[0].start, 1e-9)
        val e = SpeechText.group(listOf(w(1.0, 1.3, "Hej"), w(1.35, 6.0, "alla.")))
        assertEquals(1.35 + 0.75, e[0].end, 1e-9)
    }

    @Test fun aFillerThatBeganTheSentenceHandsOverItsCapital() {
        assertEquals("Welcome. Today we test.", SpeechText.clean(say("Welcome. Um, today we test.")).joinToString(" ") { it.text })
        assertEquals("Today we test.", SpeechText.clean(say("Uh, today we test.")).joinToString(" ") { it.text })
        // in the middle of a sentence nothing is capitalized, and a filler that was a sentence of its own leaves no mark
        assertEquals("We cut, we color.", SpeechText.clean(say("We cut, uh, we color.")).joinToString(" ") { it.text })
        assertEquals("Welcome. today", SpeechText.clean(say("Welcome. Um. today")).joinToString(" ") { it.text })
    }

    @Test fun aLineTheNextOneCutsShortIsStillRead() {
        // "phone." said just before the next sentence: it was on screen for two frames
        val t = SpeechText.tidy(listOf(SpeechLine(4.5, 6.0, "that runs entirely on the"), SpeechLine(7.64, 7.72, "phone."), SpeechLine(7.72, 10.6, "We cut, we color, and we add captions,")))
        val f = 3 / 25.0
        assertEquals(7.64, t[1].start, 1e-9)
        assertEquals(7.64 + 0.7, t[1].end, 1e-9)
        // the next block comes in when it has been read (three frames after it), and is read in turn
        assertEquals(7.64 + 0.7 + f, t[2].start, 1e-9)
        assertEquals(t[2].start + 38 / 14.0, t[2].end, 1e-9)
        // the next block keeps 0.7 s of its own: it gives what it can spare
        val s = SpeechText.tidy(listOf(SpeechLine(1.0, 1.1, "Yes."), SpeechLine(1.1, 2.0, "No.")))
        assertEquals(1.3 - f, s[0].end, 1e-9)
        assertEquals(1.3, s[1].start, 1e-9)
        // and one that has none to spare is left where it is
        val n = SpeechText.tidy(listOf(SpeechLine(1.0, 1.1, "Yes."), SpeechLine(1.1, 1.5, "No.")))
        assertEquals(1.1, n[1].start, 1e-9)
    }

    @Test fun shortGapsClose() {
        // under 20 frames between two blocks: closed to the three frames between blocks; a longer gap stays
        val t = SpeechText.tidy(listOf(SpeechLine(0.0, 1.0, "a"), SpeechLine(2.0, 3.0, "b"), SpeechLine(5.0, 6.0, "c")))
        assertEquals(2.0 - 3 / 25.0, t[0].end, 1e-9)
        assertEquals(3.5, t[1].end, 1e-9)
        // at 50 fps the frames are shorter
        val h = SpeechText.tidy(listOf(SpeechLine(0.0, 1.0, "a"), SpeechLine(2.0, 3.0, "b")), SpeechText.Plan(fps = 50.0))
        assertEquals(1.5, h[0].end, 1e-9)
    }

    // ---- Swedish subtitling practice ("Riktlinjer för undertextning i Sverige", 2020) ----

    private val tv = SpeechText.Plan(twoLines = true, lineChars = 37, maxLen = 7.0)

    /** 3.1: long enough to read – 1.5 s at the least, 14 characters a second, at most 7 s beyond the speech. */
    @Test fun blocksStayLongEnoughToRead() {
        val full = "Det här är en rad med fyrtio tecken, nära"
        val t = SpeechText.tidy(listOf(SpeechLine(0.0, 1.0, full), SpeechLine(10.0, 10.3, "Ja.")))
        assertEquals(full.length / 14.0, t[0].end, 1e-9)
        assertTrue(t[0].end >= 2.9)
        assertEquals(10.0 + 1.5, t[1].end, 1e-9)
        // speech longer than reading needs: a moment after it
        assertEquals(5.4, SpeechText.tidy(listOf(SpeechLine(0.0, 5.0, "Kort.")))[0].end, 1e-9)
    }

    /** 3.2: a block leaves with the picture – when it changes just after the block, or while it lingers – and comes in with it. */
    @Test fun blocksFollowThePictureChanges() {
        // the speech ends at 1.0, the block would stay until 1.5; the picture changes at 1.7 (under 20 frames later): it stays until then
        val a = SpeechText.tidy(listOf(SpeechLine(0.0, 1.0, "Hej.")), SpeechText.Plan(cuts = listOf(1.7)))
        assertEquals(1.7, a[0].end, 1e-9)
        // the picture changes at 1.2, while the block lingers after its speech: it leaves with the picture
        val b = SpeechText.tidy(listOf(SpeechLine(0.0, 1.0, "Hej.")), SpeechText.Plan(cuts = listOf(1.2)))
        assertEquals(1.2, b[0].end, 1e-9)
        // the speech begins 0.3 s after a picture change: the block comes in with the picture
        val c = SpeechText.tidy(listOf(SpeechLine(2.3, 3.0, "Hej.")), SpeechText.Plan(cuts = listOf(2.0)))
        assertEquals(2.0, c[0].start, 1e-9)
        // but not while the block before is still being spoken
        val d = SpeechText.tidy(listOf(SpeechLine(0.5, 2.1, "Först."), SpeechLine(2.3, 3.0, "Sen.")), SpeechText.Plan(cuts = listOf(2.0)))
        assertEquals(2.3, d[1].start, 1e-9)
        // the timeline's end is a picture change too
        assertEquals(1.1, SpeechText.tidy(listOf(SpeechLine(0.0, 1.0, "Slut.")), SpeechText.Plan(cuts = listOf(1.1)))[0].end, 1e-9)
    }

    /** 1.3, 1.7: two lines of at most 37 characters, broken where grammar allows, the upper line the shorter. */
    @Test fun twoLineBlocksAsOnTv() {
        val blocks = SpeechText.group(say("Det finns många saker att tänka på, till exempel hur länge en text ska ligga i bild och var man ska bryta raderna."), tv)
        for (b in blocks) {
            val lines = b.text.split('\n')
            assertTrue(b.text, lines.size <= 2 && lines.all { it.trim('–').length <= 37 })
            if (lines.size == 2) {
                assertTrue(b.text, lines[0].substringAfterLast(' ').trimEnd(',', '–') !in setOf("en", "att", "och", "på", "hur", "man", "ska", "till"))
            }
        }
        // never more blocks than one line a block, and a block ends at the clause (the comma) rather than filling up
        assertTrue(blocks.size <= SpeechText.group(say("Det finns många saker att tänka på, till exempel hur länge en text ska ligga i bild och var man ska bryta raderna.")).size)
        assertEquals("Det finns många saker att tänka på–", blocks[0].text)
        val two = SpeechText.group(say("Här sitter jag och spelar patiens med mig själv."), tv).single().text.split('\n')
        assertEquals("Här sitter jag", two[0])
        assertTrue(two[0].length < two[1].length)
        // a sentence that fits one line stays one line
        assertEquals("Vi åkte till Sicilien i somras.", SpeechText.group(say("Vi åkte till Sicilien i somras."), tv).single().text)
    }

    /** 1.4: a sentence over two blocks – dashes when it runs on, three dots across a pause. */
    @Test fun continuationMarks() {
        val run = say("Vi måste ta oss ut ur den här grottan, innan regnet kommer och den svämmar över allt vi har.")
        val blocks = SpeechText.group(run).map { it.text }
        assertTrue(blocks.toString(), blocks.size >= 2 && blocks[0].endsWith("–") && blocks[1].startsWith("–") && !blocks[0].contains(",–"))
        // a pause in the middle of the sentence: dots
        val paused = say("Varför berättade du inte") + say("om vampyren i badkaret?", 3.0)
        assertEquals(listOf("Varför berättade du inte…", "…om vampyren i badkaret?"), SpeechText.group(paused).map { it.text })
        // a sentence end needs nothing
        assertEquals(listOf("Det var kul.", "Ja."), SpeechText.group(say("Det var kul. Ja.")).map { it.text })
    }

    /** Swedish writes the numbers up to twelve as words in running text – not with units, times or numbered things. */
    @Test fun swedishNumbersAsWords() {
        fun s(text: String, lang: String = "sv") = SpeechText.sentences(say(text), language = lang).joinToString(" ") { it.text }
        assertEquals("I över tio år, två gånger.", s("I över 10 år, 2 gånger."))
        assertEquals("Tolv personer kom.", s("12 personer kom."))
        assertEquals("Det kostar 10 kr, 5 % mer, kl. 10 på sidan 3.", s("Det kostar 10 kr, 5 % mer, kl. 10 på sidan 3."))
        assertEquals("Det var 1 och 13 och 2024.", s("Det var 1 och 13 och 2024."))
        // other languages keep the recognizer's digits
        assertEquals("For 10 years.", s("For 10 years.", "en"))
    }

    /** 2.1: sentences as written Swedish has them – capitals after a sentence end, a small word's capital inside one goes, full stops where the speech ends. */
    @Test fun sentenceEndsAndCapitals() {
        fun s(vararg w: Pair<Double, String>) = SpeechText.sentences(w.map { (t, x) -> SpeechLine(t, t + 0.3, x) }).joinToString(" ") { it.text }
        // a word after a full stop gets its capital; the first word too
        assertEquals("Hej. Hur mår du?", s(0.0 to "hej.", 0.4 to "hur", 0.8 to "mår", 1.2 to "du?"))
        // a piece of the recognizer began with a capital in the middle of the sentence: "Innan" becomes "innan"
        assertEquals("Grottan innan regnet.", s(0.0 to "Grottan", 1.4 to "Innan", 1.8 to "regnet."))
        // the speech ends: a full stop
        assertEquals("Vi ses i morgon.", s(0.0 to "Vi", 0.4 to "ses", 0.8 to "i", 1.2 to "morgon"))
        // a pause of 2 s ends the sentence; one of 1.2 s too when the next word begins one ("Anna")
        assertEquals("Nu går vi. Sen.", s(0.0 to "Nu", 0.4 to "går", 0.8 to "vi", 3.2 to "sen"))
        assertEquals("Nu går vi. Anna kommer.", s(0.0 to "Nu", 0.4 to "går", 0.8 to "vi", 2.4 to "Anna", 2.8 to "kommer."))
        // a short pause before a name doesn't
        assertEquals("Vi träffade Anna i går.", s(0.0 to "Vi", 0.4 to "träffade", 0.9 to "Anna", 1.3 to "i", 1.7 to "går."))
        // an abbreviation's full stop doesn't end the sentence; "..." is written "…"
        assertEquals("Frukt, t.ex. äpplen och…", s(0.0 to "Frukt,", 0.4 to "t.ex.", 0.8 to "äpplen", 1.2 to "och..."))
        // a join between two clips' sound ends a sentence when the next word begins with a capital
        val j = SpeechText.sentences(listOf(SpeechLine(0.0, 0.3, "Det"), SpeechLine(0.4, 0.7, "var"), SpeechLine(0.8, 1.1, "allt"),
            SpeechLine(1.2, 1.5, "Nästa"), SpeechLine(1.6, 1.9, "del.")), joins = listOf(1.15)).joinToString(" ") { it.text }
        assertEquals("Det var allt. Nästa del.", j)
        // the recognizer's comma where the speaker stopped, before "men": a new sentence (not before "som", not after a short pause)
        assertEquals("Det var värre. Men nu är det sommar.", s(0.0 to "Det", 0.4 to "var", 0.8 to "värre,", 2.4 to "men", 2.8 to "nu", 3.2 to "är", 3.6 to "det", 4.0 to "sommar."))
        assertEquals("Det var värre, men nu.", s(0.0 to "Det", 0.4 to "var", 0.8 to "värre,", 1.6 to "men", 2.0 to "nu."))
        assertEquals("Anna, som kom.", s(0.0 to "Anna,", 1.8 to "som", 2.2 to "kom."))
        // a short reply before a pause is a sentence of its own
        assertEquals("Ja. Absolut.", s(0.0 to "Ja,", 1.2 to "absolut."))
        assertEquals("Ja, absolut.", s(0.0 to "Ja,", 0.5 to "absolut."))
        // acronyms and English "I" keep their capitals
        assertEquals("Vi gick till SVT och I said yes.", s(0.0 to "Vi", 0.4 to "gick", 0.8 to "till", 1.2 to "SVT", 1.6 to "och", 2.0 to "I", 2.4 to "said", 2.8 to "yes."))
    }
}
