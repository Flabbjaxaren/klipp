package se.gendut.klipp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.K75SoundFilm.MUSIC
import se.gendut.klipp.K75SoundFilm.clip
import se.gendut.klipp.K75SoundFilm.track

/**
 * Two edits that could harm the film: "Remove filler words" cut out words that mean something ("Jag ringer er i morgon",
 * "um zehn Uhr"), and *Fade out at the end* stopped halfway when its sheet closed, or went on into the next project.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class FillersAndEndFadeTest {
    @get:Rule val film = ProjectCoverageFixture()

    // ---- filler words

    /** The filler words the engine is asked to cut, with one stored transcript per language in [languages]. */
    private fun fillers(vararg languages: String, tracks: List<Long>? = null): List<String> {
        film.engine.answer("transcript.inspect") {
            JSONObject().put("words", JSONArray()).put("items", JSONArray(languages.mapIndexed { i, l -> JSONObject().put("item", i + 1L).put("language", l) }))
        }
        film.engine.answer("transcript.removeFillers") { JSONObject().put("removed", 0) }
        film.run { removeFillers(tracks) }
        return film.engine.calls("transcript.removeFillers").last().getJSONArray("fillers").let { a -> List(a.length()) { a.getString(it) } }
    }

    /** The words of [sentence] that go: matched whole, in lower case and without punctuation around them, as the engine does. */
    private fun cut(sentence: String, fillers: List<String>) = sentence.split(' ').filter { w -> w.trim { !it.isLetterOrDigit() }.lowercase() in fillers }

    @Test fun wordsThatMeanSomethingStayInTheFilm() {
        film.openFilm()
        val said = listOf(
            "sv" to "Jag ringer er i morgon.", "sv" to "Är det er bil? Mm. Mhm.", "sv" to "Skruven är 5 mm lång.",
            "de" to "Er kommt um zehn Uhr, um zu helfen.", "de" to "Sie kehrte um.", "da" to "Det er godt.", "no" to "Hun er her.",
            "pt" to "Um dia comprei um carro.", "en" to "She went to the ER.", "en" to "The battery holds 5 Ah.",
            // (the language on automatic: it isn't known)
            "" to "Jag ringer er i morgon.", "" to "Wir treffen uns um acht.",
        )
        for ((language, sentence) in said) assertEquals("$language: $sentence", emptyList<String>(), cut(sentence, fillers(language)))
    }

    @Test fun hesitationsAreStillCut() {
        film.openFilm()
        assertEquals(listOf("eh,", "Öh", "öhm"), cut("Jag eh, tänkte. Öh ja öhm nej", fillers("sv")))
        assertEquals(listOf("Äh,", "ähm"), cut("Äh, wir ähm gehen", fillers("de")))
        assertEquals(listOf("Uh,", "erm", "hmm"), cut("Uh, we erm could hmm go", fillers("")))
        assertEquals(listOf("Um,", "um"), cut("Um, we could um go", fillers("en")))
    }

    @Test fun umGoesOnlyWhenEveryTranscriptIsEnglish() {
        film.openFilm()
        assertTrue("um" in fillers("en", "en"))
        for (other in listOf("de", "pt", "sv", "")) assertEquals("with \"$other\" beside it", false, "um" in fillers("en", other))
        assertEquals("no transcript", false, "um" in fillers())
        film.engine.refuse("transcript.inspect", "can't be read")
        assertEquals("not known", false, "um" in fillers("en"))
    }

    @Test fun theChosenTracksAreStillTheOnesLookedThrough() {
        film.openFilm()
        fillers("sv", tracks = listOf(20L))
        assertEquals("[20]", film.engine.calls("transcript.removeFillers").last().getJSONArray("tracks").toString())
        fillers("sv")
        assertEquals("every track", false, film.engine.calls("transcript.removeFillers").last().has("tracks"))
        film.engine.answer("klipp.removePauses") { JSONObject().put("removed", 0) }
        film.run { removePauses(0.8, 0.15, listOf(20L)) }
        val p = film.engine.calls("klipp.removePauses").single()
        assertEquals(Triple(0.8, 0.15, "[20]"), Triple(p.getDouble("minSeconds"), p.getDouble("keepSeconds"), p.getJSONArray("tracks").toString()))
    }

    // ---- the fade at the film's end

    private val other = 300L

    /** Two sounds running on past the picture's end (5 s), on A2 and A3. */
    private fun twoSounds(c: JSONObject) {
        c.k75Track(1).k75Add(clip(MUSIC, 0.0, 8.0))
        c.k75Audio().put(track(22, "A3", clip(other, 0.0, 8.0)))
    }

    /** [then] is done as the engine is asked for [id] (which it does all the same). */
    private fun during(id: String, then: (JSONObject) -> Unit) = film.engine.refuse(id, "") { then(it); false }

    private fun fadesOut() = film.seq.audio.flatMap { it.transitions }.filter { it.to == null }.mapNotNull { it.from }

    /** The fade asked for by a sheet that closes as the engine is asked for [at]. */
    private fun fadeAndCloseAt(at: String, on: Boolean) {
        var sheet: Job? = null
        during(at) { sheet?.cancel() }
        film.call { coroutineScope { sheet = launch { fadeSoundsAtEnd(listOf(MUSIC, other), 5.0, on) } } }
        film.engine.accept()
        assertTrue("the sheet closed", checkNotNull(sheet).isCancelled)
    }

    @Test fun aSheetClosedHalfwayLeavesNoHalfFade() {
        film.openSoundFilm(change = ::twoSounds)
        val before = film.seq
        val had = film.steps
        fadeAndCloseAt("timeline.trim", on = true)
        assertEquals("both sounds end with the picture", listOf(5.0, 5.0), listOf(film.clip(MUSIC).duration, film.clip(other).duration))
        assertEquals("and both fade out", listOf(MUSIC, other), fadesOut())
        assertEquals("one step", had + 1, film.steps)
        val faded = film.seq
        film.run { undo() }
        assertEquals("all of it taken back", before, film.seq)
        film.run { redo() }
        assertEquals(faded, film.seq)
    }

    @Test fun theFadesAreAllTakenAwayWhenTheSheetClosesHalfway() {
        film.openSoundFilm(change = ::twoSounds)
        film.call { fadeSoundsAtEnd(listOf(MUSIC, other), 5.0, true) }.getOrThrow()
        val had = film.steps
        fadeAndCloseAt("sequence.removeTransition", on = false)
        assertEquals(emptyList<Long>(), fadesOut())
        assertEquals(had + 1, film.steps)
    }

    @Test fun aFadeStillWaitingWhenTheSheetClosesIsNotMade() {
        film.openSoundFilm(change = ::twoSounds)
        var waiting: Job? = null
        during("timeline.trim") { waiting?.cancel() }
        film.call { coroutineScope {
            launch { fadeSoundsAtEnd(listOf(MUSIC), 5.0, true) }
            waiting = launch { fadeSoundsAtEnd(listOf(other), 5.0, true) }
        } }
        assertEquals(listOf(MUSIC), fadesOut())
        assertEquals(8.0, film.clip(other).duration, 1e-6)
        film.engine.accept()
        // (the lock is free again)
        assertEquals(1, film.call { fadeSoundsAtEnd(listOf(other), 5.0, true) }.getOrThrow())
    }

    @Test fun aFadeWaitingOutAProjectSwitchLeavesTheNextProjectAlone() {
        film.openSoundFilm(change = ::twoSounds)
        // another project, with the same clip numbers
        film.write("next", "Nästa") { c -> c.getJSONArray("media").put(K75SoundFilm.song()); twoSounds(c) }
        val saving = CompletableDeferred<Unit>()
        during("file.save") { saving.complete(Unit) }
        val r = film.call {
            openProject("next")
            // (the switch saves the project it leaves: it has the lock)
            saving.await()
            assertEquals("film", currentId)
            fadeSoundsAtEnd(listOf(MUSIC, other), 5.0, true)
        }
        assertEquals("next", film.controller.currentId)
        assertEquals(0, r.getOrThrow())
        assertEquals(0, film.engine.calls("timeline.trim").size)
        assertEquals(listOf(8.0, 8.0), listOf(film.clip(MUSIC).duration, film.clip(other).duration))
        assertEquals(emptyList<Long>(), fadesOut())
        assertEquals("no step in the new project", false, Str.t(R.string.simple_undo_fade_end) in film.engine.labels)
        // and a fade asked for in it is made
        assertEquals(2, film.call { fadeSoundsAtEnd(listOf(MUSIC, other), 5.0, true) }.getOrThrow())
    }
}
