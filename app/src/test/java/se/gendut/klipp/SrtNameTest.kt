package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The file name the save dialog is given for a caption track, from the project's and the track's names. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class SrtNameTest {
    @get:Rule val f = ProjectCoverageFixture()

    private fun proposed(project: String, track: String): String {
        f.write("namn", project) { c ->
            c.getJSONObject("sequence").getJSONArray("captionTracks").put(0, JSONObject().put("id", 40L).put("name", track).put("enabled", true))
        }
        f.run { openProject("namn") }
        f.messages.clear()
        val names = ArrayList<String>()
        f.controller.captionSaver = { names += it }
        f.run { exportCaptionsSrt(40) }
        // (the dialog closed without a place: the next one may open)
        f.run { srtPicked(null) }
        assertEquals("nothing said: ${f.messages}", 0, f.messages.size)
        return names.single()
    }

    @Test fun plainNamesAreKept() = assertEquals("Resan 2026 – Svenska.srt", proposed("Resan 2026", "Svenska"))

    @Test fun aBackslashIsReplacedLikeASlash() = assertEquals("a_b_c – d_e.srt", proposed("a\\b/c", "d\\e"))

    @Test fun everyReservedCharacterIsReplaced() = assertEquals("_________ – x_y.srt", proposed("\\/:*?\"<>|", "x\ny"))

    @Test fun aDotFirstDoesNotHideTheFile() = assertEquals("film – Svenska.srt", proposed(".film", "Svenska."))

    @Test fun aLongNameIsNotCutInTheMiddleOfAnEmoji() {
        val name = proposed("a".repeat(99) + "\uD83C\uDFAC film", "Svenska")
        assertEquals("a".repeat(99) + ".srt", name)
        assertTrue(name.none { it.isSurrogate() })
    }
}
