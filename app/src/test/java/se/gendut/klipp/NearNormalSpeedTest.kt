package se.gendut.klipp

import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.PlaybackCoverageFixture.uriOf
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.FillPlanner
import se.gendut.klipp.engine.HoldPick
import se.gendut.klipp.engine.HoldTarget
import se.gendut.klipp.engine.RenderCache

/**
 * A clip fitted to a length a hair off its own (a speed within 0.1 % of 100 %) lasts as long as it does on the timeline:
 * Media3 starts each item where the ones before it end, so a wrong length moved every later clip's picture from its sound.
 * And a picture held for long tells its own time in every slot it fills.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NearNormalSpeedTest {
    private fun own(c: Composition, sound: Boolean): List<EditedMediaItem> = c.sequences.flatMap { it.editedMediaItems }
        .filter { it.mediaItem.localConfiguration?.uri.toString().startsWith("file:///coverage/") && it.removeVideo == sound }

    private fun range(i: EditedMediaItem) = i.mediaItem.clippingConfiguration.let { it.startPositionUs to it.endPositionUs }

    /** The item's length in its sequence, as Media3 reckons it: its part of the file through its speed (µs). */
    private fun lengthUs(i: EditedMediaItem) = range(i).let { (a, b) -> (b - a) / i.speedProvider.getSpeed(0).toDouble() }

    /** Ten minutes at [speed] from [sourceIn], then two seconds more, on the picture track and a sound track. */
    private fun timeline(speed: Double, sourceIn: Double, mediaSec: Double) = snap(
        listOf(track(1, listOf(clip(1, 0.0, 600.0, sourceIn = sourceIn, speed = speed), clip(2, 600.0, 2.0)))),
        listOf(track(9, listOf(clip(3, 0.0, 600.0, sourceIn = sourceIn, speed = speed), clip(4, 600.0, 2.0)))),
        mediaSec = mediaSec,
    )

    private fun assertLasts(what: String, i: EditedMediaItem) = assertEquals(what, 600e6, lengthUs(i), 1_000.0)

    @Test fun theClipAfterStartsWhereTheTimelineHasIt() {
        for (speed in listOf(1.0005, 0.9995, 1.001, 0.999, 1.00005, 0.99995)) {
            val s = timeline(speed, sourceIn = 1.0, mediaSec = 700.0)
            val preview = CompositionBuilder.buildFull(s, uriOf)!!.composition
            assertEquals(2, own(preview, sound = false).size)
            assertLasts("preview, $speed", own(preview, sound = false).first())
            assertEquals(2, own(preview, sound = true).size)
            assertLasts("sound, $speed", own(preview, sound = true).first())
            val export = CompositionBuilder.buildFull(s, uriOf, output = ExportSettings(audio = false))!!.composition
            assertLasts("export, $speed", own(export, sound = false).first())
        }
    }

    /** Played at the speed chosen, over the part of the file that speed takes – picture and sound, preview and export. */
    @Test fun itPlaysAtTheChosenSpeed() {
        val s = timeline(1.0005, 1.0, 700.0)
        val preview = CompositionBuilder.buildFull(s, uriOf)!!.composition
        val export = CompositionBuilder.buildFull(s, uriOf, output = ExportSettings(audio = false))!!.composition
        for (i in listOf(own(preview, sound = false).first(), own(export, sound = false).first())) {
            assertEquals(999_000L to 601_299_000L, range(i))
            assertEquals(1.0005f, i.speedProvider.getSpeed(0), 0f)
        }
        val sound = own(preview, sound = true).first()
        assertEquals(1_000_000L to 601_300_000L, range(sound))
        assertEquals(1.0005f, sound.speedProvider.getSpeed(0), 0f)
    }

    /** A whole file slowed a little has nothing after its end to play: its own speed fills the length. */
    @Test fun aWholeFileSlowedALittleKeepsItsSpeed() {
        val i = own(CompositionBuilder.buildFull(timeline(0.9995, 0.0, 599.7), uriOf)!!.composition, sound = false).first()
        assertEquals(0L to 599_700_000L, range(i))
        assertEquals(0.9995f, i.speedProvider.getSpeed(0), 0f)
        assertLasts("the whole file", i)
    }

    @Test fun everySpeedButOneIsPutOnTheItem() {
        assertNull(CompositionBuilder.itemSpeed(1.0))
        assertNull(CompositionBuilder.itemSpeed(1.0 + 1e-9))
        for (v in listOf(1.00005, 0.99995, 1.001, 0.998, 2.0)) assertEquals(v.toFloat(), CompositionBuilder.itemSpeed(v)!!.getSpeed(0), 0f)
    }

    /** The freeze frame's rule with the time-map prototype places the frames at the same speed as the item. */
    @Test fun theFreezeFramesRuleKeepsTheSpeed() {
        val p = HoldPick.Shown(30.0, 1.0005, 0L, 600_000_000L, Long.MAX_VALUE, 500_000L, 18_000L, media3Speed = true)
        val rule = HoldTarget.ShownRule(p, 500_000L, 0L)
        assertEquals(600e6, (rule.tau(rule.clipStart + 600_300_000L) - rule.tau(rule.clipStart)).toDouble(), 50.0)
    }

    /** Parts rendered at 1 before are made again; other speeds' keys are as they were. */
    @Test fun onlyRenderedPartsNearNormalSpeedAreMadeAgain() {
        assertNotEquals("1.0005", RenderCache.speedKey(1.0005))
        assertNotEquals("0.999", RenderCache.speedKey(0.999))
        for (v in listOf(1.0, 0.5, 1.002, 2.0)) assertEquals(v.toString(), RenderCache.speedKey(v))
    }

    // ------------------------------------------------------------------------------------------- held pictures

    /** A screen recording standing still for 20 s in a 60 fps timeline: 1200 slots noted before the first is drawn. */
    @Test fun aPictureHeldForLongKeepsItsTimeInEverySlot() {
        val p = FillPlanner(60.0, 0L, 30_000_000L, segStartUs = 0L)
        assertEquals(listOf(0L), p.next(0L).toList())
        val slots = p.next(20_000_000L)
        assertEquals(1200, slots.size)
        for (t in slots.dropLast(1)) assertEquals("slot $t", 0L, p.sourceOf(t))
        assertEquals(20_000_000L, p.sourceOf(slots.last()))
    }

    /** The same after the file's last picture, up to the clip's end. */
    @Test fun theLastPictureHeldForLongKeepsItsTime() {
        val p = FillPlanner(60.0, 0L, 20_000_000L, segStartUs = 0L)
        p.next(0L)
        val slots = p.end()
        assertEquals(1199, slots.size)
        assertTrue(slots.all { p.sourceOf(it) == 0L })
    }
}
