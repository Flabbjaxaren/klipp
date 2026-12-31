package se.gendut.klipp.engine

/**
 * What it costs to divide a text between two of its [words] – at a line's end or a caption's. Swedish and English have
 * word lists; other languages go by punctuation, numbers, names and short words.
 */
internal class CaptionBreaks(private val words: List<String>, language: String) {
    private val bare = words.map { w -> w.filter { it.isLetterOrDigit() }.lowercase() }
    private val lex = lexicon(language)

    /** The sentence ends with word i. */
    val sentence = BooleanArray(words.size) { endsSentence(it) }

    /** The cost of dividing after word i: 0 at a sentence's end, [TIED] or more between words that belong together. */
    val cost = DoubleArray(words.size) { costAfter(it) }

    private fun lexicon(language: String): Lexicon {
        val code = language.trim().lowercase().substringBefore('-').substringBefore('_')
        LEXICONS[code]?.let { return it }
        if (code.isNotEmpty() && code != "auto") return if (code == "de" || code == "lb") GERMAN else GENERIC
        // not told: the language whose small words are found, when they clearly are
        val sv = bare.count { it in SWEDISH.function && it !in ENGLISH.function }
        val en = bare.count { it in ENGLISH.function && it !in SWEDISH.function }
        val enough = maxOf(1, words.size / 12)
        return when {
            sv >= enough && sv > en * 1.5 -> SWEDISH
            en >= enough && en > sv * 1.5 -> ENGLISH
            else -> GENERIC
        }
    }

    private fun endsSentence(i: Int): Boolean {
        val w = words[i].trimEnd(*CLOSERS)
        if (w.isEmpty() || w.last() !in ENDS) return false
        val next = words.getOrNull(i + 1)?.firstOrNull { it.isLetterOrDigit() } ?: return true
        if (w.last() == '…' || w.endsWith("..")) return !next.isLowerCase()
        if (w.last() != '.') return true
        val core = w.trimStart { !it.isLetterOrDigit() }
        val low = core.lowercase()
        if (low in lex.closing) return next.isUpperCase()
        if (low in lex.abbreviations) return false
        // "3. mars", "A. Berg"
        if (number(i) && next.isLowerCase()) return false
        if (core.length == 2 && core[0].isUpperCase() && next.isUpperCase()) return false
        return true
    }

    private fun number(i: Int) = bare[i].isNotEmpty() && bare[i].all { it.isDigit() }
    private fun year(i: Int): Boolean {
        // Removing punctuation inside the word would turn 14.30 into the year 1430.
        val t = words[i].trim { !it.isLetterOrDigit() }
        return t.length == 4 && t.toIntOrNull()?.let { it in 1000..2100 } == true
    }
    private fun capital(i: Int) = words[i].firstOrNull { it.isLetterOrDigit() }?.isUpperCase() == true

    private fun costAfter(i: Int): Double {
        if (i >= words.size - 1 || sentence[i]) return 0.0
        val w = words[i].trimEnd(*CLOSERS)
        val end = w.lastOrNull() ?: return OPEN
        if (end in CLAUSE || w.endsWith("..")) return AFTER_CLAUSE
        val a = bare[i]; val b = bare[i + 1]
        // a dash standing alone: after it, not before
        if (a.isEmpty()) return AFTER_CLAUSE
        if (b.isEmpty()) return TIED
        val opens = b in lex.prepositions || b in lex.conjunctions
        if (oneThing(i, a, b, opens)) return ONE_THING
        if (a in lex.prepositions || a in lex.conjunctions || a in lex.auxiliaries || a in lex.subjects && !opens) return FUNCTION
        if (a in lex.articles && !opens) return FUNCTION
        if (a in lex.negations && !opens) return TIED
        if (b in lex.clitics) return TIED
        // "har precis | köpt"
        if (a in lex.adverbs && i > 0 && bare[i - 1] in lex.auxiliaries && !opens) return TIED
        if (!opens && b !in lex.function && (a in lex.adjectives || lex.adjectiveEnds.any { a.length > it.length + 2 && a.endsWith(it) })) return TIED
        if (lex.shortWords && a.length <= 3 && !number(i) && !capital(i)) return SHORT_WORD
        return when {
            b in lex.conjunctions -> 6.0
            b in lex.articles || b in lex.numerals || number(i + 1) -> 7.0
            b in lex.prepositions -> 8.0
            else -> OPEN
        }
    }

