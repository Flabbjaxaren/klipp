package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Keyframe lookups find their segment by binary search and evaluate a position's x and y with one search and one ease.
 * The timeline's volume line and waveform evaluate a clip's level at hundreds of points per draw on the UI thread, and
 * the audio thread evaluates a piece's level and its track's automation about 1,500 times a second; a ducked music bed
 * under a long interview carries hundreds of level keys, and every lookup scanned them from the first. The values must
 * stay exactly what the linear scan gave (bit for bit) for every list sorted by time, as every source hands them over.
 */
class KeyframeLookupTest {
    /** A list that counts how often its elements are read. */
    private class Counting<T>(private val items: List<T>) : AbstractList<T>() {
        var gets = 0
        override val size get() = items.size
        override fun get(index: Int): T { gets++; return items[index] }
    }

    private val interps = listOf("Linear", "Hold", "EaseIn", "EaseOut", "Bezier", "AutoBezier", "ContinuousBezier")

    /** [n] keys at increasing times, interpolations and influences mixed, with two components (x, y). */
    private fun keys(n: Int, rnd: Random = Random(7)): List<Kf> = (0 until n).map { i ->
        Kf(i.toLong(), i * 0.5, listOf(rnd.nextDouble(-100.0, 100.0), rnd.nextDouble(-100.0, 100.0)), interps[i % interps.size],
            rnd.nextDouble(0.0, 1.0), rnd.nextDouble(0.0, 1.0))
    }

    /** The reads a logarithmic lookup may need over [n] keys (search, its check and the boundary keys). */
    private fun bound(n: Int) = 2 * kotlin.math.ceil(kotlin.math.log2(n.toDouble())).toInt() + 8

    @Test
    fun valueAtIsLogarithmic() {
        val n = 10_000
        for (t in listOf(0.75, (n - 2) * 0.5 + 0.25, n * 0.25 + 0.1)) for (reversed in listOf(false, true)) {
            val list = Counting(keys(n))
            list.valueAt(t, 0, reversed)
            assertTrue("valueAt($t) read ${list.gets} keys of $n", list.gets <= bound(n))
        }
    }

    @Test
    fun positionIsOneLookupForXAndY() {
        val n = 10_000
        val list = Counting(keys(n))
        val c = ClipSnap(1, 1, "c", 0.0, n * 0.5, 0.0, 1.0, null, kf = mapOf(KfKeys.POSITION to list))
        c.at((n - 2) * 0.5 + 0.25)
        assertTrue("position read ${list.gets} keys of $n for x and y", list.gets <= bound(n))
    }

    @Test
    fun volumeAtIsLogarithmic() {
        val n = 10_000
        for (t in listOf(0.25, (n - 2) * 0.5 + 0.25, n * 0.25 + 0.1)) {
            val list = Counting((0 until n).map { it * 0.5 to (it % 13) - 6.0 })
            TrackSnap(1, "A1", false, false, emptyList(), volKf = list).volumeAt(t)
            assertTrue("volumeAt($t) read ${list.gets} points of $n", list.gets <= bound(n))
        }
    }

    // --- The linear lookups as they were, the oracle for bit-identical values ---

    private fun refValueAt(k: List<Kf>, t: Double, i: Int, reversed: Boolean): Double? {
        if (k.isEmpty()) return null
        if (t <= k.first().t) return k.first().v.getOrNull(i)
        if (t >= k.last().t) return k.last().v.getOrNull(i)
        for (j in 0 until k.size - 1) {
            val a = k[j]; val b = k[j + 1]
            if (t >= a.t && t < b.t) {
                val va = a.v.getOrNull(i) ?: return null
                val vb = b.v.getOrNull(i) ?: return va
                val p = if (b.t > a.t) (t - a.t) / (b.t - a.t) else 1.0
                if (!reversed) return va + (vb - va) * ease(a.interp, a.outInf, b.interp, b.inInf, p)
                if (p <= 0.0) return va
                return vb + (va - vb) * ease(b.interp, b.outInf, a.interp, a.inInf, 1 - p)
            }
        }
        return k.last().v.getOrNull(i)
    }

