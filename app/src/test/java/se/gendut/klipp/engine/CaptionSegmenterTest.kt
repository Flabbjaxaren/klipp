package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Words → captions: where they divide, that no word is lost, and when they are on screen. */
class CaptionSegmenterTest {
    /** [text] spoken from [t0]; [k]: how slowly. */
    private fun say(text: String, t0: Double = 0.0, k: Double = 1.0): List<SpeechLine> {
        var t = t0
        return text.split(" ").map { x -> val d = k * (0.05 * x.length + 0.08); SpeechLine(t, t + d, x).also { t += d + 0.03 * k } }
    }

    private fun run(words: List<SpeechLine>, p: CaptionProfile = CaptionProfile.TV, language: String = "sv", fps: Double = 25.0, duration: Double = 0.0,
                    cuts: List<Double> = emptyList(), uncertain: List<Double> = emptyList(), fits: ((String) -> Boolean)? = null) =
        CaptionSegmenter.generate(words, p, language, fps, duration, cuts, uncertain, fits)

    private fun flat(lines: List<SpeechLine>) = lines.joinToString(" ") { it.text.replace('\n', ' ') }

    /** What always holds, whatever comes in. */
    private fun sound(words: List<SpeechLine>, r: CaptionReport, fps: Double, duration: Double) {
        assertEquals(words.flatMap { w -> w.text.split(Regex("\\s+")).filter { it.isNotEmpty() } }.joinToString(" "), flat(r.lines))
        val (n, d) = FrameTime.rate(fps)
        for (l in r.lines) {
            assertTrue("$l", l.end > l.start && l.start >= 0.0)
            assertTrue("$l", l.text.isNotBlank() && l.text.split('\n').none { it.isBlank() })
            if (duration > 0 && duration * n / d < 1.0) {
                assertEquals(0.0, l.start, 0.0)
                assertEquals(duration, l.end, 1e-9)
            } else for (t in listOf(l.start, l.end)) assertTrue("$l off the frames", abs(t * n / d - Math.round(t * n / d)) < 1e-4)
            if (duration > 0) assertTrue("$l after $duration", l.end <= duration + 1e-5)
        }
        assertTrue(r.lines.zipWithNext().all { (a, b) -> a.end <= b.start + 1e-9 })
        assertEquals(r.problems.map { it.start }, r.review)
        assertTrue(r.averageCps.isFinite())
    }

    @Test fun theLinesBreakWhereAReaderWould() {
        for (text in listOf(
            "Jag tycker att vi ska åka\ntill Stockholm i morgon.",
            "Vi har precis köpt\nen ny lägenhet i Göteborg.",
            "Jag vet inte om jag kommer\natt kunna göra det i morgon.",
        )) {
            val r = run(say(text.replace('\n', ' '), 1.0))
            assertEquals(listOf(text), r.lines.map { it.text })
            // the language not told: heard from the words
            assertEquals(listOf(text), run(say(text.replace('\n', ' '), 1.0), language = "auto").lines.map { it.text })
        }
    }

    @Test fun aShortCaptionStaysOnOneLine() {
        assertEquals(listOf("Vi åkte till Sicilien i somras."), run(say("Vi åkte till Sicilien i somras.")).lines.map { it.text })
    }

