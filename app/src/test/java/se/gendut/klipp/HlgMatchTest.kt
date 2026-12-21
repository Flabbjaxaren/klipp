package se.gendut.klipp

import kotlin.math.pow
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.GradeNode
import org.junit.Assert.*
import org.junit.Test
import se.gendut.klipp.engine.HlgMatch
import se.gendut.klipp.engine.HlgMatch.Sample

class HlgMatchTest {
    @Test fun onlyIdenticalFullFrameFilmLooksAllowAutomaticMatching() {
        val n = GradeNode(1, film = Film())
        fun grade(node: GradeNode) = ClipGrade(nodes = listOf(node))
        val a = grade(n)
        assertTrue(HlgMatch.compatible(a, grade(n.copy(id = 3))))
        assertFalse(HlgMatch.compatible(a, null))
        assertFalse(HlgMatch.compatible(a, grade(n.copy(film = Film(gamma = 1.2f)))))
        for (different in listOf(n.copy(sat = .8f), n.copy(mix = .5f), n.copy(film = Film(effectsOnly = true)))) {
            assertFalse(HlgMatch.compatible(grade(different), grade(different)))
        }
    }

    private val scene = DoubleArray(144) { ((it * 31) % 17) / 4.0 }

    @Test fun matchingFollowsMeasuredLightInEitherDirection() {
        for (target in listOf(.03, .05, .09)) {
            val power = checkNotNull(HlgMatch.estimate(Sample(scene, .05),
                Sample(DoubleArray(144) { scene[it]*.9 + .2 }, target)))
            assertEquals(target, .05.pow(power), 1e-8)
        }
    }

    @Test fun differentShotsAndUnreliableReferencesAreSkipped() {
        val a = Sample(scene,.05)
        assertNull(HlgMatch.estimate(a, Sample(scene.reversedArray(),.07)))
        assertNull(HlgMatch.estimate(a, Sample(DoubleArray(144) { 1.0 },.08)))
        for (level in listOf(0.0, .001, .2, 1.0)) assertNull(HlgMatch.estimate(a, Sample(scene,level)))
    }
}