    /** Names, dates, amounts and set phrases. */
    private fun oneThing(i: Int, a: String, b: String, opens: Boolean): Boolean {
        if ("$a $b" in lex.fixed) return true
        val bNumber = number(i + 1)
        if (number(i)) {
            if (b in lex.units || bNumber || b in lex.months || b in lex.numerals) return true
            if (!year(i) && !opens && b !in lex.auxiliaries) return true
        }
        if (a in lex.numerals && !opens && b !in lex.auxiliaries) return true
        if (bNumber && (a in lex.months || a in lex.weekdays || a in lex.numberLeads)) return true
        if (b in lex.numerals && a in lex.numberLeads) return true
        if (a in lex.weekdays && b in lex.articles) return true
        val bCapital = capital(i + 1)
        if (bCapital && (a in lex.titles || a in PARTICLES)) return true
        if (!lex.names || !capital(i)) return false
        return b in PARTICLES || bCapital && a !in lex.function && a !in lex.adverbs
    }

    private class Lexicon(
        articles: String = "", prepositions: String = "", conjunctions: String = "", auxiliaries: String = "", subjects: String = "",
        clitics: String = "", negations: String = "", adverbs: String = "", adjectives: String = "", adjectiveEnds: String = "",
        units: String = "", numerals: String = "", months: String = "", weekdays: String = "", numberLeads: String = "", titles: String = "",
        abbreviations: String = "", closing: String = "", fixed: String = "",
        /** Two words with capitals are a name (not where every noun has one). */
        val names: Boolean = true,
        /** No word lists: a short word is taken for an article or preposition. */
        val shortWords: Boolean = false,
    ) {
        val articles = set(articles); val prepositions = set(prepositions); val conjunctions = set(conjunctions)
        val auxiliaries = set(auxiliaries); val subjects = set(subjects); val clitics = set(clitics)
        val negations = set(negations); val adverbs = set(adverbs); val adjectives = set(adjectives)
        val adjectiveEnds = set(adjectiveEnds); val numerals = set(numerals); val months = set(months)
        val units = set(units)
        val weekdays = set(weekdays); val numberLeads = set(numberLeads); val titles = set(titles)
        val abbreviations = set(abbreviations); val closing = set(closing)
        val fixed = fixed.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        val function = this.articles + this.prepositions + this.conjunctions + this.auxiliaries + this.subjects

        private fun set(s: String): Set<String> = s.split(' ').filter { it.isNotEmpty() }.toHashSet()
    }

