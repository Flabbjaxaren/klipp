package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.FaceFollow
import kotlin.math.abs
import kotlin.math.hypot

/**
 * A false first detection used to lock face following for the rest of the clip: the follower took the first face a
 * wide search found near the window as the chosen face, and when that was a false detection – seen once, never again –
 * it kept looking where it had been, and the real face, a few face sizes away, was outside its gate for good (Tears of
 * Steel cut as 8-bit HEVC, 10-bit HLG and PQ, and portrait: the same on the CPU and the GPU). Now a face chosen from the
 * window counts only once it has been seen [FaceFollow.CONFIRM_HITS] times; one unseen for [FaceFollow.TENTATIVE_HOLD]
 * frames before that is let go, its frames withdrawn, and the window searched again. A confirmed face is still never
 * exchanged for another one elsewhere.
 *
 * MediaPipe is stood in for by [look]: it finds the faces in the requested crop that are big enough there, all faces in
 * a wide search's square, and – only in wide searches – the false detections given for that frame.
 */
class FaceFalseStartTest {
    private class Face(val x: Double, val y: Double, val size: Double)

    private fun obs(f: Face) = FaceFollow.Obs(f.x, f.y, f.size, 0.0, FloatArray(10))

    /** What the landmarker would return for [req]: a face in the crop when it is at least [minPx] (RMS radius) in its 256 px. */
    private fun look(req: FaceFollow.Request, faces: List<Face>, falseHits: List<Face>, minPx: Double = 8.0): List<FaceFollow.Obs> {
        val seen = ArrayList<Face>()
        for (f in faces) {
            val inCrop = abs(f.x - req.cx) < req.side / 2 && abs(f.y - req.cy) < req.side / 2 && f.size * 256 / req.side >= minPx
            val inSearch = req.search?.let { s -> abs(f.x - s[0]) <= s[2] && abs(f.y - s[1]) <= s[2] } ?: false
            if (inCrop || inSearch) seen += f
        }
        if (req.search != null) seen += falseHits
        return seen.map(::obs)
    }

    /**
     * Follows [frames] frames (1-based) of a scene – [scene] gives the faces in a frame, [falseHits] the false detections
     * a wide search makes in it – keeping what the follower gives and dropping withdrawn frames, as WindowTracker does.
     */
    private fun follow(w: Int, h: Int, want: DoubleArray, frames: Int, scene: (Int) -> List<Face>, falseHits: (Int) -> List<Face> = { emptyList() }): List<FaceFollow.Obs?> {
        val f = FaceFollow.Follower(w, h, want[0], want[1], want[2])
        val out = ArrayList<FaceFollow.Obs?>()
        for (i in 1..frames) {
            out += f.step(look(f.request(), scene(i), falseHits(i)))
            for (k in f.withdrawn) out[k - 1] = null
        }
        return out
    }

    private fun at(o: FaceFollow.Obs?, x: Double, y: Double, tol: Double = 1.0) = o != null && hypot(o.cx - x, o.cy - y) <= tol

    /**
     * The case as recorded on the phone (tos_hevc8, follow face · fill frame, 1280×534 analysed): nothing in the first
     * 15 frames, a single false face at (657, 328), size 32, in the wide search of frame 16, a tiny false one (733, 240,
     * 9) in a later search, and the real face from frame 41 to 65 at (750…825, ~248), size 25–28 – which the old follower
     * never took (3.8 face sizes from the false one, its gate stops at 3). Frames 66–121 had no face; a small one, half
     * the size, at frame 122.
     */
    private val recorded = mapOf(
        41 to Face(750.0, 249.0, 25.0), 42 to Face(761.0, 249.0, 25.0), 43 to Face(770.0, 248.0, 25.0), 44 to Face(777.0, 248.0, 25.0),
        45 to Face(783.0, 248.0, 26.0), 46 to Face(787.0, 248.0, 26.0), 47 to Face(792.0, 249.0, 27.0), 48 to Face(794.0, 249.0, 27.0),
        49 to Face(796.0, 250.0, 27.0), 50 to Face(797.0, 249.0, 27.0), 51 to Face(797.0, 247.0, 27.0), 52 to Face(798.0, 245.0, 27.0),
        53 to Face(798.0, 244.0, 27.0), 54 to Face(798.0, 245.0, 27.0), 55 to Face(799.0, 245.0, 26.0), 56 to Face(801.0, 244.0, 28.0),
        57 to Face(803.0, 242.0, 28.0), 58 to Face(805.0, 241.0, 27.0), 59 to Face(807.0, 240.0, 28.0), 60 to Face(810.0, 241.0, 28.0),
        61 to Face(812.0, 242.0, 27.0), 62 to Face(813.0, 245.0, 27.0), 63 to Face(815.0, 248.0, 27.0), 64 to Face(819.0, 250.0, 26.0),
        65 to Face(825.0, 252.0, 27.0), 122 to Face(585.0, 261.0, 13.0),
    )

