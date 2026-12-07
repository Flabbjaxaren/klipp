package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.github.takahirom.roborazzi.captureRoboImage
import androidx.compose.ui.test.onRoot
import org.junit.Assert.assertEquals
import androidx.compose.ui.test.onAllNodesWithTag
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.PersonBox
import se.gendut.klipp.engine.PersonDetector
import java.io.File
import java.security.MessageDigest

/** Follow person: the picture with a frame around each person – who is followed, and that a tap chooses another. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class FollowPersonTest {
    @get:Rule val rule = createComposeRule()
    private val picture = ImageBitmap(320, 180)
    private val two = listOf(PersonBox(0.15f, 0.2f, 0.3f, 0.9f, 0.8f), PersonBox(0.6f, 0.25f, 0.72f, 0.85f, 0.7f))

    private fun show(boxes: List<PersonBox>, chosen: Int, followed: Boolean = false, progress: Float? = null, message: String? = null,
                     onPick: (Int) -> Unit = {}, onFollow: () -> Unit = {}, onAgain: () -> Unit = {}) {
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize().background(K.Bg)) {
                    Column { PersonPicker(picture, boxes, chosen, followed, looking = false, progress = progress, message = message, onPick = onPick, onFollow = onFollow, onCancel = {}, onLookAgain = onAgain) }
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun everyPersonHasAFrameThatSaysWhoIsFollowedAndThatATapFollows() {
        var picked = -1
        var go = 0
        val chosen = androidx.compose.runtime.mutableStateOf(0)
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize().background(K.Bg)) {
                    Column { PersonPicker(picture, two, chosen.value, false, looking = false, progress = null, message = null, onPick = { picked = it; chosen.value = it }, onFollow = { go++ }, onCancel = {}, onLookAgain = {}) }
                }
            }
        }
        rule.waitForIdle()
        // the line above the picture says what to do; the frames say which is which
        rule.onNodeWithTag("followPerson:hint").assertTextEquals("Tryck på personen som ska följas.")
        rule.onNodeWithTag("followPerson:chip:0", useUnmergedTree = true).assertTextEquals("Följs")
        rule.onNodeWithTag("followPerson:chip:1", useUnmergedTree = true).assertTextEquals("Tryck för att följa")
        // for a screen reader: each frame is a named button
        rule.onNodeWithContentDescription("Person 1 av 2, följs").assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/shots/60_folj_person.png")
        // a tap on the other person's frame follows them instead
        rule.onNodeWithContentDescription("Person 2 av 2, tryck för att följa").performClick()
        rule.waitForIdle()
        assertEquals(1, picked)
        rule.onNodeWithTag("followPerson:chip:1", useUnmergedTree = true).assertTextEquals("Följs")
        rule.onNodeWithTag("followPerson:chip:0", useUnmergedTree = true).assertTextEquals("Tryck för att följa")
        rule.onNodeWithTag("followPerson:go").performClick()
        assertEquals(1, go)
    }

    @Test fun nobodyInThePictureSaysSoAndOffersToLookAgain() {
        var again = 0
        show(emptyList(), 0, onAgain = { again++ })
        rule.onNodeWithTag("followPerson:hint").assertTextEquals("Hittar ingen person i den här bilden. Flytta spelhuvudet dit personen syns och leta igen.")
        rule.onNodeWithTag("followPerson:go").assertDoesNotExist()
        rule.onNodeWithTag("followPerson:again").performClick()
        assertEquals(1, again)
    }

    @Test fun whileFollowingOnlyCancelIsOfferedAndAfterItTheFollowedFrame() {
        show(two, 0, progress = 0.4f)
        rule.onNodeWithTag("followPerson:cancel").assertIsDisplayed()
        rule.onNodeWithTag("followPerson:go").assertDoesNotExist()
    }

    @Test fun afterwardsTheOneFrameIsTheFollowedPerson() {
        show(listOf(two[1]), 0, followed = true, message = "Följer personen (12 nyckelbilder) – justera Position som vanliga nyckelbilder.")
        rule.onNodeWithTag("followPerson:chip:0", useUnmergedTree = true).assertTextEquals("Följs")
        rule.onNodeWithTag("followPerson:msg").assertIsDisplayed()
        rule.onNodeWithTag("followPerson:hint").assertTextEquals("Ramen visar vem som följs – spela eller dra för att se den röra sig.")
    }

    /** The bundled model is the published file, unchanged (LICENSES/third-party/mediapipe/SOURCE.txt). */
    @Test fun theModelIsThePublishedFile() {
        val f = File("src/main/assets/${PersonDetector.MODEL}")
        val sha = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
        assertEquals("0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb", sha)
        assertEquals(4602795L, f.length())
    }

    /**
     * M8: the sheet open when the clip was made a freeze frame: "No person found … move the playhead" stood above the
     * reason, though there is nothing to look for in a freeze frame.
     */
    @Test fun aFreezeFrameGetsItsReasonAlone() {
        val why = Str.t(R.string.analysis_freeze_frame)
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize().background(K.Bg)) {
                    Column { PersonPicker(null, emptyList(), 0, false, looking = false, progress = null, message = why, onPick = {}, onFollow = {}, onCancel = {}, onLookAgain = {}, blocked = why) }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("followPerson:hint").assertTextEquals(why)
        for (tag in listOf("followPerson:msg", "followPerson:again", "followPerson:go"))
            assertTrue("$tag shown", rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty())
    }
}
