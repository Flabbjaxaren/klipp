package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.effect.Contrast
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.KlippFrameFill
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbAdjustment
import androidx.media3.effect.SingleColorLut
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.PlaybackCoverageFixture.uriOf
import se.gendut.klipp.engine.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the composition handed to the player and the export holds: clip edges, layers, transitions, sound and missing files. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackCoverageCompositionTest {
    @After fun noTimingHook() { AudioStreams.timingForTest = null }

    private val silent = ExportSettings(audio = false)

    /** The composition's items that play one of the timeline's own files. */
    private fun items(c: Composition): List<EditedMediaItem> = c.sequences.flatMap { it.editedMediaItems }.filter { uri(it).startsWith("file:///coverage/") }
    private fun uri(i: EditedMediaItem) = i.mediaItem.localConfiguration?.uri?.toString().orEmpty()
    private fun range(i: EditedMediaItem) = i.mediaItem.clippingConfiguration.let { it.startPositionUs to it.endPositionUs }
    private fun fx(i: EditedMediaItem) = i.effects.videoEffects

    /** One float frame through [p]. */
    private fun run(p: AudioProcessor, vararg frame: Float): List<Float> {
        val out = p.configure(AudioProcessor.AudioFormat(48_000, frame.size, C.ENCODING_PCM_FLOAT))
        // (Media3 leaves a processor that changes nothing out of the chain)
        if (!p.isActive) return frame.toList()
        p.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val b = ByteBuffer.allocateDirect(frame.size * 4).order(ByteOrder.nativeOrder())
        frame.forEach { b.putFloat(it) }
        b.flip()
        p.queueInput(b)
        val o = p.output.order(ByteOrder.nativeOrder())
        return List(out.channelCount) { o.getFloat() }
    }

    // ------------------------------------------------------------------------------------------- clip edges

    @Test fun aClipIsReadAMillisecondEarlyButNeverBeforeItsFile() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0, sourceIn = 0.0), clip(2, 2.0, 2.0, sourceIn = 3.0)))))
        val i = items(CompositionBuilder.buildFull(s, uriOf)!!.composition)
        assertEquals(listOf(0L to 2_000_000L, 2_999_000L to 4_999_000L), i.map(::range))
        assertTrue(i.all { it.removeAudio && it.durationUs == 10_000_000L })
    }

    @Test fun aFasterClipTakesMoreOfItsFileAndCarriesItsSpeed() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0, speed = 2.0)))))
        val i = items(CompositionBuilder.buildFull(s, uriOf)!!.composition).single()
        assertEquals(999_000L to 4_999_000L, range(i))
        assertEquals(2f, i.speedProvider.getSpeed(0), 0f)
        assertEquals(C.TIME_UNSET, i.speedProvider.getNextSpeedChangeTimeUs(0))
    }

    /** The probed length can be a fraction short of the clip's end; Media3 refuses an item that ends after its media. */
    @Test fun aFileProbedTooShortStillHoldsItsClip() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0)))), mediaSec = 2.98)
        val i = items(CompositionBuilder.buildFull(s, uriOf)!!.composition).single()
        assertEquals(2_999_000L, range(i).second)
        assertEquals(2_999_000L, i.durationUs)
    }

    @Test fun aPartOfTheTimelineIsCutAtItsEdgesAndHasNoSound() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0)))), listOf(track(9, listOf(clip(3, 0.0, 4.0)))))
        val b = CompositionBuilder.buildFull(s, uriOf, output = ExportSettings(), range = 1.0..3.0)!!
        assertEquals(1.0, b.plan!!.origin, 0.0)
        assertEquals(3.0, b.plan!!.total, 0.0)
        assertEquals(1, b.composition.sequences.size)
        assertEquals(listOf(1_999_000L to 2_999_000L, 999_000L to 1_999_000L), items(b.composition).map(::range))
        // its first frame is pinned to its first slot
        assertEquals(1, b.composition.effects.videoEffects.count { it is KlippFrameFill })
    }

    @Test fun aPictureIsShownForItsLengthAtTheTimelinesRate() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0)))))
        val photo: (Long) -> Uri? = { Uri.parse("file:///coverage/play/photo.jpg") }
        val i = items(CompositionBuilder.buildFull(s, photo, output = silent)!!.composition).single()
        assertEquals(2_000_000L, i.durationUs)
        assertEquals(25, i.frameRate)
        assertEquals(2000L, i.mediaItem.localConfiguration!!.imageDurationMs)
        assertTrue(CompositionBuilder.anyStills(s, photo))
    }

    @Test fun aFreezeFrameCountsAsAStillOnlyWhereItIsSeen() {
        val moving = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0)))))
        val held = track(2, listOf(clip(2, 0.0, 2.0).copy(hold = 1.5)))
        assertFalse(CompositionBuilder.anyStills(moving, uriOf))
        assertTrue(CompositionBuilder.anyStills(snap(listOf(held)), uriOf))
        assertFalse(CompositionBuilder.anyStills(snap(listOf(track(1, listOf(clip(1, 0.0, 2.0))), held.copy(enabled = false))), uriOf))
        assertFalse(CompositionBuilder.anyStills(Snapshot.EMPTY, uriOf))
    }

    // ------------------------------------------------------------------------------------------- missing files

    @Test fun aClipWithoutAFileLeavesTheOthersPlaying() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0)))))
        val b = CompositionBuilder.buildFull(s, { id -> uriOf(id).takeIf { id == 2L } })!!
        assertEquals(listOf("file:///coverage/play/2.mp4"), items(b.composition).map(::uri))
        assertTrue(b.hasVideo)
        assertNull(CompositionBuilder.buildFull(s, { null }))
    }

    @Test fun nothingToPlayBuildsNothing() {
        assertNull(CompositionBuilder.buildFull(Snapshot.EMPTY, uriOf))
        assertNull(CompositionBuilder.buildFull(snap(listOf(track(1, emptyList()))), uriOf))
    }

    // ------------------------------------------------------------------------------------------- layers

    private fun twoLayers(mediaSec: Double) = snap(listOf(track(1, listOf(clip(1, 0.0, 4.0, sourceIn = 0.0))), track(2, listOf(clip(2, 1.0, 1.0)))), mediaSec = mediaSec)

    /** The upper clip gets 0.2 s more material than it shows, unless its file ends with it. */
    @Test fun anUpperClipReadsOnOnlyAsFarAsItsFileGoes() {
        fun upper(sec: Double): Pair<Long, Long> {
            val b = CompositionBuilder.buildFull(twoLayers(sec), uriOf)!!
            assertTrue(b.multi)
            assertTrue(b.composition.videoCompositorSettings is LayerCompositor)
            return range(items(b.composition).single { uri(it).endsWith("/2.mp4") })
        }
        assertEquals(999_000L to 2_199_000L, upper(10.0))
        assertEquals(999_000L to 1_999_000L, upper(2.0))
    }

    @Test fun withoutTheCompositorOnlyTheBottomTrackPlays() {
        val b = CompositionBuilder.buildFull(twoLayers(10.0), uriOf, forceSingle = true)!!
        assertFalse(b.multi)
        assertEquals(listOf("T1"), b.plan!!.layers.map { it.name })
        assertEquals(listOf("file:///coverage/play/1.mp4"), items(b.composition).map(::uri))
    }

    @Test fun placeAndOpacityAreDrawnOnTheClipWhenItPlaysAlone() {
        fun of(c: ClipSnap) = fx(items(CompositionBuilder.buildFull(snap(listOf(track(1, listOf(c)))), uriOf)!!.composition).single())
        val plain = clip(1, 0.0, 2.0)
        assertTrue(of(plain).none { it is MotionMatrix || it is RgbAdjustment || it is KeyframedOpacity })
        val moved = of(plain.copy(x = 100.0, opacity = 50.0))
        assertEquals(1, moved.count { it is MotionMatrix })
        assertEquals(0.5f, moved.filterIsInstance<RgbAdjustment>().single().getMatrix(0, false)[0], 1e-6f)
        val fading = of(plain.copy(kf = mapOf(KfKeys.OPACITY to listOf(Kf(0, 0.0, listOf(0.0)), Kf(1, 1.0, listOf(100.0))))))
        assertEquals(1, fading.count { it is KeyframedOpacity })
        assertTrue(fading.none { it is RgbAdjustment })
    }

    /** The key reads the source's own colors, the mask is cut after the grade. */
    @Test fun theKeyComesBeforeTheGradeAndTheMaskAfter() {
        fun of(l: LayerFx) = fx(items(CompositionBuilder.buildFull(snap(listOf(track(1, listOf(clip(1, 0.0, 2.0))))), uriOf,
            grades = mapOf(1L to ClipGrade(listOf(GradeNode(1, sat = 0.2f)), layer = l)))!!.composition).single())
        val keyed = of(LayerFx(key = ChromaKey()))
        val at = keyed.indices.filter { keyed[it] is LayerFxEffect }
        assertEquals(2, at.size)
        assertTrue("the grade lies between the key and the mask", at[1] - at[0] > 1)
        assertEquals(1, of(LayerFx(mask = LayerMask())).count { it is LayerFxEffect })
        assertEquals(0, of(LayerFx(blend = BlendMode.SCREEN)).count { it is LayerFxEffect })
    }

    // ------------------------------------------------------------------------------------------- transitions

    private fun joined(effect: String) = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0)), listOf(TransitionSnap(7, effect, 1.5, 1.0, 1, 2)))))

    @Test fun aPushIsDrawnInTheExportAndIsACutInThePreview() {
        val e = CompositionBuilder.buildFull(joined("push"), uriOf, output = silent)!!
        assertTrue(e.multi)
        assertTrue(items(e.composition).all { i -> fx(i).any { it is TransitionFxEffect } })
        val p = CompositionBuilder.buildFull(joined("push"), uriOf, transitions = false)!!
        assertFalse(p.multi)
        assertEquals(2, items(p.composition).size)
        assertTrue(items(p.composition).none { i -> fx(i).any { it is TransitionFxEffect } })
    }

    /** Nothing lies under the dissolve: the bars beside its upper pictures are black. */
    @Test fun aDissolveOverNothingIsFlattenedOnBlack() {
        val b = CompositionBuilder.buildFull(joined("cross_dissolve"), uriOf, output = silent)!!
        assertTrue(b.plan!!.layers.first().segs.all { it.flat })
        assertEquals(2, items(b.composition).count { i -> fx(i).any { it is FlattenBlack } })
        assertTrue(items(b.composition).none { i -> fx(i).any { it is TransitionFxEffect } })
    }

    @Test fun aFadeFromBlackStaysInThePreview() {
        fun faded(effect: String) = CompositionBuilder.buildFull(snap(listOf(track(1, listOf(clip(1, 0.0, 2.0)), listOf(TransitionSnap(7, effect, 0.0, 1.0, null, 1))))), uriOf, transitions = false)!!
        val black = faded("cross_dissolve")
        assertEquals(listOf(Ramp(0.0, 1.0, 0f, 1f)), black.plan!!.blackFades)
        assertEquals(1, black.composition.effects.videoEffects.count { it is BlackFade })
        // a fade from white tints the clip itself
        val white = faded("dip_to_white")
        assertTrue(white.composition.effects.videoEffects.none { it is BlackFade })
        assertEquals(1, items(white.composition).count { i -> fx(i).any { it is TransitionFxEffect } })
    }

    // ------------------------------------------------------------------------------------------- the whole picture

    @Test fun theExportsSizeComesLastAndItsRateIsTheLowerOne() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0)))))
        val small = CompositionBuilder.buildFull(s, uriOf, output = ExportSettings(height = 360, fps = 10.0, audio = false))!!
        assertTrue(small.composition.effects.videoEffects.last() is Presentation)
        assertEquals(10.0, small.frameOwner!!.fps, 0.0)
        val same = CompositionBuilder.buildFull(s, uriOf, output = ExportSettings(fps = 60.0, audio = false))!!
        assertTrue(same.composition.effects.videoEffects.none { it is Presentation })
        assertEquals(25.0, same.frameOwner!!.fps, 0.0)
    }

    @Test fun theLookFallsBackToMedia3sOwnEffects() {
        val lut = CubeLut("test", 2, FloatArray(24) { 0.5f }, floatArrayOf(0f, 0f, 0f), floatArrayOf(1f, 1f, 1f))
        val look = Look(exposure = 1f, contrast = 0.2f, sat = 0.3f, lut = lut)
        assertTrue(CompositionBuilder.videoEffects(Look.NONE).isEmpty())
        assertTrue(CompositionBuilder.videoEffects(look).single() is LookEffect)
        val plain = CompositionBuilder.videoEffects(look.copy(tetra = false))
        assertEquals(4, plain.size)
        assertEquals(2f, (plain[0] as RgbAdjustment).getMatrix(0, false)[0], 1e-6f)
        assertTrue(plain[1] is SingleColorLut)
        assertTrue(plain[2] is Contrast)
        assertTrue(plain[3] is HslAdjustment)
        assertTrue(CompositionBuilder.videoEffects(look.copy(tetra = false, lutMix = 0f)).none { it is SingleColorLut })
        assertTrue(CompositionBuilder.videoEffects(Look(contrast = 0.2f, tetra = false)).single() is Contrast)
    }

    // ------------------------------------------------------------------------------------------- sound

    @Test fun aTrackPlaysUnlessItCannotBeHeard() {
        val t = track(1, emptyList())
        assertTrue(CompositionBuilder.trackPlays(t, anySolo = false, master = 1f))
        assertFalse(CompositionBuilder.trackPlays(t.copy(muted = true), anySolo = false, master = 1f))
        assertFalse(CompositionBuilder.trackPlays(t, anySolo = true, master = 1f))
        assertTrue(CompositionBuilder.trackPlays(t.copy(solo = true), anySolo = true, master = 1f))
        val low = t.copy(volumeDb = -90.0)
        assertFalse(CompositionBuilder.trackPlays(low, anySolo = false, master = 1f))
        // automation can raise it again, the master can't be
        val automated = low.copy(volKf = listOf(0.0 to -90.0, 1.0 to 0.0))
        assertTrue(CompositionBuilder.trackPlays(automated, anySolo = false, master = 1f))
        assertFalse(CompositionBuilder.trackPlays(automated.copy(autoMode = "Off"), anySolo = false, master = 1f))
        assertFalse(CompositionBuilder.trackPlays(automated, anySolo = false, master = 0f))
    }

    @Test fun aSoundExportNeedsAClipThatIsHeard() {
        fun has(c: ClipSnap = clip(1, 0.0, 2.0), master: Float = 1f, vararg more: TrackSnap) =
            CompositionBuilder.hasSound(snap(emptyList(), listOf(track(1, listOf(c))) + more), master)
        assertTrue(has())
        assertFalse(has(clip(1, 0.0, 2.0).copy(enabled = false)))
        assertFalse(has(master = 0f))
        // the only soloed track is empty
        assertFalse(has(more = arrayOf(track(2, emptyList()).copy(solo = true))))
        assertFalse(CompositionBuilder.hasSound(Snapshot.EMPTY, 1f))
    }

    @Test fun volumeAndChannelsComeOutAsAsked() {
        assertNull(CompositionBuilder.gainProcessor(1.0005f))
        assertEquals(listOf(0.25f, -0.125f), run(CompositionBuilder.gainProcessor(0.5f)!!, 0.5f, -0.25f))
        assertEquals(listOf(0.5f, 0.5f), run(CompositionBuilder.stereoUpmix(), 0.5f))
        assertEquals(listOf(0.5f, -0.25f), run(CompositionBuilder.stereoUpmix(), 0.5f, -0.25f))
        assertEquals(listOf(0.5f), run(CompositionBuilder.stereoDownmix(), 0.5f))
        for (p in listOf(CompositionBuilder.stereoUpmix(), CompositionBuilder.stereoDownmix())) {
            // 5.1: the left front only to the left, the centre alike to both sides
            val left = run(p, 0.5f, 0f, 0f, 0f, 0f, 0f)
            assertEquals(2, left.size)
            assertTrue(left[0] > 0f && left[1] == 0f)
            val centre = run(p, 0f, 0f, 0.5f, 0f, 0f, 0f)
            assertTrue(centre[0] > 0f && centre[0] == centre[1])
        }
        assertEquals(0.5f, CompositionBuilder.dbToGain(-6.0206), 1e-4f)
    }

    @Test fun theExportStopsOnSoundItCouldNotCheck() {
        val piece = AudioPiece(0.0, 1.0, 77, 0.0, 1.0, 0.0)
        assertNull(CompositionBuilder.playedPick(piece, { null }, strict = true))
        for (t in listOf(null, AudioStreams.Timing.FAILED)) {
            AudioStreams.timingForTest = { t }
            val e = assertThrows(AudioStreams.MissingStreamsException::class.java) { CompositionBuilder.playedPick(piece, uriOf, strict = true) }
            assertEquals(1, e.missing.size)
        }
        AudioStreams.timingForTest = { AudioStreams.Timing.UNCERTAIN }
        val e = assertThrows(AudioStreams.TimingUncertainException::class.java) { CompositionBuilder.playedPick(piece, uriOf, strict = true) }
        assertEquals(1, e.files.size)
        // the preview plays it as it is
        assertEquals(uriOf(77), CompositionBuilder.playedPick(piece, uriOf, strict = false)!!.uri)
        AudioStreams.timingForTest = { AudioStreams.Timing.REGULAR }
        assertEquals(uriOf(77), CompositionBuilder.playedPick(piece, uriOf, strict = true)!!.uri)
    }

    /** The clip's effects and the track's are chains of their own, and only for a track that plays. */
    @Test fun clipAndTrackEffectsAreMadeForTracksThatPlay() {
        val native = object : FxNative {
            var made = 0L
            val set = ArrayList<Pair<Long, Double>>()
            override fun create(json: String): Long = ++made
            override fun free(fx: Long) {}
            override fun set(fx: Long, index: Int, param: String, value: Double): Boolean { set += fx to value; return true }
            override fun latency(fx: Long, rate: Int) = 0
            override fun reset(fx: Long) {}
            override fun process(fx: Long, data: FloatArray, len: Int, channels: Int, rate: Int) {}
        }
        val fx = FxRegistry(native)
        val eq = listOf(AfxSnap(0, "eq", true, mapOf("gain" to 3.0)))
        val heard = track(1, listOf(clip(5, 0.0, 2.0).copy(afx = eq))).copy(afx = eq)
        val muted = track(2, listOf(clip(6, 0.0, 2.0).copy(afx = eq))).copy(muted = true)
        val b = CompositionBuilder.buildFull(snap(emptyList(), listOf(heard, muted)), uriOf, fx = fx)!!
        assertFalse(b.hasVideo)
        assertNull(b.frameOwner)
        assertEquals(2L, native.made)
        assertEquals(2, items(b.composition).single().effects.audioProcessors.count { it is FxProcessor })
        fx.live(5, 0, "gain", 6.0)
        fx.live(6, 0, "gain", 9.0)
        assertEquals("only the clip's own chain", listOf(1L to 6.0), native.set)
    }

    // ------------------------------------------------------------------------------------------- where a seek goes

    @Test fun aPausedSeekAtACutShowsTheIncomingClip() {
        val cuts = doubleArrayOf(2.0)
        assertEquals(2001L, CutSeek.ms(2.0, cuts, 25.0, playing = false))
        assertEquals(2001L, CutSeek.ms(1.99, cuts, 25.0, playing = false))
        assertEquals(1960L, CutSeek.ms(1.96, cuts, 25.0, playing = false))
        assertEquals(1990L, CutSeek.ms(1.99, cuts, 25.0, playing = true))
        // paused it never rounds up past the frame
        assertEquals(40L, CutSeek.ms(0.0407, cuts, 25.0, playing = false))
        assertEquals(41L, CutSeek.ms(0.0407, cuts, 25.0, playing = true))
        assertEquals(0L, CutSeek.ms(-1.0, cuts, 25.0, playing = false))
        assertTrue(CutSeek.firstSlot(2_000_001L, cuts))
        assertFalse(CutSeek.firstSlot(2_000_002L, cuts))
    }

    @Test fun cutsAndEdgesComeFromEveryPiece() {
        val title = clip(4, 3.0, 1.0).copy(text = TextSnap("Hej", 60.0, null, null))
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0)), listOf(TransitionSnap(7, "push", 1.5, 1.0, 1, 2))), track(2, listOf(title))),
            listOf(track(3, listOf(clip(3, 0.0, 3.5)))))
        assertArrayEquals(doubleArrayOf(2.0), CutSeek.cutsOf(s), 0.0)
        assertEquals(0, CutSeek.cutsOf(Snapshot.EMPTY).size)
        val chunk = listOf(RenderCache.Chunk(0.5, 1.0, "h", false))
        assertArrayEquals(doubleArrayOf(0.5, 1.0, 1.5, 2.0, 2.5, 3.0, 3.5, 4.0), CutSeek.edgesOf(s, chunk), 0.0)
        assertArrayEquals(doubleArrayOf(1.5, 2.0, 2.5, 3.0, 4.0), CutSeek.edgesOf(s, emptyList(), audio = false), 0.0)
    }

    @Test fun aRepaintGoesAMillisecondBackAndThenHome() {
        val player = Any()
        val sought = ArrayList<Long>()
        assertEquals(499L, Repaint.next(player, 500L) { sought += it })
        assertEquals(500L, Repaint.next(player, 499L) { sought += it })
        assertEquals("a new round", 499L, Repaint.next(player, 500L) { sought += it })
        // moved meanwhile: back from the new place, not on from the old
        assertEquals(799L, Repaint.next(player, 800L) { sought += it })
        assertTrue(sought.isEmpty())
        assertEquals(0L, Repaint.next(Any(), 0L) { sought += it })
        assertEquals(listOf(1L), sought)
    }

    @Test fun aPreparedPlanIsUsedAsItIs() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0)))))
        val planned = CompositionBuilder.planned(s, uriOf)
        val b = CompositionBuilder.buildFull(s, uriOf, planned = planned, planTransform = { p -> p.copy(rendered = listOf(0.0..1.0)) })!!
        assertNotNull(planned.plan)
        assertEquals(planned.plan!!.layers, b.plan!!.layers)
        assertEquals(listOf(0.0..1.0), b.plan!!.rendered)
    }

    private val made = mutableListOf<File>()
    private fun temp() = File.createTempFile("k90cz", ".m4a").apply { writeText("x"); made += this }

    private fun isolated(block: () -> Unit) {
        try { block() } finally {
            AudioStreams.clearForTest(); ProRes.clearForTest()
            made.forEach { it.delete() }; made.clear()
        }
    }

    private fun piece(item: Long = 77, stream: Int = 0, channels: List<Int> = emptyList(), layout: Long = item) =
        AudioPiece(0.0, 1.0, item, 0.0, 1.0, 0.0, stream = stream, channels = channels, layoutItem = layout)

    private fun pick(p: AudioPiece, u: Uri, strict: Boolean = true) =
        CompositionBuilder.playedPick(p, { u }, strict)

    private fun gone(p: AudioPiece, of: (Long) -> Uri?) {
        val e = assertThrows(AudioStreams.MissingStreamsException::class.java) {
            CompositionBuilder.playedPick(p, of, strict = true)
        }
        assertEquals(p.stream, e.missing.single().second)
        assertEquals(Str.t(R.string.audio_standin_gone), e.missing.single().third)
    }

    @Test fun standInDeletedAfterPreparationStopsExport() = isolated {
        val src = Uri.fromFile(temp()); val stand = temp()
        AudioStreams.putForTest(src, listOf(2, 2), mapOf(1 to stand))
        assertEquals(Uri.fromFile(stand), pick(piece(stream = 1), src)!!.uri)
        assertTrue(stand.delete())
        assertNull(pick(piece(stream = 1), src, strict = false))
        gone(piece(stream = 1)) { src }
    }

    @Test fun unpreparedSecondaryStreamStopsExport() = isolated {
        val src = Uri.fromFile(temp())
        AudioStreams.putForTest(src, listOf(2, 2))
        assertNull(pick(piece(stream = 1), src, strict = false))
        gone(piece(stream = 1)) { src }
    }

    @Test fun streamBeyondCountStopsExport() = isolated {
        val src = Uri.fromFile(temp())
        AudioStreams.putForTest(src, listOf(2))
        assertNull(pick(piece(stream = 3), src, strict = false))
        gone(piece(stream = 3)) { src }
    }

    @Test fun channelChoicesPlayFromStandIn() = isolated {
        val src = Uri.fromFile(temp()); val stand = temp()
        AudioStreams.putForTest(src, listOf(2, 6), mapOf(1 to stand))
        for (ch in listOf(emptyList(), listOf(0), listOf(2, 3), listOf(5))) {
            val resolved = pick(piece(stream = 1, channels = ch), src)!!
            assertEquals(Uri.fromFile(stand), resolved.uri)
            assertEquals(ch, resolved.picks)
        }
    }

    @Test fun derivedFileNeedsNoStandIn() = isolated {
        val play = Uri.fromFile(temp()); val src = Uri.fromFile(temp())
        AudioStreams.putForTest(src, listOf(2, 2))
        val p = piece(item = 5, stream = 1, layout = 6)
        val got = CompositionBuilder.playedPick(p, { if (it == 5L) play else src }, strict = true)
        assertEquals(play, got!!.uri)
    }

    @Test fun negativeItemSkipsTimingCheck() = isolated {
        val u = Uri.fromFile(temp())
        AudioStreams.timingForTest = { AudioStreams.Timing.UNCERTAIN }
        assertEquals(u, pick(piece(item = -5), u)!!.uri)
    }

    @Test fun negativeLayoutIdSkipsTimingCheck() = isolated {
        val u = Uri.fromFile(temp())
        AudioStreams.timingForTest = { AudioStreams.Timing.UNCERTAIN }
        assertEquals(u, pick(piece(item = 5, layout = -6), u)!!.uri)
    }

    @Test fun missingLayoutFallsBackToFile() = isolated {
        val u = Uri.fromFile(temp())
        val of: (Long) -> Uri? = { if (it == 77L) u else null }
        AudioStreams.timingForTest = { AudioStreams.Timing.REGULAR }
        assertEquals(u, CompositionBuilder.playedPick(piece(layout = 88), of, true)!!.uri)
        AudioStreams.putForTest(u, listOf(2, 2))
        gone(piece(stream = 1, layout = 88), of)
    }

    @Test fun missingFileIsNullEvenWhenStrict() = isolated {
        assertNull(CompositionBuilder.playedPick(piece(stream = 1), { null }, strict = true))
    }

    @Test fun proResSecondarySlotPlaysIntermediate() = isolated {
        val src = Uri.fromFile(temp()); val mid = temp()
        ProRes.putForTest(src, mid, audio = listOf(ProResPlan.Slot(0, 2), ProResPlan.Slot(2, 2)))
        val u = Uri.fromFile(mid)
        val resolved = pick(piece(stream = 1, channels = listOf(0, 1)), u)!!
        assertEquals(u, resolved.uri)
        assertEquals(listOf(2, 3), resolved.picks)
        AudioStreams.timingForTest = { error("Intermediate already prepared") }
        assertEquals(listOf(1), pick(piece(channels = listOf(1)), u)!!.picks)
    }

    @Test fun proResDiscardedStreamNeverPlaysAnotherMicrophone() = isolated {
        for (slots in listOf(emptyList(), listOf(ProResPlan.Slot(0, 2), null), listOf(ProResPlan.Slot(0, 2)))) {
            val mid = temp()
            ProRes.putForTest(Uri.fromFile(temp()), mid, audio = slots)
            assertNull(pick(piece(stream = 1), Uri.fromFile(mid), strict = false))
        }
    }

    @Test fun irregularFirstStreamNeedsItsTimedCopyEvenWithChannelSelection() = isolated {
        val src = Uri.fromFile(temp())
        val p = piece(channels = listOf(2))
        AudioStreams.timingForTest = { AudioStreams.Timing.IRREGULAR }
        AudioStreams.putForTest(src, listOf(6))
        assertNull(pick(p, src, strict = false))
        gone(p) { src }
        val stand = temp()
        AudioStreams.putForTest(src, listOf(6), mapOf(0 to stand))
        val resolved = pick(p, src)!!
        assertEquals(Uri.fromFile(stand), resolved.uri)
        assertEquals(listOf(2), resolved.picks)
    }

    @Test fun failedSourceIsSilentOnlyInPreview() = isolated {
        val src = Uri.fromFile(temp())
        AudioStreams.timingForTest = { AudioStreams.Timing.FAILED }
        assertNull(pick(piece(), src, strict = false))
        assertNull(pick(piece(item = -5), src, strict = false))
        assertNull(pick(piece(layout = -6), src, strict = false))
        val error = assertThrows(AudioStreams.MissingStreamsException::class.java) { pick(piece(), src) }
        assertEquals(-1, error.missing.single().second)
    }
}