    @Test fun aFalseFirstDetectionNoLongerLocksTheFollower() {
        val falseFace = Face(657.0, 328.0, 32.0)
        val picks = follow(1280, 534, doubleArrayOf(640.0, 267.0, 640.0), 130,
            scene = { listOfNotNull(recorded[it]) },
            falseHits = { when (it) { 16 -> listOf(falseFace); 32 -> listOf(Face(733.0, 240.0, 9.0)); else -> emptyList() } })
        // the real face is taken at the first wide search after it appears and followed to its last frame
        val found = (41..65).filter { picks[it - 1] != null }
        assertTrue("real face found in ${found.size} of its 25 frames: $found", found.size >= 20)
        for (i in found) assertTrue("frame $i on the real face", at(picks[i - 1], recorded[i]!!.x, recorded[i]!!.y))
        assertTrue("found to its last frame", picks[64] != null)
        assertNull("the false face's frame is withdrawn", picks[15])
        assertTrue("never on the false face", picks.none { at(it, falseFace.x, falseFace.y) })
        // and the small face later is not it (half its size)
        assertNull(picks[121])
    }

    /** The chosen face, near the window, is taken once a false face that was nearer goes; another person never is. */
    @Test fun afterAFalseStartTheFaceInTheWindowIsTakenNotAnotherPerson() {
        val chosen = Face(700.0, 267.0, 28.0)
        val other = Face(200.0, 267.0, 30.0)
        val falseFace = Face(650.0, 270.0, 30.0)
        val picks = follow(1280, 534, doubleArrayOf(640.0, 267.0, 80.0), 90,
            scene = { listOf(chosen, other) },
            falseHits = { if (it == 1) listOf(falseFace) else emptyList() })
        for (i in 10..90) assertTrue("frame $i on the chosen face", at(picks[i - 1], chosen.x, chosen.y))
        assertTrue("never on the other person", picks.none { at(it, other.x, other.y) })
        assertNull("the false face's frame is withdrawn", picks[0])
        assertTrue("never on the false face", picks.none { at(it, falseFace.x, falseFace.y) })
    }

    /** A real face missed for a few frames right after it was first seen is let go, found again and followed. */
    @Test fun aRealFaceMissedRightAfterItWasFirstSeenIsFollowed() {
        val face = Face(600.0, 267.0, 30.0)
        val picks = follow(1280, 534, doubleArrayOf(600.0, 267.0, 60.0), 90, scene = { if (it in 2..6) emptyList() else listOf(face) })
        for (i in 7..90) assertTrue("frame $i", at(picks[i - 1], face.x, face.y))
        assertTrue(picks.all { it == null || at(it, face.x, face.y) })
    }

    /**
     * A confirmed face lost for good (a cut to the reverse shot) is not exchanged for the face that appears elsewhere,
     * however long it is gone: without its appearance that would be another person as often as the same one.
     */
    @Test fun aConfirmedFaceIsNeverExchangedForAFaceElsewhere() {
        val a = Face(400.0, 267.0, 30.0)
        val b = Face(900.0, 267.0, 30.0)
        val picks = follow(1280, 534, doubleArrayOf(400.0, 267.0, 60.0), 150, scene = { if (it <= 60) listOf(a) else listOf(b) })
        for (i in 1..60) assertTrue("frame $i on A", at(picks[i - 1], a.x, a.y))
        assertTrue("B never taken", (61..150).all { picks[it - 1] == null })
    }

    /** A face confirmed and then hidden for a while is taken again where it reappears, as before. */
    @Test fun aConfirmedFaceHiddenForAWhileIsTakenAgain() {
        val a = Face(500.0, 267.0, 30.0)
        val picks = follow(1280, 534, doubleArrayOf(500.0, 267.0, 60.0), 120, scene = { if (it in 40..70) emptyList() else listOf(a) })
        for (i in 1..39) assertNotNull("frame $i", picks[i - 1])
        for (i in 71..120) assertTrue("frame $i", at(picks[i - 1], a.x, a.y))
        assertEquals(0, (40..70).count { picks[it - 1] != null })
    }

    /**
     * Recorded on the phone (tos_sdr10 on the CPU): a still face at (598, 148), size 35, whose landmarks jumped 21 px
     * down for one frame (598, 169). The jump gave the face a velocity, the prediction ran down the picture, the face –
     * still at 148 – fell outside the gate the next frame and became another face's track for good: 34 of 240 frames
     * found where the GPU found 146. The gate now also measures from where the face was last seen.
     */
    @Test fun oneOutlyingSightingDoesNotLoseTheFace() {
        val face = Face(598.0, 148.0, 35.0)
        val picks = follow(1280, 534, doubleArrayOf(640.0, 267.0, 640.0), 200, scene = { i ->
            when {
                i < 31 -> emptyList()
                i == 44 -> listOf(Face(598.0, 169.0, 32.0))
                else -> listOf(face)
            }
        })
        val after = (45..200).count { at(picks[it - 1], face.x, face.y) }
        assertEquals("found after the outlier: $after of 156", 156, after)
    }
}