    private fun refVolumeAt(k: List<Pair<Double, Double>>, t: Double, fader: Double): Double {
        if (k.isEmpty()) return fader
        if (t <= k.first().first) return k.first().second
        if (t >= k.last().first) return k.last().second
        val i = k.indexOfLast { it.first <= t }
        val a = k[i]; val b = k[i + 1]
        val f = (t - a.first) / (b.first - a.first).coerceAtLeast(1e-9)
        return a.second + (b.second - a.second) * f
    }

    private fun same(what: String, want: Double?, got: Double?) {
        assertEquals(what, want?.toRawBits(), got?.toRawBits())
    }

    /**
     * Random sorted keys as the bridge can send them: repeated times, a key at -0.0, a NaN time (sorted last), keys
     * with zero, one or two components, every interpolation with random influences.
     */
    private fun messyKeys(n: Int, rnd: Random): List<Kf> {
        var t = rnd.nextDouble(-5.0, 5.0)
        return (0 until n).map { i ->
            if (rnd.nextInt(5) != 0) t += rnd.nextDouble(0.0, 2.0)
            val time = when {
                i == n / 3 -> Double.NaN
                i == n / 2 -> -0.0
                else -> t
            }
            val comps = when (rnd.nextInt(10)) { 0 -> 0; 1 -> 1; else -> 2 }
            Kf(i.toLong(), time, List(comps) { rnd.nextDouble(-500.0, 500.0) }, interps[rnd.nextInt(interps.size)],
                rnd.nextDouble(-0.2, 1.2), rnd.nextDouble(-0.2, 1.2))
        }.sortedBy { it.t }
    }

    /** Times to look up: before, after, on every key, -0.0, NaN, random ones, forward and jumping back. */
    private fun probes(k: List<Kf>, rnd: Random): List<Double> {
        val ts = k.map { it.t }.filter { !it.isNaN() }
        val lo = ts.minOrNull() ?: 0.0; val hi = ts.maxOrNull() ?: 1.0
        val random = List(400) { rnd.nextDouble(lo - 1, hi + 1) }
        return listOf(lo - 10, hi + 10, -0.0, 0.0, Double.NaN) + ts + random.sorted() + random.sorted().reversed() + random
    }

    @Test
    fun valuesMatchTheLinearLookup() {
        val rnd = Random(2026)
        for (n in listOf(1, 2, 3, 5, 100, 1_000, 10_000)) for (round in 0 until 3) {
            val k = messyKeys(n, rnd)
            for (t in probes(k, rnd)) for (reversed in listOf(false, true)) {
                for (i in 0..2) same("n=$n t=$t i=$i rev=$reversed", refValueAt(k, t, i, reversed), k.valueAt(t, i, reversed))
                val c = ClipSnap(1, 1, "c", 0.0, 10.0, 0.0, 1.0, null, x = 11.0, y = 22.0, reverse = reversed,
                    kf = mapOf(KfKeys.POSITION to k))
                val at = c.at(t)
                same("x n=$n t=$t rev=$reversed", refValueAt(k, t, 0, reversed) ?: 11.0, at.x)
                same("y n=$n t=$t rev=$reversed", refValueAt(k, t, 1, reversed) ?: 22.0, at.y)
            }
        }
        same("no keys", null, emptyList<Kf>().valueAt(1.0))
    }

    @Test
    fun volumeMatchesTheLinearLookup() {
        val rnd = Random(4)
        for (n in listOf(1, 2, 3, 100, 1_000, 10_000)) for (round in 0 until 3) {
            var t = rnd.nextDouble(-5.0, 5.0)
            // sorted and NaN-free, as Engine.kt hands them over; repeated times included
            val k = (0 until n).map {
                if (rnd.nextInt(4) != 0) t += rnd.nextDouble(0.0, 2.0)
                t to rnd.nextDouble(-60.0, 12.0)
            }.sortedBy { it.first }
            val track = TrackSnap(1, "A1", false, false, emptyList(), volumeDb = -3.0, volKf = k)
            val ts = k.map { it.first }
            val random = List(400) { rnd.nextDouble(ts.first() - 1, ts.last() + 1) }
            for (q in listOf(ts.first() - 10, ts.last() + 10, -0.0, 0.0) + ts + random.sorted() + random.sorted().reversed())
                same("n=$n t=$q", refVolumeAt(k, q, -3.0), track.volumeAt(q))
        }
        same("no automation", -3.0, TrackSnap(1, "A1", false, false, emptyList(), volumeDb = -3.0).volumeAt(1.0))
    }
}
