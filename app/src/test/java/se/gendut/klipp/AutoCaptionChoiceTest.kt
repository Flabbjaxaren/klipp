package se.gendut.klipp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CaptionProfile
import se.gendut.klipp.engine.CaptionReport
import se.gendut.klipp.engine.SpeechChoice
import se.gendut.klipp.engine.SpeechLine

/** What automatic captions are made with, kept apart from text-based editing's choice, and the check of the last run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoCaptionChoiceTest {
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()

    @Before fun clear() { ctx.getSharedPreferences("klipp", Context.MODE_PRIVATE).edit().clear().commit() }

    @Test fun swedishStartsCondensedBalancedForTv() {
        SpeechChoice.save(ctx, "sv", 2)
        val c = AutoCaptionChoice.load(ctx)
        assertTrue(c.condensed)
        assertEquals(1, c.tier)
        assertEquals(CaptionProfile.TV, c.profile)
        assertTrue(c.model.condensed)
    }

    @Test fun onlySwedishIsCondensedAndTheBestQualityIsNotOfferedThere() {
        val sv = AutoCaptionChoice("sv", condensedTier = 2, verbatimTier = 2)
        assertEquals(2, sv.tiers)
        assertEquals(1, sv.tier)
        assertEquals(2, sv.copy(wantsCondensed = false).tier)
        for (l in SpeechChoice.LANGUAGES - "sv") {
            val c = AutoCaptionChoice(l)
            assertFalse(l, c.condensed)
            assertFalse(l, c.model.condensed)
        }
    }

    @Test fun eachKindOfTextKeepsItsQuality() {
        val c = AutoCaptionChoice("sv").withTier(0).copy(wantsCondensed = false).withTier(2)
        assertEquals(2, c.tier)
        assertEquals(0, c.copy(wantsCondensed = true).tier)
    }

    @Test fun savedWithoutTouchingTextBasedEditing() {
        SpeechChoice.save(ctx, "en", 0)
        val c = AutoCaptionChoice("sv", condensedTier = 0).edited(CaptionProfile.TV.copy(maxChars = 30, snap = false))
        c.save(ctx)
        assertEquals(c, AutoCaptionChoice.load(ctx))
        assertEquals("en", SpeechChoice.language(ctx))
        assertEquals(0, SpeechChoice.tier(ctx))
    }

    @Test fun anEditedProfileIsTheUsersOwn() {
        val c = AutoCaptionChoice("sv", preset = CaptionPreset.SOCIAL)
        assertSame("nothing changed", c, c.edited(CaptionProfile.SOCIAL))
        val e = c.edited(CaptionProfile.SOCIAL.copy(maxLines = 1))
        assertEquals(CaptionPreset.CUSTOM, e.preset)
        assertEquals(CaptionProfile.SOCIAL.copy(maxLines = 1), e.profile)
        // a ready-made one chosen again: the own one is still there
        assertEquals(e.custom, e.copy(preset = CaptionPreset.TV).profileOf(CaptionPreset.CUSTOM))
    }

    @Test fun theReadyMadeProfilesAreWithinTheLimits() {
        for (p in listOf(CaptionProfile.TV, CaptionProfile.SOCIAL, CaptionProfile.VERBATIM)) assertEquals(p, p.limited())
    }

    @Test fun aPairStaysInOrderAndTheChangedValueWins() {
        val tv = CaptionProfile.TV
        val faster = tv.copy(targetCps = 20.0).limited(tv)
        assertEquals(20.0, faster.targetCps, 0.0); assertEquals(20.0, faster.maxCps, 0.0)
        val slower = tv.copy(maxCps = 12.0).limited(tv)
        assertEquals(12.0, slower.targetCps, 0.0); assertEquals(12.0, slower.maxCps, 0.0)
        val shorter = tv.copy(maxSeconds = 1.0).limited(tv)
        assertTrue(shorter.minSeconds <= shorter.maxSeconds)
        val pause = tv.copy(pause = 1.5).limited(tv)
        assertEquals(1.5, pause.longPause, 0.0)
    }

    @Test fun extremeAndUnreadableValuesAreLimited() {
        val p = CaptionProfile.TV.copy(maxChars = 0, maxLines = 99, targetCps = Double.NaN, maxSeconds = Double.POSITIVE_INFINITY, gapFrames = -4, extension = 1e9).limited()
        assertEquals(16, p.maxChars); assertEquals(3, p.maxLines); assertEquals(0, p.gapFrames)
        assertEquals(CaptionProfile.TV.targetCps, p.targetCps, 0.0)
        assertEquals(CaptionProfile.TV.maxSeconds, p.maxSeconds, 0.0)
        assertEquals(2.0, p.extension, 0.0)
        assertEquals(CaptionProfile.TV, decodeProfile(null))
        assertEquals(CaptionProfile.TV, decodeProfile("not json"))
        assertEquals(CaptionProfile.TV.copy(maxChars = 30), decodeProfile("{\"maxChars\":30}"))
        assertEquals(CaptionProfile.VERBATIM, decodeProfile(encodeProfile(CaptionProfile.VERBATIM)))
    }

    @Test fun stepsLeaveNoStrayDigits() {
        assertEquals(0.15, stepped(0.149, 0.05), 0.0)
        assertEquals(0.16, stepped(0.163, 0.02), 0.0)
        assertEquals(14.5, stepped(14.4, 0.5), 0.0)
    }

    private val report = CaptionReport(
        listOf(SpeechLine(1.0, 2.0, "Ja."), SpeechLine(3.0, 5.0, "Vi har precis köpt\nen ny lägenhet"), SpeechLine(8.0, 9.0, "Ja.")),
        listOf(8.0, 3.0), 13.2)
    private val made = listOf(UiCaption(1, 1f, 2f, "Ja."), UiCaption(2, 3f, 5f, "Vi har precis köpt\nen ny lägenhet"), UiCaption(3, 8f, 9f, "Ja."))

    @Test fun repeatedLinesMatchByOccurrenceEvenAfterMoving() {
        val lines = List(5000) { SpeechLine(it + 0.001, it + 0.8, "Ja.") }
        val flagged = lines.filterIndexed { i, _ -> i % 2 == 1 }.map { it.start }
        val current = lines.mapIndexed { i, line -> UiCaption(i.toLong(), i + 20f, i + 20.8f, line.text) }
        val review = captionReview(CaptionReport(lines, flagged, 5.0), current.reversed())!!
        assertEquals((1L..4999L step 2).toList(), review.toReview.map { it.id })
    }

    @Test fun theCheckFindsItsCaptions() {
        val r = captionReview(report, made)!!
        assertEquals(listOf(2L, 3L), r.toReview.map { it.id })
        assertEquals(1, r.fine)
        assertEquals(13.2, r.averageCps, 0.0)
    }

    @Test fun movedCaptionsAreFollowedAndCorrectedOnesAreDone() {
        // (a clip put in before the last two, and the second one rewritten)
        val now = listOf(made[0], made[1].copy(start = 13f, end = 15f, text = "Vi köpte en lägenhet"), made[2].copy(start = 18f, end = 19f))
        assertEquals("not the same word said earlier, though it is nearer now", listOf(3L), captionReview(report, now)!!.toReview.map { it.id })
        val shifted = made.map { it.copy(start = it.start + 2f, end = it.end + 2f) }
        assertEquals(listOf(2L, 3L), captionReview(report, shifted)!!.toReview.map { it.id })
    }

    @Test fun noCheckWithoutItsCaptions() {
        assertNull(captionReview(null, made))
        assertNull(captionReview(report, emptyList()))
        assertNull("other captions there now", captionReview(report, listOf(UiCaption(9, 1f, 2f, "Något annat"))))
        assertTrue(captionReview(CaptionReport(report.lines, emptyList(), 12.0), made)!!.toReview.isEmpty())
    }

    @Test fun stepsGoFromTheSelectedOrThePlayheadAndAround() {
        val t = made.drop(1)
        assertEquals(2L, reviewStep(t, null, 0f, 1)?.id)
        assertEquals(3L, reviewStep(t, null, 6f, 1)?.id)
        assertEquals(2L, reviewStep(t, null, 6f, -1)?.id)
        assertEquals(2L, reviewStep(t, null, 99f, 1)?.id)
        assertEquals(3L, reviewStep(t, 2, 0f, 1)?.id)
        assertEquals(2L, reviewStep(t, 3, 0f, 1)?.id)
        assertEquals(3L, reviewStep(t, 2, 0f, -1)?.id)
        assertNull(reviewStep(emptyList(), 2, 0f, 1))
    }
}
