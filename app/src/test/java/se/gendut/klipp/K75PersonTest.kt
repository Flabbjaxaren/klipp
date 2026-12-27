package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.PersonBox
import se.gendut.klipp.engine.PersonFollow

/** How far [PersonFollow] looks for a person out of sight: near where they were, never across the picture to someone else. */
class K75PersonTest {
    private val tall = listOf(0.6f, 0.75f, 0.9f)

    /** A standing person, a fifth as wide as high. */
    private fun person(cx: Float, h: Float) = PersonBox(cx - h / 10, 0.5f - h / 2, cx + h / 10, 0.5f + h / 2)
    private fun frame(i: Int, vararg boxes: PersonBox?, extra: Boolean = false) = PersonFollow.Frame(i / 12.0, boxes.filterNotNull(), extra)

    /** Follows [who] (their box in each frame; null = out of sight) with [other] in every frame, from the first frame and from the last. */
    private fun assertOnlyFollowed(name: String, who: List<PersonBox?>, other: PersonBox?) = assertOnlyFollowed(name, who, who.map { other })

    /** As above, with the other's box in each frame. */
    private fun assertOnlyFollowed(name: String, who: List<PersonBox?>, other: List<PersonBox?>) {
        for (back in listOf(false, true)) {
            val order = if (back) who.reversed() else who
            val beside = if (back) other.reversed() else other
            val frames = order.mapIndexed { i, b -> frame(i, beside[i], b) }
            val at = if (back) frames.lastIndex else 0
            val expected = order.mapIndexedNotNull { i, b -> b?.let { frames[i].t to it } }
            assertEquals("$name, ${if (back) "backward" else "forward"}", expected, PersonFollow.follow(frames, at, order[at]!!))
        }
    }

    @Test fun aTallPersonWhoIsGoneIsNotSwappedForOneAcrossThePicture() {
        for (h in tall) {
            val who = List(36) { i -> if (i <= 8) person(0.55f + 0.07f * i / 8, h) else null }
            assertOnlyFollowed("height $h", who, person(0.1f, h))
        }
    }

    @Test fun aTallPersonBackAfterAWhileIsPickedUpAgain() {
        // seen at 0.3, out of sight for ten frames, back at 0.5; the other stands at 0.95
        for (h in tall) {
            val who = List(20) { i -> when (i) { in 0..4 -> person(0.3f, h); in 5..14 -> null; else -> person(0.5f, h) } }
            assertOnlyFollowed("height $h", who, person(0.95f, h))
        }
    }

    /** So fast that the boxes of two frames don't overlap. */
    @Test fun fastMovementIsFollowed() {
        for (h in tall) assertOnlyFollowed("height $h", List(3) { person(0.2f + 0.3f * it, h) }, null)
        assertOnlyFollowed("small", List(12) { person(0.2f + 0.05f * it, 0.1f) }, null)
    }

    @Test fun theReachOfATallPersonStopsAtThirtySixHundredths() {
        for (h in tall) for (lost in 0..PersonFollow.LOST_AFTER) {
            val last = person(0.5f, h)
            val near = person(0.85f, h)
            assertSame("height $h, $lost lost", near, PersonFollow.same(last, listOf(near), lost))
            assertNull("height $h, $lost lost", PersonFollow.same(last, listOf(person(0.88f, h)), lost))
        }
    }

    @Test fun theReachOfASmallPersonStillGrowsWhileOutOfSight() {
        val last = person(0.3f, 0.1f)
        val back = person(0.39f, 0.1f)
        assertNull("too far from one frame to the next", PersonFollow.same(last, listOf(back)))
        assertSame(back, PersonFollow.same(last, listOf(back), 6))
        assertNull("further than it ever grows", PersonFollow.same(last, listOf(person(0.42f, 0.1f)), PersonFollow.LOST_AFTER))
    }

    /** The other stands within reach of the followed one, and is all that is left. */
    @Test fun someoneStandingNearIsNotTakenWhenThePersonIsGone() {
        for (h in tall) for (seen in listOf(1, 9))
            assertOnlyFollowed("height $h, seen in $seen", List(36) { i -> person(0.55f, h).takeIf { i < seen } }, person(0.3f, h))
    }

    @Test fun thePersonBackBesideSomeoneStandingNearIsPickedUpAgain() {
        for (h in tall) {
            val who = List(20) { i -> when (i) { in 0..4 -> person(0.55f, h); in 5..14 -> null; else -> person(0.5f, h) } }
            assertOnlyFollowed("height $h", who, person(0.3f, h))
        }
    }

