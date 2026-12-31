package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.json.JSONObject
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.PasteWhat

/** The editor's screen over the real controller: what a press asks for is in the project, and its answer on the screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class K90AppGradeTransferTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val film = ProjectCoverageFixture()
    @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }

    private fun open() {
        film.openFilm()
        app.show(film.state)
        assertEquals("Filmen", film.controller.currentName)
    }

    private val color = PasteWhat(color = true)

    private fun ui(block: () -> Unit) {
        rule.runOnUiThread { block() }
        app.settle()
    }

    private fun start(vararg more: Pair<Long, Float>) {
        open()
        val grades = JSONObject()
        (listOf(100L to 0.25f) + more).forEach { (id, c) ->
            grades.put(id.toString(), ClipGrade(listOf(GradeNode(1, contrast = c))).toJson())
        }
        ui { film.controller.onExtraRestore(JSONObject().put("grades", grades)) }
    }

    private fun grade(id: Long): ClipGrade? = rule.runOnUiThread<ClipGrade?> {
        film.controller.extraSave().getJSONObject("grades")
            .optJSONObject(id.toString())?.let { ClipGrade.fromJson(it) }
    }

    private fun look(id: Long): ClipGrade = grade(id) ?: ClipGrade()

    @Test fun splitHandsTheGradeToEveryPiece() {
        start()
        val original = look(100L)
        assertFalse(original == ClipGrade())
        ui { film.controller.onSplit(100L, listOf(101L, 102L)) }
        assertEquals(original, grade(100L))
        assertEquals(original, grade(101L))
        assertEquals(original, grade(102L))
    }

    @Test fun splitKeepsPiecesDisconnectedAndLeavesPoints() {
        start()
        ui { film.state.magSide = MagSide(setOf(100L), mapOf(100L to 0.5f)) }
        ui { film.controller.onSplit(100L, listOf(101L)) }
        assertEquals(setOf(100L, 101L), film.state.magSide.disconnected)
        assertEquals(mapOf(100L to 0.5f), film.state.magSide.points)
    }

    @Test fun splittingAPlainClipLeavesOthersAlone() {
        start()
        val original = look(100L)
        val side = MagSide(setOf(100L), mapOf(100L to 0.5f))
        ui { film.state.magSide = side }
        ui { film.controller.onSplit(200L, listOf(201L)) }
        assertEquals(original, grade(100L))
        assertNull(grade(201L))
        assertEquals(side, film.state.magSide)
    }

    @Test fun aReusedIdStartsClean() {
        start(101L to 0.5f)
        val other = look(101L)
        ui { film.state.magSide = MagSide(setOf(100L, 101L), mapOf(100L to 0.5f, 101L to 0.75f)) }
        ui { film.controller.onNewClips(listOf(100L)) }
        assertEquals(ClipGrade(), look(100L))
        assertEquals(other, grade(101L))
        assertEquals(setOf(101L), film.state.magSide.disconnected)
        assertEquals(mapOf(101L to 0.75f), film.state.magSide.points)
    }

    @Test fun pasteGivesEachCopyItsOwnOriginalsGrade() {
        start(101L to 0.5f)
        val first = look(100L)
        val second = look(101L)
        assertFalse(first == second)
        ui { film.controller.onCopied(listOf(100L, 101L)) }
        // the copy holds the grade as it was when copied
        ui { film.controller.onNewClips(listOf(100L)) }
        ui { film.controller.onPasted(mapOf(300L to 100L, 301L to 101L)) }
        assertEquals(first, grade(300L))
        assertEquals(second, grade(301L))
    }

    @Test fun pasteOfAnUngradedClipGivesNoGrade() {
        start()
        val original = look(100L)
        ui { film.controller.onCopied(listOf(200L)) }
        ui { film.controller.onPasted(mapOf(300L to 200L)) }
        assertNull(grade(300L))
        assertEquals(original, grade(100L))
    }

    @Test fun pastedColourHasItsOwnUndoAndRedo() {
        start()
        ui { film.controller.onCopied(listOf(100L)) }
        ui { film.controller.onAttributes(100L, listOf(200L, 201L), color, null) }
        val first = look(200L)
        val second = look(201L)
        assertFalse(first == ClipGrade())
        assertFalse(second == ClipGrade())
        ui { film.state.undo() }
        assertEquals(ClipGrade(), look(200L))
        assertEquals(ClipGrade(), look(201L))
        ui { film.state.redo() }
        assertEquals(first, look(200L))
        assertEquals(second, look(201L))
    }

    @Test fun equalOrColourlessPasteRecordsNoStep() {
        start()
        ui { film.controller.onCopied(listOf(100L, 200L)) }
        ui { film.controller.onAttributes(100L, listOf(300L), color, null) }
        val pasted = look(300L)
        assertFalse(pasted == ClipGrade())
        ui { film.controller.onAttributes(100L, listOf(300L), color, null) }
        ui { film.controller.onAttributes(200L, listOf(301L), color, null) }
        assertEquals(pasted, look(300L))
        assertEquals(ClipGrade(), look(301L))
        // one undo reaches the first paste only if the other two added no step
        ui { film.state.undo() }
        assertEquals(ClipGrade(), look(300L))
    }

    @Test fun splittingTheSoundKeepsThePictureGradeThroughCopyAndPaste() {
        start()
        assertEquals(0.25f, look(100L).nodes.single().contrast, 0.0001f)
        film.run { split(110, 1f) }
        val tail = film.seq.video[0].clips.single { it.start == 1.0 }
        val sound = film.seq.audio[0].clips.single { it.start == 1.0 }
        assertEquals(look(100L), look(tail.id))
        assertNull(grade(sound.id))

        val before = film.seq.video.flatMap { it.clips }.map { it.id }.toSet()
        ui { film.controller.copyClips(listOf(tail.id)) }
        film.run { pasteClips(6.0, false) }
        val pasted = film.seq.video.flatMap { it.clips }.single { it.id !in before }
        assertEquals(look(100L), look(pasted.id))
    }

    @Test fun splittingThePictureDoesNotGradeTheSound() {
        start()
        assertEquals(0.25f, look(100L).nodes.single().contrast, 0.0001f)
        film.run { split(100, 1f) }
        val tail = film.seq.video[0].clips.single { it.start == 1.0 }
        val sound = film.seq.audio[0].clips.single { it.start == 1.0 }
        assertEquals(look(100L), look(tail.id))
        assertNull(grade(sound.id))
    }
}
