package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.KfEase
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.TICKS_PER_SECOND
import se.gendut.klipp.engine.at

/** Animating a film through the real controller: keyframes, eases, the volume line, transitions and titles, with their undo steps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class])
class K75PropsAutomationTest {
    @get:Rule val film = ProjectCoverageFixture()

    private fun keys(id: Long, key: String): List<Kf> = film.clip(id).kf[key].orEmpty()
    private fun values(id: Long, key: String) = keys(id, key).map { it.v.first() }
    private fun times(id: Long, key: String) = keys(id, key).map { it.t }

    private fun assertAll(expected: List<Double>, actual: List<Double>, eps: Double = 1e-4) {
        assertEquals("$expected / $actual", expected.size, actual.size)
        expected.zip(actual).forEach { (e, a) -> assertEquals(e, a, eps) }
    }

    /** The film with clip 100's [key] animated: (timeline time, value) – the clip reads its file from 1 s. */
    private fun openWithKeys(key: String, vararg at: Pair<Double, Double>) {
        film.write("film", "Filmen") { o ->
            val id = if (key == KfKeys.LEVEL) "audio" else "video"
            val c = o.getJSONObject("sequence").getJSONArray(id).getJSONObject(0).getJSONArray("clips").getJSONObject(0)
            c.put("kf", JSONObject().put(key, JSONArray(at.map { (t, v) ->
                JSONObject().put("mt", Math.round((t + 1.0) * TICKS_PER_SECOND)).put("v", JSONArray().put(v)).put("interp", "Linear")
            })))
        }
        film.run { openProject("film") }
        film.messages.clear()
    }

    // ---------------------------------------------------------------- keyframes

    @Test fun moveAndScaleInTheViewerIsOneStepAndOnlyTheAnimatedValueIsKeyed() {
        film.openFilm()
        film.run { toggleAnimation(100, KfKeys.SCALE, 0f) }
        assertAll(listOf(100.0), values(100, KfKeys.SCALE))
        film.state.playhead = 1f
        film.oneStep { setProps(100, x = 800f, scale = 150f) }
        assertAll(listOf(0.0, 1.0), times(100, KfKeys.SCALE))
        assertAll(listOf(100.0, 150.0), values(100, KfKeys.SCALE))
        assertFalse("the position isn't animated by it", film.clip(100).kf.containsKey(KfKeys.POSITION))
        assertEquals(800.0, film.clip(100).x!!, 1e-3)
        assertEquals("the height stays at the middle", 360.0, film.clip(100).y!!, 1e-3)
        film.state.playhead = 0.5f
        assertEquals("halfway", 125f, film.controller.props(100)!!.scale, 0.1f)
        assertEquals("the neighbour is untouched", 100.0, film.clip(101).scale, 0.0)
    }

    @Test fun anUnchangedValueMakesNoStep() {
        film.openFilm()
        val had = film.steps
        film.run { setProps(100, scale = 100f, rotation = 0f, opacity = 100f) }
        assertEquals(had, film.steps)
    }

    @Test fun animationOffKeepsWhatIsSeenAtThePlayhead() {
        openWithKeys(KfKeys.SCALE, 0.0 to 100.0, 1.0 to 200.0)
        film.oneStep { toggleAnimation(100, KfKeys.SCALE, 0.52f) }
        assertTrue(keys(100, KfKeys.SCALE).isEmpty())
        assertEquals(152.0, film.clip(100).scale, 0.1)
    }

    @Test fun severalAnimationsOffIsOneStep() {
        film.openFilm()
        film.run { toggleAnimation(100, KfKeys.SCALE, 0f) }
        film.run { toggleAnimation(100, KfKeys.OPACITY, 0f) }
        assertEquals(setOf(KfKeys.SCALE, KfKeys.OPACITY), film.clip(100).kf.keys)
        film.oneStep { toggleAnimations(100, listOf(KfKeys.SCALE, KfKeys.OPACITY), 0f) }
        assertTrue(film.clip(100).kf.isEmpty())
        val had = film.steps
        film.run { toggleAnimations(100, emptyList(), 0f) }
        assertEquals(had, film.steps)
    }

    @Test fun theDiamondOnTheLastFrameTakesTheHiddenKeyAtTheEndToo() {
        openWithKeys(KfKeys.SCALE, 0.0 to 100.0, 1.96 to 140.0, 2.0 to 150.0)
        film.oneStep { toggleKeyframe(100, KfKeys.SCALE, 2f) }
        assertAll(listOf(0.0), times(100, KfKeys.SCALE))
        // and again: a new one, on the last frame and not on the cut
        film.oneStep { toggleKeyframe(100, KfKeys.SCALE, 2f) }
        assertAll(listOf(0.0, 1.96), times(100, KfKeys.SCALE))
    }

    @Test fun aNewDiamondTakesTheCurvesValueThere() {
        openWithKeys(KfKeys.OPACITY, 0.0 to 0.0, 1.0 to 100.0)
        film.oneStep { toggleKeyframe(100, KfKeys.OPACITY, 0.24f) }
        assertAll(listOf(0.0, 24.0, 100.0), values(100, KfKeys.OPACITY), 0.05)
    }

    @Test fun zoomPresetsDoNotAddUp() {
        film.openFilm()
        film.oneStep { applyZoomPreset(100, true) }
        assertAll(listOf(100.0, 115.0), values(100, KfKeys.SCALE))
        assertAll(listOf(0.0, 1.96), times(100, KfKeys.SCALE))
        repeat(2) { film.run { applyZoomPreset(100, false) } }
        assertAll(listOf(115.0, 100.0), values(100, KfKeys.SCALE))
        assertTrue(keys(100, KfKeys.SCALE).all { KfEase.of(it.interp) == KfEase.LINEAR })
    }

    @Test fun easesOfOneAndOfSeveralKeyframes() {
        openWithKeys(KfKeys.SCALE, 0.0 to 100.0, 0.8 to 140.0, 1.6 to 100.0)
        val mts = keys(100, KfKeys.SCALE).map { it.mt }
        for (e in listOf(KfEase.EASY, KfEase.IN, KfEase.OUT, KfEase.HOLD, KfEase.LINEAR)) {
            film.run { setEase(100, KfKeys.SCALE, mts[1], e) }
            assertEquals(listOf(KfEase.LINEAR, e, KfEase.LINEAR), keys(100, KfKeys.SCALE).map { KfEase.of(it.interp) })
        }
        film.oneStep { setEases(100, KfKeys.SCALE, mts + mts, KfEase.HOLD) }
        assertTrue(keys(100, KfKeys.SCALE).all { it.interp == "Hold" })
        film.state.playhead = 0.76f
        assertEquals("held until the next one", 100f, film.controller.props(100)!!.scale, 1e-3f)
        film.run { setInterpolation(100, KfKeys.SCALE, mts[0], "linear") }
        assertEquals("Linear", keys(100, KfKeys.SCALE)[0].interp)
    }

    @Test fun aHandleDraggedOnAStraightSideEasesItInOneStep() {
        openWithKeys(KfKeys.SCALE, 0.0 to 100.0, 1.0 to 140.0)
        val mt = keys(100, KfKeys.SCALE)[0].mt
        film.oneStep { setInfluence(100, KfKeys.SCALE, mt, null, 7.0, "easeOut") }
        val k = keys(100, KfKeys.SCALE)[0]
        assertEquals("EaseOut", k.interp)
        assertEquals("at most the whole segment", 1.0, k.outInf, 0.0)
        assertEquals("the other side as it was", 1.0 / 3, k.inInf, 1e-9)
        val had = film.steps
        film.run { setInfluence(100, KfKeys.SCALE, mt, null, null, "hold") }
        assertEquals("nothing dragged, nothing done", had, film.steps)
    }

    @Test fun aGroupOfKeyframesMovesWithoutSwallowingItsOwn() {
        openWithKeys(KfKeys.SCALE, 0.0 to 100.0, 0.4 to 120.0, 0.8 to 140.0)
        fun shifted(by: Float) = keys(100, KfKeys.SCALE).map { KfEdit(it.mt, null, it.t.toFloat() + by) }
        film.oneStep { editKeyframes(100, KfKeys.SCALE, shifted(0.4f)) }
        assertAll(listOf(0.4, 0.8, 1.2), times(100, KfKeys.SCALE))
        assertAll(listOf(100.0, 120.0, 140.0), values(100, KfKeys.SCALE))
        film.oneStep { editKeyframes(100, KfKeys.SCALE, shifted(-0.4f)) }
        assertAll(listOf(0.0, 0.4, 0.8), times(100, KfKeys.SCALE))
        assertAll(listOf(100.0, 120.0, 140.0), values(100, KfKeys.SCALE))
    }

    @Test fun typedValuesAreKeptToWhatThePropertyCanBe() {
        openWithKeys(KfKeys.OPACITY, 0.0 to 50.0, 1.0 to 60.0)
        val (a, b) = keys(100, KfKeys.OPACITY).map { it.mt }
        film.oneStep { editKeyframes(100, KfKeys.OPACITY, listOf(KfEdit(a, listOf(-20.0), null), KfEdit(b, listOf(300.0), 1.4f))) }
        assertAll(listOf(0.0, 100.0), values(100, KfKeys.OPACITY))
        assertAll(listOf(0.0, 1.4), times(100, KfKeys.OPACITY))
        val had = film.steps
        film.run { editKeyframes(100, KfKeys.OPACITY, listOf(KfEdit(a, null, null), KfEdit(b, emptyList(), null))) }
        film.run { setKeyframeValue(100, KfKeys.OPACITY, a, emptyList()) }
        film.run { deleteKeyframes(100, KfKeys.OPACITY, emptyList()) }
        assertEquals("nothing to change", had, film.steps)
        film.run { setKeyframeValue(100, KfKeys.OPACITY, a, listOf(33.0)) }
        assertEquals(33.0, values(100, KfKeys.OPACITY)[0], 1e-9)
        film.run { moveKeyframe(100, KfKeys.OPACITY, a, 9f) }
        assertEquals("a key moved past the clip stops on its last frame", 1.96, times(100, KfKeys.OPACITY).last(), 1e-4)
    }

    @Test fun deletingChosenKeyframesIsOneStepAndAMissingOneIsSaid() {
        openWithKeys(KfKeys.SCALE, 0.0 to 100.0, 0.4 to 120.0, 0.8 to 140.0)
        val mts = keys(100, KfKeys.SCALE).map { it.mt }
        film.oneStep { deleteKeyframes(100, KfKeys.SCALE, listOf(mts[0], mts[2], mts[0])) }
        assertAll(listOf(120.0), values(100, KfKeys.SCALE))
        val before = film.seq
        film.messages.clear()
        film.run { deleteKeyframe(100, KfKeys.SCALE, mts[0]) }
        assertEquals(before, film.seq)
        assertEquals(1, film.messages.size)
    }

    @Test fun resetTakesTheAnimationsAwayWithTheValues() {
        openWithKeys(KfKeys.SCALE, 0.0 to 130.0, 1.0 to 180.0)
        film.state.playhead = 0.5f
        film.run { setProps(100, x = 100f, y = 50f, rotation = 30f, opacity = 40f) }
        film.state.playhead = 0.5f
        film.oneStep { resetMotion(100) }
        val c = film.clip(100)
        assertTrue(c.kf.isEmpty())
        assertAll(listOf(640.0, 360.0, 100.0, 0.0, 100.0), listOf(c.x!!, c.y!!, c.scale, c.rotation, c.opacity))
        assertFalse(c.hasMotion(1280, 720))
    }

    // ---------------------------------------------------------------- the volume line

    @Test fun theVolumeLineFromFlatToShapedAndBack() {
        film.openFilm()
        film.run { setLevelLine(110, emptyList(), -99.0) }
        assertEquals("never under the slider's end", -60.0, film.clip(110).levelDb, 0.0)
        film.run { setLevelLine(110, emptyList(), -6.0) }
        film.run { addLevelKey(110, 0f) }
        film.run { addLevelKey(110, 1f) }
        // new points lie on the line
        assertAll(listOf(-6.0, -6.0), values(110, KfKeys.LEVEL))
        val mt = keys(110, KfKeys.LEVEL)[1].mt
        film.oneStep { moveLevelKey(110, mt, 1.52f, 40.0) }
        assertAll(listOf(0.0, 1.52), times(110, KfKeys.LEVEL))
        assertAll(listOf(-6.0, 15.0), values(110, KfKeys.LEVEL))
        film.oneStep { setLevelLine(110, keys(110, KfKeys.LEVEL).map { it.mt to it.v[0] - 3.0 }, 0.0) }
        assertAll(listOf(-9.0, 12.0), values(110, KfKeys.LEVEL))
        assertEquals(1.5, film.clip(110).at(0.76).levelDb, 0.05)
        for (k in keys(110, KfKeys.LEVEL)) film.run { deleteLevelKey(110, k.mt) }
        assertTrue(keys(110, KfKeys.LEVEL).isEmpty())
        assertNull("the picture has no part in it", film.clip(100).kf[KfKeys.LEVEL])
    }

    @Test fun theSavedLevelReportsItsEditOrThatNothingChanged() {
        film.openFilm()
        val said = ArrayList<Long>()
        film.run { setLevel(110, -12f) { said += it } }
        assertEquals(film.controller.snapshot.editSerial, said.single())
        film.run { setLevel(110, -12f) { said += it } }
        film.run { setLevel(999, -12f) { said += it } }
        assertEquals("the same value, and a clip that isn't there", listOf(-1L, -1L), said.drop(1))
        assertEquals(-12.0, film.clip(110).levelDb, 1e-6)
    }

    // ---------------------------------------------------------------- transitions

    private fun transitions() = film.seq.video[0].transitions

    @Test fun aCutTransitionFromAddedToRemoved() {
        film.openFilm()
        val added = ArrayList<Long>()
        film.oneStep { addCutTransition(101, "cross_dissolve", 1f) { added += it } }
        val x = transitions().single()
        assertEquals(100L to 101L, x.from to x.to)
        assertEquals(1.0, x.duration, 1e-6)
        film.run { addCutTransition(101, "push", 0.4f) { added += it } }
        assertEquals("the one there is chosen, no second one made", listOf(x.id, x.id), added)
        assertEquals("cross_dissolve", transitions().single().effect)

        film.oneStep { setTransitionType(x.id, "dip_to_black", true) }
        val y = transitions().single()
        assertEquals("dip_to_black" to true, y.effect to y.reverse)
        assertAll(listOf(x.start, x.duration), listOf(y.start, y.duration))
        val had = film.steps
        film.run { setTransitionType(y.id, "dip_to_black", true) }
        assertEquals("the same type again is no edit", had, film.steps)

        film.run { resizeTransition(y.id, 0.4f) }
        assertEquals(0.4, transitions().single().duration, 1e-6)
        film.run { removeTransition(y.id) }
        assertTrue(transitions().isEmpty())
    }

    @Test fun aTransitionThatCanNotChangeTypeIsStillThere() {
        film.openFilm()
        film.run { addCutTransition(101, "cross_dissolve", 1f) {} }
        val x = transitions().single()
        film.engine.refuse("sequence.applyVideoTransition", "no such effect") { it.getString("effect") == "broken" }
        film.messages.clear()
        film.run { setTransitionType(x.id, "broken", false) }
        val y = transitions().single()
        assertEquals("cross_dissolve", y.effect)
        assertAll(listOf(x.start, x.duration), listOf(y.start, y.duration))
        assertEquals(listOf(Str.t(R.string.projectcontroller_transition_change_failed)), film.messages.toList())
    }

    @Test fun fadesStayOnTheirSideOfTheCut() {
        film.openFilm()
        film.run { setFade(100, false, 0.4f) }
        val x = transitions().single()
        assertEquals("not a dissolve into the next clip", 100L to null, x.from to x.to)
        assertAll(listOf(1.6, 2.0), listOf(x.start, x.end))
        assertEquals(0.4f, film.controller.props(100)!!.fadeOut!!, 1e-4f)
        assertNull(film.controller.props(101)!!.fadeIn)
        film.run { setTransition(100, false, null) }
        assertTrue(transitions().isEmpty())
        film.run { setFade(110, true, 0.2f) }
        assertEquals("constant_power", film.seq.audio[0].transitions.single().effect)
    }

    // ---------------------------------------------------------------- titles

    @Test fun titlesFindAFreeTrackAndTypingIsOneStep() {
        film.openFilm()
        var first = -1L
        film.run { addTitle("Hej", 0.52f, "", 2.0) { first = it } }
        assertEquals(first, film.state.selected)
        assertEquals("over the film", listOf(first), film.seq.video[1].clips.map { it.id })
        assertEquals(0.52, film.clip(first).start, 1e-6)
        var second = -1L
        film.run { addTitle("  ", 1f, "", 2.0) { second = it } }
        assertNotEquals(first, second)
        assertEquals("the track was taken: a new one on top", 3, film.seq.video.size)
        assertEquals(Str.t(R.string.projectcontroller_default_title), film.clip(second).text!!.text)

        val typing = Any()
        val had = film.steps
        film.run { setTitle(first, "Hej d", null, null, null, typing) }
        film.run { setTitle(first, "Hej då\nvännen", null, null, null, typing) }
        assertEquals("one session, one step", had + 1, film.steps)
        assertEquals("Hej då\nvännen", film.clip(first).text!!.text)
        assertEquals("the timeline shows its first line", "Hej då", film.clip(first).name)
        film.run { undo() }
        assertEquals("Hej", film.clip(first).text!!.text)
        film.run { setTitle(first, null, null, 0x3366CC, null, null) }
        assertEquals(0x3366CC, film.controller.props(first)!!.textColor)
    }

    @Test fun commandsForAClipThatIsGoneDoNothing() {
        film.openFilm()
        val before = film.seq
        film.run {
            toggleAnimation(999, KfKeys.SCALE, 0f); toggleKeyframe(999, KfKeys.SCALE, 0f); applyZoomPreset(999, true)
            moveKeyframe(999, KfKeys.SCALE, 0, 1f); editKeyframes(999, KfKeys.SCALE, listOf(KfEdit(0, listOf(1.0), 1f)))
            addLevelKey(999, 0f); moveLevelKey(999, 0, 0f, 0.0); resetMotion(999); setTransition(999, true, 1f)
            setFade(999, true, 1f); setTransitionType(999, "push", false); addCutTransition(999, "push", 1f) { throw AssertionError("added") }
        }
        assertEquals(before, film.seq)
        assertEquals(0, film.steps)
        assertTrue(film.messages.toString(), film.messages.isEmpty())
        assertNull(film.controller.props(999))
    }
}