    /** Two ways to step past 0.3: beside it on both sides, and right on it. */
    private val walks = listOf(0.52f, 0.54f)
    private fun walk(from: Float, i: Int) = from - 0.04f * i
    private fun hidden(x: Float) = x > 0.25f && x < 0.35f

    @Test fun walkingBehindSomeoneThePersonIsFoundOnTheOtherSide() {
        for (h in tall) for (from in walks) {
            val who = List(10) { i -> walk(from, i).let { x -> if (hidden(x)) null else person(x, h) } }
            assertOnlyFollowed("height $h from $from", who, person(0.3f, h))
        }
    }

    @Test fun walkingInFrontOfSomeoneThePersonIsNeverLetGo() {
        for (h in tall) for (from in walks) {
            val who = List(10) { person(walk(from, it), h) }
            assertOnlyFollowed("height $h from $from", who, who.map { b -> person(0.3f, h).takeIf { !hidden(b.cx) } })
        }
    }

    /** The other walks right over the place where the followed one was last seen, who then comes back behind them. */
    @Test fun someoneWalkingOverThePlaceIsNotTaken() {
        for (h in tall) {
            val who = List(20) { i -> when (i) { in 0..4 -> person(0.5f, h); in 5..15 -> null; else -> person(0.45f, h) } }
            assertOnlyFollowed("height $h", who, List(20) { person(0.3f + 0.02f * it, h) })
        }
    }

    @Test fun closeTogetherAMissedFrameDoesNotMixThemUp() {
        val a = person(0.36f, 0.6f)
        val b = person(0.32f, 0.6f)
        assertOnlyFollowed("both missed, then the followed one alone", listOf(a, null, a, a), listOf(b, null, null, b))
    }

    /** Someone was behind the followed one a moment ago; when the followed one is gone, they are not taken for them. */
    @Test fun someoneCoveredAMomentAgoIsNotTakenWhenThePersonIsGone() {
        val who = List(20) { i -> person(0.5f, 0.6f).takeIf { i <= 10 } }
        val behind = person(0.46f, 0.6f)
        assertOnlyFollowed("one behind", who, List(20) { i -> behind.takeIf { i == 0 || i >= 12 } })
        // At frame 1 the same two boxes could be a pan onto the neighbour's place.
        // Once only one box remains, there is no evidence for choosing either identity.
        assertNeverSomeoneElse("two behind", who,
            List(20) { i -> when { i == 0 -> listOf(person(0.54f, 0.6f)); i == 1 || i >= 12 -> listOf(behind); else -> emptyList() } },
            listOf(0))
    }

    /** Someone was behind the followed one long ago and never came out: their old place doesn't take the followed one's box. */
    @Test fun someoneCoveredLongAgoIsForgotten() {
        val who = List(80) { i -> when { i < 60 -> person(0.5f, 0.6f); i == 60 -> null; else -> person(0.46f, 0.6f) } }
        assertOnlyFollowed("back where the other was", who, List(80) { i -> person(0.46f, 0.6f).takeIf { i == 0 } })
    }

    /** As [assertOnlyFollowed], with any number of others in each frame. */
    private fun assertOnlyFollowedAmong(name: String, who: List<PersonBox?>, others: List<List<PersonBox>>) {
        for (back in listOf(false, true)) {
            val order = if (back) who.reversed() else who
            val beside = if (back) others.reversed() else others
            val frames = order.mapIndexed { i, b -> frame(i, *beside[i].toTypedArray(), b) }
            val at = if (back) frames.lastIndex else 0
            val expected = order.mapIndexedNotNull { i, b -> b?.let { frames[i].t to it } }
            assertEquals("$name, ${if (back) "backward" else "forward"}", expected, PersonFollow.follow(frames, at, order[at]!!))
        }
    }

    /** The detector misses someone standing near, and finds them again just when the followed one is gone. */
    @Test fun someoneMissedForAMomentIsNotTakenWhenThePersonIsGone() {
        for (h in tall) for (missed in listOf(1, 3, 15))
            assertOnlyFollowed("height $h, missed in $missed", List(36) { i -> person(0.55f, h).takeIf { i <= missed } },
                List(36) { i -> person(0.3f, h).takeIf { i == 0 || i > missed } })
    }

