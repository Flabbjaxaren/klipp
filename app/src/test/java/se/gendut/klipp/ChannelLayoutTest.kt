package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AudioChannels
import se.gendut.klipp.engine.ChannelLayout
import se.gendut.klipp.engine.ChannelLayouts
import se.gendut.klipp.engine.Downmix
import se.gendut.klipp.engine.PcmSamples
import se.gendut.klipp.engine.ProjectChannelLayouts
import se.gendut.klipp.engine.Speaker
import se.gendut.klipp.engine.mix.ClipAudioSource
import se.gendut.klipp.engine.mix.PcmDecoder
import se.gendut.klipp.engine.mix.TrackFormat

/**
 * The alpha.15 review's F15: a stream of more than two channels is folded down by where its channels play – the file's
 * or decoder's channel mask, the user's choice, else the usual order for the count, which is then said (never silently
 * assumed). Before, the count alone decided: a 2.1 stream's LFE went into the centre, an L-C-R-S stream's surround to
 * the back left, a film-order 5.1's right front into the centre.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ChannelLayoutTest {
    @get:Rule val rule = createComposeRule()
    @After fun clear() { ChannelLayouts.clearForTest(); ProjectChannelLayouts.load(null) }

    private val h = 0.70710677f
    // Android's AudioFormat channel bits
    private val FL = 0x4; private val FR = 0x8; private val FC = 0x10; private val LFE = 0x20; private val BL = 0x40; private val BR = 0x80
    private val BC = 0x400; private val SL = 0x800; private val SR = 0x1000

    private fun rows(l: ChannelLayout) = Downmix.matrix(l).toList().chunked(2).map { it[0] to it[1] }

    @Test fun masksNameTheSpeakers() {
        assertEquals(listOf(Speaker.FL, Speaker.FR, Speaker.LFE), ChannelLayouts.fromMask(FL or FR or LFE, 3)!!.speakers)
        assertNull("a mask that names another count", ChannelLayouts.fromMask(FL or FR, 3))
        // 2.1: the LFE is left out (the count alone took the third channel for a centre)
        assertEquals(listOf(1f to 0f, 0f to 1f, 0f to 0f), rows(ChannelLayouts.fromMask(FL or FR or LFE, 3)!!))
        // L C R S as four channels: the centre on both sides, the surround behind on both (quad by the count)
        assertEquals(listOf(1f to 0f, 0f to 1f, h to h, 0.5f to 0.5f), rows(ChannelLayouts.fromMask(FL or FR or FC or BC, 4)!!))
        // quad
        assertEquals(listOf(1f to 0f, 0f to 1f, h to 0f, 0f to h), rows(ChannelLayouts.fromMask(FL or FR or BL or BR, 4)!!))
        // 5.1 with side surrounds, 5.1 with back surrounds: the same fold, LFE out
        val side = ChannelLayouts.fromMask(FL or FR or FC or LFE or SL or SR, 6)!!
        val back = ChannelLayouts.fromMask(FL or FR or FC or LFE or BL or BR, 6)!!
        assertEquals(listOf(1f to 0f, 0f to 1f, h to h, 0f to 0f, h to 0f, 0f to h), rows(side))
        assertEquals(rows(back), rows(side))
        // 6.1 and 7.1
        assertEquals(0.5f to 0.5f, rows(ChannelLayouts.fromMask(FL or FR or FC or LFE or BC or SL or SR, 7)!!)[4])
        assertEquals(listOf(h to 0f, 0f to h, h to 0f, 0f to h), rows(ChannelLayouts.fromMask(FL or FR or FC or LFE or BL or BR or SL or SR, 8)!!).drop(4))
        // mono and stereo pass as they are
        assertEquals(listOf(1f to 1f), rows(ChannelLayouts.assumed(1)))
        assertEquals(listOf(1f to 0f, 0f to 1f), rows(ChannelLayouts.assumed(2)))
    }

    @Test fun anUnknownLayoutIsAssumedAndMarkedSoTheUserCanSayOtherwise() {
        val f = Uri.parse("file:///m/rec.wav")
        val l = ChannelLayouts.of(f, 0, 4)!!
        assertEquals(ChannelLayout.Source.ASSUMED, l.source)
        // the choices for four channels hold quad, L C R S and 3.1, and separate channels
        val c = ChannelLayouts.choices(4)
        assertTrue(c.any { it.speakers == listOf(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.BC) })
        assertTrue(c.last().speakers.all { it == Speaker.OTHER })
        // the file said: its order
        ChannelLayouts.learned(f, 0, ChannelLayouts.fromMask(FL or FR or FC or BC, 4)!!)
        assertEquals(ChannelLayout.Source.FILE, ChannelLayouts.of(f, 0, 4)!!.source)
        // the user's choice wins over the file's and the decoder's
        val mine = ChannelLayouts.decode("FL,FR,FC,LFE")!!
        assertEquals(mine, ChannelLayouts.resolve(4, FL or FR or BL or BR, mine))
        assertEquals("the decoder's mask over the file's", listOf(Speaker.FL, Speaker.FR, Speaker.BL, Speaker.BR),
            ChannelLayouts.resolve(4, FL or FR or BL or BR, ChannelLayouts.fromMask(FL or FR or FC or BC, 4)).speakers)
    }

    /** Eight channels clicking in turn at 100·(c+1), the decoder saying [mask]. */
    private class Clicks(val channels: Int, val mask: Int) : PcmDecoder {
        var done = false
        override fun seek(us: Long) {}
        override fun next(): PcmDecoder.Block? {
            if (done) return null
            done = true
            val n = 2000
            return PcmDecoder.Block(0, 48_000, channels, FloatArray(n * channels) { i -> if ((i / channels) == 100 * (i % channels + 1)) 1f else 0f }, mask)
        }
        override fun close() {}
    }

    private fun play(dec: PcmDecoder, picks: List<Int> = emptyList(), layout: ChannelLayout? = null): FloatArray {
        val s = ClipAudioSource(dec, 0, 1.0, picks, TrackFormat(48_000, 2), 1000, layout = layout)
        val out = FloatArray(2000); s.read(0, 1000, out); s.close()
        return out
    }

    /** The continuous mix (preview and export): the decoder's mask decides, the user's choice over it. */
    @Test fun theMixFoldsByTheDecodersMask() {
        // 2.1: the LFE click (300) is heard nowhere
        val lfe = play(Clicks(3, FL or FR or LFE))
        assertEquals(0f, lfe[300 * 2], 0f); assertEquals(0f, lfe[300 * 2 + 1], 0f)
        // film-order 5.1 chosen by the user (L C R Ls Rs LFE): the third channel (300) is the right front
        val film = play(Clicks(6, 0), layout = ChannelLayouts.decode("FL,FC,FR,SL,SR,LFE")!!)
        assertEquals(0f, film[300 * 2], 0f); assertEquals(1f, film[300 * 2 + 1], 0f)
        assertEquals(h, film[200 * 2], 1e-6f); assertEquals(h, film[200 * 2 + 1], 1e-6f)
        // a decoder that gave stereo from a 5.1 file: no second fold
        val two = play(Clicks(2, FL or FR), layout = ChannelLayouts.assumed(6))
        assertEquals(1f, two[100 * 2], 0f); assertEquals(1f, two[200 * 2 + 1], 0f)
        // one chosen channel: just that one, on both sides
        val one = play(Clicks(6, 0), picks = listOf(2))
        assertEquals(1f, one[300 * 2], 0f); assertEquals(1f, one[300 * 2 + 1], 0f)
    }

    /** The player's path and the rendered effects take the same layout (a ProRes stream's picks folded by it). */
    @Test fun thePlayersMatrixFoldsPicksByTheirLayout() {
        val film = ChannelLayouts.decode("FL,FC,FR,SL,SR,LFE")!!
        val m = AudioChannels.matrix(8, (0..5).toList(), film)
        assertEquals(0f, m.getMixingCoefficient(2, 0), 0f); assertEquals(1f, m.getMixingCoefficient(2, 1), 0f)
        assertEquals(0f, m.getMixingCoefficient(5, 0), 0f)
        // the rendered effects' raw fold
        val f = java.io.File.createTempFile("chl", ".raw")
        val b = java.nio.ByteBuffer.allocate(6 * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        floatArrayOf(0f, 0f, 1f, 0f, 0f, 0f).forEach { b.putFloat(it) }
        f.writeBytes(b.array())
        Downmix.rawToStereo(f, film)
        val o = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(0f, o.getFloat(0), 0f); assertEquals(1f, o.getFloat(4), 0f)
        f.delete()
    }

    /** Speech and beats (analysis) hear the fold too: the centre's dialogue counts, the LFE doesn't. */
    @Test fun analysisFoldsByTheLayout() {
        val l = ChannelLayouts.assumed(6)
        val frame = floatArrayOf(0f, 0f, 1f, 0f, 0f, 0f) // the centre
        val lfe = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f)
        assertEquals(h, PcmSamples.mono(frame, 6, emptyList(), l)[0], 1e-6f)
        assertEquals(0f, PcmSamples.mono(lfe, 6, emptyList(), l)[0], 0f)
    }

    /** The project keeps its choices by media item and hands them on by the items' files. */
    @Test fun theProjectKeepsItsChoices() {
        ProjectChannelLayouts.set(7, 1, ChannelLayouts.decode("FL,FR,FC,BC")!!)
        val saved = ProjectChannelLayouts.toJson()
        ProjectChannelLayouts.load(null)
        ProjectChannelLayouts.load(JSONObject(saved.toString()))
        val f = Uri.parse("content://x/7")
        ProjectChannelLayouts.apply { if (it == 7L) f else null }
        assertEquals(listOf(Speaker.FL, Speaker.FR, Speaker.FC, Speaker.BC), ChannelLayouts.of(f, 1, 4)!!.speakers)
        assertEquals(ChannelLayout.Source.USER, ChannelLayouts.of(f, 1, 4)!!.source)
        // an old project without choices: none
        ProjectChannelLayouts.load(JSONObject())
        ProjectChannelLayouts.apply { f }
        assertEquals(ChannelLayout.Source.ASSUMED, ChannelLayouts.of(f, 1, 4)!!.source)
    }

    /** The clip's properties say an assumed order and offer the others; a choice is handed to the project. */
    @Test fun thePropertiesSayTheAssumedOrderAndLetItBeChosen() {
        val fake = FakeProps()
        val chosen = mutableListOf<String?>()
        val backend = object : PropsBackend by fake {
            override fun setChannelLayout(item: Long, stream: Int, layout: ChannelLayout?) { chosen += layout?.code }
        }
        fake.p = ClipProps(1L, "film.mkv", true, null, null, layout = LayoutChoice(7, 0, ChannelLayouts.assumed(4), ChannelLayouts.choices(4)))
        val st = EditorState().apply { props = backend; selected = 1L; inspecting = true }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.waitForIdle()
        rule.onNodeWithTag("channels:why").performScrollTo().assertTextContains("antar", substring = true)
        rule.onNodeWithTag("channels:1").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(listOf<String?>("FL,FR,FC,BC"), chosen)
    }
}
