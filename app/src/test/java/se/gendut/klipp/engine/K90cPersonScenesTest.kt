package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class K90cPersonScenesTest {
    private fun frame(t: Double, boxes: List<PersonBox>) = PersonFollow.Frame(t, boxes)
    private fun follow(f: List<PersonFollow.Frame>, at: Int, start: PersonBox) = PersonFollow.follow(f, at, start)

    // Heltal / 1024 ger exakta Float-värden.
    private fun box(x: Int, y: Int = 300, score: Float = 1f) =
        PersonBox(x / 1024f, y / 1024f, (x + 80) / 1024f, (y + 240) / 1024f, score)

    private fun scene(kind: Int, n: Int, v: Int, variant: Int): List<PersonFollow.Frame> = List(32) { i ->
        val x = 400 + v * i
        val boxes = ArrayList<PersonBox>()
        val hidden = (kind == 3 && i in 12..15) ||
            (kind == 5 && i in 6 until (if (variant == 0) 12 else 28))
        if (!hidden) boxes += box(x)
        if (kind == 4 && i % 3 == 1) boxes += box(x + 6, 304, 0.625f) // dubbeldetektion
        for (k in 1..n) {
            val side = if (k % 2 == 0) -1 else 1
            val rank = (k + 1) / 2
            val nx = when (kind) {
                0 -> x + side * rank * 180                    // gemensam panorering
                1 -> x + side * (rank * 144 - 12 * i)         // korsande
                2 -> x + side * rank * 56                     // tät grupp
                3 -> x + side * (rank * 168 - 12 * i)         // skymning
                4 -> x + side * rank * 140
                else -> 400 + side * rank * 150 + (v / 2) * i // återkomst
            }
            if (nx in 0..944) boxes += box(nx, 300 + k * 4)
        }
        if (i % 2 == 1) boxes.reverse() // ordningen i en frame ska inte spela roll
        frame(i * (variant + 1) / 16.0, boxes)
    }

    private fun check(name: String, frames: List<PersonFollow.Frame>, start: PersonBox): List<Pair<Double, PersonBox>> {
        val forward = follow(frames, 0, start)
        val end = frames.last().t
        val reversed = frames.asReversed().map { frame(end - it.t, it.boxes) }
        val backward = follow(reversed, reversed.lastIndex, start)
        assertEquals(name, forward, backward.asReversed().map { (end - it.first) to it.second })
        forward.zipWithNext { a, b -> assertTrue("$name: tidsordning", a.first < b.first) }
        for ((t, b) in forward) {
            assertTrue("$name: ej observerad vid $t", b in frames.single { it.t == t }.boxes)
        }
        return forward
    }

    @Test fun scenesAreSymmetricInTime() {
        var scenes = 0
        for (kind in 0..5) for (n in 1..4) for (v in listOf(-8, -3, 0, 3, 8)) for (variant in 0..1) {
            val name = "kind=$kind n=$n v=$v variant=$variant"
            val track = check(name, scene(kind, n, v, variant), box(400))
            if (kind == 0) assertEquals(name, List(32) { it * (variant + 1) / 16.0 to box(400 + v * it) }, track)
            scenes++
        }
        assertEquals(240, scenes)
    }

    @Test fun simpleCaseIsFollowedAllTheWay() {
        val frames = List(32) { frame(it / 16.0, listOf(box(200 + 4 * it), box(800))) }
        val expected = List(32) { it / 16.0 to box(200 + 4 * it) }
        assertEquals(expected, follow(frames, 0, box(200)))
        assertEquals(expected, follow(frames, 31, box(324)))
    }
}