    /** Others far away, seen later, don't take the place in the memory of the one near enough to be mixed up. */
    @Test fun theOneNearIsRememberedBeforeThoseFarAway() {
        val near = person(0.42f, 0.1f)
        val far = listOf(0.1f, 0.2f, 0.8f, 0.9f).map { person(it, 0.1f) }
        assertOnlyFollowedAmong("four far away", List(30) { i -> person(0.5f, 0.1f).takeIf { i <= 2 } },
            List(30) { i -> when (i) { 0 -> listOf(near); 1 -> far; 2 -> emptyList(); else -> listOf(near) } })
    }

    /** The camera pans over a group: each one's new box overlaps the next one's old box the most. */
    @Test fun noOneInAGroupIsTakenWhenTheCameraPansAndThePersonIsGone() {
        for (h in tall) for (step in listOf(0.04f, -0.04f, 0.05f, -0.05f)) for (seen in listOf(1, 3)) {
            fun at(x: Float, i: Int) = person(x + step * i, h)
            assertOnlyFollowedAmong("height $h, step $step, seen in $seen", List(6) { i -> at(0.55f, i).takeIf { i < seen } },
                List(6) { i -> listOf(at(0.3f, i), at(0.36f, i)) })
        }
    }

    /** Someone missed near another who stands still: that one keeps their own box, and the followed one gets theirs back. */
    @Test fun aMissedNeighbourDoesNotPushAnotherOntoTheReturningPerson() {
        val still = person(0.36f, 0.6f)
        val who = listOf(person(0.5f, 0.6f), person(0.5f, 0.6f), null, person(0.41f, 0.6f), person(0.41f, 0.6f))
        assertOnlyFollowedAmong("one missed, one still", who, List(5) { i -> if (i == 0) listOf(person(0.32f, 0.6f), still) else listOf(still) })
    }

    /**
     * In every frame the followed one or no one, never someone else, forward and backward; in the frames [found] they are
     * found. [who] and [others] as in [assertOnlyFollowedAmong].
     */
    private fun assertNeverSomeoneElse(name: String, who: List<PersonBox?>, others: List<List<PersonBox>>, found: Iterable<Int>) {
        for (back in listOf(false, true)) {
            fun time(i: Int) = (if (back) who.lastIndex - i else i) / 12.0
            val frames = who.indices.map { i -> PersonFollow.Frame(time(i), others[i] + listOfNotNull(who[i])) }.sortedBy { it.t }
            val track = PersonFollow.follow(frames, if (back) frames.lastIndex else 0, who[0]!!).toMap()
            val way = "$name, ${if (back) "backward" else "forward"}"
            for (i in who.indices) track[time(i)]?.let { assertEquals("$way, frame $i", who[i], it) }
            for (i in found) assertEquals("$way, found in frame $i", who[i], track[time(i)])
        }
    }

    /** A pan so fast that the boxes hardly overlap: the followed one is kept, and once gone no one takes their place. */
    @Test fun inAFastPanNoOneElseIsTaken() {
        for (h in tall) for (step in listOf(0.04f, -0.04f, 0.08f, -0.08f)) for (seen in listOf(1, 3)) for (near in listOf(listOf(0.3f), listOf(0.3f, 0.36f))) {
            fun at(x: Float, i: Int) = person(x + step * i, h)
            assertNeverSomeoneElse("height $h, step $step, seen in $seen, ${near.size} others", List(6) { i -> at(0.55f, i).takeIf { i < seen } },
                List(6) { i -> near.map { at(it, i) } }, 0 until seen)
        }
    }

    /** Standing as far apart as the camera pans in a frame, each one comes right onto the next one's place. */
    @Test fun inAPanOntoTheNextOnesPlaceNoOneElseIsTaken() {
        for (h in tall) for (step in listOf(0.08f, -0.08f)) for (seen in listOf(1, 3)) {
            fun at(n: Int, i: Int) = person(0.5f - step * n + step * i, h)
            assertNeverSomeoneElse("height $h, step $step, seen in $seen", List(6) { i -> at(0, i).takeIf { i < seen } },
                List(6) { i -> listOf(at(1, i), at(2, i)) }, listOf(0))
        }
    }

    /** The same places with the camera still: someone else missed in a frame doesn't cost the followed one. */
    @Test fun evenlySpacedAMissedNeighbourChangesNothing() {
        for (h in tall) assertOnlyFollowedAmong("height $h", List(6) { person(0.5f, h) },
            List(6) { i -> listOfNotNull(person(0.42f, h), person(0.34f, h).takeIf { i != 3 }) })
    }

