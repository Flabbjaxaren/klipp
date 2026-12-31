package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90fChunkEdgesTest {
    private val uriOf: (Long) -> Uri? = { id -> Uri.parse("file:///media/$id.mp4") }
    private fun plan(total: Double, vararg layers: List<Seg>, origin: Double = 0.0) =
        LayerPlan(1280, 720, total, layers.mapIndexed { i, s -> Layer("V${layers.size - i}", s) }, origin = origin)
    private fun media(a: Double, b: Double, ramp: Ramp? = null, fx: SegFx? = null) =
        Seg(a, b - a, SegSrc.Media(1, 1.0, 1.0), null, ramp = ramp, fx = fx)
    private fun ramp(a: Double, b: Double) = Ramp(a, b, 0f, 1f)

    private fun parts(p: LayerPlan) = RenderCache.chunks(p, { null }, uriOf, 25.0, 720)

    private fun assertEdges(p: LayerPlan, vararg expected: Double) {
        val c = parts(p)
        assertEquals(expected.size - 1, c.size)
        c.forEachIndexed { i, x ->
            assertEquals(expected[i], x.a, 1e-6)
            assertEquals(expected[i + 1], x.b, 1e-6)
        }
    }

    @Test fun shortLastStretchJoinsPrevious() =
        assertEdges(plan(3.12, listOf(media(0.0, 3.0), media(3.0, 3.12))), 0.0, 3.12)

    @Test fun shortFirstStretchJoinsNext() =
        assertEdges(plan(3.0, listOf(media(0.0, 0.12), media(0.12, 3.0))), 0.0, 3.0)

    @Test fun shortGapJoinsNext() =
        assertEdges(plan(4.0, emptyList(), listOf(media(0.0, 2.0), media(2.12, 4.0))), 0.0, 2.0, 4.0)

    @Test fun shortTailWithEmptyLayerJoinsPrevious() =
        assertEdges(plan(2.12, emptyList(), listOf(media(0.0, 2.0))), 0.0, 2.12)

    @Test fun originAndTotalBoundTheChunks() =
        // 8 is too close to total, so the last piece is 5 s.
        assertEdges(plan(9.0, listOf(media(0.0, 12.0)), origin = 1.0), 1.0, 4.0, 9.0)

    @Test fun longPushStaysWholeWhileBothSidesSplit() {
        val out = SegFx(TransitionType.PUSH, false, false, 7.0, 15.0, 11.0, false)
        val inc = out.copy(incoming = true, over = true)
        // The segment boundary at 11 must not become a chunk edge.
        val top = listOf(media(7.0, 11.0, fx = inc), media(11.0, 15.0, fx = inc), media(15.0, 22.0))
        val bottom = listOf(media(0.0, 7.0), media(7.0, 11.0, fx = out), media(11.0, 15.0, fx = out))
        assertEdges(plan(22.0, top, bottom), 0.0, 4.0, 7.0, 15.0, 20.0, 22.0)
    }

    @Test fun rampChangesOnlyTheOverlappingChunk() {
        val plain = plan(20.0, listOf(media(0.0, 20.0)))
        val ramped = plan(20.0, listOf(media(0.0, 20.0, ramp = ramp(9.0, 10.0))))
        assertEdges(plain, 0.0, 4.0, 8.0, 12.0, 16.0, 20.0)
        assertEdges(ramped, 0.0, 4.0, 8.0, 12.0, 16.0, 20.0)
        val before = parts(plain)
        val after = parts(ramped)
        for (i in before.indices) {
            if (i == 2) {
                assertNotEquals(before[i].hash, after[i].hash)
                assertTrue(after[i].heavy)
            } else {
                assertEquals(before[i].hash, after[i].hash)
                assertEquals(before[i].heavy, after[i].heavy)
            }
        }
    }

    private fun clipOf(id: Long, a: Double, b: Double, reverse: Boolean = false, held: Boolean = false): ClipSnap =
        ClipSnap(id, 1, "media", a, b-a, 1.0, 1.0, null, reverse = reverse, hold = if (held) 1.0 else null)
    private fun seg(c: ClipSnap, a: Double = 0.0, b: Double = 12.0, ramp: Ramp? = null) =
        media(a, b, ramp).copy(clip = c)
    private fun whip(s: Seg) =
        s.copy(windows = listOf(SegFx(TransitionType.WHIP, false, false, 4.0, 8.0, 6.0, false)))
    private fun split(s: Seg) = parts(plan(12.0, listOf(whip(s))))

    @Test fun cleanPartsReuseLongerFileWithOffsets() {
        val c = clipOf(1, 0.0, 12.0)
        val plain = parts(plan(12.0, listOf(seg(c))))
        val full = plain[1].longer.first().first
        val p = split(seg(c))
        assertEquals(listOf(0.0, 4.0, 8.0), p.map { it.a })
        assertEquals(setOf(full to 0.0), p[0].longer.toSet())
        assertTrue(p[1].longer.isEmpty())
        assertEquals(setOf(full to 8.0), p[2].longer.toSet())
    }
    @Test fun rampBlocksOnlyThePartItTouches() {
        val p = split(seg(clipOf(1, 0.0, 12.0), ramp = ramp(0.0, 1.0)))
        assertTrue(p[0].longer.isEmpty())
        assertFalse(p[2].longer.isEmpty())
    }
    @Test fun outsideClipBoundsIsNotReused() {
        val p = split(seg(clipOf(1, 1.0, 11.0)))
        assertTrue(p.first().longer.isEmpty())
        assertTrue(p.last().longer.isEmpty())
    }
    @Test fun reverseAndHoldAreNotReused() {
        for (c in listOf(clipOf(1, 0.0, 12.0, reverse = true), clipOf(1, 0.0, 12.0, held = true)))
            assertTrue(split(seg(c)).all { it.longer.isEmpty() })
    }
    @Test fun reversedLayoutItemNamesOriginalAndPlayedFile() {
        val src = SegSrc.Media(2, 1.0, 1.0)
        val s = seg(clipOf(1, 0.0, 12.0, reverse = false).copy(item = 2, layoutItem = 1, reversedFile = true)).copy(src = src)
        val chunk = parts(plan(12.0, listOf(s))).first()
        assertEquals(setOf(uriOf(1), uriOf(2)), chunk.media)
    }
    @Test fun shortTailOfLowestClipJoinsPreviousPart() {
        val upper = listOf(seg(clipOf(3, 7.88, 10.0), 7.88, 10.0))
        val lower = listOf(seg(clipOf(1, 0.0, 8.0), 0.0, 8.0), seg(clipOf(2, 8.0, 12.0), 8.0, 12.0))
        val p = parts(plan(12.0, upper, lower))
        assertEquals(listOf(0.0, 4.0, 8.0, 10.0), p.map { it.a })
        assertEquals(8.0, p[1].b, 1e-6)
    }

    private fun times(step: Long, n: Int = 4) = List(n) { it * step }
    private fun whole(t: List<Long>?, len: Long? = null, step: Long = 0) = RenderCache.wholeVerdict(t, len, step)
    private val whole12 get() = seg(clipOf(1, 0.0, 12.0))

    @Test fun unlinkedKeysNeverCollideWithLinked() {
        val p = plan(12.0, listOf(whip(whole12)))
        val l = parts(p)
        val u = RenderCache.chunks(p, { null }, { null }, 25.0, 720)
        assertEquals(l.size, u.size)
        fun keys(h: String, o: List<Pair<String, Double>>) = o.map { it.first } + h
        val linked = l.flatMap { keys(it.hash, it.longer) }.toSet()
        assertTrue(u.flatMap { keys(it.hash, it.longer) }.none { it in linked })
        l.zip(u).forEach { (x, y) -> assertNotEquals(x.media, y.media) }
    }
    @Test fun laterRampOnlyBlocksBorrowingWhereItOverlaps() {
        val c = parts(plan(12.0, listOf(seg(clipOf(1, 0.0, 12.0), ramp = ramp(8.0, 10.0)))))
        assertEquals(listOf(true, true, false), c.map { it.longer.isNotEmpty() })
    }
    @Test fun windowsOutsideTheSegmentChangeNothing() {
        val out = listOf(-4.0 to 0.0, 12.0 to 16.0).map { (a, b) ->
            SegFx(TransitionType.WHIP, false, false, a, b, (a + b) / 2, false) }
        fun shape(s: Seg) = parts(plan(12.0, listOf(s))).map { listOf(it.a, it.b, it.hash, it.longer) }
        assertEquals(shape(whole12), shape(whole12.copy(windows = out)))
    }
    @Test fun planShorterThanMinChunkIsNotSplit() {
        val c = parts(plan(0.12, listOf(seg(clipOf(1, 0.0, 0.12), 0.0, 0.12))))
        assertEquals(1, c.size)
        c.forEach { assertEquals(0.0, it.a, 1e-6); assertEquals(0.12, it.b, 1e-6) }
    }
    @Test fun tooFewFramesAreNeverWhole() {
        assertNull(RenderCache.holeIn(listOf(0L)))
        listOf(null, emptyList(), listOf(0L)).forEach { assertFalse(whole(it)) }
    }
    @Test fun holeThresholdsAreExclusive() {
        assertTrue(whole(times(40_000) + listOf(620_000L, 660_000L)))  // gap = 500 ms
        assertFalse(whole(times(40_000) + listOf(620_001L, 660_001L)))
        assertTrue(whole(times(100_000) + 1_100_000L)) // low fps: gap = 8 steps
        assertFalse(whole(times(100_000) + 1_100_001L))
    }
    @Test fun endToleranceUsesTheLongerStep() {
        val t = times(40_000, 25)
        assertTrue(whole(t, 1_041_000))
        assertFalse(whole(t, 1_041_001))
        assertTrue(whole(t, 1_161_000, 100_000))
        assertFalse(whole(t, 1_161_001, 100_000))
    }
}
