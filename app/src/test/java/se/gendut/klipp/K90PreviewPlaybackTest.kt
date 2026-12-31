package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import kotlinx.coroutines.Deferred
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.engine.*
import java.io.File
import java.time.Instant

/** What the export makes ready and writes into the file, the look on the processor, and which sounds a start keeps clear of. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [K75ExportingTransformerShadow::class, K75ExportingExtractorShadow::class])
class K90PreviewPlaybackTest {
    private val ctx get() = K75Exporting.ctx
    private val movies = K75ExportingMediaProvider

    @Before fun setUp() = K75Exporting.setUp()
    @After fun tearDown() = K75Exporting.tearDown()

    /** The film was recorded when its first clip was, whatever order the files were imported in; a zero date is none. */
    @Test fun theFileGetsTheFirstClipsRecordingDate() {
        val bytes = javaClass.classLoader!!.getResource("hdr/sdr.mp4")!!.readBytes()
        val own = Mp4Date.read(File.createTempFile("k90", ".mp4", ctx.cacheDir).apply { writeBytes(bytes) })
        fun dated(first: String?): Long? {
            K75ExportingEncoder.reset(); movies.reset()
            K75ExportingEncoder.plan = { it.finish(bytes = bytes) }
            val later = K75Exporting.source()
            val earlier = K75Exporting.source()
            fun says(u: Uri, date: String) = ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(ctx, u), MediaMetadataRetriever.METADATA_KEY_DATE, date)
            says(later, "20240506T070809.000Z")
            if (first != null) says(earlier, first)
            val s = snap(listOf(track(1, listOf(clip(2, 0.0, 2.0), clip(1, 2.0, 2.0)))))
            val files = mapOf(1L to later, 2L to earlier)
            val r = K75Exporting.run { Exporter.export(ctx, s, { files[it] }, "Film", settings = ExportSettings(audio = false), onProgress = {}) }
            assertTrue("${r.exceptionOrNull()}", r.isSuccess)
            return Mp4Date.read(movies.rows.values.single().file)
        }
        val recorded = Instant.parse("2023-04-05T06:07:08Z").toEpochMilli()
        assertNotEquals(recorded, own)
        assertEquals(recorded, dated("20230405T060708.000Z"))
        assertEquals("without milliseconds", recorded, dated("20230405T060708Z"))
        for (none in listOf(null, "19040101T000000.000Z", "19700101T000000.000Z", "2023")) assertEquals("$none", own, dated(none))
    }

    private fun composition(vararg films: FilmEffect): Composition {
        val item = EditedMediaItem.Builder(MediaItem.fromUri("file:///k90/none.mp4")).setRemoveAudio(true).setEffects(Effects(emptyList(), films.toList())).build()
        // (the same clip twice: its film is made ready once)
        return Composition.Builder(listOf(EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO)).addItem(item).addItem(item).build())).build()
    }

    @Test fun eachFilmIsMadeReadyOnceBeforeTheEncoderAndACancelEndsIt() {
        Spektra.init(ctx)
        // (the file's size can't be read: the export's own is used)
        K75ExportingExtractorShadow.tracks = emptyList()
        val film = Film(grainAmount = 0f)
        val two = composition(FilmEffect(film), FilmEffect(film, refShort = 512))
        val told = ArrayList<Int?>()
        K75Exporting.run { Exporter.prepareFilm(ctx, composition(), 64 to 36) { told += it } }
        assertTrue("no film, nothing said", told.isEmpty())

        var job: Deferred<Unit>? = null
        job = K75Exporting.begin { Exporter.prepareFilm(ctx, two, 64 to 36) { told += it; if (it == 25) job!!.cancel() } }
        K75Exporting.drive(job)
        assertTrue(job.isCancelled)
        assertEquals("the line goes away", listOf(0, 25, null), told)

        for (size in listOf(64 to 36, null)) {
            told.clear()
            K75Exporting.run { Exporter.prepareFilm(ctx, two, size) { told += it } }
            assertEquals("size $size", listOf(0, 25, 50, 75, 100, null), told)
        }
    }

    private fun clips(film: Film, vararg uris: Uri) = Composition.Builder(listOf(
        EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO)).apply {
            uris.forEach {
                addItem(EditedMediaItem.Builder(MediaItem.fromUri(it)).setRemoveAudio(true)
                    .setEffects(Effects(emptyList(), listOf(FilmEffect(film, refShort = 512))))
                    .build())
            }
        }.build())).build()

    private fun source(name: String, w: Int, h: Int) = Uri.parse("file:///k90fq/$name").also {
        Perf.rememberCodec(it, Perf.Codec("video/avc", null, false, width = w, height = h))
    }

    // A cache miss invokes the checkpoint before any work and before insertion.
    private class ColdFrame : RuntimeException()
    private fun warm(film: Film, w: Int, h: Int) = try {
        FilmFx.setup(film).forImage(w, h, 512) { throw ColdFrame() }
        true
    } catch (_: ColdFrame) {
        false
    }

    private fun prepare(c: Composition, expect: Pair<Int, Int>?, progress: ((Int?) -> Unit)? = null) {
        Spektra.init(ctx)
        K75Exporting.run { Exporter.prepareFilm(ctx, c, expect, progress) }
    }

    @Test fun fiveSourcesKeepTheFirstFour() {
        val film = Film(grainAmount = 0.011f)
        val uris = List(5) { source("lru$it", 80 + 2 * it, 44) }
        val told = mutableListOf<Int?>()
        prepare(clips(film, *uris.toTypedArray(), uris[0]), null) { told += it }
        assertEquals((0..100 step 10).toList() + listOf(null), told)
        repeat(4) { assertTrue(warm(film, 80 + 2 * it, 44)) }
        assertFalse(warm(film, 88, 44))
    }

    @Test fun eachAxisFallsBackSeparatelyWithNullProgress() {
        listOf(
            (80 to 0) to (80 to 36), (0 to 44) to (64 to 44),
            (-1 to 46) to (64 to 46), (82 to -1) to (82 to 36),
            (84 to 48) to (84 to 48),
        ).forEachIndexed { i, (probed, wanted) ->
            val film = Film(grainAmount = 0.021f + i * 0.001f)
            prepare(clips(film, source("axis$i", probed.first, probed.second)), 64 to 36)
            assertTrue("case $i", warm(film, wanted.first, wanted.second))
            assertFalse("case $i", warm(film, 64, 36))
        }
    }

    @Test fun unresolvedDimensionsAreSkipped() {
        listOf(0 to 0, 90 to 0, 0 to 50).forEachIndexed { i, (w, h) ->
            val film = Film(grainAmount = 0.031f + i * 0.001f)
            val told = mutableListOf<Int?>()
            prepare(clips(film, source("skip$i", w, h)), null) { told += it }
            assertEquals(listOf(0, 50, 100, null), told)
            assertFalse(warm(film, w, h))
        }
    }

    /** Exposure, then the LUT, then the rest – as the player's effects lie. */
    @Test fun theLooksLutComesAfterTheExposureAndIsMixedIn() {
        val inverse = CubeLut("inverse", 2, FloatArray(24) { i -> 1f - ((i / 3 shr i % 3) and 1) }, FloatArray(3), FloatArray(3) { 1f })
        val src = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 80, 40)) }
        fun check(what: String, color: Int, look: Look) {
            val c = look.applyTo(src).getPixel(1, 1)
            assertTrue("$what: ${K75LayersStage.hex(c)}", K75LayersStage.near(c, color, 1))
        }
        check("whole", Color.rgb(55, 175, 215), Look(lut = inverse))
        check("half", Color.rgb(128, 128, 128), Look(lut = inverse, lutMix = 0.5f))
        check("exposed first", Color.rgb(0, 95, 175), Look(exposure = 1f, lut = inverse))
        check("a mix of nothing", Color.rgb(255, 160, 80), Look(exposure = 1f, lut = inverse, lutMix = 0f))
        assertSame("nothing to do", src, Look(lut = inverse, lutMix = 0f).applyTo(src))
    }

    /** Only a sound that is heard has pieces a start must keep clear of. */
    @Test fun aStartKeepsClearOnlyOfSoundsThatPlay() {
        val voice = track(1, listOf(clip(1, 1.0, 2.0), clip(2, 4.0, 1.0).copy(enabled = false)), listOf(TransitionSnap(9, "fade", 2.5, 1.0, 1, null)))
        val music = track(2, listOf(clip(3, 6.0, 2.0)))
        val picture = Layer("V1", listOf(Seg(0.0, 10.0, SegSrc.Media(7, 0.0, 1.0), null)))
        fun edges(vararg audio: TrackSnap, bottom: Layer? = picture, sound: Boolean = true) =
            CutSeek.edgesOf(snap(emptyList(), audio.toList()), bottom, sound) { false }.toList()
        val heard = listOf(1.0, 2.5, 3.0, 3.5)
        assertEquals(heard + listOf(6.0, 8.0), edges(voice, music))
        assertEquals("muted", heard, edges(voice, music.copy(muted = true)))
        assertEquals("another one solo", heard, edges(voice.copy(solo = true), music))
        assertEquals("solo but muted", emptyList<Double>(), edges(voice.copy(solo = true, muted = true), music))
        assertEquals("one mix", emptyList<Double>(), edges(voice, music, sound = false))
        assertEquals("no picture known: every edge", listOf(6.0, 8.0), edges(music.copy(muted = true), bottom = null))
    }
}