    /** Two walk past each other: after the meeting it can't be told who is who, so it must not be the other one. */
    @Test fun twoWhoCrossAreNotMixedUp() {
        for (h in tall) for (step in listOf(0.04f, 0.08f))
            assertNeverSomeoneElse("height $h, step $step", List(12) { person(0.3f + step * it, h) },
                List(12) { listOf(person(0.7f - step * it, h)) }, 0..2)
    }

    /** Alone after a missed frame and nearer the other's place, the followed one is not held to be the other from then on. */
    @Test fun oneUnsureFrameDoesNotMakeTheFollowedOneSomeoneElse() {
        val a = person(0.36f, 0.6f)
        val b = person(0.32f, 0.6f)
        assertNeverSomeoneElse("alone, then both", listOf(a, null, person(0.325f, 0.6f), a, a), listOf(emptyList(), emptyList(), emptyList(), emptyList(), listOf(b))
            .mapIndexed { i, o -> if (i == 0) listOf(b) else o }, listOf(0, 3, 4))
    }

    @Test fun twoNeighboursPanningQuicklyAreNotTheMissingThirdPerson() {
        for (step in listOf(0.08f, -0.08f)) {
            val a = person(0.55f, 0.6f)
            assertOnlyFollowedAmong("quick pan $step", listOf(a, null, null, null),
                List(4) { i -> listOf(person(0.30f + step * i, 0.6f), person(0.36f + step * i, 0.6f)) })
        }
    }

    @Test fun whenBothAreLostDoNotClaimTheNeighbour() {
        val a = person(0.36f, 0.6f)
        val b = person(0.32f, 0.6f)
        for (missed in listOf(1, 2)) {
            val who = listOf(a) + List(missed + 2) { null } + listOf(a)
            val others = List(who.size) { i -> if (i in 1..missed) emptyList() else listOf(b) }
            assertNeverSomeoneElse("both lost $missed", who, others, listOf(0, who.lastIndex))
        }
    }

    @Test fun oneOfThreeStandingStillIsMissed() {
        val a = person(0.30f, 0.6f)
        val b = person(0.40f, 0.6f)
        val c = person(0.50f, 0.6f)
        assertNeverSomeoneElse("still", listOf(a, a, a), listOf(listOf(b, c), listOf(b), listOf(b, c)), listOf(0, 2))
    }

    @Test fun aPanOntoTheTargetIsNotProofOfIdentity() {
        for (step in listOf(0.08f, -0.08f, 0.04f, -0.04f)) for (move in listOf(0f, step)) {
            val a = person(0.5f, 0.6f)
            val b = person(0.5f - step, 0.6f)
            assertNeverSomeoneElse("single neighbour $step then $move",
                listOf(a, person(0.5f + step, 0.6f), null, null),
                listOf(listOf(b), listOf(a), listOf(person(0.5f + move, 0.6f)), listOf(person(0.5f + 2 * move, 0.6f))), listOf(0))
        }
    }

    @Test fun theKnownMotionDistinguishesTheTwoInAPan() {
        for (step in listOf(0.05f, -0.05f)) {
            val who = List(4) { person(0.5f + step * it, 0.6f) }
            val beside = List(4) { i -> if (i < 2) emptyList() else listOf(person(who[i].cx - step * 1.6f, 0.6f)) }
            assertNeverSomeoneElse("known speed $step", who, beside, who.indices)
        }
    }

    @Test fun aLoneBoxAfterAnAmbiguousGroupPanDoesNotResolveIt() {
        for (step in listOf(0.08f, -0.08f)) {
            fun at(i: Int) = person(0.5f + step * i, 0.6f)
            assertNeverSomeoneElse("two neighbours $step", listOf(at(0), at(1), null),
                listOf(listOf(at(-1), at(-2)), listOf(at(0), at(-1)), listOf(at(0))), listOf(0))
        }
    }

    @Test fun aNewArrivalCannotResolveAnAmbiguousPan() {
        for (step in listOf(0.08f, -0.08f)) for (move in listOf(0f, step)) {
            fun at(x: Float) = person(x, 0.6f)
            val entrant = if (move == 0f) 0.9f else 0.02f
            val newcomer = at(if (step > 0) entrant else 1f - entrant)
            val end = listOf(at(0.5f + move), newcomer)
            for (pair in listOf(end, end.reversed())) {
                assertNeverSomeoneElse("new arrival $step then $move",
                    listOf(at(0.5f), at(0.5f + step), null),
                    listOf(listOf(at(0.5f - step)), listOf(at(0.5f)), pair), listOf(0))
            }
        }
    }

