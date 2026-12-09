package se.gendut.klipp

import android.net.Uri
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.McrawConvert
import se.gendut.klipp.engine.McrawConvert.SoundLoss
import se.gendut.klipp.engine.McrawStore

/**
 * A15-F19: a RAW develop that goes on without its source's sound (the sound not ready in time, a codec that stopped
 * answering, a sound file that can't be read) is not passed off as a whole import. It says so and why: the develop's
 * summary, the import's message, and – for as long as the develop is used – its RAW settings (kept in the develops'
 * index). A source without sound is no such case. Before, every one of these was "no sound", as if the file had none.
 * (The UI texts in Swedish, as Robolectric runs here.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RawSoundLossTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @After fun tearDown() { McrawStore.dir(ctx).listFiles()?.forEach { it.delete() } }

    /** How the develop's sound ended → why the file is without it (null: it is in it, or the source has none). */
    @Test fun whyTheFileIsWithoutTheSourcesSound() {
        // in the file
        assertNull(McrawConvert.soundLoss(muxed = true, done = true, failure = null, encoded = true, tracked = true))
        // the source turned out to have none (done, no error, nothing encoded): no loss
        assertNull(McrawConvert.soundLoss(muxed = false, done = true, failure = null, encoded = false, tracked = false))
        // not done when the develop stopped waiting
        assertEquals(SoundLoss(SoundLoss.SLOW), McrawConvert.soundLoss(muxed = false, done = false, failure = null, encoded = false, tracked = true))
        // an error – a codec that gave nothing back, the stop, a sound file that can't be read
        val e = IllegalStateException("the codec gave nothing back for 500 tries")
        assertEquals(SoundLoss(SoundLoss.FAILED, e.message), McrawConvert.soundLoss(muxed = false, done = true, failure = e, encoded = false, tracked = false))
        // ready only after the file began without a track for it
        assertEquals(SoundLoss(SoundLoss.LATE), McrawConvert.soundLoss(muxed = false, done = true, failure = null, encoded = true, tracked = false))
        // encoded, a track, but nothing came out
        assertEquals(SoundLoss.FAILED, McrawConvert.soundLoss(muxed = false, done = true, failure = null, encoded = true, tracked = true)?.reason)
    }

    /** The develop's summary tells a source without sound from one whose sound was left out. */
    @Test fun theSummaryTellsNoSoundFromLeftOut() {
        assertEquals(" with sound", McrawConvert.soundText(true, null))
        assertTrue(McrawConvert.soundText(false, null).contains("the source has none"))
        val slow = McrawConvert.soundText(false, SoundLoss(SoundLoss.SLOW))
        assertTrue(slow, slow.contains("WITHOUT the source's sound") && slow.contains("${McrawConvert.SOUND_WAIT_S} s"))
        assertTrue(McrawConvert.soundText(false, SoundLoss(SoundLoss.FAILED, "decoder error")).contains("decoder error"))
    }

    /** The import says it (not a plain success) – only when the sound was left out. */
    @Test fun theImportSaysTheClipCameInWithoutItsSound() {
        val withSound = McrawConvert.Result(Uri.parse("file:///d/a.mp4"), "Converted …", "")
        assertNull(developedNote("take.mcraw", withSound))
        val lost = McrawConvert.Result(Uri.parse("file:///d/a.mp4"), "Converted …", "", soundLost = SoundLoss(SoundLoss.SLOW))
        assertEquals("take.mcraw kom in utan sitt ljud: ljudet var inte klart 180 s efter bilden", developedNote("take.mcraw", lost))
        val failed = McrawConvert.Result(Uri.parse("file:///d/a.mp4"), "Converted …", "", soundLost = SoundLoss(SoundLoss.FAILED, "stopped"))
        assertEquals("take.mcraw kom in utan sitt ljud: ljudet gick inte att läsa eller koda (stopped)", developedNote("take.mcraw", failed))
    }

    /**
     * Kept with the develop: the index notes why (the RAW settings show it for as long as a project uses the develop),
     * and a develop handed out again (an import of the same file at the same settings) says it again.
     */
    @Test fun theDevelopKeepsWhyItIsWithoutSound() {
        val src = Uri.parse("file:///raw/take.mcraw")
        val f = McrawStore.fileFor(ctx, src, "take.mcraw", 800)
        f.writeText("develop")
        McrawStore.record(ctx, f, src, "take.mcraw", 800, "slog3", auto = false, soundLost = SoundLoss(SoundLoss.FAILED, "the codec gave nothing back for 500 tries"))
        val info = McrawStore.infoOf(ctx, Uri.fromFile(f))
        assertNotNull(info)
        assertEquals(SoundLoss(SoundLoss.FAILED, "the codec gave nothing back for 500 tries"), info!!.soundLost)
        assertEquals("Framkallat utan RAW-videons ljud: ljudet gick inte att läsa eller koda (the codec gave nothing back for 500 tries).", soundLostLine(info.soundLost!!))
        // handed out again: the import is told once more
        val again = McrawStore.develop(ctx, src, "take.mcraw", 800) {}
        assertEquals(Uri.fromFile(f), again.uri)
        assertEquals(info.soundLost, again.soundLost)
        assertNotNull(developedNote("take.mcraw", again))
        // a develop with its sound (or of a source without) has no such note
        val g = McrawStore.fileFor(ctx, Uri.parse("file:///raw/other.mcraw"), "other.mcraw", 800)
        g.writeText("develop")
        McrawStore.record(ctx, g, Uri.parse("file:///raw/other.mcraw"), "other.mcraw", 800, "slog3", auto = false)
        assertNull(McrawStore.infoOf(ctx, Uri.fromFile(g))!!.soundLost)
        assertNull(McrawStore.develop(ctx, Uri.parse("file:///raw/other.mcraw"), "other.mcraw", 800) {}.soundLost)
        // the late one's own words
        assertEquals("ljudet blev klart först när filen redan hade börjats utan det", McrawStore.soundLostText(SoundLoss(SoundLoss.LATE)))
    }
}
