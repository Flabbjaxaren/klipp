package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.effect.KlippFrameFill
import androidx.media3.effect.KlippHlgPass
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.PlaybackCoverageFixture.uriOf
import se.gendut.klipp.engine.*
import se.gendut.klipp.engine.mix.ContinuousExport
import java.io.File

/** What the export and the preview are built of where there is no clip, where a clip is held, and where HDR goes in or out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75ExportingTransformerShadow::class, K75ExportingExtractorShadow::class])
class K75ExportingCompositionTest {
    private val silent = ExportSettings(audio = false)
    private val gl = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    private val mediaCodec = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC

    @Before fun setUp() {
        K75Exporting.setUp()
        BlankFrame.init(K75Exporting.ctx)
    }

    @After fun tearDown() {
        for (i in 1L..3L) Perf.hdrForTest(uriOf(i)!!, null)
        K75Exporting.tearDown()
    }

    private fun items(c: Composition, sequence: Int = 0): List<EditedMediaItem> = c.sequences[sequence].editedMediaItems
    private fun uri(i: EditedMediaItem) = i.mediaItem.localConfiguration?.uri
    private fun fx(i: EditedMediaItem) = i.effects.videoEffects
    private fun range(i: EditedMediaItem) = i.mediaItem.clippingConfiguration.let { it.startPositionUs to it.endPositionUs }
    private fun one(vararg c: ClipSnap) = snap(listOf(track(1, c.toList())))
    private val gapped = one(clip(1, 1.0, 2.0), clip(2, 4.0, 2.0))

    // ------------------------------------------------------------------------------------------- empty stretches

    @Test fun thePreviewReadsOnThroughAnEmptyStretchAsVideo() {
        val i = items(CompositionBuilder.buildFull(gapped, uriOf)!!.composition)
        assertEquals(listOf(LiveCuts.GAP_URI, uriOf(1), LiveCuts.GAP_URI, uriOf(2)), i.map(::uri))
        assertEquals(0L to 1_000_000L, range(i[0]))
        assertTrue(i[0].removeAudio)
        assertEquals(listOf(1_000_000L, 4_000_000L), listOf(i[1], i[3]).map { fx(it).filterIsInstance<PrerollDrop>().single().startUs })
    }

    /** The black video is SDR: beside an HDR clip, and with a renderer per item, the stretch is Media3's own gap. */
    @Test fun anEmptyStretchBesideHdrOrWithSeveralRenderersIsMedia3sGap() {
        Perf.hdrForTest(uriOf(1)!!, true)
        val beside = items(CompositionBuilder.buildFull(gapped, uriOf)!!.composition)
        assertEquals(4, beside.size)
        assertTrue(beside.none { uri(it) == LiveCuts.GAP_URI })
        Perf.hdrForTest(uriOf(1)!!, false)
        LiveCuts.oneRenderer = false
        val several = items(CompositionBuilder.buildFull(gapped, uriOf)!!.composition)
        assertTrue(several.none { uri(it) == LiveCuts.GAP_URI || fx(it).any { e -> e is PrerollDrop } })
        assertEquals(listOf(uriOf(1), uriOf(2)), several.map(::uri).filter { it in listOf(uriOf(1), uriOf(2)) })
    }

    @Test fun theExportShowsABlankPictureWithAFrameInEverySlot() {
        val blank = Uri.fromFile(BlankFrame.file()!!)
        val i = items(CompositionBuilder.buildFull(gapped, uriOf, output = silent)!!.composition)
        assertEquals(listOf(blank, uriOf(1), blank, uriOf(2)), i.map(::uri))
        for (gap in listOf(i[0], i[2])) {
            assertEquals(1_000_000L, gap.durationUs)
            assertEquals(1000L, gap.mediaItem.localConfiguration!!.imageDurationMs)
            assertEquals(25, gap.frameRate)
            assertTrue(fx(gap)[0] is Presentation && fx(gap)[1] is KlippFrameFill)
        }
        assertTrue("the clips too", listOf(i[1], i[3]).all { fx(it).count { e -> e is KlippFrameFill } == 1 })
    }

    /** The shorter layer is filled to the film's end, and an upper layer's clip reads on into the stretch after it. */
    @Test fun aLayerThatEndsEarlyIsFilledToTheEnd() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 6.0))), track(2, listOf(clip(2, 1.0, 1.0)))))
        val b = CompositionBuilder.buildFull(s, uriOf, output = silent)!!
        val upper = b.composition.sequences.map { it.editedMediaItems }.single { l -> l.any { uri(it) == uriOf(2) } }
        assertEquals(3, upper.size)
        assertEquals(999_000L to 2_199_000L, range(upper[1]))
        assertEquals(6_000_000L, upper[0].durationUs + 1_200_000L + upper[2].durationUs)
    }

    @Test fun hdrFillsEmptyStretchesWithItsBlackVideoInPieces() {
        val black = File(K75Exporting.ctx.cacheDir, "black.mp4").apply { writeBytes(byteArrayOf(1)) }
        val s = one(clip(1, 0.0, 2.0), clip(2, 42.0, 2.0))
        fun build(k: HdrKeep) = CompositionBuilder.buildFull(s, uriOf, output = silent.copy(hdr = true), hdrKeep = k)!!
        val pieces = items(build(HdrKeep(false, black, HdrKeep.BLACK_LENGTH_S)).composition).filter { uri(it) == Uri.fromFile(black) }
        // 40 s in pieces of at most 18, each read 1 ms early as the clips are
        assertEquals(listOf(999_000L to 18_999_000L, 999_000L to 18_999_000L, 999_000L to 4_999_000L), pieces.map(::range))
        assertTrue(pieces.all { it.durationUs == 20_000_000L && it.removeAudio && fx(it).any { e -> e is KlippFrameFill } })
        for (none in listOf(null, File(black.path + ".gone")))
            assertThrows(CompositionBuilder.HdrBlackMissing::class.java) { build(HdrKeep(true, none, HdrKeep.BLACK_LENGTH_S)) }
    }

    // ------------------------------------------------------------------------------------------- text without a picture

    private val caption = CaptionSnap(5, 0.5, 1.0, "Hej")
    private val title = clip(4, 0.0, 3.0).copy(text = TextSnap("Titel", 60.0, null, null))

    @Test fun textAloneIsExportedOnBlackButNotInThePreview() {
        val s = one(title).let { it.copy(sequence = it.sequence!!.copy(captions = listOf(caption))) }
        val b = CompositionBuilder.buildFull(s, uriOf, output = silent)!!
        val base = items(b.composition).single()
        assertTrue(b.hasVideo)
        assertEquals(Uri.fromFile(BlankFrame.file()!!), uri(base))
        assertEquals(3_000_000L, base.durationUs)
        assertEquals(1, b.composition.effects.videoEffects.count { it is OverlayEffect })
        assertNull("the preview draws the text itself", CompositionBuilder.buildFull(s, uriOf))
        assertNull(CompositionBuilder.buildFull(s, uriOf, output = silent, range = 0.0..1.0))
        assertTrue(CompositionBuilder.exportHasContent(s))
        assertFalse(CompositionBuilder.exportHasContent(Snapshot.EMPTY))
    }

    @Test fun textAndMatteAreDrawnOverTheWholePictureAndCanBeLeftOut() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 3.0))), track(2, listOf(title))), captions = listOf(caption))
        val side = ProjectSide(Matte(2.39f), { _, _ -> 0f }, TitleFollow.Data())
        fun effects(overlays: Boolean, st: ExportSettings = silent, range: ClosedFloatingPointRange<Double>? = null) =
            CompositionBuilder.buildFull(s, uriOf, overlays = overlays, output = st, side = side, range = range)!!.composition.effects.videoEffects
        val all = effects(true)
        val matte = all.indexOfFirst { it is MatteEffect }
        val text = all.indexOfFirst { it is OverlayEffect }
        assertTrue("the text lies over the matte", matte in 0 until text)
        assertTrue(all[0] is Presentation)
        assertTrue(effects(false).none { it is MatteEffect || it is OverlayEffect })
        assertTrue("a pre-rendered part has no matte", effects(true, range = 0.0..1.0).none { it is MatteEffect })
        assertEquals(1, effects(true, silent.copy(hlg = true)).count { it is OverlayEffect })
    }

    // ------------------------------------------------------------------------------------------- freeze frames

    private fun picture(s: Snapshot, clip: Long, sec: Double, mode: Int = Composition.HDR_MODE_KEEP_HDR): File =
        FrameHolds.fullFor(uriOf(clip)!!, sec, mode, HoldPicks.of(s).getValue(clip))!!.apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }

    @Test fun aFreezeFrameWithoutItsPictureIsAStretchUntilItIsMade() {
        val s = one(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0).copy(hold = 1.5))
        val blank = Uri.fromFile(BlankFrame.file()!!)
        assertEquals(listOf(uriOf(1), blank), items(CompositionBuilder.buildFull(s, uriOf, output = silent)!!.composition).map(::uri))
        val made = picture(s, 2, 1.5)
        val held = items(CompositionBuilder.buildFull(s, uriOf, output = silent)!!.composition)[1]
        assertEquals(Uri.fromFile(made), uri(held))
        assertEquals(2_000_000L, held.durationUs)
        assertEquals(2000L, held.mediaItem.localConfiguration!!.imageDurationMs)
        assertEquals(1, fx(held).count { it is KlippFrameFill })
    }

    @Test fun anHdrClipsFreezeFrameFollowsItsClipsWayIntoHlg() {
        Perf.hdrForTest(uriOf(1)!!, true)
        val s = one(clip(1, 0.0, 2.0).copy(hold = 1.5))
        val signal = picture(s, 1, 1.5, FrameHolds.HLG)
        val decoded = picture(s, 1, 1.5, mediaCodec)
        fun build(mode: Int, grades: Map<Long, ClipGrade> = emptyMap()): Pair<EditedMediaItem, HlgBuildNotes> {
            val notes = HlgBuildNotes()
            val b = CompositionBuilder.buildFull(s, uriOf, hdrMode = mode, output = silent.copy(hlg = true), grades = grades, hlgNotes = notes)!!
            return items(b.composition).single() to notes
        }
        build(gl).let { (item, notes) ->
            assertEquals(Uri.fromFile(signal), uri(item))
            assertEquals(setOf(signal), notes.holdPictures.toSet())
            assertTrue(fx(item).none { it is SdrHlg.Effect })
        }
        build(gl, mapOf(1L to ClipGrade(listOf(GradeNode(1, sat = 1.2f))))).let { (item, _) ->
            assertEquals("to SDR values before the grade and back after it", listOf(true, false), fx(item).filterIsInstance<SdrHlg.Effect>().map { it.toSdr })
        }
        // the decoder's tone mapping: the clip comes in as SDR, its freeze frame too
        assertEquals(Uri.fromFile(decoded), uri(build(mediaCodec).first))
    }

    // ------------------------------------------------------------------------------------------- HLG

    @Test fun eachClipGetsTheConversionItsSourceAndGradeNeed() {
        Perf.hdrForTest(uriOf(1)!!, true)
        Perf.hdrForTest(uriOf(2)!!, false)
        val s = one(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0))
        fun build(mode: Int, notes: HlgBuildNotes = HlgBuildNotes(), vararg n: GradeNode) = items(CompositionBuilder.buildFull(s, uriOf, hdrMode = mode,
            output = silent.copy(hlg = true), grades = if (n.isEmpty()) emptyMap() else listOf(1L, 2L).associateWith { ClipGrade(n.toList()) }, hlgNotes = notes)!!.composition)
        assertEquals("ungraded: the pass sees to an HDR signal", listOf(1, 1), build(gl).map { i -> fx(i).count { it is KlippHlgPass } })
        // HSL curves stop at SDR white: the HDR clip is tone mapped before them, the SDR clip expanded as video after
        val curve = GradeNode(1, hsl = HslCurves().with(HslKind.HUE_SAT, HslCurve(listOf(0f to 0.5f, 0.3f to 0.8f, 1f to 0.5f))))
        val tonedNotes = HlgBuildNotes()
        val toned = build(gl, tonedNotes, curve)
        assertTrue(toned.all { i -> fx(i).none { it is KlippHlgPass } })
        assertEquals(listOf(false, true), toned.map { i -> fx(i).any { it === SdrHlg.Video } })
        assertEquals(setOf(1L), tonedNotes.toneMapped.toSet())
        val graded = build(gl, n = arrayOf(GradeNode(1, sat = 1.2f)))
        assertEquals(2, fx(graded[0]).count { it is KlippHlgPass })
        // rendered by the grade itself
        val notes = HlgBuildNotes()
        val own = build(gl, notes, GradeNode(1, drt = Drt()))
        assertTrue(own.all { i -> fx(i).none { it is KlippHlgPass || it === SdrHlg.Video } })
        assertTrue(notes.hdrBeforeDrt)
        // an SDR clip matched to the HDR one beside it
        val matched = build(gl, HlgBuildNotes(mapOf(2L to 1.2f)), curve)
        assertTrue(fx(matched[1]).any { it is SdrHlg.MatchedVideo } && fx(matched[1]).none { it === SdrHlg.Video })
    }

    // ------------------------------------------------------------------------------------------- size, rate and live grades

    @Test fun largeFootageIsScaledDownBeforeTheEffectsOfThePreview() {
        val source = K75Exporting.source()
        val s = one(clip(1, 0.0, 2.0))
        SourceSizes.probed(source, 3840, 2160)
        fun scaled(short: Int, out: Int = short) = fx(items(CompositionBuilder.buildFull(s, { source }, previewShort = short, outShort = out)!!.composition).single()).count { it is Presentation }
        assertEquals("only the fit to the frame", 1, scaled(0))
        assertEquals(2, scaled(360))
        assertEquals("computed small, shown at full size", 2, scaled(360, out = 0))
    }

    @Test fun aLiveGradeAndTheNodeCacheReplaceTheFixedOne() {
        val source = K75Exporting.source()
        val c = clip(1, 0.0, 0.5, sourceIn = 0.0)
        val grade = ClipGrade(listOf(GradeNode(1, sat = 1.3f, cache = true), GradeNode(2, contrast = 1.2f)))
        val s = one(c)
        fun item(cache: Boolean) = items(CompositionBuilder.buildFull(s, { source }, grades = mapOf(1L to grade), liveGrades = true, nodeCache = cache)!!.composition).single()
        val request = NodeCache.request(c, source, MediaProbe.length(source, 10.0), grade)
        assertNotNull(request)
        assertEquals("not made yet", source, uri(item(true)))
        val file = File(K75Exporting.ctx.cacheDir, "k75-node.mp4").apply { writeBytes(byteArrayOf(1)) }
        NodeCache.putReadyForTest(request!!.key, file, source.toString())
        assertEquals(Uri.fromFile(file), uri(item(true)))
        assertEquals(source, uri(item(false)))
        assertTrue("the nodes in the file aren't computed again", fx(item(true)).count { it is GradeNodeEffect } < fx(item(false)).count { it is GradeNodeEffect })
    }

    @Test fun aPartRenderedWithItsPreRollStartsOnItsSlotAndAPreparedPlanIsForTheWhole() {
        val s = one(clip(1, 0.0, 4.0))
        val b = CompositionBuilder.buildFull(s, uriOf, output = silent, range = 1.0..3.0, visibleFrom = 1.5)!!
        assertEquals(1, b.composition.effects.videoEffects.count { it is KlippFrameFill })
        assertEquals(1_000_000L, b.frameOwner!!.originUs)
        assertTrue("cut inside the clip", b.frameOwner!!.cutAtStart)
        assertFalse(CompositionBuilder.buildFull(s, uriOf, output = silent, range = 0.0..3.0)!!.frameOwner!!.cutAtStart)
        val planned = CompositionBuilder.planned(s, uriOf)
        assertThrows(IllegalArgumentException::class.java) { CompositionBuilder.buildFull(s, uriOf, planned = planned, range = 1.0..3.0) }
        assertThrows(IllegalArgumentException::class.java) { CompositionBuilder.buildFull(s, uriOf, planned = planned, transitions = false) }
    }

    // ------------------------------------------------------------------------------------------- sound

    private fun sounding(mix: String = "Stereo", rate: Int = 44_100): Snapshot {
        AudioStreams.timingForTest = { AudioStreams.Timing.REGULAR }
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0)))), listOf(track(2, listOf(clip(2, 1.0, 1.0)))))
        return s.copy(sequence = s.sequence!!.copy(mix = mix, sampleRate = rate))
    }

    @Test fun theMixedSoundTakesThePiecesPlace() {
        val s = sounding()
        val wav = File(K75Exporting.ctx.cacheDir, "mix.wav")
        fun build(mix: ContinuousExport.Mix?, st: ExportSettings = ExportSettings()) = CompositionBuilder.buildFull(s, uriOf, output = st, continuous = mix)!!.composition
        val mixed = build(ContinuousExport.Mix(Uri.fromFile(wav), wav, 88_200, 44_100))
        assertEquals(2, mixed.sequences.size)
        assertEquals(Uri.fromFile(wav), uri(items(mixed, 1).single()))
        assertEquals(2_000_000L, items(mixed, 1).single().durationUs)
        assertEquals("nothing to hear: no sound track", 1, build(ContinuousExport.Mix(null, null, 0, 44_100)).sequences.size)
        val pieces = build(null)
        assertEquals("the pause before the clip and the clip", listOf(null, uriOf(2)), items(pieces, 1).map(::uri).map { it?.takeIf { u -> u == uriOf(2) } })
        assertEquals(1, build(null, silent).sequences.size)
    }

    @Test fun monoAndTheSampleRateAreSetOnTheWholeSound() {
        fun processors(s: Snapshot, st: ExportSettings?) = CompositionBuilder.buildFull(s, uriOf, output = st)!!.composition.effects.audioProcessors
        fun rateOf(s: Snapshot, st: ExportSettings) = processors(s, st).filterIsInstance<androidx.media3.common.audio.SonicAudioProcessor>().single()
            .configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT)).sampleRate
        fun folds(s: Snapshot, st: ExportSettings?) = processors(s, st).count { it is androidx.media3.common.audio.ChannelMixingAudioProcessor }
        assertEquals(44_100, rateOf(sounding(), ExportSettings()))
        assertEquals(32_000, rateOf(sounding(), ExportSettings(sampleRate = 32_000)))
        assertEquals(0, folds(sounding(), ExportSettings()))
        assertEquals(1, folds(sounding(), ExportSettings(mono = true)))
        assertEquals(1, folds(sounding("Mono"), ExportSettings()))
        assertEquals("the preview of a mono project", 1, folds(sounding("Mono"), null))
        assertTrue(processors(sounding(), null).isEmpty())
        assertTrue(processors(sounding("Mono"), silent).isEmpty())
    }

    // ------------------------------------------------------------------------------------------- the trace

    @Test fun theTraceNamesEveryItemAsItIsBuilt() {
        val s = one(clip(1, 1.0, 2.0), clip(2, 3.0, 2.0).copy(hold = 1.5))
        picture(s, 2, 1.5)
        fun trace(st: ExportSettings?, range: ClosedFloatingPointRange<Double>? = null, of: Snapshot = s): List<String> {
            TauTrace.start()
            try { assertNotNull(CompositionBuilder.buildFull(of, uriOf, output = st, range = range)) } finally { TauTrace.stop() }
            return TauTrace.read(0, 1000).first
        }
        val export = trace(silent)
        assertEquals(1, export.count { it.startsWith("gapitem kind=image sec=1.0 gapUs=1000000 ") })
        assertEquals(listOf("clip", "image"), export.filter { it.startsWith("item layer=0 ") }.map { it.substringAfter("kind=").substringBefore(' ') })
        assertEquals(1, export.count { it.startsWith("plan export origin=0 fps=25.0 out=25.0 ") })
        assertTrue(export.any { it.startsWith("seg export k=0 clip=1 ") && "media item=1 " in it })
        assertTrue(export.any { it.startsWith("seg export k=1 clip=2 ") && "still item=2 sec=1.5 " in it })
        val play = trace(null, of = one(clip(1, 1.0, 2.0)))
        assertEquals(1, play.count { it.startsWith("gapitem kind=gapvideo sec=1.0 ") })
        assertTrue(play.any { it.startsWith("plan play ") })
        assertTrue(trace(silent, 1.0..2.0).any { it.startsWith("plan render origin=1000000 ") })
        // off: nothing more is written
        val before = TauTrace.read(0, 1000).first
        CompositionBuilder.buildFull(s, uriOf, output = silent)
        assertEquals(before, TauTrace.read(0, 1000).first)
    }
}
