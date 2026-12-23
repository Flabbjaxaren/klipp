package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/**
 * The tile a LUT's blue step lies in, worked out in the shaders: right also on a GPU whose division lands a hair beside the
 * whole number (the trial's beginner, Galaxy S22 Ultra: "log footage" turned the picture into a negative).
 */
class LutTileTest {
    @Test fun aDivisionALittleOffStillGivesTheTile() {
        for (tiles in 1..12) for (b in 0 until 65) for (err in listOf(1f - 2e-7f, 1f, 1f + 2e-7f)) {
            val ty = kotlin.math.floor((b + 0.5f) * (1f / tiles * err))
            assertEquals("$b of $tiles", b / tiles, ty.toInt())
            assertEquals(b % tiles, (b - ty * tiles).toInt())
        }
    }

    @Test fun noShaderDividesAWholeTileNumber() {
        val dir = listOf("src/main/java/se/gendut/klipp/engine", "app/src/main/java/se/gendut/klipp/engine").map(::File).first { it.isDirectory }
        for (f in listOf("Lut.kt", "Grade.kt", "GpuGrade.kt")) {
            val s = File(dir, f).readText()
            assertFalse(f, Regex("mod\\((i\\.b|tile),").containsMatchIn(s))
            assertFalse(f, Regex("floor\\((i\\.b|tile) /").containsMatchIn(s))
        }
    }
}
