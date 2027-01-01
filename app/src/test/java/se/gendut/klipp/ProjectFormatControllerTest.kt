package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.SaveOutcome

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class ProjectFormatControllerTest {
    @get:Rule val film = ProjectCoverageFixture()

    @Test fun futureSideCannotBeOpenedRenamedOrOverwritten() {
        film.write("future")
        val project = film.project("future").readBytes()
        val side = film.side("future")
        val bytes = JSONObject(side.readText()).put("minReader", 2).put("newData", "keep").toString().toByteArray()
        side.writeBytes(bytes)
        film.run { openProject("future") }
        assertNotEquals("future", film.controller.currentId)
        assertTrue(film.messages.toString(), film.messages.any { it.contains(Str.t(R.string.projectcontroller_format_newer)) })
        film.run { renameProject("future", "Changed") }
        film.call { save() }
        assertArrayEquals(bytes, side.readBytes())
        assertArrayEquals(project, film.project("future").readBytes())
    }

    @Test fun legacyProjectIsMarkedAndReopens() {
        film.openFilm()
        val before = film.seq
        assertEquals(SaveOutcome.SAVED, film.call { save() })
        assertEquals(1, JSONObject(film.side("film").readText()).getInt("minReader"))
        film.restart()
        film.run { restore() }
        assertEquals(before, film.seq)
    }

    private fun legacy() {
        film.write("legacy")
        val file = film.project("legacy")
        file.writeText(JSONObject(file.readText()).put("legacySchema", 16).toString())
    }

    @Test fun migratedOriginalsPrecedeFirstSave() {
        legacy()
        val timeline = film.project("legacy").readBytes()
        val metadata = film.side("legacy").readBytes()
        film.run { openProject("legacy") }
        assertEquals("legacy", film.controller.currentId)
        val copies = film.dir.resolve("versions/legacy").listFiles()!!.filter { it.name.startsWith("original-v16-") }
        assertEquals(SaveOutcome.SAVED, film.call { save() })
        assertArrayEquals(timeline, copies.single { it.name.endsWith(".fcproj") }.readBytes())
        assertArrayEquals(metadata, copies.single { it.name.endsWith(".media.json") }.readBytes())
    }

    @Test fun failingToKeepOriginalsBlocksMigrationAndSubsequentSave() {
        legacy()
        val timeline = film.project("legacy").readBytes()
        val metadata = film.side("legacy").readBytes()
        film.dir.resolve("versions").mkdirs()
        film.dir.resolve("versions/legacy").writeText("blocks directory creation")
        film.run { openProject("legacy") }
        assertNotEquals("legacy", film.controller.currentId)
        film.call { save() }
        assertArrayEquals(timeline, film.project("legacy").readBytes())
        assertArrayEquals(metadata, film.side("legacy").readBytes())
    }

    @Test fun failedMigrationRestoresThePreviousEngineBeforeItCanSave() {
        film.openFilm()
        film.run { move(film.ui(101), 3f, ProjectCoverageFilm.V1, false) }
        assertEquals(SaveOutcome.SAVED, film.call { save() })
        val timeline = film.project("film").readBytes()
        // The controller saves on departure and updates only the modification timestamp.
        fun metadata() = JSONObject(film.side("film").readText()).apply {
            getJSONObject("meta").remove("modified")
        }.toString()
        val side = metadata()
        legacy()
        film.dir.resolve("versions").mkdirs()
        film.dir.resolve("versions/legacy").writeText("blocks directory creation")
        film.run { openProject("legacy") }
        assertEquals("film", film.controller.currentId)
        assertEquals(SaveOutcome.SAVED, film.call { save() })
        assertArrayEquals(timeline, film.project("film").readBytes())
        assertEquals(side, metadata())
        film.restart()
        film.run { restore() }
        assertEquals("film", film.controller.currentId)
        assertEquals(3.0, film.clip(101).start, 0.0)
    }

    @Test fun restoringFutureVersionCreatesNoProject() {
        film.openFilm()
        val version = film.dir.resolve("versions/film").apply { mkdirs() }
        film.project("film").copyTo(version.resolve("123.fcproj"))
        val side = version.resolve("123.media.json")
        val bytes = """{"minReader":2}""".toByteArray()
        side.writeBytes(bytes)
        fun projects() = film.dir.listFiles()!!.filter { it.extension == "fcproj" }.toSet()
        val before = projects()
        film.run { restoreVersion("film", 123L) }
        assertEquals(before, projects())
        assertArrayEquals(bytes, side.readBytes())
        assertEquals("film", film.controller.currentId)
        assertTrue(film.messages.toString(), film.messages.any { it.contains(Str.t(R.string.projectcontroller_format_newer)) })
    }
}
