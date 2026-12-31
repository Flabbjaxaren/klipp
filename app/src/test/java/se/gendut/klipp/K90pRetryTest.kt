package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechRetry
import se.gendut.klipp.engine.SpeechRetry.Heard
import se.gendut.klipp.engine.SpeechRetry.Span
import se.gendut.klipp.engine.SpeechRetry.Window

class K90pRetryTest {
    private val ok = listOf(listOf("vi", "går"))
    private val none = emptyList<List<String>>()

    private fun line(s: Double, e: Double, t: String) = SpeechLine(s, e, t)
    private fun h(s: Double, e: Double, t: String, p: Double = 0.9) = Heard(s, e, t, p)
    private fun pair(s: Double) = listOf(h(s, s + 0.5, "vi"), h(s + 0.5, s + 1.0, "går"))
    private fun accept(heard: List<Heard>, words: List<SpeechLine> = emptyList()) =
        SpeechRetry.accept(heard, words, listOf(Span(0.0, 30.0)), Span(0.0, 30.0), 30.0)
    private fun texts(heard: List<Heard>, words: List<SpeechLine> = emptyList()) =
        accept(heard, words).map { p -> p.map { it.text } }
    private fun plan(vararg r: Span) = SpeechRetry.plan(emptyList(), r.toList(), 30.0)

    @Test fun planMinimumSpeechAndJoinLimit() {
        assertEquals(listOf(Window(1.0, 1.5, 0.5)), plan(Span(1.0, 1.5)))
        assertEquals(emptyList<Window>(), plan(Span(1.0, 1.49)))
        assertEquals(listOf(Window(1.0, 4.0, 1.0)), plan(Span(1.0, 1.5), Span(3.5, 4.0)))
        assertEquals(2, plan(Span(1.0, 1.5), Span(3.75, 4.25)).size)
    }

    @Test fun planSplitsLongSpeechAndKeepsThreeLargestInTimeOrder() {
        assertEquals(listOf(Window(1.0, 13.0, 12.0), Window(13.0, 14.0, 1.0)), plan(Span(1.0, 14.0)))
        val got = plan(Span(1.0, 2.0), Span(6.0, 6.5), Span(11.0, 14.0), Span(18.0, 20.0))
        assertEquals(listOf(1.0, 11.0, 18.0), got.map { it.start })
    }

    @Test fun trimsSmallCollisionButRejectsLarge() {
        val before = listOf(line(4.0, 5.0, "hej"))
        val small = listOf(h(4.91, 5.4, "vi"), h(5.4, 5.8, "går"))
        assertEquals(5.0, accept(small, before).single().first().start, 1e-9)
        assertEquals(none, texts(listOf(h(4.89, 5.4, "vi"), small[1]), before))
    }

    @Test fun dropsNeighbourRepeatOnlyWithinHalfSecond() {
        val before = listOf(line(1.0, 2.0, "och"))
        fun from(s: Double) = listOf(h(s, s + 0.4, "och")) + pair(s + 0.4)
        assertEquals(ok, texts(from(2.5), before))
        assertEquals(listOf(listOf("och", "vi", "går")), texts(from(2.75), before))
        assertEquals(none, texts(pair(2.25), listOf(line(1.0, 1.5, "vi"), line(1.5, 2.0, "går"))))
    }

    @Test fun rejectsEmptyOverlapAndInterveningWord() {
        val vi = h(5.0, 5.5, "vi")
        assertEquals(none, texts(listOf(vi, h(5.5, 6.0, "..."))))
        assertEquals(none, texts(listOf(vi, h(5.4, 5.9, "går"))))
        assertEquals(none, texts(listOf(vi, h(6.0, 6.5, "går")), listOf(line(5.6, 5.9, "nu"))))
    }

    @Test fun probabilityLimits() {
        fun withP(a: Double, b: Double) = listOf(h(5.0, 5.5, "vi", a), h(5.5, 6.0, "går", b))
        assertEquals(ok, texts(withP(0.2, 1.0)))
        assertEquals(none, texts(withP(0.19, 1.0)))
        assertEquals(none, texts(withP(0.5, 0.6)))
    }

    @Test fun duplicateSearchReachesTenSecondsEachWay() {
        fun written(s: Double) = listOf(line(s, s + 0.2, "vi"), line(s + 0.2, s + 0.4, "går"))
        assertEquals(none, texts(pair(20.0), written(10.1)))
        assertEquals(ok, texts(pair(20.0), written(9.6)))
        assertEquals(none, texts(pair(2.0), written(12.5)))
        assertEquals(ok, texts(pair(2.0), written(13.0)))
    }
}