    @Test fun wordsThatBelongTogether() {
        fun cost(text: String, after: Int, language: String = "sv") = CaptionBreaks(text.split(" "), language).cost[after]
        fun tied(text: String, after: Int, language: String = "sv") = assertTrue("$text / $after", cost(text, after, language) >= CaptionBreaks.TIED)
        tied("igår kom Anna Berg hem", 2)          // a name
        tied("den 3 mars åkte vi", 1)              // a date
        tied("det kostar 300 kronor nu", 2)        // an amount and its unit
        tied("det kostar tio miljoner kronor", 2)
        tied("vi såg en bil", 2)                   // article and noun
        tied("en ny lägenhet", 1)                  // adjective and noun
        tied("vi har redan ätit", 1)               // auxiliary and verb
        tied("vi har redan ätit", 2)
        tied("vi bor i Lund", 2)                   // preposition
        tied("han kommer inte hem", 1)             // negation
        tied("vi ses i morgon bitti", 2)           // a set phrase
        tied("we live in a house", 2, "en")
        tied("we have just eaten", 2, "en")
        assertTrue(cost("vi åt, sedan gick vi", 1) < 5.0)
        assertTrue(cost("vi åkte hem och åt", 2) < cost("vi åkte hem genast ändå", 2))
        assertEquals(0.0, cost("Det var kul. Sedan gick vi", 2), 0.0)
        // a full stop that ends no sentence
        assertTrue(cost("vi tar t.ex. bilen dit", 2) > 0.0)
        assertTrue(cost("den 3. mars", 1) > 0.0)
    }

    @Test fun aLongInterviewIsDividedWithinTheProfile() {
        val words = say("När vi kom fram till byn vid havet, så gick vi direkt ner till stranden och badade hela dagen. " +
            "Det var första gången som jag såg havet, och jag kommer aldrig att glömma den känslan. " +
            "Min mormor hade bott där i hela sitt liv, men hon berättade nästan ingenting om det för oss.", 2.0, 1.25)
        for (p in listOf(CaptionProfile.TV, CaptionProfile.SOCIAL, CaptionProfile.VERBATIM)) {
            val r = run(words, p, duration = 60.0)
            sound(words, r, 25.0, 60.0)
            assertTrue(r.lines.size > 2)
            for (l in r.lines) {
                val rows = l.text.split('\n')
                assertTrue("$l", rows.size <= p.maxLines && rows.all { it.length <= p.maxChars })
                assertTrue("$l", l.end - l.start <= p.maxSeconds + 1e-6)
            }
            for (x in r.problems) assertTrue("$x", CaptionIssue.LONG_LINE !in x.issues && CaptionIssue.OVERLAP !in x.issues && CaptionIssue.TOO_LONG !in x.issues)
        }
        val tv = run(words, duration = 60.0)
        assertTrue(tv.lines.joinToString("|") { it.text }, tv.problems.none { CaptionIssue.BAD_BREAK in it.issues })
    }

    @Test fun nothingIsHeldOverALongPause() {
        val words = say("Vi går nu.", 1.0) + say("Kom hit.", 5.0)
        val r = run(words)
        assertEquals(listOf("Vi går nu.", "Kom hit."), r.lines.map { it.text })
        assertTrue(r.lines[0].end < 4.0)
    }

    @Test fun aShortAnswerIsHeldLongEnough() {
        val r = run(listOf(SpeechLine(2.0, 2.2, "Ja.")), duration = 10.0)
        assertEquals(2.0, r.lines[0].start, 1e-9)
        assertEquals(3.0, r.lines[0].end, 1e-9)
        assertTrue(r.problems.isEmpty())
        // at the project's end it begins earlier instead, as far as it takes
        val e = run(listOf(SpeechLine(9.9, 10.0, "Ja.")), duration = 10.0)
        assertEquals(10.0, e.lines[0].end, 1e-9)
        assertTrue(e.lines[0].start < 9.9)
    }

    @Test fun everyRateKeepsToItsFrames() {
        val words = say("Det här är en ganska lång mening som måste delas upp i flera delar, och sedan fortsätter den en stund till.", 0.013) +
            say("Efter pausen kommer en mening till.", 12.3456)
        for (fps in listOf(1.0, 12.5, 23.976, 24000.0 / 1001, 24.0, 25.0, 29.97, 30.0, 47.952, 50.0, 59.94, 60000.0 / 1001, 60.0, 119.88, 120.0)) {
            for (duration in listOf(15.0, 14.337)) sound(words, run(words, fps = fps, duration = duration), fps, duration)
        }
        for (fps in listOf(0.0, -5.0, Double.NaN, Double.POSITIVE_INFINITY)) sound(words, run(words, fps = fps, duration = 15.0), fps, 15.0)
    }

