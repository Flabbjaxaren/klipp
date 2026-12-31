package se.gendut.klipp

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.os.Looper
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.ChannelLayout
import se.gendut.klipp.engine.ChannelLayout.Source
import se.gendut.klipp.engine.ChannelLayouts
import se.gendut.klipp.engine.ExportSources
import se.gendut.klipp.engine.ProjectChannelLayouts
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.Speaker
import se.gendut.klipp.engine.SpeechCoverageDecoder
import se.gendut.klipp.engine.SpeechCoverageDecoders
import se.gendut.klipp.engine.SpeechCoverageNative
import se.gendut.klipp.engine.speechCoverageForgetAudio
import se.gendut.klipp.engine.speechCoverageUntil
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Whose word counts for a stream's channel order, and how a file and its decoder are asked for it in the background: what
 * they say is learned, what they don't say is told – never another stream's order, nor one of a file since replaced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SpeechCoverageDecoders::class])
class K90MeterChannelLayoutTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val main get() = shadowOf(Looper.getMainLooper())
    private val before = ChannelLayouts.onUnknown
    private val unknown = CopyOnWriteArrayList<Triple<Uri, Int, Int>>()

    private val lcrs = 0x4 or 0x8 or 0x10 or 0x400
    private val quad = 0x4 or 0x8 or 0x40 or 0x80

    @Before fun fresh() {
        SpeechCoverageNative.reset(); ChannelLayouts.clearForTest(); ProjectChannelLayouts.load(null); SourceIds.resetForTest(ctx.filesDir)
        ChannelLayouts.onUnknown = { uri, stream, n -> unknown += Triple(uri, stream, n) }
    }

    @After fun reset() {
        main.idle()
        ChannelLayouts.onUnknown = before
        ProjectChannelLayouts.load(null); ChannelLayouts.clearForTest(); speechCoverageForgetAudio()
        SourceIds.resetForTest(); SpeechCoverageNative.reset()
    }

    private fun file(name: String, vararg tracks: MediaFormat): Uri = Uri.parse("content://k90.layout/$name").also { u ->
        for (t in tracks) ShadowMediaExtractor.addTrack(DataSource.toDataSource(ctx, u), t, ByteArray(64))
    }
    private fun sound(channels: Int, mask: Int? = null, mime: String = "audio/mp4a-latm") =
        MediaFormat.createAudioFormat(mime, 48_000, channels).apply { mask?.let { setInteger(MediaFormat.KEY_CHANNEL_MASK, it) } }
    private fun output(channels: Int, mask: Int? = null) = sound(channels, mask, "audio/raw")
    private fun layout(code: String, source: Source = Source.USER) = ChannelLayouts.decode(code, source)!!
    private fun of(uri: Uri, stream: Int = 0, n: Int = 4) = ChannelLayouts.of(uri, stream, n)!!

    /** Everything asked before this has been answered (the questions are taken in turn): a file whose format says its order. */
    private fun answered() {
        val last = file("last-${System.nanoTime()}", sound(4, quad))
        ChannelLayouts.probe(ctx, last, listOf(4))
        speechCoverageUntil("the questions before") { of(last).source == Source.FILE }
        main.idle()
    }

    // ---- orders by count

    @Test fun everyCountHasItsUsualOrderAndOffersItFirst() {
        val usual = mapOf(
            3 to "FL,FR,FC", 4 to "FL,FR,BL,BR", 5 to "FL,FR,FC,BL,BR", 6 to "FL,FR,FC,LFE,BL,BR",
            7 to "FL,FR,FC,LFE,BC,SL,SR", 8 to "FL,FR,FC,LFE,BL,BR,SL,SR",
        )
        for ((n, code) in usual) {
            val a = ChannelLayouts.assumed(n)
            assertEquals(code, a.code)
            assertEquals("said to be a guess", Source.ASSUMED, a.source)
            val offered = ChannelLayouts.choices(n)
            assertTrue("$n: the usual first", offered.first().sameOrder(a))
            assertTrue("$n", offered.all { it.count == n && it.source == Source.USER })
            assertEquals("$n: each once", offered.size, offered.map { it.code }.toSet().size)
            assertTrue("$n: places of their own last", offered.last().speakers.all { it == Speaker.OTHER })
        }
        assertEquals("2.1 and a surround behind", listOf("L R C", "L R LFE", "L R Cb", "? ? ?"), ChannelLayouts.choices(3).map { it.label })
        assertTrue("the film order", "FL,FC,FR,SL,SR,BL,BR,LFE" in ChannelLayouts.choices(8).map { it.code })
        // a recorder of ten tracks: left, right and eight of no known place; nothing named to choose
        assertEquals("FL,FR" + ",OTHER".repeat(8), ChannelLayouts.assumed(10).code)
        assertEquals(1, ChannelLayouts.choices(10).size)
        assertEquals("a count that can't be is one channel", 1, ChannelLayouts.assumed(0).count)
        for ((n, code) in listOf(1 to "FC", 2 to "FL,FR")) assertEquals("nothing to guess", code to Source.FILE, ChannelLayouts.assumed(n).let { it.code to it.source })
    }

    @Test fun masksAndCodesThatNameNothingAreNoLayout() {
        assertNull(ChannelLayouts.fromMask(0, 4))
        assertNull(ChannelLayouts.fromMask(-1, 4))
        assertNull(ChannelLayouts.fromMask(quad, 0))
        assertNull(ChannelLayouts.decode(""))
        assertNull(ChannelLayouts.decode("FL,FR,SOFA"))
        assertEquals("FL,FR,LFE", layout(" FL, FR ,LFE").code)
        assertTrue(!layout("FL,FR").sameOrder(null) && !layout("FL,FR").sameOrder(layout("FR,FL")))
    }

    @Test fun theFirstWhoKnowsDecides() {
        val mine = layout("FL,FR,FC,LFE"); val files = layout("FL,FR,FC,BC", Source.FILE)
        fun said(mask: Int, chosen: ChannelLayout?) = ChannelLayouts.resolve(4, mask, chosen).let { it.code to it.source }
        assertEquals(mine.code to Source.USER, said(quad, mine))
        assertEquals("the decoder over the file", "FL,FR,BL,BR" to Source.FILE, said(quad, files))
        assertEquals("a decoder that says nothing: the file", files.code to Source.FILE, said(0, files))
        assertEquals("a choice for another count is no choice", "FL,FR,BL,BR" to Source.ASSUMED, said(0, layout("FL,FR,LFE")))
        assertEquals("FL,FR,BL,BR" to Source.ASSUMED, said(0, null))
    }

    // ---- what is known per file

    @Test fun aChoiceHoldsForItsStreamItsCountAndTheExportsCopy() {
        val uri = file("known"); val copy = Uri.parse("file:///copies/known")
        assertNull("stereo: nothing to fold", ChannelLayouts.of(uri, 0, 2))
        ChannelLayouts.learned(uri, 0, layout("FL,FR,FC,BC", Source.FILE))
        ChannelLayouts.setUsers(mapOf("$uri#1" to layout("FL,FR,FC,LFE")))
        assertEquals(Source.FILE, of(uri).source)
        assertEquals("FL,FR,FC,LFE", of(uri, 1).code)
        assertEquals("known for four, asked for six", Source.ASSUMED, of(uri, 0, 6).source)
        assertEquals(Source.ASSUMED, of(uri, 1, 6).source)
        assertEquals("a file of its own", Source.ASSUMED, of(copy).source)
        ExportSources.aliasForTest(copy, uri)
        try { assertEquals("the export's copy is folded as the source", "FL,FR,FC,BC" to "FL,FR,FC,LFE", of(copy).code to of(copy, 1).code) }
        finally { ExportSources.aliasForTest(copy, null) }
    }

    @Test fun onlyNewsPlansPlaybackAgain() {
        val uri = file("news"); val other = file("newsreel")
        main.idle()
        var at = ChannelLayouts.revision
        fun news(n: Int, what: String, act: () -> Unit) { act(); main.idle(); at += n; assertEquals(what, at, ChannelLayouts.revision) }
        val l = layout("FL,FR,FC,BC", Source.FILE)
        news(1, "learned") { ChannelLayouts.learned(uri, 0, l) }
        news(0, "the same again") { ChannelLayouts.learned(uri, 0, l) }
        news(1, "another file's") { ChannelLayouts.learned(other, 0, l) }
        news(1, "chosen") { ChannelLayouts.setUsers(mapOf("$uri#1" to l)) }
        news(0, "the same choices") { ChannelLayouts.setUsers(mapOf("$uri#1" to l)) }
        news(1, "the file replaced") { ChannelLayouts.sourceChanged(uri) }
        assertEquals("what was learned of it is gone, of the other not", Source.ASSUMED to Source.FILE, of(uri).source to of(other).source)
        assertEquals("the choice is the project's: it stays", l.code, of(uri, 1).code)
    }

    @Test fun aProjectsDamagedChoicesAreLeftOut() {
        val good = "FL,FR,FC,LFE"; val uri = file("linked")
        ProjectChannelLayouts.load(JSONObject().put("7:1", good).put("7:2", "FL,NOWHERE").put("x:1", good).put("7:y", good).put("8:0", good))
        assertEquals("an order that isn't one is not kept", setOf("7:1", "x:1", "7:y", "8:0"), ProjectChannelLayouts.chosen.keys)
        ProjectChannelLayouts.apply { if (it == 7L) uri else null }
        assertEquals(good to Source.USER, of(uri, 1).let { it.code to it.source })
        for (s in listOf(0, 2)) assertEquals("stream $s", Source.ASSUMED, of(uri, s).source)
        ProjectChannelLayouts.set(7, 1, null)
        ProjectChannelLayouts.apply { uri }
        assertEquals("taken back", Source.ASSUMED, of(uri, 1).source)
        assertEquals("the item linked now has its own", good, of(uri, 0).code)
    }

    // ---- asked for

    @Test fun theFilesOwnFormatIsEnough() {
        // the sound streams are counted without the picture; the stereo one is not asked for
        val uri = file("format", MediaFormat.createVideoFormat("video/avc", 64, 64), sound(2), sound(4, lcrs))
        ChannelLayouts.probe(ctx, uri, listOf(2, 4))
        speechCoverageUntil("the file's order") { of(uri, 1).source == Source.FILE }
        assertEquals("FL,FR,FC,BC", of(uri, 1).code)
        assertEquals(0, SpeechCoverageNative.decoders.get())
        ChannelLayouts.probe(ctx, uri, listOf(2, 4))
        answered()
        assertEquals("known: not asked again", emptyList<Any>(), unknown.toList())
    }

    @Test fun theDecoderIsAskedWhenTheFileDoesntSay() {
        val told = SpeechCoverageDecoder(output(4, lcrs))
        SpeechCoverageNative.decoder = { told }
        // (a mask of two for four channels says nothing)
        val uri = file("decoder", sound(4, 0x4 or 0x8))
        ChannelLayouts.probe(ctx, uri, listOf(4))
        speechCoverageUntil("the decoder's order") { of(uri).source == Source.FILE }
        assertEquals("FL,FR,FC,BC", of(uri).code)
        // one that gives sound without announcing its format
        val released = AtomicInteger()
        val atOnce = object : SpeechCoverageDecoder() {
            override val outputFormat = output(4, quad)
            override fun releaseOutputBuffer(index: Int, render: Boolean) { released.incrementAndGet(); super.releaseOutputBuffer(index, render) }
        }
        SpeechCoverageNative.decoder = { atOnce }
        val direct = file("direct", sound(4))
        ChannelLayouts.probe(ctx, direct, listOf(4))
        speechCoverageUntil("the format of its sound") { of(direct).source == Source.FILE }
        assertEquals("FL,FR,BL,BR", of(direct).code)
        assertEquals("the buffer given back, both decoders let go", listOf(1, 1, 1), listOf(released.get(), told.released.get(), atOnce.released.get()))
        assertTrue(unknown.isEmpty())
    }

    @Test fun whatNobodySaysIsToldOnceAndStaysAGuess() {
        val answers = linkedMapOf(
            "folded to stereo by the decoder" to output(2, 0x4 or 0x8),
            "no mask" to output(4),
            "no channel count" to MediaFormat().apply { setInteger(MediaFormat.KEY_CHANNEL_MASK, quad) },
            "a mask of another count" to output(4, 0x4 or 0x8 or 0x10),
        )
        for ((what, format) in answers) {
            val d = SpeechCoverageDecoder(format)
            SpeechCoverageNative.decoder = { d }
            val uri = file("silent-${what.length}", sound(4))
            unknown.clear()
            ChannelLayouts.probe(ctx, uri, listOf(4))
            ChannelLayouts.probe(ctx, uri, listOf(4))
            answered()
            assertEquals(what, listOf(Triple(uri, 0, 4)), unknown.toList())
            assertEquals(what, Source.ASSUMED, of(uri).source)
            assertEquals(what, 1, d.released.get())
        }
        assertEquals("one question each", answers.size, SpeechCoverageNative.decoders.get())
    }

    @Test fun aDecoderThatNeverAnswersOrCannotBeMadeIsGivenUp() {
        val polls = AtomicInteger()
        val mute = object : SpeechCoverageDecoder() {
            override fun dequeueInputBuffer(timeoutUs: Long) = if (polls.get() < 5) -1 else 0
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int { polls.incrementAndGet(); return MediaCodec.INFO_TRY_AGAIN_LATER }
        }
        SpeechCoverageNative.decoder = { mute }
        val a = file("mute", sound(4))
        ChannelLayouts.probe(ctx, a, listOf(4))
        answered()
        assertTrue("given up after a while: ${polls.get()}", polls.get() in 100..1000)
        assertEquals(1, mute.released.get())
        SpeechCoverageNative.decoder = { throw java.io.IOException("no codec") }
        val b = file("codecless", sound(4))
        ChannelLayouts.probe(ctx, b, listOf(4))
        answered()
        assertEquals(listOf(a, b), unknown.map { it.first })
        ChannelLayouts.onUnknown = null
        ChannelLayouts.probe(ctx, file("nobody listens", sound(4)), listOf(4))
        answered()
        assertEquals(2, unknown.size)
    }

    /** Another extractor numbered the streams and lists more of them: this one's stream may be another – nothing is learned. */
    @Test fun anotherStreamsOrderIsNeverTaken() {
        val numbered = file("numbered", sound(4, quad))
        AudioStreams.putForTest(numbered, listOf(4, 4))
        ChannelLayouts.probe(ctx, numbered, listOf(4))
        val short = file("short", sound(4, quad))
        AudioStreams.putForTest(short, listOf(4))
        ChannelLayouts.probe(ctx, short, listOf(4, 4))
        answered()
        assertEquals(listOf(Triple(numbered, 0, 4), Triple(short, 1, 4)), unknown.toList())
        assertEquals(Source.ASSUMED, of(numbered).source)
        assertEquals("the stream that is there, and the one that isn't", Source.FILE to Source.ASSUMED, of(short).source to of(short, 1).source)
        assertEquals(0, SpeechCoverageNative.decoders.get())
    }

    @Test fun anAnswerAboutAReplacedFileIsThrownAway() {
        val uri = file("replaced", sound(4))
        SourceIds.accept(ctx, uri, "first")
        val reached = CountDownLatch(1); val open = CountDownLatch(1)
        SpeechCoverageNative.decoder = { object : SpeechCoverageDecoder(output(4, lcrs)) { override fun start() { reached.countDown(); open.await(30, TimeUnit.SECONDS) } } }
        ChannelLayouts.probe(ctx, uri, listOf(4))
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS))
            assertEquals("replaced while it is asked", 2, SourceIds.accept(ctx, uri, "second"))
        } finally { open.countDown() }
        answered()
        assertEquals("the old file's order", Source.ASSUMED, of(uri).source)
        assertTrue("nor is the new one called unknown", unknown.isEmpty())
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder(output(4, quad)) }
        ChannelLayouts.probe(ctx, uri, listOf(4))
        answered()
        assertEquals("the new file is asked itself", "FL,FR,BL,BR" to Source.FILE, of(uri).let { it.code to it.source })
    }
}