    companion object {
        /** From this cost on, the words belong together. */
        const val TIED = 35.0
        private const val FUNCTION = 40.0
        private const val ONE_THING = 60.0
        private const val AFTER_CLAUSE = 3.0
        private const val SHORT_WORD = 22.0
        private const val OPEN = 14.0

        private const val ENDS = ".?!…。！？؟।"
        private const val CLAUSE = ",;:…、，،؛–—"
        private val CLOSERS = charArrayOf('"', '”', '“', '»', '«', ')', ']', '\'', '’')
        private val PARTICLES = setOf("von", "van", "af")

        private val SWEDISH = Lexicon(
            articles = "en ett den det de denna denne detta dessa min mitt mina din ditt dina sin sitt sina vår vårt våra er ert era hans hennes dess deras " +
                "alla några någon något varje ingen inget inga vilken vilket vilka samma",
            prepositions = "på i av för till med om från under över vid hos mot utan genom efter före mellan bakom framför inom utanför enligt bland kring längs sedan trots åt ur",
            conjunctions = "och men eller att som så eftersom när medan fast där innan tills därför samt fastän ifall",
            auxiliaries = "har hade ha ska skall skulle kan kunde kunna vill ville vilja måste får fick få är var vara varit blir blev bli bör borde brukar brukade",
            subjects = "jag du han hon vi ni man",
            clitics = "inte aldrig ju väl nog också mig dig sig oss honom henne dem",
            negations = "inte aldrig ej icke",
            adverbs = "precis redan just inte aldrig alltid också bara nog ju väl verkligen alltså faktiskt nu snart nyligen ofta ännu kanske inte då idag igår",
            adjectives = "ny nytt nya stor stort stora större största liten litet lilla små mindre minsta gammal gammalt gamla god gott goda bra bättre bästa " +
                "lång långt långa hel helt hela egen eget egna annan annat andra första sista senaste nästa vacker vackert vackra fin fint fina " +
                "svår svårt svåra kort korta hög högt höga låg lågt låga ung unga mycket många flera flesta få svensk svenskt svenska",
            adjectiveEnds = "ig igt iga isk iskt iska",
            units = "kronor krona kr öre euro dollar kg kilo gram g ton km mil meter m cm mm liter procent",
            numerals = "två tre fyra fem sex sju åtta nio tio elva tolv tretton fjorton femton sexton sjutton arton nitton tjugo trettio fyrtio femtio sextio sjuttio " +
                "åttio nittio hundra tusen miljon miljoner miljard miljarder halv",
            months = "januari februari mars april maj juni juli augusti september oktober november december",
            weekdays = "måndag tisdag onsdag torsdag fredag lördag söndag måndagen tisdagen onsdagen torsdagen fredagen lördagen söndagen",
            numberLeads = "kl klockan nr nummer kapitel sida sidan år cirka ca ungefär omkring runt drygt knappt nästan paragraf",
            titles = "herr fru fröken doktor dr professor kung kungen drottning drottningen prins prinsessan statsminister statsministern minister ministern president presidenten",
            abbreviations = "t.ex. bl.a. dvs. d.v.s. kl. ca. nr. dr. prof. st. s.k. fr.o.m. t.o.m. p.g.a. resp. jfr. tel. sid. ev. inkl. exkl. f.d. o.d.",
            closing = "osv. o.s.v. etc. m.m. m.fl. mm. kr.",
            fixed = "i morgon, i dag, i går, i kväll, i natt, i morse, i år, i fjol, i övermorgon, till exempel, på grund, grund av, för att, så att, trots att, därför att, " +
                "genom att, utan att, efter att, även om, till och, och med, från och, över huvud, huvud taget, i alla, alla fall, i alla fall, bland annat, i stort, stort sett, " +
                "det vill, vill säga, en av, ett av, tycker om, tyckte om, håller med, höll med, ser ut, såg ut, kommer ihåg, kom ihåg, tar reda, reda på, " +
                "lika bra, så kallad, så kallade, så kallat, mer än, mindre än, i stället, till slut, ta hand, tar hand, hand om, med hjälp, hjälp av, i och, och för, för sig, " +
                "ha rätt, har rätt, på riktigt, om och, för länge, länge sedan, så småningom, var och, och en",
        )

        private val ENGLISH = Lexicon(
            articles = "the a an my your his her its our their this these those some any every each no",
            prepositions = "of to in on at with from for by about into over under between through after before during without against around",
            conjunctions = "and but or that because when while if so which who where although unless since as than",
            auxiliaries = "is are was were be been am have has had will would can could shall should may might must do does did gonna wanna " +
                "isnt arent wasnt werent havent hasnt hadnt wont wouldnt cant couldnt shouldnt dont doesnt didnt",
            subjects = "i you he she we they im youre hes shes were theyre ive youve weve theyve ill youll well theyll its",
            clitics = "not never me him us them too",
            negations = "not never",
            adverbs = "just already never always also only really actually now soon still not probably",
            adjectives = "new old big small little good better best great long short whole own other first last next same many few high low young",
            adjectiveEnds = "ful ous",
            units = "kronor kr euros euro dollars dollar pounds kg kilos grams g tons km miles meters metres m cm mm liters litres percent",
            numerals = "one two three four five six seven eight nine ten eleven twelve twenty thirty forty fifty sixty seventy eighty ninety hundred thousand million billion half",
            months = "january february march april may june july august september october november december",
            weekdays = "monday tuesday wednesday thursday friday saturday sunday",
            numberLeads = "number chapter page about around roughly almost nearly",
            titles = "mr mrs ms miss dr doctor professor king queen prince princess president minister sir",
            abbreviations = "mr. mrs. ms. dr. prof. st. e.g. i.e. vs. no. approx.",
            closing = "etc. a.m. p.m. inc. ltd. jr. sr.",
            fixed = "of course, for example, at least, at all, as well, such as, kind of, sort of, a lot, lot of, in order, order to, going to, have to, has to, had to, " +
                "want to, used to, next to, because of, instead of, out of, more than, less than, right now, each other, look at, looks like, ice cream",
        )

        private val GENERIC = Lexicon(shortWords = true)
        private val GERMAN = Lexicon(names = false, shortWords = true)
        private val LEXICONS = mapOf("sv" to SWEDISH, "en" to ENGLISH)
    }
}