    @Test fun captionsFollowEachOtherAtTheGapOrClearlyApart() {
        val words = say("Det här är en ganska lång mening som måste delas upp i flera delar, och sedan fortsätter den en stund till innan den tar slut.", 1.0, 1.3)
        for (fps in listOf(23.976, 25.0, 29.97, 59.94)) {
            val r = run(words, fps = fps, duration = 40.0)
            assertTrue(r.lines.size > 1)
            for ((a, b) in r.lines.zipWithNext()) {
                val frames = Math.round((b.start - a.end) * fps)
                assertTrue("$fps: $frames", frames == 2L || frames > 0.4 * fps - 1)
            }
        }
    }

    @Test fun anEdgeNearACutIsMovedToIt() {
        val words = say("Vi går nu.", 5.1)
        assertEquals(5.0, run(words, duration = 20.0, cuts = listOf(5.0)).lines[0].start, 1e-9)
        assertEquals(5.2, run(words, duration = 20.0, cuts = listOf(5.2)).lines[0].start, 1e-9)
        // too far off, or not asked for
        val own = run(words, duration = 20.0).lines[0].start
        assertEquals(own, run(words, duration = 20.0, cuts = listOf(4.5)).lines[0].start, 1e-9)
        assertEquals(own, run(words, CaptionProfile.TV.copy(snap = false), duration = 20.0, cuts = listOf(5.0)).lines[0].start, 1e-9)
        // an end near a cut: off the profile's gap before it
        val end = run(words, duration = 20.0).lines[0].end
        val cut = end + 0.12
        assertEquals(cut - 0.08, run(words, duration = 20.0, cuts = listOf(cut)).lines[0].end, 1e-6)
    }

