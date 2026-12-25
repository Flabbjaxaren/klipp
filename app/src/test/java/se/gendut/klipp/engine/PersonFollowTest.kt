package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Following one person through a clip's detections ([PersonFollow]). */
class PersonFollowTest {
    private fun box(cx: Float, cy: Float = 0.5f, w: Float = 0.12f, h: Float = 0.5f) = PersonBox(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
    private fun frames(n: Int, boxes: (Int) -> List<PersonBox>) = List(n) { PersonFollow.Frame(it / 12.0, boxes(it)) }

    @Test fun aWalkingPersonIsFollowedThroughTheClip() {
        // one person walking from the left to the right
        val f = frames(48) { listOf(box(0.2f + 0.6f * it / 47)) }
        val track = PersonFollow.follow(f, 0, f[0].boxes[0])
        assertEquals(48, track.size)
        assertEquals(0.8f, track.last().second.cx, 1e-3f)
    }

    @Test fun itKeepsToTheChosenOneOfTwo() {
        // two persons: A stands at 0.25, B walks from 0.9 to 0.55 – the list's order changes from frame to frame
        val f = frames(40) { i -> listOf(box(0.25f), box(0.9f - 0.35f * i / 39)).let { if (i % 2 == 0) it else it.reversed() } }
        val b = f[0].boxes.first { it.cx > 0.5f }
        val track = PersonFollow.follow(f, 0, b)
        assertEquals(40, track.size)
        assertTrue("always B", track.all { it.second.cx > 0.5f })
        val a = f[0].boxes.first { it.cx < 0.5f }
        assertTrue("always A", PersonFollow.follow(f, 0, a).all { it.second.cx < 0.3f })
    }

    @Test fun chosenInTheMiddleItIsFollowedBothWays() {
        val f = frames(30) { listOf(box(0.2f + 0.5f * it / 29)) }
        val track = PersonFollow.follow(f, 15, f[15].boxes[0])
        assertEquals(30, track.size)
        assertEquals(f.map { it.t }, track.map { it.first })
    }

    @Test fun aMomentOutOfSightIsPickedUpAgain() {
        // missed for 8 frames (behind something), then back a little further on
        val f = frames(40) { i -> if (i in 12..19) emptyList() else listOf(box(0.2f + 0.4f * i / 39)) }
        val track = PersonFollow.follow(f, 0, f[0].boxes[0])
        assertEquals(32, track.size)
        assertEquals(0.6f, track.last().second.cx, 1e-3f)
    }

    @Test fun missesInExtraFramesDoNotCount() {
        // found, missed in 18 regular frames and 4 extra ones, then found again in an extra one
        val start = box(0.5f)
        val gap = List(18) { PersonFollow.Frame((it + 1) / 12.0, emptyList()) }
        val extras = List(4) { PersonFollow.Frame(1.5 + (it + 1) / 60.0, emptyList(), extra = true) }
        val f = listOf(PersonFollow.Frame(0.0, listOf(start))) + gap + extras + PersonFollow.Frame(1.5 + 5 / 60.0, listOf(start), extra = true)
        assertEquals(listOf(f.first().t, f.last().t), PersonFollow.follow(f, 0, start).map { it.first })
    }

    @Test fun nineteenRegularMissesGiveThePersonUp() {
        val f = frames(21) { i -> if (i in 1..19) emptyList() else listOf(box(0.5f)) }
        assertEquals(1, PersonFollow.follow(f, 0, f[0].boxes[0]).size)
    }

    @Test fun aPersonWhoLeavesIsNotSwappedForSomeoneFarAway() {
        // the followed one walks out on the left after frame 10; someone else stands far to the right all along
        val f = frames(60) { i -> listOfNotNull(if (i <= 10) box(0.3f - 0.02f * i) else null, box(0.85f)) }
        val track = PersonFollow.follow(f, 0, f[0].boxes.first { it.cx < 0.5f })
        assertEquals(11, track.size)
        assertTrue(track.all { it.second.cx < 0.4f })
    }

    @Test fun someoneMuchNearerTheCameraIsSomeoneElse() {
        val small = box(0.5f, h = 0.3f)
        assertNull(PersonFollow.same(small, listOf(box(0.5f, h = 0.9f, w = 0.4f))))
        assertNotNull(PersonFollow.same(small, listOf(box(0.52f, h = 0.33f))))
    }

    @Test fun theFrameAimsAtTheUpperBody() {
        val b = PersonBox(0.4f, 0.5f, 0.6f, 0.9f)
        assertEquals(0.5f, b.aimX, 1e-6f)
        // a third down from the top of the box: above its middle (the hips), below the head
        assertEquals(0.62f, b.aimY, 1e-6f)
        assertEquals(listOf(Triple(1.0, 0.5f, 0.62f)), PersonFollow.centers(listOf(1.0 to b)))
        // a tall box (someone close, or standing in a portrait clip): at most 0.12 below its top – the face stays in a
        // frame a third of the picture high
        assertEquals(0.12f, PersonBox(0.04f, 0.0f, 0.99f, 0.97f).aimY, 1e-6f)
        assertEquals(0.32f, PersonBox(0.4f, 0.2f, 0.6f, 1.0f).aimY, 1e-6f)
    }

    @Test fun theBoxBetweenTwoAnalysedFramesIsInBetween() {
        val track = listOf(0.0 to box(0.2f), 0.1 to box(0.4f), 3.0 to box(0.8f))
        assertEquals(0.3f, PersonFollow.at(track, 0.05)!!.cx, 1e-4f)
        assertEquals(0.2f, PersonFollow.at(track, 0.0)!!.cx, 1e-4f)
        // a long gap (the person was out of sight): no box in it; and none well outside the track
        assertNull(PersonFollow.at(track, 1.5))
        assertNull(PersonFollow.at(track, 4.0))
        assertNotNull(PersonFollow.at(track, 3.1))
    }

    @Test fun thePersonsShownAreTheSureOnesLeftToRight() {
        val tiny = PersonBox(0.1f, 0.1f, 0.12f, 0.14f, 0.9f)
        val shown = PersonFollow.shown(listOf(box(0.8f).copy(score = 0.6f), tiny, box(0.2f).copy(score = 0.9f)))
        assertEquals(2, shown.size)
        assertEquals(0.2f, shown[0].cx, 1e-4f)
        assertEquals(0.8f, shown[1].cx, 1e-4f)
        // not sure enough to offer: the "person" a blurred empty room gave on the vivo (0.48, filling the frame)
        val room = PersonBox(0.0f, 0.0f, 0.97f, 0.85f, 0.48f)
        val sure = PersonFollow.shown(listOf(room, box(0.2f).copy(score = 0.84f)))
        assertEquals(1, sure.size)
        assertEquals(0.2f, sure[0].cx, 1e-4f)
        // a smaller box is shown from 0.4 (someone seated in profile against the light); one filling the frame from 0.6
        assertEquals(1, PersonFollow.shown(listOf(box(0.5f).copy(score = 0.45f))).size)
        assertEquals(0, PersonFollow.shown(listOf(box(0.5f).copy(score = 0.35f))).size)
        assertEquals(1, PersonFollow.shown(listOf(PersonBox(0.04f, 0.0f, 0.99f, 0.97f, 0.89f))).size)
    }
}
