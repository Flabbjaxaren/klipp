package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.TitleLook

/**
 * The titles' and captions' panels over the real controller ([ProjectCoverageFixture]): what is tapped goes through the
 * controller to the test engine and back into the panel before the next step.
 */
internal class K75TitlesHost(private val rule: ComposeContentTestRule, private val f: ProjectCoverageFixture) {
    /** [content] in a scrolling column, as the sheets have it. */
    fun show(content: @Composable () -> Unit) {
        rule.setContent {
            KlippTheme { Column(Modifier.fillMaxSize().background(K.Bg).verticalScroll(rememberScrollState())) { content() } }
        }
        settle()
    }

    /** The controller's work done and shown – twice, as what is shown can ask for more. */
    fun settle() = repeat(2) { rule.waitForIdle(); f.run {}; rule.waitForIdle() }

    fun change(block: () -> Unit) { rule.runOnIdle(block); settle() }

    fun tap(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); settle() }

    /** A tap in a dialog or a menu, or on what doesn't scroll. */
    fun press(tag: String) { rule.onNodeWithTag(tag).performClick(); settle() }

    /**
     * [text] instead of what the field has. The tag is on the field itself (free text, a roll) or on the row with its
     * label (the two lines of a name or a chapter): the text is set on the one that takes it, which gets the focus.
     */
    fun type(tag: String, text: String) {
        rule.onNode(hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag)))).performScrollTo().performTextReplacement(text)
        rule.waitForIdle()
    }

    /** Typing pauses long enough for what was typed to be saved. */
    fun pause(ms: Long = 1000) { rule.mainClock.advanceTimeBy(ms); settle() }

    /** A drag along a slider from its middle to [to] of its width: one value is committed. */
    fun slide(tag: String, to: Float = 0.75f) {
        rule.onNodeWithTag("prop:$tag").performScrollTo().performTouchInput {
            down(Offset(width * 0.5f, height / 2f))
            moveTo(Offset(width * (0.5f + to) / 2f, height / 2f))
            moveTo(Offset(width * to, height / 2f))
            up()
        }
        settle()
    }

    fun has(tag: String): Boolean = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
}

internal val ProjectCoverageFixture.titles: List<ClipSnap> get() = seq.video.flatMap { it.clips }.filter { it.text != null }

internal fun ProjectCoverageFixture.lookOf(id: Long): TitleLook = TitleLook.parse(checkNotNull(controller.props(id)).titleLook)

internal fun ProjectCoverageFixture.styleOf(track: Long = 40L): CaptionStyle = checkNotNull(controller.captionStyle(track))

/** A title on the timeline, made by the controller; its id. */
internal fun ProjectCoverageFixture.makeTitle(text: String = "Hej", look: TitleLook = TitleLook(), at: Float = 0f): Long {
    var id = 0L
    run { addTitle(text, at, look.encode()) { id = it } }
    check(id > 0L) { "no title was made: $messages" }
    return id
}
