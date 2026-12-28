package se.gendut.klipp

import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.runtime.MutableState
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.VideoEncoderSettings
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.engine.*
import java.io.File

/** The whole export with only Media3's encoding replaced: what is tried again, what is saved, what is said, what is left behind. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75ExportingTransformerShadow::class, K75ExportingExtractorShadow::class])
class K75ExportingExportTest {
    private val ctx get() = K75Exporting.ctx
    private val encoder = K75ExportingEncoder
    private val movies = K75ExportingMediaProvider
    private val silent = ExportSettings(audio = false)

    private val gl = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    private val mediaCodec = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
    private val keep = Composition.HDR_MODE_KEEP_HDR

    @Before fun setUp() = K75Exporting.setUp()

    @After fun tearDown() {
        toneMap(0)
        ExportSources.freeForTest = null
        ExportSources.setNoRoomForTest(false)
        ExportPlace.choose(ctx, null)
        K75Exporting.tearDown()
    }

    /** The clips after each other, two seconds each. */
    private fun timeline(vararg sources: Uri): Snapshot = snap(listOf(track(1, sources.indices.map { clip(it + 1L, it * 2.0, 2.0) })))
    private fun files(vararg sources: Uri): (Long) -> Uri? = { sources.getOrNull(it.toInt() - 1) }

    private fun export(
        source: Uri, settings: ExportSettings = silent, grades: Map<Long, ClipGrade> = emptyMap(), s: Snapshot = timeline(source), progress: (Int) -> Unit = {},
    ): Result<Uri> = K75Exporting.run { Exporter.export(ctx, s, files(source), "Film", grades = grades, settings = settings, onProgress = progress) }

    private fun modes() = encoder.attempts.map { it.composition.hdrMode }
    private fun message(r: Result<*>) = r.exceptionOrNull()?.message
    private fun leftovers() = ctx.cacheDir.listFiles { f -> f.name.startsWith("export_") }.orEmpty().toList()
    private fun kept() = File(ctx.filesDir, "package-replace").listFiles().orEmpty().toList()

    /** Nothing was saved and nothing half made is left. */
    private fun assertNothingSaved() {
        assertTrue(movies.rows.values.all { it.deleted })
        assertTrue(leftovers().isEmpty())
    }

    private fun toneMap(v: Int) {
        @Suppress("UNCHECKED_CAST")
        (encoder.read(VideoPipeline, "hdrToneMap\$delegate") as MutableState<Int>).value = v
    }

    private fun signal(name: String): ByteArray =
        listOf("src", "app/src").map { File("$it/androidTest/assets/signals/$name") }.first { it.exists() }.readBytes()

    private fun resource(name: String): ByteArray = javaClass.classLoader!!.getResource(name)!!.readBytes()

    // ------------------------------------------------------------------------------------------- made and saved

    @Test fun aFinishedFilmIsPublishedInMoviesAndSaidAsItTurnedOut() {
        val r = export(K75Exporting.source())
        val (id, row) = movies.rows.entries.single()
        assertEquals(Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id.toString()), r.getOrThrow())
        assertEquals("Film.mp4", row.name)
        assertEquals("no longer pending", 0, row.pending)
        assertFalse(row.deleted)
        assertArrayEquals(encoder.FILM, row.file.readBytes())
        assertEquals("1280×720 · ${rateText(5_000_000)}", Exporter.lastResult)
        assertTrue(ExportGuard.isPublished(ctx))
        assertEquals(1, encoder.attempts.size)
        assertTrue(leftovers().isEmpty())
    }

    @Test fun anotherSizeThanAskedForIsSaid() {
        encoder.plan = { it.finish(width = 640, height = 360, bitrate = androidx.media3.common.C.RATE_UNSET_INT) }
        assertTrue(export(K75Exporting.source()).isSuccess)
        assertEquals("640×360 · " + Str.t(R.string.playback_export_size_mismatch, 1280, 720), Exporter.lastResult)
    }

    @Test fun aFilmThatLostItsEffectsIsSaid() {
        encoder.plan = { FilmGl.colorOnly.incrementAndGet(); it.finish() }
        assertTrue(export(K75Exporting.source()).isSuccess)
        assertTrue(Exporter.lastResult!!.endsWith(" · " + Str.t(R.string.export_film_color_only)))
    }

    @Test fun theProgressIsPassedOnWhileTheEncoderWorks() {
        encoder.percent = 37
        encoder.plan = { a -> Handler(Looper.getMainLooper()).postDelayed({ a.finish() }, 700) }
        val seen = ArrayList<Int>()
        assertTrue(export(K75Exporting.source(), progress = { seen += it }).isSuccess)
        assertTrue("polled several times", seen.size >= 2)
        assertEquals(setOf(37), seen.toSet())
    }

    @Test fun theExportsOwnDateIsWrittenIntoTheFile() {
        val film = resource("hdr/sdr.mp4")
        encoder.plan = { it.finish(bytes = film) }
        val before = System.currentTimeMillis() / 1000 * 1000
        assertTrue(export(K75Exporting.source(), silent.copy(exportDate = true)).isSuccess)
        val date = Mp4Date.read(movies.rows.values.single().file)
        assertNotNull(date)
        assertTrue(date!! in before..System.currentTimeMillis())
    }

    @Test fun anEmptyTimelineIsNotEncoded() {
        val source = K75Exporting.source()
        val r = K75Exporting.run { Exporter.export(ctx, timeline(source), { null }, "Film", settings = silent, onProgress = {}) }
        assertEquals(Str.t(R.string.playback_timeline_empty), message(r))
        assertTrue(encoder.attempts.isEmpty())
        assertNull(Exporter.lastResult)
        assertNothingSaved()
    }

    // ------------------------------------------------------------------------------------------- the encoder's settings

    @Test fun theChosenSettingsReachTheEncoder() {
        assertTrue(export(K75Exporting.source(), silent.copy(bitrateMbps = 8f, cbr = true, keyframeSec = 2f, audioKbps = 128)).isSuccess)
        val a = encoder.attempts.single()
        assertEquals(MimeTypes.VIDEO_H264, a.request.videoMimeType)
        assertEquals(8_000_000, a.video.bitrate)
        assertEquals(android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, a.video.bitrateMode)
        assertEquals(2f, a.video.iFrameIntervalSeconds, 0f)
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, a.video.profile)
        assertFalse(a.factory.ignoreBitrateCap)
        assertNotNull(a.factory.videoFormatHook)
        assertEquals(128_000, (encoder.read(a.factory, "requestedAudioEncoderSettings") as androidx.media3.transformer.AudioEncoderSettings).bitrate)
    }

    @Test fun automaticSettingsUseTheStandardBitrateAndTheOrdinaryProfileWhenHighIsOff() {
        val st = silent.copy(highProfile = false)
        assertTrue(export(K75Exporting.source(), st).isSuccess)
        val v = encoder.attempts.single().video
        assertEquals((st.videoMbps(1280, 720, 25.0).toFloat() * 1_000_000).toInt(), v.bitrate)
        assertEquals(android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, v.bitrateMode)
        assertEquals(VideoEncoderSettings.NO_VALUE, v.profile)
    }


    @Test fun aSizeNoCodecCanMakeIsRefusedBeforeEncoding() {
        val r = export(K75Exporting.source(), silent.copy(height = 8640))
        assertEquals(Str.t(R.string.exportplan_size_none, 15360, 8640), message(r))
        assertTrue(encoder.attempts.isEmpty())
    }

    // ------------------------------------------------------------------------------------------- tried again

    @Test fun aBitrateTheEncoderRefusesIsTriedOnceMoreWithinItsRange() {
        encoder.plan = { if (it.number == 1) it.fail(encoder.codecError(ExportException.ERROR_CODE_ENCODER_INIT_FAILED)) else it.finish() }
        assertTrue(export(K75Exporting.source(), silent.copy(bitrateMbps = 60f)).isSuccess)
        assertEquals(listOf(true, false), encoder.attempts.map { it.factory.ignoreBitrateCap })
        assertNotSame("a build of its own", encoder.attempts[0].composition, encoder.attempts[1].composition)
        assertEquals(1, movies.rows.size)
    }

    @Test fun anErrorThatIsNotTheBitratesIsNotTriedAgain() {
        val e = encoder.readError()
        encoder.plan = { it.fail(e) }
        val r = export(K75Exporting.source(), silent.copy(bitrateMbps = 60f))
        assertEquals(e.message, message(r))
        assertEquals(1, encoder.attempts.size)
        assertTrue(movies.rows.isEmpty())
        assertNothingSaved()
    }

    @Test fun theDefaultMakesEightBitH264OfATenBitSource() {
        VideoPipeline.depthReader = { _, _ -> 10 }
        assertTrue(export(K75Exporting.source()).isSuccess)
        val only = encoder.attempts.single()
        assertEquals(MimeTypes.VIDEO_H264, only.request.videoMimeType)
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, only.video.profile)
        assertFalse(Exporter.lastResult!!.contains(Str.t(R.string.playback_made_8bit)))
    }

    @Test fun aFailedTenBitEncodeBecomesAnEightBitFileAndIsSaid() {
        VideoPipeline.depthReader = { _, _ -> 10 }
        encoder.plan = { if (it.number == 1) it.fail(encoder.codecError(ExportException.ERROR_CODE_ENCODER_INIT_FAILED)) else it.finish() }
        assertTrue(export(K75Exporting.source(), silent.copy(bitDepth = 0)).isSuccess)
        val (ten, eight) = encoder.attempts
        assertEquals(MimeTypes.VIDEO_H265, ten.request.videoMimeType)
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, ten.video.profile)
        assertEquals("the plan's codec is kept", MimeTypes.VIDEO_H265, eight.request.videoMimeType)
        assertEquals(VideoEncoderSettings.NO_VALUE, eight.video.profile)
        assertTrue(Exporter.lastResult!!.endsWith(Str.t(R.string.playback_made_8bit)))
    }

    @Test fun aTenBitFileThatWorksSaysNothingOfEightBits() {
        VideoPipeline.depthReader = { _, _ -> 10 }
        assertTrue(export(K75Exporting.source(), silent.copy(bitDepth = 0)).isSuccess)
        assertEquals(1, encoder.attempts.size)
        assertFalse(Exporter.lastResult!!.contains(Str.t(R.string.playback_made_8bit)))
    }

    @Test fun tenBitsChosenByHandNeverBecomeEight() {
        val refused = encoder.codecError(ExportException.ERROR_CODE_ENCODING_FAILED)
        encoder.plan = { it.fail(refused) }
        val r = export(K75Exporting.source(), silent.copy(bitDepth = 10))
        assertEquals(Str.t(R.string.playback_ten_bit_failed), message(r))
        assertSame(refused, r.exceptionOrNull()!!.cause)
        assertEquals(1, encoder.attempts.size)

        // a file that can't be read isn't the ten bits' fault
        encoder.reset()
        val unread = encoder.readError()
        encoder.plan = { it.fail(unread) }
        assertSame(unread, export(K75Exporting.source(), silent.copy(bitDepth = 10)).exceptionOrNull())
        assertEquals(1, encoder.attempts.size)
        assertNothingSaved()
    }

    @Test fun hdrIsToneMappedTheOtherWayWhenTheFirstFails() {
        for ((setting, order, method) in listOf(Triple(0, listOf(gl, mediaCodec), "MediaCodec"), Triple(1, listOf(mediaCodec, gl), "OpenGL"))) {
            toneMap(setting)
            encoder.reset()
            encoder.plan = { if (it.number == 1) it.fail(encoder.codecError(ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)) else it.finish() }
            assertTrue(export(K75Exporting.source(VideoHdr.Kind.HLG)).isSuccess)
            assertEquals(order, modes())
            assertTrue(Exporter.lastResult!!.endsWith(Str.t(R.string.playback_tone_fallback, method)))
        }
    }

    @Test fun whenBothToneMappingsFailTheLastErrorIsTold() {
        val errors = listOf(encoder.codecError(ExportException.ERROR_CODE_DECODING_FAILED), encoder.codecError(ExportException.ERROR_CODE_DECODER_INIT_FAILED))
        encoder.plan = { it.fail(errors[it.number - 1]) }
        assertSame(errors[1], export(K75Exporting.source(VideoHdr.Kind.PQ)).exceptionOrNull())
        assertEquals(listOf(gl, mediaCodec), modes())
        assertNothingSaved()
    }

    @Test fun aSourceWhoseColourCannotBeReadIsNamed() {
        val r = export(K75Exporting.source(known = false))
        assertEquals(Str.t(R.string.playback_hdr_unknown, "c1"), message(r))
        assertTrue(encoder.attempts.isEmpty())
    }

    // ------------------------------------------------------------------------------------------- HDR and HLG files

    private fun black(kind: String) = File(ctx.cacheDir, "hdr_black_v1_${kind}_25.mp4").apply { writeBytes(byteArrayOf(1)) }

    @Test fun keptHdrIsSavedOnlyWhenTheFileHoldsTheSignal() {
        assertTrue("the test phone encodes HDR", EncoderCaps.hlgSupported && EncoderCaps.pqSupported)
        black("hlg"); black("pq")
        for ((kind, own, other) in listOf(Triple(VideoHdr.Kind.HLG, "hlg.mp4", "pq.mp4"), Triple(VideoHdr.Kind.PQ, "pq.mp4", "hlg.mp4"))) {
            encoder.reset(); movies.reset()
            encoder.plan = { it.finish(bytes = signal(own)) }
            assertTrue(export(K75Exporting.source(kind), silent.copy(hdr = true)).isSuccess)
            assertEquals(listOf(keep), modes())
            assertEquals(MimeTypes.VIDEO_H265, encoder.attempts.single().request.videoMimeType)
            assertEquals(1, movies.rows.size)

            for (wrong in listOf(other, "sdr-ramp.mp4")) {
                encoder.reset(); movies.reset()
                encoder.plan = { it.finish(bytes = signal(wrong)) }
                val r = export(K75Exporting.source(kind), silent.copy(hdr = true))
                assertEquals(Str.t(R.string.playback_hdr_invalid, kind.tag), message(r))
                assertEquals("the check's failure is no reason to encode again", 1, encoder.attempts.size)
                assertTrue(movies.rows.isEmpty())
            }
        }
        assertTrue(leftovers().isEmpty())
    }

    @Test fun aSilentFallBackFromHdrIsStopped() {
        black("hlg")
        // seen by the progress poll while the encoder still works
        encoder.plan = { it.fallBack(keep, gl) }
        assertEquals(Str.t(R.string.playback_hdr_fallback), message(export(K75Exporting.source(VideoHdr.Kind.HLG), silent.copy(hdr = true))))
        assertEquals(1, encoder.cancels)
        // a film that ends before the poll looked
        encoder.reset()
        encoder.plan = { it.fallBack(keep, gl); it.finish(bytes = signal("hlg.mp4")) }
        assertEquals(Str.t(R.string.playback_hdr_fallback), message(export(K75Exporting.source(VideoHdr.Kind.HLG), silent.copy(hdr = true))))
        assertEquals(0, encoder.cancels)
        assertTrue(movies.rows.isEmpty())
        // another fallback (the size) that keeps HDR is no reason to stop
        encoder.reset()
        encoder.plan = { it.fallBack(keep, keep); it.finish(bytes = signal("hlg.mp4")) }
        assertTrue(export(K75Exporting.source(VideoHdr.Kind.HLG), silent.copy(hdr = true)).isSuccess)
    }

    @Test fun anEmptyStretchInHdrNeedsItsBlackVideo() {
        val source = K75Exporting.source(VideoHdr.Kind.HLG)
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0), clip(2, 3.0, 2.0, item = 1)))))
        val r = export(source, silent.copy(hdr = true), s = s)
        assertEquals(Str.t(R.string.playback_hdr_black_missing), message(r))
        assertTrue(encoder.attempts.isEmpty())
        val b = black("hlg")
        encoder.plan = { it.finish(bytes = signal("hlg.mp4")) }
        assertTrue(export(source, silent.copy(hdr = true), s = s).isSuccess)
        assertTrue(encoder.attempts.single().composition.sequences.single().editedMediaItems.any { it.mediaItem.localConfiguration?.uri == Uri.fromFile(b) })
    }

    private val hsl = HslCurves().with(HslKind.HUE_SAT, HslCurve(listOf(0f to 0.5f, 0.3f to 0.8f, 1f to 0.5f)))

    @Test fun hlgFromSdrIsMadeOnceWithTheHdrEncoder() {
        encoder.plan = { it.finish(bytes = signal("hlg.mp4")) }
        assertTrue(export(K75Exporting.source(), silent.copy(hlg = true)).isSuccess)
        val a = encoder.attempts.single()
        assertEquals(keep, a.composition.hdrMode)
        assertEquals(MimeTypes.VIDEO_H265, a.request.videoMimeType)
        assertNotSame("the encoder is told HLG by a factory of Klipp's", a.factory, a.givenFactory)
        assertEquals("Media3 picks the HDR profile", VideoEncoderSettings.NO_VALUE, a.video.profile)
        // without HDR sources there is no other way to try
        encoder.reset()
        val e = encoder.codecError(ExportException.ERROR_CODE_ENCODING_FAILED)
        encoder.plan = { it.fail(e) }
        assertSame(e, export(K75Exporting.source(), silent.copy(hlg = true)).exceptionOrNull())
        assertEquals(1, encoder.attempts.size)
    }

    @Test fun hlgSaysWhichHdrClipsWentThroughSdr() {
        encoder.plan = { it.finish(bytes = signal("hlg.mp4")) }
        fun receipt(vararg n: GradeNode): String {
            assertTrue(export(K75Exporting.source(VideoHdr.Kind.HLG), silent.copy(hlg = true), if (n.isEmpty()) emptyMap() else mapOf(1L to ClipGrade(n.toList()))).isSuccess)
            return Exporter.lastResult!!
        }
        val plain = "1280×720 · ${rateText(5_000_000)}"
        assertEquals(plain, receipt())
        assertEquals("$plain · " + Str.p(R.plurals.playback_hlg_tone_mapped, 1, 1), receipt(GradeNode(1, hsl = hsl)))
        assertEquals("$plain · " + Str.t(R.string.app_hlg_hdr_before_drt), receipt(GradeNode(1, drt = Drt())))
    }

    @Test fun hlgFallsBackToTheDecodersToneMappingAndSaysSo() {
        encoder.plan = { if (it.number == 1) it.fail(encoder.codecError(ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)) else it.finish(bytes = signal("hlg.mp4")) }
        assertTrue(export(K75Exporting.source(VideoHdr.Kind.HLG), silent.copy(hlg = true), mapOf(1L to ClipGrade(listOf(GradeNode(1, hsl = hsl))))).isSuccess)
        assertEquals(listOf(gl, mediaCodec), modes())
        assertTrue(Exporter.lastResult!!.endsWith(Str.t(R.string.playback_hlg_via_sdr)))
        // both ways failed: no receipt of a file
        encoder.reset()
        encoder.plan = { it.fail(encoder.codecError(ExportException.ERROR_CODE_ENCODING_FAILED)) }
        assertTrue(export(K75Exporting.source(VideoHdr.Kind.HLG), silent.copy(hlg = true)).isFailure)
        assertEquals(listOf(gl, mediaCodec), modes())
        assertNull(Exporter.lastResult)
    }

    // ------------------------------------------------------------------------------------------- stopped

    @Test fun aCancelStopsTheEncoderAndLeavesNothing() {
        encoder.plan = { File(it.path).writeText("half") }
        val source = K75Exporting.source(VideoHdr.Kind.HLG)
        val job = K75Exporting.begin { Exporter.export(ctx, timeline(source), files(source), "Film", settings = silent, onProgress = {}) }
        K75Exporting.drive(job) { encoder.attempts.isNotEmpty() }
        assertEquals(1, leftovers().size)
        job.cancel()
        K75Exporting.drive(job)
        assertTrue(job.isCancelled)
        assertEquals("no other tone mapping is tried", 1, encoder.attempts.size)
        assertEquals(1, encoder.cancels)
        assertTrue(movies.rows.isEmpty())
        assertNothingSaved()
    }

    @Test fun theTestBuildsEncoderFailureStopsTheEncoder() {
        val was = ExportLatch.enabled
        ExportLatch.enabled = true
        try {
            ExportTestPoints.failNextEncode()
            encoder.percent = 40
            encoder.plan = {}
            val seen = ArrayList<Int>()
            assertEquals("test point: the encoder failed", message(export(K75Exporting.source(), progress = { seen += it })))
            assertTrue(seen.isEmpty())
            assertEquals(1, encoder.cancels)
            assertNothingSaved()
        } finally { ExportLatch.enabled = was }
    }

    // ------------------------------------------------------------------------------------------- sources that change

    private val inPlace = silent.copy(copySources = false)
    private fun Uri.file() = File(path!!)

    @Test fun aSourceChangedWhileTheFilmIsMadeIsNotSaved() {
        fun case(text: Int, change: (File) -> Unit) = text to change
        val changes = listOf(
            case(R.string.playback_source_changed_during) { f -> f.writeText("another film, and longer than the first") },
            // the same length and the same time: only the content tells
            case(R.string.playback_source_changed_during) { f -> val t = f.lastModified(); f.writeText(f.readText().reversed()); assertTrue(f.setLastModified(t)) },
            case(R.string.playback_source_unreadable_after) { f -> assertTrue(f.delete()) },
        )
        for ((text, change) in changes) {
            encoder.reset()
            val source = K75Exporting.source(VideoHdr.Kind.HLG)
            encoder.plan = { change(source.file()); it.finish() }
            val r = export(source, inPlace)
            assertTrue(r.exceptionOrNull() is SourceChangedException)
            assertEquals(Str.t(text, source.lastPathSegment!!), message(r))
            assertEquals("not encoded again", 1, encoder.attempts.size)
            assertTrue(movies.rows.isEmpty())
            assertNothingSaved()
        }
    }

    @Test fun anUntouchedSourceReadInPlaceIsSaved() {
        assertTrue(export(K75Exporting.source(), inPlace).isSuccess)
        assertEquals(1, movies.rows.size)
    }

    @Test fun aSourceChangedOrGoneBeforeTheExportStopsIt() {
        val changed = K75Exporting.source()
        assertEquals(false, SourceIds.checkCheap(ctx, changed))
        changed.file().writeText("another film, and longer than the first")
        val r = export(changed, inPlace)
        assertTrue(r.exceptionOrNull() is SourceChangedException)
        assertEquals(Str.t(R.string.playback_source_changed_before, changed.lastPathSegment!!), message(r))

        val gone = K75Exporting.source()
        assertTrue(gone.file().delete())
        assertEquals(Str.t(R.string.playback_source_unreadable, gone.lastPathSegment!!), message(export(gone, inPlace)))
        assertTrue(encoder.attempts.isEmpty())
    }

    /** The project is still dropping what it made of the old file: neither way of reading the sources goes on. */
    @Test fun aChangeTheProjectIsDealingWithStopsTheExportUntilItIsDone() {
        val source = K75Exporting.source()
        SourceIds.onProjectSource = {}
        SourceIds.checkCheap(ctx, source)
        source.file().writeText("another film, and longer than the first")
        assertEquals(true, SourceIds.checkCheap(ctx, source))
        Perf.hdrForTest(source, false)
        for (st in listOf(silent, inPlace)) {
            val r = export(source, st)
            assertEquals(Str.t(R.string.playback_source_changed_before, source.lastPathSegment!!), message(r))
        }
        assertTrue(encoder.attempts.isEmpty())
        SourceIds.handled(source)
        for (st in listOf(silent, inPlace)) assertTrue(export(source, st).isSuccess)
    }

    @Test fun theEncoderReadsVerifiedCopiesThatAreRemovedAfterwards() {
        val f = File.createTempFile("k75source", ".mp4").apply { deleteOnExit(); writeBytes(resource("hdr/sdr.mp4")) }
        try {
            // (Robolectric's disk says it is full)
            ExportSources.freeForTest = { Long.MAX_VALUE }
            val copies = ExportSources.dir(ctx)
            var read: Uri? = null
            var whole = false
            encoder.plan = { a ->
                read = a.composition.sequences.single().editedMediaItems.first().mediaItem.localConfiguration!!.uri
                whole = File(read!!.path!!).readBytes().contentEquals(f.readBytes())
                a.finish()
            }
            val s = snap(listOf(track(1, listOf(clip(1, 0.0, 0.2, sourceIn = 0.0)))))
            assertTrue(export(Uri.fromFile(f), s = s).isSuccess)
            assertEquals(copies.path, File(read!!.path!!).parent)
            assertTrue(whole)
            assertTrue(copies.listFiles().orEmpty().isEmpty())
            assertTrue("the source itself stays", f.exists())

            // no room for the copies
            encoder.reset()
            ExportSources.freeForTest = { 0L }
            assertTrue(export(Uri.fromFile(f), s = s).exceptionOrNull() is ExportSources.Refused)
            assertTrue(ExportSources.noRoom)
            assertTrue(encoder.attempts.isEmpty())
        } finally { f.delete() }
    }

    // ------------------------------------------------------------------------------------------- freeze frames

    @Test fun aFreezeFrameIsTakenFromTheOriginalOrStopsTheExport() {
        val source = K75Exporting.source()
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0).copy(hold = 1.5)))))
        FrameHolds.taker = { _, _, _, _, _, _ -> error("no frame") }
        assertEquals(Str.t(R.string.holds_original_failed, source.lastPathSegment!!, 1.5), message(export(source, s = s)))
        assertTrue(encoder.attempts.isEmpty())

        FrameHolds.taker = { _, _, _, _, _, _ -> FrameHolds.Picture(HoldImage.Info(8, 4)) { _, row -> row.fill(30_000) } }
        assertTrue(export(source, s = s).isSuccess)
        val item = encoder.attempts.single().composition.sequences.single().editedMediaItems.single().mediaItem.localConfiguration!!
        assertEquals("holds", File(item.uri.path!!).parentFile!!.name)
        assertEquals(2000L, item.imageDurationMs)
    }

    // ------------------------------------------------------------------------------------------- saving

    /** The film was made: a failed save never encodes it again, it is kept in the app instead. */
    @Test fun aFilmMoviesDoesNotTakeIsKeptInTheApp() {
        val length = encoder.FILM.size.toLong()
        val video = K75ExportingExtractorShadow.tracks
        fun case(why: String, broken: () -> Unit) = broken to why
        val cases = listOf(
            case(Str.t(R.string.playback_create_file_failed)) { movies.refuseInsert = true },
            case(Str.t(R.string.playback_write_file_failed)) { movies.refusePublish = true },
            case(Str.t(R.string.playback_copy_not_whole, 10L, length)) { movies.cutShort = true },
            case(Str.t(R.string.playback_copy_unreadable)) { K75ExportingExtractorShadow.tracks = emptyList() },
        )
        VideoPipeline.depthReader = { _, _ -> 10 }
        for ((i, case) in cases.withIndex()) {
            val (broken, why) = case
            encoder.reset(); movies.reset(); K75ExportingExtractorShadow.tracks = video
            broken()
            // (Auto: a 10-bit film, which a failed encode – not a failed save – would make again in 8 bits)
            val r = export(K75Exporting.source(), silent.copy(bitDepth = 0))
            assertEquals(Str.t(R.string.export_video_kept), message(r))
            assertEquals(why, r.exceptionOrNull()!!.cause?.message)
            assertEquals(1, encoder.attempts.size)
            assertNothingSaved()
            assertEquals(i + 1, kept().size)
            assertTrue(kept().all { it.name.endsWith("_Film.mp4") && it.length() == length })
        }
    }

    @Test fun aFolderThatCannotBeReachedGivesWayToMovies() {
        val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AFilmer")
        val note = Str.t(R.string.playback_place_unreachable, "Filmer")
        // the grant is there but the folder isn't
        ExportPlace.choose(ctx, tree)
        assertEquals(tree, ExportPlace.usable(ctx))
        assertTrue(export(K75Exporting.source()).isSuccess)
        assertTrue(Exporter.lastResult!!.endsWith(note))
        // the grant taken back
        ctx.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertNull(ExportPlace.usable(ctx))
        assertTrue(export(K75Exporting.source()).isSuccess)
        assertTrue(Exporter.lastResult!!.endsWith(note))
        assertEquals(2, movies.rows.values.count { it.pending == 0 && !it.deleted })
        // no folder chosen: nothing to say
        ExportPlace.choose(ctx, null)
        assertTrue(export(K75Exporting.source()).isSuccess)
        assertFalse(Exporter.lastResult!!.contains(note))
    }

    // ------------------------------------------------------------------------------------------- sound only

    @Test fun aSoundFileIsRefusedBeforeAnythingIsMade() {
        val source = K75Exporting.source()
        val sound = ExportSettings(soundOnly = true)
        assertEquals(Str.t(R.string.sound_empty), message(export(source, sound)))
        val long = snap(emptyList(), listOf(track(2, listOf(clip(1, 0.0, 100_000.0)))), mediaSec = 200_000.0)
        assertEquals(Str.t(R.string.sound_large), message(export(source, sound, s = long)))
        val muted = snap(emptyList(), listOf(track(2, listOf(clip(1, 0.0, 2.0))).copy(muted = true)))
        assertEquals(Str.t(R.string.sound_empty), message(export(source, sound, s = muted)))
        assertTrue(encoder.attempts.isEmpty())
        assertTrue(movies.rows.isEmpty())
    }
}