    @Test fun equallyPlausiblePansStayAmbiguousWhenBoxesDisappear() {
        for (step in listOf(0.08f, -0.08f)) for (extra in listOf(false, true)) {
            fun at(i: Float) = person(0.5f + step * i, 0.6f)
            val end = listOfNotNull(at(0f), at(5f).takeIf { extra })
            val group = listOf(at(-1f), at(-2f))
            val shifted = listOf(at(0f), at(-1f))
            assertNeverSomeoneElse("unknown speed $step $extra", listOf(at(0f), null, null),
                listOf(group, shifted, end), listOf(0))
            assertNeverSomeoneElse("equal distances $step $extra", listOf(at(-0.5f), at(0f), at(1f), null),
                listOf(listOf(at(-1f)), listOf(at(-1f)), listOf(at(0f)), end), listOf(0, 1))
            assertNeverSomeoneElse("equal group motion $step $extra", listOf(at(-0.5f), at(0f), null, null),
                listOf(group, group, shifted, end), listOf(0, 1))
        }
    }

    @Test fun aContinuouslyVisibleNeighbourIsNeverForgotten() {
        val a = person(0.36f, 0.6f)
        val b = person(0.32f, 0.6f)
        for (direction in listOf(1, -1)) {
            val frames = List(23) { i -> PersonFollow.Frame(direction * i * 0.12,
                when (i) { 0 -> listOf(a, b); 1 -> emptyList(); else -> listOf(b) }) }.sortedBy { it.t }
            val track = PersonFollow.follow(frames, if (direction > 0) 0 else frames.lastIndex, a)
            assertEquals(listOf(0.0 to a), track)
        }
    }

    /** Boxes that count how often they are read: once or more for each other person the search remembers. */
    private class CountedBoxes(private val boxes: List<PersonBox>) : AbstractList<PersonBox>() {
        var reads = 0
            private set
        override val size get() = boxes.size
        override fun get(index: Int): PersonBox { reads++; return boxes[index] }
    }

    /** Small figures show at the edges of a followed person, each at a place of its own for one frame, through a long clip. */
    @Test fun theWorkPerFrameDoesNotGrowInALongClip() {
        val who = person(0.5f, 0.9f)
        val places = listOf(who.l, who.r).flatMap { x ->
            List(44) { k -> (0.07f + 0.02f * k).let { y -> PersonBox(x - 0.01f, y - 0.01f, x + 0.01f, y + 0.01f) } }
        }
        for (back in listOf(false, true)) {
            val counted = List(1200) { CountedBoxes(listOf(places[it % places.size], who)) }
            val frames = counted.mapIndexed { i, b -> PersonFollow.Frame(i / 12.0, b) }
            val track = PersonFollow.follow(frames, if (back) frames.lastIndex else 0, who)
            assertEquals("followed all the way", frames.map { it.t to who }, track)
            val most = counted.maxOf { it.reads }
            assertTrue("$most reads of two boxes in one frame", most <= 16)
        }
    }

    /** The detector's second box for the same person (the upper body) is not someone else: alone, it is still them. */
    @Test fun aSecondBoxOfTheSamePersonIsStillThem() {
        val whole = person(0.5f, 0.6f)
        val upper = whole.copy(b = whole.t + 0.55f * whole.h)
        val f = listOf(frame(0, whole, upper), frame(1, upper), frame(2, upper))
        assertEquals(listOf(whole, upper, upper), PersonFollow.follow(f, 0, whole).map { it.second })
    }

    @Test fun someoneElseInTheExtraFramesIsNotTakenAndTheReturnIs() {
        val other = person(0.1f, 0.6f)
        val start = person(0.62f, 0.6f)
        val back = person(0.8f, 0.6f)
        fun frames(missed: Int) = listOf(frame(0, other, start)) + List(missed) { frame(it + 1, other) } +
            List(4) { frame(missed + 1 + it, other, extra = true) } + frame(missed + 5, other, back, extra = true)
        val f = frames(PersonFollow.LOST_AFTER)
        assertEquals("the extra misses don't count", listOf(f.first().t to start, f.last().t to back), PersonFollow.follow(f, 0, start))
        val given = frames(PersonFollow.LOST_AFTER + 1)
        assertEquals("one regular miss more: given up", listOf(given.first().t to start), PersonFollow.follow(given, 0, start))
    }
}