    @Test fun strangeTimesLoseNoWords() {
        val text = "Det här är många ord som alla sägs samtidigt, och ingen av dem får försvinna eller byta plats med någon annan."
        val all = text.split(" ")
        val same = all.map { SpeechLine(5.0, 5.0, it) }
        val broken = all.mapIndexed { i, w -> when (i % 4) {
            0 -> SpeechLine(Double.NaN, Double.NaN, w)
            1 -> SpeechLine(Double.POSITIVE_INFINITY, 3.0, w)
            2 -> SpeechLine(4.0, 2.0, w)
            else -> SpeechLine(4.0, Double.NaN, w)
        } }
        val late = all.mapIndexed { i, w -> SpeechLine(100.0 + i, 101.0 + i, w) }
        val before = all.map { SpeechLine(-3.0, -2.0, it) }
        for (duration in listOf(0.0, 0.01, 0.04, 0.2, 1.0, 6.0, 60.0)) for (words in listOf(same, late, before)) sound(words, run(words, duration = duration), 25.0, duration)
        for (duration in listOf(0.2, 60.0)) assertEquals(all, flat(run(broken, duration = duration).lines).split(" "))
        for (duration in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0)) sound(same, run(same, duration = duration), 25.0, 0.0)
        // spread out to be readable, and said to be unsure
        val r = run(same, duration = 60.0)
        assertTrue(r.problems.any { CaptionIssue.UNSURE_SYNC in it.issues })
    }

    @Test fun wordsALittleOutOfOrderKeepTheirOrder() {
        val words = listOf(SpeechLine(1.0, 1.3, "Vi"), SpeechLine(1.5, 1.7, "går"), SpeechLine(1.4, 1.6, "hem"), SpeechLine(1.8, 2.1, "nu."))
        assertEquals("Vi går hem nu.", flat(run(words).lines))
        // Even a large jump within the input cannot move words ahead of earlier ones.
        assertEquals("Vi går hem nu. Hej där.", flat(run(words.map { it.copy(start = it.start + 9, end = it.end + 9) } + say("Hej där.", 2.0)).lines))
    }

    @Test fun shorterThanOneFrame() {
        val line = run(say("Ja.", 0.0), duration = 0.01).lines.single()
        assertEquals(0.01, line.end, 1e-8)
    }

    @Test fun emptyAndOversizedWords() {
        assertTrue(run(emptyList()).lines.isEmpty())
        assertTrue(run(listOf(SpeechLine(1.0, 2.0, "  "))).lines.isEmpty())
        val long = "x".repeat(90)
        val r = run(listOf(SpeechLine(1.0, 1.5, "Se"), SpeechLine(1.6, 4.0, long), SpeechLine(4.1, 4.4, "där.")), duration = 20.0)
        assertEquals("Se $long där.", flat(r.lines))
        assertTrue(r.problems.any { CaptionIssue.LONG_LINE in it.issues })
        // several words in one
        assertEquals("ett två tre", flat(run(listOf(SpeechLine(1.0, 2.0, " ett  två\ntre "))).lines))
    }

    @Test fun oddProfilesStillWork() {
        val words = say("En mening som ska delas upp, vad profilen än säger om saken.", 1.0)
        for (p in listOf(CaptionProfile(0, 0, 0.0, 0.0, 0.0, 0.0, 0), CaptionProfile(20, 3), CaptionProfile(minSeconds = 9.0, maxSeconds = 1.0),
            CaptionProfile(targetCps = Double.NaN, maxCps = 1.0, extension = -1.0, snapSeconds = Double.NaN))) sound(words, run(words, p, duration = 30.0), 25.0, 30.0)
        val three = run(words, CaptionProfile(20, 3), duration = 30.0)
        assertTrue(three.lines.all { l -> l.text.split('\n').let { it.size <= 3 && it.all { x -> x.length <= 20 } } })
    }

    @Test fun nothingIsAddedToTheText() {
        val words = say("Ja, det är så – tror jag … men vi får se.", 1.0)
        val r = run(words)
        assertEquals(words.joinToString(" ") { it.text }, flat(r.lines))
    }

    @Test fun otherLanguagesDivideByPunctuationAndLength() {
        val texts = mapOf(
            "de" to "Wir sind gestern mit dem Zug nach Hamburg gefahren, weil das Wetter dort viel besser war als hier.",
            "fr" to "Nous avons pris le train pour Lyon hier matin, parce que la voiture était encore au garage.",
            "en" to "We took the train to the coast yesterday, because the car was still being repaired by my brother.",
            "ru" to "Вчера мы поехали на поезде к морю, потому что машина всё ещё была в ремонте.",
            "ar" to "ذهبنا أمس بالقطار إلى البحر، لأن السيارة كانت لا تزال قيد الإصلاح في المدينة.",
            "xx" to "lorem ipsum dolor sit amet consectetur adipiscing elit sed do eiusmod tempor incididunt ut labore",
        )
        for ((language, text) in texts) {
            val words = say(text, 1.0, 1.3)
            val r = run(words, language = language, duration = 30.0)
            sound(words, r, 25.0, 30.0)
            assertTrue(language, r.lines.all { l -> l.text.split('\n').all { it.length <= 37 } })
            assertTrue(language, r.problems.none { CaptionIssue.SUSPECT_TEXT in it.issues })
        }
        // characters outside the basic plane count once
        assertEquals(2, CaptionSegmenter.shown("😀a"))
        assertEquals(3, CaptionSegmenter.shown("<i>Hej</i>"))
    }

    @Test fun theReadingSpeedCountsSpacesNotLineBreaks() {
        val r = run(say("Jag tycker att vi ska åka till Stockholm i morgon.", 1.0))
        val l = r.lines.single()
        assertTrue('\n' in l.text)
        assertEquals(50, CaptionSegmenter.shown(l.text))
        assertEquals(50 / (l.end - l.start), r.averageCps, 1e-9)
    }

    @Test fun theCheckFindsWhatIsWrong() {
        fun issues(r: CaptionReport) = r.problems.flatMap { it.issues }.toSet()
        // speech too fast to read
        assertTrue(CaptionIssue.TOO_FAST in issues(run(say("Det här säger någon alldeles för fort för att man ska hinna läsa det som sägs.", 1.0, 0.4), duration = 4.0)))
        // unsure word times: only the caption they are in
        val two = say("Vi går nu.", 1.0) + say("Kom hit.", 5.0)
        assertEquals(listOf(1), run(two, uncertain = listOf(5.1, Double.NaN)).problems.map { it.index })
        assertTrue(run(two).problems.isEmpty())
        // the same thing over and over
        assertTrue(CaptionIssue.SUSPECT_TEXT in issues(run(say("tack tack tack tack tack", 1.0))))
        assertFalse(CaptionIssue.SUSPECT_TEXT in issues(run(say("Nej, nej, det går inte.", 1.0))))
        assertTrue(CaptionIssue.SUSPECT_TEXT in issues(run(say("Undertexter från någon", 1.0))))
    }

    @Test fun aCaptionTooWideForThePictureIsBrokenOtherwise() {
        val words = say("Vi åkte till Sicilien i somras med hela familjen.", 1.0)
        val narrow = run(words, fits = { t -> t.split('\n').all { it.length <= 20 } })
        assertTrue(narrow.lines.all { l -> l.text.split('\n').all { it.length <= 20 } })
        assertEquals(words.joinToString(" ") { it.text }, flat(narrow.lines))
        assertTrue(narrow.problems.none { CaptionIssue.OUTSIDE_PICTURE in it.issues })
        // nothing fits: the words are there all the same, and it is said
        val none = run(words, fits = { false })
        assertEquals(words.joinToString(" ") { it.text }, flat(none.lines))
        assertEquals(none.lines.size, none.problems.count { CaptionIssue.OUTSIDE_PICTURE in it.issues })
    }

    @Test fun hoursOfSpeechWithoutAPause() {
        val one = "Det var första gången som jag såg havet och jag kommer aldrig att glömma den känslan men sedan åkte vi hem igen "
        val words = say(one.repeat(1000).trim(), 0.0, 1.1)
        val seen = ArrayList<Float>()
        val t0 = System.nanoTime()
        val end = words.last().end + 5
        val r = CaptionSegmenter.generate(words, CaptionProfile.TV, "sv", 29.97, end, cuts = List(5000) { it * 1.7 }) { seen += it }
        val took = (System.nanoTime() - t0) / 1e9
        assertTrue("$took s for ${words.size} words", took < 10.0)
        assertEquals(words.size, r.lines.sumOf { l -> l.text.split(' ', '\n').size })
        assertTrue(r.lines.zipWithNext().all { (a, b) -> a.end <= b.start + 1e-9 })
        assertEquals(0f, seen.first(), 0f); assertEquals(1f, seen.last(), 0f)
        assertTrue(seen.zipWithNext().all { (a, b) -> a <= b })
    }

    @Test(expected = InterruptedException::class) fun theWorkEndsWhenProgressThrows() {
        CaptionSegmenter.generate(say("Vi går nu."), CaptionProfile.TV, "sv", 25.0, 10.0) { throw InterruptedException() }
    }

    private fun br(text: String, language: String = "sv") = CaptionBreaks(text.split(" "), language)
    private fun assertTied(b: CaptionBreaks, i: Int) = assertTrue("index $i: ${b.cost[i]}", b.cost[i] >= CaptionBreaks.TIED)

    @Test fun initialsStayWithTheName() {
        val b = br("Vi läste J. R. R. Tolkien igår")
        for (i in 2..4) {
            assertFalse(b.sentence[i])
            assertTied(b, i)
        }
    }

    @Test fun swedishTitlesAndParticles() {
        val name = br("Carl von Linné reste")
        assertTied(name, 0)
        assertTied(name, 1)
        val title = br("då talade statsminister Olof Palme länge")
        assertTied(title, 2)
        assertTied(title, 3)
        assertTrue(title.cost[4] < title.cost[3])
    }

    @Test fun abbreviationsDoNotEndSentences() {
        for (abbr in listOf("t.ex.", "bl.a.", "p.g.a.", "dr.")) {
            assertFalse(abbr, br("Vi mötte $abbr Berg").sentence[2])
        }
        assertTied(br("Vi mötte dr. Berg"), 2)
    }

    @Test fun closingAbbreviationsDependOnWhatFollows() {
        assertTrue(br("Vi köpte mjölk osv. Sedan gick vi").sentence[3])
        assertFalse(br("Vi köpte mjölk osv. och gick").sentence[3])
        assertTrue(br("Det kostade 50 kr. Sedan gick vi").sentence[3])
        assertFalse(br("Det kostade 50 kr. styck då").sentence[3])
    }

    @Test fun timesAndAmountsStayTogether() {
        val time = br("tåget går kl. 14.30 från Lund")
        assertFalse(time.sentence[2])
        assertTied(time, 2)
        assertTrue(time.cost[3] < time.cost[2])
        val amount = br("vi betalade 3 500 kronor")
        assertTied(amount, 2)
        assertTied(amount, 3)
        assertTied(br("det tog 25 minuter"), 2)
    }

    @Test fun datesAndYears() {
        val date = br("på tisdag den 5 maj kom de")
        for (i in 1..3) assertTied(date, i)
        assertTied(br("den 3 mars 2026 flyttade vi"), 2)
        val year = br("år 1995 började allt")
        assertTied(year, 0)
        assertTrue(year.cost[1] < CaptionBreaks.TIED)
    }

    @Test fun divideBeforeSubordinateClause() {
        val b = br("Jag stannade hemma eftersom det regnade")
        assertTrue(b.cost[2] < b.cost[1])
        assertTrue(b.cost[2] < b.cost[3])
        assertTied(b, 3)
        val comma = br("Jag stannade hemma, eftersom det regnade")
        assertTrue(comma.cost[2] < b.cost[2])
    }

    @Test fun questionMarkEndsEvenBeforeLowerCase() {
        val b = br("Kommer du? ja det gör jag")
        assertTrue(b.sentence[1])
        assertEquals(0.0, b.cost[1], 0.0)
        assertFalse(b.sentence[0])
    }

    @Test fun ellipsisDependsOnWhatFollows() {
        for (dots in listOf("…", "...")) {
            assertFalse(br("Jag vet inte$dots kanske imorgon").sentence[2])
            assertTrue(br("Jag vet inte$dots Kanske imorgon").sentence[2])
        }
        val b = br("Jag vet inte… kanske imorgon")
        assertTrue(b.cost[2] > 0.0 && b.cost[2] < b.cost[1])
    }

    @Test fun closingQuotesDoNotHideSentenceEnd() {
        for (word in listOf("hit.”", "hit!\"", "hit?»", "hit.’)")) {
            val b = br("Han sa ”kom $word Sedan gick han")
            assertTrue(word, b.sentence[3])
            assertEquals(word, 0.0, b.cost[3], 0.0)
        }
    }

    @Test fun autoFindsSwedish() {
        val expected = br("vi såg en bil", "sv").cost[2]
        for (language in listOf("auto", "", "sv-SE")) {
            assertEquals(expected, br("vi såg en bil", language).cost[2], 0.0)
        }
        assertTrue(expected > br("vi såg en bil", "fi").cost[2])
    }

    @Test fun autoFindsEnglish() {
        val auto = br("we live in the house", "auto")
        assertTied(auto, 3)
        assertEquals(br("we live in the house", "en_US").cost[3], auto.cost[3], 0.0)
        assertTrue(auto.cost[3] > br("we live in the house", "fi").cost[3])
    }

    @Test fun autoNeedsAClearMajorityInMixedText() {
        val unclear = br("och men en the and hus", "auto")          // 3 mot 2
        assertEquals(br("och men en the and hus", "fi").cost[2], unclear.cost[2], 0.0)
        assertTrue(unclear.cost[2] < CaptionBreaks.TIED)
        assertTied(br("och men att en the and hus", "auto"), 3)     // 4 mot 2
    }

    @Test fun autoMinimumGrowsWithTextLength() {
        fun text(size: Int) = "en bil" + " xxxx".repeat(size - 2)
        assertTied(br(text(23), "auto"), 0)                         // ett småord räcker
        assertTrue(br(text(24), "auto").cost[0] < CaptionBreaks.TIED) // två krävs
    }

    @Test fun germanCapitalsAreNotNecessarilyNames() {
        val text = "wir sahen Haus Garten"
        for (language in listOf("de", "de-DE", "lb")) {
            assertTrue(br(text, language).cost[2] < CaptionBreaks.TIED)
        }
        assertTied(br(text, "fi"), 2)
    }

    @Test fun genericFallbackUsesShapeOfWords() {
        val b = br("talossa on iso sauna, noin 5 km täältä", "fi")
        assertTrue(b.cost[1] > b.cost[0])        // kort ord
        assertTrue(b.cost[3] < b.cost[0])        // komma
        assertTied(b, 5)                         // tal och enhet
    }

    @Test
    fun openersDoNotHideAbbreviationsOrInitials() {
        for ((language, plain, quoted) in listOf(
            Triple("sv", "Se t.ex. Anna", "Se (t.ex. Anna"),
            Triple("sv", "Se bl.a. Anna", "Se \"bl.a. Anna"),
            Triple("sv", "Hos A. Berg", "Hos \"A. Berg"),
            Triple("en", "See e.g. Anna", "See (e.g. Anna"),
            Triple("en", "Ask J. Smith", "Ask “J. Smith"),
        )) {
            val cost = br(quoted, language).cost[1]
            assertTrue(quoted, cost > 0.0)
            assertEquals(quoted, br(plain, language).cost[1], cost, 0.0)
        }
    }

    @Test
    fun bothEllipsesCostAsAPause() {
        for ((language, text) in listOf("sv" to "Jag tänkte@ kanske sen", "en" to "I thought@ maybe later", "de" to "Ich dachte@ vielleicht später")) {
            val comma = br(text.replace("@", ","), language).cost[1]
            assertEquals(comma, br(text.replace("@", "..."), language).cost[1], 0.0)
            assertEquals(comma, br(text.replace("@", "…"), language).cost[1], 0.0)
        }
    }

    @Test
    fun yearLikeAmountsStayWithTheirUnit() {
        for (n in listOf("1000", "1500", "2025", "2100")) {
            for (unit in listOf("kronor", "kg", "kr")) assertTied(br("Det var $n $unit totalt"), 2)
            for (unit in listOf("dollars", "kg")) assertTied(br("It was $n $unit total", "en"), 2)
        }
    }

    @Test
    fun realYearsStayFreeAndTimesAreNotYears() {
        assertTrue(br("År 1995 kom hon hem").cost[1] < CaptionBreaks.TIED)
        assertTrue(br("In 1995 she came home", "en").cost[1] < CaptionBreaks.TIED)
        assertTrue(br("Under (1995) började allt").cost[1] < CaptionBreaks.TIED)
        assertTied(br("Klockan 14.30 svensk tid"), 1)
        assertTied(br("Klockan 14:30 svensk tid"), 1)
        assertTied(br("Vi sålde 1.500 biljetter"), 2)
    }

    @Test
    fun segmentationKeepsAmountAndUnitTogether() {
        for ((language, text) in listOf(
            "sv" to "Den gamla bilen som vi köpte i somras kostade faktiskt 1500 kronor mer än vad vi hade tänkt oss från början",
            "en" to "The old car that we bought last summer actually cost us 1500 dollars more than we had planned from the start",
        )) {
            val words = say(text)
            val r = run(words, language = language)
            sound(words, r, 25.0, 0.0)
            val unit = if (language == "sv") "kronor" else "dollars"
            assertTrue(flat(r.lines), r.lines.any { "1500 $unit" in it.text })
        }
    }
}
