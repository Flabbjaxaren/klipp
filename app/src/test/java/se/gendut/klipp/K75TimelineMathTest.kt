package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The timeline's own arithmetic, without a screen (an [EditorState] reads its texts from the app's resources). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K75TimelineMathTest {
    @Test fun aTakenBackCutNeedsToHaveBeenDeep() {
        val k = KnifeBack(back = 12f, arm = 28f)
        assertFalse("not deep yet: back up changes nothing", k.update(5f))
        assertTrue(k.on)
        assertFalse(k.update(30f))
        assertFalse("between the two it stays", k.update(20f))
        assertTrue(k.on)
        assertTrue("back up: taken back", k.update(11f))
        assertFalse(k.on)
        assertFalse(k.update(20f))
        assertFalse(k.on)
        assertTrue("down again: it cuts", k.update(29f))
        assertTrue(k.on)
    }

    @Test fun aBoxShowsItsOwnPartOfTheSource() {
        fun span(speed: Float = 1f, reverse: Boolean = false, hold: Boolean = false, live: Float = 4f, cut: Float = 0f) =
            liveSourceSpan(10f, 4f, speed, reverse, hold, live, cut)
        assertEquals(10.0 to 14.0, span())
        assertEquals("cut a second in at double speed", 12.0 to 18.0, span(speed = 2f, live = 3f, cut = 1f))
        assertEquals("a reversed clip begins at its source's end", 14.0 to 10.0, span(reverse = true))
        assertEquals(13.0 to 10.0, span(reverse = true, live = 3f, cut = 1f))
        assertEquals("a start pulled out", 9.0 to 14.0, span(live = 5f, cut = -1f))
        assertEquals(10.0 to 10.0, span(hold = true, live = 9f, cut = 2f))
    }

    private fun bars(from: Double, to: Double, width: Float, step: Double): List<Pair<Float, Double>> =
        ArrayList<Pair<Float, Double>>().also { out -> forEachWaveBar(from, to, width, step) { x, t -> out += x to t } }

    @Test fun waveBarsLieOnTheSourcesGrid() {
        assertEquals(listOf(12.5f to 0.0, 37.5f to 1.0, 62.5f to 2.0, 87.5f to 3.0), bars(0.0, 4.0, 100f, 1.0))
        assertEquals("backwards: the first bar is to the right", listOf(87.5f to 0.0, 62.5f to 1.0, 37.5f to 2.0, 12.5f to 3.0), bars(4.0, 0.0, 100f, 1.0))
        // half a second trimmed: the bar whose middle is on the edge is still there, the grid the same
        assertEquals(listOf(0.0, 1.0, 2.0, 3.0), bars(0.5, 4.0, 100f, 1.0).map { it.second })
        assertEquals(listOf(1.0, 2.0, 3.0), bars(0.6, 4.0, 100f, 1.0).map { it.second })
        assertTrue(bars(2.0, 2.0, 100f, 1.0).isEmpty())
        assertTrue(bars(0.0, 4.0, 0f, 1.0).isEmpty())
        assertTrue(bars(0.0, 4.0, 100f, 0.0).isEmpty())
    }

    @Test fun stepsFollowZoomAndSpeed() {
        assertEquals(0.125, waveBarSource(6f, 48f, 1f), 1e-9)
        assertEquals("backwards at double speed", 0.25, waveBarSource(6f, 48f, -2f), 1e-9)
        assertEquals("a power of two of seconds", 4.0, filmTileSource(192f, 48f, 1f, 8f), 1e-9)
        assertEquals("a long clip has at most eight tiles", 16.0, filmTileSource(192f, 48f, 1f, 100f), 1e-9)
        assertEquals(1.0 / 64, filmTileSource(1f, 1000f, 1f, 0.01f), 1e-9)
    }

    @Test fun boundsThatCrossGiveTheLowerOne() {
        assertEquals(3f, 9f.coerceInSafe(1f, 3f), 0f)
        assertEquals(1f, 0f.coerceInSafe(1f, 3f), 0f)
        assertEquals(5f, 4f.coerceInSafe(5f, 3f), 0f)
        assertEquals(17f to 18f, volBandOf(4f, 1f))
        assertEquals(34f to 94f, volBandOf(100f, 2f))
    }

    @Test fun howFarAFadeReachesIn() {
        val fade = UiTransition(1, 2, 0f, 1.5f, -1, to = 5)
        val cross = UiTransition(2, 2, 9f, 11f, 0, 10f, from = 5, to = 6)
        val all = listOf(fade, cross)
        assertEquals(1.5f, fadeReach(all, null, 5, inEdge = true), 1e-6f)
        assertEquals("a crossfade lies across the cut", -1f, fadeReach(all, null, 5, inEdge = false), 1e-6f)
        assertEquals(-1f, fadeReach(all, null, 6, inEdge = true), 1e-6f)
        assertEquals(0f, fadeReach(all, null, 6, inEdge = false), 0f)
        assertEquals("the one being dragged goes first", 3f, fadeReach(all, fade.copy(end = 3f), 5, inEdge = true), 1e-6f)
        assertEquals("another clip's drag changes nothing", 1.5f, fadeReach(all, cross.copy(end = 12f), 5, inEdge = true), 1e-6f)
        assertEquals("made a fade of the other clip: the old crossfade is gone here", 0f,
            fadeReach(all, UiTransition(2, 2, 10f, 11f, -1, to = 6), 5, inEdge = false), 0f)
    }

    @Test fun playedOnOrSentAway() {
        assertFalse(playheadJumped(5f, 5.04f))
        assertFalse(playheadJumped(5f, 4.97f))
        assertTrue(playheadJumped(5f, 4.9f))
        assertTrue(playheadJumped(5f, 6.1f))
        assertEquals("inside the film: its end", 20f, glideLimit(3f, 5f, 20f), 0f)
        assertEquals("sent past the end", 25f, glideLimit(3f, 25f, 20f), 0f)
        assertEquals("from past the end", 30f, glideLimit(30f, 5f, 20f), 0f)
        assertEquals(0f, glideLimit(-1f, -2f, -3f), 0f)
    }

    @Test fun theCaptionLanesHeight() {
        assertEquals(60f, captionLaneHeight(1, 500f, strip = false), 0f)
        assertEquals(138f, captionLaneHeight(3, 500f, strip = false), 0f)
        assertEquals("the tracks keep two fifths", 90f, captionLaneHeight(3, 150f, strip = false), 0.001f)
        assertEquals("a strip takes the room there is", 138f, captionLaneHeight(3, 150f, strip = true), 0f)
        assertEquals("never lower than closed", CAPTION_LANE_DP, captionLaneHeight(2, 20f, strip = false), 0f)
    }

    @Test fun captionTracksAreRowsInTheirOwnOrder() {
        fun cap(id: Long, track: Long) = UiCaption(id, id.toFloat(), id + 1f, "t", track)
        val st = EditorState(emptyList())
        assertTrue(captionRows(st).isEmpty())
        st.captions = listOf(cap(1, 8), cap(2, 8))
        assertEquals(listOf(8L), captionRows(st))
        st.captions += cap(3, 9)
        assertEquals("no order known: as they come", listOf(8L, 9L), captionRows(st))
    }

    private val tenWide: (String) -> Int = { minOf(10, it.length) }

    @Test fun captionsAreBrokenBetweenWords() {
        assertEquals(emptyList<String>(), captionLaneLines("  \n ", 2, tenWide))
        assertEquals(listOf("kort"), captionLaneLines(" kort\n", 2, tenWide))
        assertEquals(listOf("hej på dig", "du där"), captionLaneLines("hej på dig du där", 3, tenWide))
        assertEquals("the last line holds what is left", listOf("hej på dig", "du där som alltid"), captionLaneLines("hej på dig\ndu där som alltid", 2, tenWide))
        assertEquals("a word with no room is cut", listOf("abcdefghij", "klm"), captionLaneLines("abcdefghijklm", 3, tenWide))
        assertEquals("no room at all still goes on", listOf("a", "bc"), captionLaneLines("abc", 2) { 0 })
    }

    @Test fun brokenLinesAreMeasuredAgainOnlyWhenSomethingChanged() {
        val wraps = CaptionLaneWraps()
        var measured = 0
        fun lines(text: String = "hej på dig du där", width: Float = 100f, size: Float = 12f, most: Int = 2, part: Int = 0) =
            wraps.lines(1, part, text, width, size, most) { t, _ -> measured++; minOf(10, t.length) }
        val first = lines()
        val once = measured
        assertTrue(once > 0)
        assertSame("a hair wider is the same", first, lines(width = 100.4f))
        assertEquals(once, measured)
        for (change in listOf({ lines(width = 120f) }, { lines(width = 120f, size = 14f) }, { lines(text = "nya ord som är långa", width = 120f, size = 14f) },
            { lines(text = "nya ord som är långa", width = 120f, size = 14f, most = 3) }, { lines(part = 1) })) {
            val was = measured
            change()
            assertTrue("measured again", measured > was)
        }
        wraps.clear()
        val was = measured
        lines(part = 1)
        assertTrue("forgotten", measured > was)
    }
}
