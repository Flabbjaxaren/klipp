package se.gendut.klipp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.Download
import se.gendut.klipp.engine.NativeHandle
import se.gendut.klipp.engine.SpeechAudio
import se.gendut.klipp.engine.SpeechChoice
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechText
import se.gendut.klipp.engine.WordAligner
import se.gendut.klipp.engine.speechCoverageJson
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** The edges of what turns sound and Whisper's answer into words, captions and files. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv")
class K90SpeechEdgesTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()

    /** [seconds] of faint noise with a clear tone in each of [tones]. */
    private fun sound(seconds: Double, vararg tones: Pair<Double, Double>): FloatArray {
        val r = Random(7)
        return FloatArray((seconds * SpeechAudio.RATE).toInt()) { i ->
            val t = i / SpeechAudio.RATE.toDouble()
            val on = tones.any { t >= it.first && t < it.second }
            (r.nextFloat() - 0.5f) * 0.002f + if (on) (0.3 * sin(2 * PI * 500 * t)).toFloat() else 0f
        }
    }

    private fun words(vararg w: Triple<Double, Double, String>) = w.map { SpeechLine(it.first, it.second, it.third) }
    /** Words half a second each, end to end. */
    private fun spoken(text: String) = text.split(" ").mapIndexed { i, s -> SpeechLine(i * 0.5, (i + 1) * 0.5, s) }

    // ---- word edges

    @Test fun edgesInASoundWithoutSamplesStay() {
        val given = listOf(null, 0.1 to 0.2)
        assertEquals(given, WordAligner.Level(FloatArray(0)).refine(given))
        // (shorter than one long window)
        assertEquals(listOf(null), WordAligner.Level(FloatArray(400)).refine(listOf(null)))
    }

    @Test fun aWordWithoutLengthIsLeftAsItIsAndDoesNotStopTheOthers() {
        val r = WordAligner.Level(sound(2.0, 0.4 to 0.6, 1.4 to 1.6)).refine(listOf(0.45 to 0.55, 1.0 to 1.0, null, 1.45 to 1.55))
        assertEquals(1.0 to 1.0, r[1])
        assertNull(r[2])
        assertEquals(0.4, r[0]!!.first, 0.03)
        assertEquals(0.6, r[0]!!.second, 0.03)
        assertEquals(1.4, r[3]!!.first, 0.03)
        assertEquals(1.6, r[3]!!.second, 0.03)
    }

    @Test fun wordsAtTheSoundsStartAndEndStayInsideIt() {
        val r = WordAligner.Level(sound(1.0, 0.0 to 0.3, 0.7 to 1.0)).refine(listOf(0.0 to 0.25, 0.75 to 1.5))
        assertEquals(0.0, r[0]!!.first, 0.0)
        assertEquals(0.3, r[0]!!.second, 0.03)
        assertEquals(0.7, r[1]!!.first, 0.03)
        assertEquals("not past the last sample", 1.0, r[1]!!.second, 1e-9)
    }

    // ---- downloads

    @Test fun aFileOfAnotherLengthIsReplacedByTheWholePart() {
        val out = File(ctx.cacheDir, "k90-model.bin").apply { writeText("old") }
        val part = File(out.path + ".part").apply { writeText("the right one") }
        val sha = MessageDigest.getInstance("SHA-256").digest(part.readBytes()).joinToString("") { "%02X".format(it) }
        val told = ArrayList<Long>()
        val d = Download("https://example.invalid/x", sha, part.length(), out) { error("asked the server") }
        runBlocking { d.run { told += it } }
        assertEquals("the right one", out.readText())
        assertFalse(part.exists())
        // whole now: neither checked nor asked for again
        runBlocking { d.run { told += it } }
        assertEquals(listOf(13L, 13L), told)
        // a part longer than the file is no start of it: begun again from the server
        out.delete()
        part.writeText("the right one and more")
        assertEquals("asked the server", assertThrows(IllegalStateException::class.java) { runBlocking { d.run {} } }.message)
        assertFalse(part.exists())
    }

    // ---- Whisper's answer as text

    @Test fun linesThatSayNothingOrFlashByAreDropped() {
        val json = speechCoverageJson(Triple(0, 900, "  "), Triple(0, 900, "…"), Triple(0, 900, "www.exempel.se"), Triple(1000, 1020, "kort"),
            Triple(1000, 2000, " Hej \n  på dig "))
        val line = SpeechText.parse(json, 10.0) { it * 2 }.single()
        assertEquals(SpeechLine(22.0, 24.0, "Hej på dig"), line)
        assertTrue(SpeechText.parse("[]", 0.0) { it }.isEmpty())
    }

    @Test fun aMarkBeforeAnyWordIsDroppedAndAWordNeverEndsBeforeItStarts() {
        val w = SpeechText.words(speechCoverageJson(Triple(0, 100, "–"), Triple(500, 300, "Hej"), Triple(600, 700, ""), Triple(700, 800, "textning.nu")), 5.0)
        assertEquals(listOf(SpeechLine(5.5, 5.5, "Hej")), w)
    }

    @Test fun onlyFillersAndSlipsAreLeftOut() {
        fun said(vararg w: Triple<Double, Double, String>) = SpeechText.clean(words(*w)).map { it.text }
        // a small letter hands on no capital; a sentence's own does
        assertEquals(listOf("vi", "går"), said(Triple(0.0, 0.2, "eh"), Triple(0.3, 0.5, "vi"), Triple(0.5, 0.8, "går")))
        assertEquals(listOf("Vi"), said(Triple(0.0, 0.2, "Um,"), Triple(0.3, 0.5, "vi")))
        // in the middle of a sentence the filler's capital says nothing
        assertEquals(listOf("sen", "vi"), said(Triple(0.0, 0.2, "sen"), Triple(0.2, 0.3, "Eh"), Triple(0.3, 0.5, "vi")))
        // the full stop goes to the word before, unless it has one or there is none
        assertEquals(listOf("slut."), said(Triple(0.0, 0.2, "slut,"), Triple(0.3, 0.5, "hmm.")))
        assertEquals(listOf("slut!"), said(Triple(0.0, 0.2, "slut!"), Triple(0.3, 0.5, "hmm.")))
        assertTrue(said(Triple(0.0, 0.2, "hmm.")).isEmpty())
        // said twice in a row is a slip; after a pause, a new sentence, or as a number it is meant
        assertEquals(listOf("Ja,"), said(Triple(0.0, 0.2, "Ja"), Triple(0.3, 0.5, "ja,")))
        assertEquals(listOf("ja", "ja"), said(Triple(0.0, 0.2, "ja"), Triple(1.0, 1.2, "ja")))
        assertEquals(listOf("Ja.", "Ja"), said(Triple(0.0, 0.2, "Ja."), Triple(0.3, 0.5, "Ja")))
        assertEquals(listOf("5", "5"), said(Triple(0.0, 0.2, "5"), Triple(0.3, 0.5, "5")))
    }

    @Test fun aLongSentenceIsNotDividedInsideWhatBelongsTogether() {
        fun lines(text: String, max: Int) = SpeechText.group(spoken(text), maxChars = max).map { it.text }
        assertEquals("a number and what it counts", listOf("Vi såg", "12 bilar"), lines("Vi såg 12 bilar", 12))
        assertEquals("a name", listOf("Där kom", "Anna Berg"), lines("Där kom Anna Berg", 12))
        val no = lines("Pappa sover inte länge", 16)
        assertTrue("$no", no.size == 2 && no.none { it.startsWith("inte") })
        assertEquals("nothing is lost", "Pappa sover inte länge", no.joinToString(" "))
        // a word longer than a line is a line of its own
        assertEquals(listOf("Midsommarstångsresning"), lines("Midsommarstångsresning", 10))
        assertTrue(SpeechText.group(emptyList()).isEmpty())
    }

    // ---- decoded sound

    @Test fun aBlockOutsideThePieceAddsNothing() {
        fun placed(byTime: Boolean): List<Float> {
            val out = ArrayList<Float>()
            val p = SpeechAudio.TimePlacer(1.0, 2.0, byTime)
            p.block(0.5, 10, FloatArray(3) { 9f }) { out += it }
            p.block(2.0, 10, FloatArray(3) { 9f }) { out += it }
            assertTrue(out.isEmpty())
            // starts half a second in and goes on past the end
            p.block(1.5, 10, FloatArray(8) { 1f }) { out += it }
            return out
        }
        assertEquals("silence until it starts", List(5) { 0f } + List(5) { 1f }, placed(byTime = true))
        assertEquals("by its count: straight on", List(5) { 1f }, placed(byTime = false))
    }

    @Test fun theSampleListGrowsAndKeepsItsOrder() {
        val b = SpeechAudio.FloatArrayBuilder(0)
        for (i in 0 until 3000) b.add(i.toFloat())
        assertEquals(3000, b.size)
        assertArrayEquals(FloatArray(3000) { it.toFloat() }, b.toArray(), 0f)
    }

    // ---- choices

    @Test fun captionsFitTheWidthTheirStyleLeavesThem() {
        assertNull(AutoCaptions.captionFits(CaptionStyle(), 0, 1080))
        assertNull(AutoCaptions.captionFits(CaptionStyle(), 1920, 0))
        val line = "En rad med ungefär trettio tecken"
        val wide = AutoCaptions.captionFits(CaptionStyle(), 1920, 1080)!!
        val narrow = AutoCaptions.captionFits(CaptionStyle(wrapWidth = 0.2f), 1920, 1080)!!
        assertTrue(wide(line))
        assertFalse(wide("$line $line $line"))
        assertTrue(narrow("Hej"))
        assertFalse(narrow(line))
        assertTrue("each line of its own", wide("$line\n$line"))
        assertTrue("nothing to draw", narrow(""))
    }

    @Test fun thePhonesLanguageIsOfferedWhenWhisperKnowsIt() {
        val before = Locale.getDefault()
        try {
            for ((phone, offered) in listOf("nn" to "no", "nb" to "no", "sv" to "sv", "is" to "auto")) {
                Locale.setDefault(Locale(phone))
                assertEquals(phone, offered, SpeechChoice.defaultLanguage())
            }
        } finally { Locale.setDefault(before) }
    }

    @Test fun aNativeHandleIsFreedOnceAndOnlyWhenThereIsOne() {
        val freed = ArrayList<Long>()
        assertEquals("the work is told of a failed load", 0L, runBlocking { NativeHandle.use({ 0L }, { freed += it }) { it } })
        assertTrue(freed.isEmpty())
        assertThrows(IllegalStateException::class.java) { runBlocking { NativeHandle.use({ 5L }, { freed += it }) { error("work") } } }
        assertEquals(listOf(5L), freed)
        assertThrows(IllegalStateException::class.java) { runBlocking { NativeHandle.use({ error("load") }, { freed += it }) { } } }
        assertEquals(listOf(5L), freed)
    }
}
