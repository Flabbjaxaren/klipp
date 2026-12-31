package se.gendut.klipp

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.TrackCoverageStage.Companion.film
import se.gendut.klipp.TrackCoverageStage.Companion.until
import se.gendut.klipp.engine.PersonBox

/** Follow person at its edges: nobody to pan to, a choice without a file, and the sheet through it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [TrackCoverageShadows.Extractor::class,
    TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class, TrackCoverageShadows.Native::class, TrackCoverageShadows.Persons::class])
class K90TrackFollowTest {
    @get:Rule val rule = createComposeRule()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var stage: TrackCoverageStage? = null
    @Before fun setUp() { TrackCoverageStage.reset(ctx); film { t -> listOf(person(0.2), person(0.55 + 0.1 * t)) } }
    @After fun tearDown() {
        Film.open.countDown(); FollowPerson.leave()
        try { until("the film is let go") { Film.codecs.get() == 0 && Film.extractors.get() == 0 } } finally { stage?.close() }
    }
    private fun person(x: Double) = TrackCoverageStage.box(x, 0.5, 0.06, 0.3)
    private fun on(clip: StageClip) = TrackCoverageStage(clips = arrayOf(clip)).also { stage = it }
    private fun look(s: TrackCoverageStage) { FollowPerson.look(ctx, s.controller, 1, 0f); until("looked") { !FollowPerson.looking } }
    private fun follow(s: TrackCoverageStage) { FollowPerson.follow(ctx, s.controller); until("followed") { FollowPerson.progress == null } }
    private fun failed(why: String) = Str.t(R.string.followperson_failed, why)

    /** Seen only at a reversed clip's very start, which is past its last analysed frame; and an error without words. */
    @Test fun whatCannotBeFollowedIsToldAndTheClipLeftAsItWas() {
        film { t -> listOfNotNull(person(0.5).takeIf { t > 1.99 }) }
        val s = on(StageClip(1, reverse = true))
        val breaks = Runnable { throw IllegalStateException() }
        Film.onDetect = breaks; look(s)
        assertEquals(failed("IllegalStateException") to null, FollowPerson.message to FollowPerson.choice)
        Film.onDetect = null; look(s)
        assertEquals(1, FollowPerson.choice!!.boxes.size)
        follow(s)
        assertEquals(failed(Str.t(R.string.followperson_none)), FollowPerson.message)
        Film.onDetect = breaks; follow(s)
        assertEquals(failed("IllegalStateException"), FollowPerson.message)
        assertNotNull("can be tried again", FollowPerson.choice)
        assertTrue(s.changed().isEmpty() && FollowPerson.tracks.isEmpty())
    }

    /** A choice that doesn't know its file goes by the clip alone – and by nothing when the clip has no file. */
    @Test fun aChoiceWithoutAFileGoesByItsClip() {
        val s = on(StageClip(1)); look(s)
        val c = FollowPerson.choice!!
        s.link(1, null)
        for (choice in listOf(null, FollowPerson.Choice(1, c.at, c.picture, c.boxes, c.epoch, c.item))) {
            FollowPerson.show(choice)
            FollowPerson.follow(ctx, s.controller)
            assertEquals(null to null, FollowPerson.progress to FollowPerson.message)
        }
        s.link(1, TrackCoverageStage.newFile()); follow(s)
        s.assertFramed("the first one", 1) { 0.2 }
    }

    private fun hint(text: Int) = rule.onNodeWithTag("followPerson:hint").assertTextEquals(Str.t(text))
    private fun shown(tag: String) = rule.onAllNodesWithTag("followPerson:$tag").fetchSemanticsNodes().isNotEmpty()
    private fun press(tag: String) { rule.onNodeWithTag("followPerson:$tag").performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun await(what: String, done: () -> Boolean) { until(what) { rule.waitForIdle(); done() }; rule.waitForIdle() }

    /** Nobody at first, one further on; stopped midway, then followed; the playhead off the clip; and the clip made a freeze frame. */
    @Test fun theSheetFromNobodyToSomeoneFollowed() {
        film { t -> listOfNotNull(person(0.55 + 0.1 * t).takeIf { t >= 0.99 }) }
        val s = on(StageClip(1))
        s.state.playhead = 0f
        rule.setContent { KlippTheme { FollowPersonSheet(s.state, s.controller, 1) {} } }
        await("looked") { FollowPerson.choice != null && !FollowPerson.looking }
        hint(R.string.followperson_nobody)
        s.state.playhead = 1f; press("again")
        await("someone is found") { shown("go") && !FollowPerson.looking }
        hint(R.string.followperson_one)
        Film.gateAt = 40; press("go")
        await("midway") { Film.reached.count == 0L && (FollowPerson.progress ?: 0f) > 0f }
        hint(R.string.followperson_working)
        rule.onNodeWithTag("followPerson:box:0").assertHasNoClickAction()
        press("cancel"); Film.open.countDown()
        await("it says that it stopped") { FollowPerson.message == Str.t(R.string.masktrack_canceled) && shown("go") }
        press("go")
        await("the followed one's frame") { FollowPerson.progress == null && !shown("go") }
        hint(R.string.followperson_follows)
        s.state.playhead = 3f
        await("past the clip, the picture to choose in") { shown("go") }
        s.edit(StageClip(1, hold = 1.0)); rule.waitForIdle()
        hint(R.string.analysis_freeze_frame)
        assertFalse("the reason alone", shown("msg") || shown("again") || shown("go"))
    }

    /** What is drawn: the accent round the chosen one, white dashes round the other, the picture itself untouched inside. */
    @Test fun theChosenOneIsFramedInTheAccentAndTheOtherDashed() {
        val grey = 0xFF606060.toInt(); val a = PersonBox(0.15f, 0.2f, 0.3f, 0.9f); val b = PersonBox(0.6f, 0.2f, 0.75f, 0.9f)
        val picture = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888).apply { eraseColor(grey) }.asImageBitmap()
        rule.setContent { KlippTheme { Column { PersonPicker(picture, listOf(a, b), 0, false, false, null, null, {}, {}, {}, {}) } } }
        val shot = rule.onNodeWithTag("followPerson:picture").captureToImage().asAndroidBitmap()
        val k = minOf(shot.width / 320f, shot.height / 180f)
        fun like(x: Float, y: Float, color: Int): Boolean {
            val p = shot.getPixel(((shot.width - 320 * k) / 2 + x * 320 * k).toInt(), ((shot.height - 180 * k) / 2 + y * 180 * k).toInt())
            return listOf(0, 8, 16).all { kotlin.math.abs((p shr it and 255) - (color shr it and 255)) <= 4 }
        }
        val down = (35..80).map { it / 100f }
        assertTrue("an unbroken frame", down.all { like(a.l, it, K.Primary.toArgb()) })
        val dashes = down.map { like(b.l, it, 0xFFFFFFFF.toInt()) }
        assertTrue("dashes and gaps: $dashes", true in dashes && false in dashes)
        assertEquals("the other one as it is, the chosen one tinted", true to false, like(b.cx, 0.6f, grey) to like(a.cx, 0.6f, grey))
    }
}
