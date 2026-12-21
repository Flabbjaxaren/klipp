package se.gendut.klipp

import android.net.Uri
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ChromaKey
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.GradeNodeEffect
import se.gendut.klipp.engine.HdrKeep
import se.gendut.klipp.engine.HlgBuildNotes
import se.gendut.klipp.engine.HlgRoute
import se.gendut.klipp.engine.HoldImage
import se.gendut.klipp.engine.HslCurve
import se.gendut.klipp.engine.HslCurves
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerFxEffect
import se.gendut.klipp.engine.MediaProbe
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.SdrHlg
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.VideoPipeline
import se.gendut.klipp.engine.VideoStill
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The HLG export's one rule (the 517 HDR review): the dialog and the render decide alike how an HDR clip goes in – its
 * HDR range kept where the chain keeps what is above SDR white, otherwise tone mapped to SDR before its grade (before,
 * the render sent it the HDR way anyway and the 8-bit textures or a film cut its highlights hard); its freeze frames
 * the way the clip goes; what a node does decides, not what a field holds.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HlgRouteTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val gl = androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    private val codec = androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC

    /** Item 1: an HLG file (a real HEVC clip, its colour box says HLG – what Media3 reads); item 2: SDR. */
    private lateinit var hlgFile: File
    private val uriOf: (Long) -> Uri? = { if (it == 1L) Uri.fromFile(hlgFile) else Uri.parse("file:///media/$it.mp4") }

    @Before fun setUp() {
        se.gendut.klipp.engine.AudioStreams.timingForTest = { se.gendut.klipp.engine.AudioStreams.Timing.REGULAR }
        hlgFile = File(kotlin.io.path.createTempDirectory("hlg_route").toFile(), "hlg.mp4")
        hlgFile.writeBytes(javaClass.classLoader!!.getResource("hdr/hlg_colr.mp4")!!.readBytes())
        Perf.hdrForTest(uriOf(1)!!, true)
        Perf.hdrForTest(uriOf(2)!!, false)
        se.gendut.klipp.engine.Spektra.init(ctx)
        FrameHolds.init(ctx)
    }

    @After fun tearDown() {
        se.gendut.klipp.engine.AudioStreams.timingForTest = null
        Perf.hdrForTest(uriOf(1)!!, null)
        Perf.hdrForTest(uriOf(2)!!, null)
        androidx.media3.effect.KlippPrecision.highPrecision = true
        VideoPipeline.depthReader = null
        SourceIds.resetForTest()
    }

    private fun snapshot(): Snapshot = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText()))

    // clip 11 and 16: item 1 (HDR), clip 14: item 2 (SDR)
    private fun node(vararg n: GradeNode) = ClipGrade(nodes = n.toList())
    private val sat = GradeNode(1, sat = 1.2f)
    private val film = GradeNode(1, film = Film())
    private val hsl = HslCurves().with(se.gendut.klipp.engine.HslKind.HUE_SAT, HslCurve(listOf(0f to 0.5f, 0.3f to 0.8f, 1f to 0.5f)))

    @Test fun extendedGradesRespectTheWholeChainAndOnlyRunOnHdrInGl() {
        val curve = GradeNode(1, hsl = hsl)
        val lut = GradeNode(2, lut = "test.cube")
        val grade = node(curve, lut)
        assertEquals(HlgRoute.EXACT, HlgRoute.of(grade, true, true))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(grade, false, true))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(curve, film), true, true))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(lut, GradeNode(3, drt = Drt()), sat), true, true))
        val s = snapshot()
        val grades = listOf(11L, 14L).associateWith { node(curve) }
        val facts = exportHdrFacts(ctx, s, grades, 1, uriOf)
        assertEquals(listOf(11L), facts.hlgIn.affected.map { it.id })
        assertTrue(checkNotNull(facts.wideInputs).affected.isEmpty())
        for (mode in listOf(gl, codec)) {
            val notes = HlgBuildNotes()
            val c = CompositionBuilder.build(s, uriOf, grades = grades, hdrMode = mode,
                output = ExportSettings(hlg = true, wideGrade = true), hlgNotes = notes)!!
            fun wide(id: Long) = effectsOf(c, uriOf(id)!!).flatten().filterIsInstance<GradeNodeEffect>().any { it.wideGrade }
            assertEquals(mode == gl, wide(1))
            assertFalse(wide(2))
            assertEquals(mode == codec, 11L in notes.toneMapped)
        }
    }

    @Test fun filmIsIndependentAndRequiresRec709AndFloatingPoint() {
        val curve = GradeNode(2, hsl = hsl)
        val mixed = node(curve, film)
        val logFilm = film.copy(film = Film(input = se.gendut.klipp.engine.OpenDrt.Input.SLOG3.key))
        assertEquals(HlgRoute.EXACT, HlgRoute.of(mixed, true, wideFilm = true))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(mixed, false, wideFilm = true))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(logFilm), true, true, true))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(curve), true, wideFilm = true))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(film), true, wideGrade = true))
        val s = snapshot()
        val grades = mapOf(11L to mixed, 14L to node(film), 16L to node(curve))
        val facts = exportHdrFacts(ctx, s, grades, 1, uriOf)
        assertEquals(listOf(11L, 16L), facts.hlgIn.affected.map { it.id })
        assertEquals(listOf(11L), checkNotNull(facts.wideInputs).affected.map { it.id })
        assertEquals(listOf(16L), checkNotNull(facts.filmInputs).affected.map { it.id })
        assertTrue(checkNotNull(facts.bothInputs).affected.isEmpty())
        for (mode in listOf(gl, codec)) {
            val notes = HlgBuildNotes()
            val c = CompositionBuilder.build(s, uriOf, grades = grades, hdrMode = mode,
                output = ExportSettings(hlg = true, wideFilm = true), hlgNotes = notes)!!
            fun films(id: Long) = effectsOf(c, uriOf(id)!!).flatten().filterIsInstance<se.gendut.klipp.engine.FilmEffect>()
            assertEquals(mode == gl, films(1).single().wide)
            // The SDR print gets headroom from its input, never a second HDR-to-SDR transform.
            assertTrue(films(2).single().expandPrint)
            assertFalse(films(1).single().expandPrint)
            assertEquals(if (mode == gl) se.gendut.klipp.engine.VideoHdr.Kind.HLG else null, films(1).single().filmSource)
            assertNull(films(2).single().filmSource)
            assertEquals(if (mode == gl) setOf(16L) else setOf(11L, 16L), notes.toneMapped)
        }
    }

    @Test fun logStatusFollowsTheVisibleSdrTaggedPrintAndPrecision() {
        val log = node(film.copy(film = Film(input = "vivo")))
        fun status(id: Long, grade: ClipGrade) = exportHdrFacts(ctx, snapshot(), mapOf(id to grade), 1, uriOf).hlgIn
        assertNull(status(11L, log).logStatus)
        assertNull(status(14L, node(film)).logStatus)
        assertNull(status(14L, node(film.copy(film = Film(input = "vivo", effectsOnly = true)))).logStatus)
        assertEquals(R.string.hlg_log_active, status(14L, log).logStatus)
        assertEquals(Str.t(R.string.hlg_log_active), status(14L, log).note())
        androidx.media3.effect.KlippPrecision.highPrecision = false
        assertEquals(R.string.hlg_log_depth, status(14L, log).logStatus)
    }

    @Test fun cameraLogUsesItsOwnInputOnlyOnSdrTaggedVideoDuringHdrExport() {
        for (input in listOf("vivo", "apple", "slog3")) {
            val grade = node(film.copy(film = Film(input = input)))
            fun expands(hlg: Boolean, id: Long): Boolean {
                val built = CompositionBuilder.build(snapshot(), uriOf, grades = mapOf(11L to grade, 14L to grade),
                    hdrMode = gl, output = ExportSettings(hlg = hlg))!!
                return effectsOf(built, uriOf(id)!!).flatten()
                    .filterIsInstance<se.gendut.klipp.engine.FilmEffect>().single().expandPrint
            }
            assertTrue(expands(true, 2L))
            assertFalse(expands(false, 2L))
            assertFalse(expands(true, 1L))
        }
    }

    @Test fun previewCurveIsAppliedOnlyAtTheFirstPrint() {
        val pq = se.gendut.klipp.engine.VideoHdr.Kind.PQ
        val g = node(GradeNode(1, film = Film(effectsOnly = true)), film.copy(id = 2), film.copy(id = 3))
        val prints = g.effects(wideGrade = true, filmSource = pq).filterIsInstance<se.gendut.klipp.engine.FilmEffect>()
        assertEquals(listOf(null, pq, null), prints.map { it.filmSource })
        assertTrue(g.effects().filterIsInstance<se.gendut.klipp.engine.FilmEffect>().all { it.filmSource == null })
    }

    @Test fun sdrHeadroomIsAppliedOnceBeforeSubsequentFilmEffects() {
        val g = node(GradeNode(1, film = Film(effectsOnly = true)), film.copy(id = 2), film.copy(id = 3))
        fun prints(expand: Boolean) = g.effects(expandPrint = expand).filterIsInstance<se.gendut.klipp.engine.FilmEffect>()
        assertEquals(listOf(false, true, false), prints(true).map { it.expandPrint })
        assertTrue(prints(false).none { it.expandPrint })
    }

    @Test fun wideGradeIsOptInPerProject() {
        assertFalse(ExportSettings.fromJson(JSONObject()).wideGrade)
        assertFalse(ExportSettings.fromJson(JSONObject()).wideFilm)
        val settings = ExportSettings(hlg = true, wideGrade = true, wideFilm = true)
        assertEquals(settings, ExportSettings.fromJson(settings.toJson()))
        ExportSettings.save(ctx, "wide-530", settings)
        assertTrue(ExportSettings.load(ctx, "wide-530").wideGrade)
        assertFalse(ExportSettings.load(ctx, "new-530").wideGrade)
        assertTrue(ExportSettings.load(ctx, "wide-530").wideFilm)
        assertFalse(ExportSettings.load(ctx, "new-530").wideFilm)
    }

    @Test fun theRouteGoesByWhatActs() {
        assertEquals(HlgRoute.SIGNAL, HlgRoute.of(null))
        assertEquals(HlgRoute.SIGNAL, HlgRoute.of(ClipGrade()))
        assertEquals(HlgRoute.EXACT, HlgRoute.of(node(sat), float = true))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(sat), float = false))
        // a film, a LUT, HSL curves, an OpenDRT before the end – each where it acts
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(film)))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(GradeNode(1, sat = 1.2f, lut = "x.cube"))))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(GradeNode(1, hsl = hsl))))
        assertEquals(HlgRoute.TONE_MAPPED, HlgRoute.of(node(GradeNode(1, drt = Drt()), GradeNode(2, sat = 1.2f))))
        assertEquals(HlgRoute.OWN, HlgRoute.of(node(GradeNode(1, sat = 1.2f), GradeNode(2, drt = Drt()))))
        // what doesn't act doesn't count: a film's node turned off, at zero mix, a film turned off, a LUT at zero mix,
        // flat HSL curves – the other node's grade goes the HDR way
        assertEquals(HlgRoute.EXACT, HlgRoute.of(node(film.copy(enabled = false), GradeNode(2, sat = 1.2f))))
        assertEquals(HlgRoute.EXACT, HlgRoute.of(node(film.copy(mix = 0f), GradeNode(2, sat = 1.2f))))
        assertEquals(HlgRoute.EXACT, HlgRoute.of(node(GradeNode(1, sat = 1.2f, filmOff = Film()))))
        assertEquals(HlgRoute.EXACT, HlgRoute.of(node(GradeNode(1, sat = 1.2f, lut = "x.cube", lutMix = 0f))))
        assertEquals(HlgRoute.EXACT, HlgRoute.of(node(GradeNode(1, sat = 1.2f, hsl = HslCurves()))))
        // only a film's node, off: ungraded
        assertEquals(HlgRoute.SIGNAL, HlgRoute.of(node(film.copy(enabled = false))))
        assertTrue(HlgRoute.SIGNAL.keepsHdr && HlgRoute.EXACT.keepsHdr && !HlgRoute.TONE_MAPPED.keepsHdr && !HlgRoute.OWN.keepsHdr)
    }

    private fun effectsOf(c: androidx.media3.transformer.Composition, uri: Uri) =
        c.sequences[0].editedMediaItems.filter { it.mediaItem.localConfiguration?.uri == uri }.map { it.effects.videoEffects }

    private fun build(s: Snapshot, grades: Map<Long, ClipGrade>, notes: HlgBuildNotes? = null, hdrMode: Int = gl) =
        CompositionBuilder.build(s, uriOf, grades = grades, hdrMode = hdrMode, output = ExportSettings(hlg = true), hlgNotes = notes)!!

    private fun isToHlg(e: androidx.media3.common.Effect) = e is GradeNodeEffect || (e is SdrHlg.Effect && !e.toSdr)

    @Test fun onlyHdrSourcesRenderedByOpenDrtNeedTheInputWarning() {
        val s = snapshot()
        val drt = node(GradeNode(1, drt = Drt(input = se.gendut.klipp.engine.OpenDrt.Input.REC709.key)))
        for (id in listOf(11L, 14L)) {
            val grades = mapOf(id to drt, 16L to node(film))
            val dialog = hlgInputs(ctx, s, grades, uriOf)
            val notes = HlgBuildNotes()
            build(s, grades, notes)
            assertEquals(id == 11L, dialog.hdrBeforeDrt)
            assertEquals(if (id == 11L) listOf(11L, 16L) else listOf(16L), dialog.affected.map { it.id })
            assertEquals(HlgRoute.Limit.FILM, dialog.affected.last().reason)
            if (id == 11L) assertEquals(HlgRoute.Limit.BEFORE_DRT, dialog.affected.first().reason)
            assertEquals(dialog.hdrBeforeDrt, notes.hdrBeforeDrt)
            // A film can now expand highlights, but its source was still tone mapped.
            assertEquals(1, dialog.toneMapped)
            assertEquals(setOf(16L), notes.toneMapped)
        }
    }

    @Test fun theDialogAndTheRenderDecideAlike() {
        val s = snapshot()
        val variants = listOf(
            "ungraded" to emptyMap(),
            "saturation" to mapOf(11L to node(sat)),
            "film" to mapOf(11L to node(film)),
            "film off" to mapOf(11L to node(film.copy(enabled = false), GradeNode(2, sat = 1.2f))),
            "HSL" to mapOf(16L to node(GradeNode(1, hsl = hsl))),
            "OpenDRT then more" to mapOf(11L to node(GradeNode(1, drt = Drt()), GradeNode(2, sat = 1.2f))),
            "both" to mapOf(11L to node(sat), 16L to node(film)),
        )
        for (float in listOf(true, false)) {
            androidx.media3.effect.KlippPrecision.highPrecision = float
            for ((name, grades) in variants) {
                val dialog = hlgInputs(ctx, s, grades, uriOf)
                val notes = HlgBuildNotes()
                val c = build(s, grades, notes)
                val fx = effectsOf(c, uriOf(1)!!)
                assertEquals(2, fx.size)
                // the render: the HDR way = the HLG marker on the clip; tone mapped = none, BT.2408 after the grade
                val hdrWay = fx.count { e -> e.any { it is androidx.media3.effect.KlippHlgPass } }
                val toneMapped = fx.count { e -> e.none { it is androidx.media3.effect.KlippHlgPass || (it is SdrHlg.Effect && it.toSdr) } && e.any(::isToHlg) }
                val at = "$name, float $float"
                assertEquals(at, 2, hdrWay + toneMapped)
                assertEquals(at, dialog.toneMapped, toneMapped)
                assertEquals(at, dialog.toneMapped, notes.toneMapped.size)
                assertEquals(at, notes.toneMapped, dialog.affected.map { it.id }.toSet())
                if (!float) assertTrue(dialog.affected.all { it.reason == HlgRoute.Limit.DEPTH })
                assertEquals(at, hdrWay > 0, dialog.hdrIn)
                assertEquals(at, toneMapped > 0 && !float, dialog.eightBit)
                assertTrue(at, (hlgToneMappedNote(dialog) != null) == (toneMapped > 0))
            }
        }
    }

    @Test fun withFloatingPointOffAGradedHdrClipIsToneMappedNotCut() {
        val s = snapshot()
        val grades = mapOf(11L to node(sat))
        androidx.media3.effect.KlippPrecision.highPrecision = false
        val off = effectsOf(build(s, grades), uriOf(1)!!).first()
        assertTrue("no marker: the GPU tone maps it", off.none { it is androidx.media3.effect.KlippHlgPass })
        assertTrue(off.none { it is SdrHlg.Effect })
        androidx.media3.effect.KlippPrecision.highPrecision = true
        val on = effectsOf(build(s, grades), uriOf(1)!!).first()
        assertEquals(2, on.count { it is androidx.media3.effect.KlippHlgPass })
    }

    private fun frame(w: Int = 8, h: Int = 4): VideoStill.Frame {
        val hi = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        val lo = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        val u = HoldImage.sample(0.5f)
        for (i in 0 until w * h * 4) { hi.put(i, (u ushr 8).toByte()); lo.put(i, u.toByte()) }
        return VideoStill.Frame(w, h, hi, lo)
    }

    /** Clip 11 as a freeze frame at 1 s; both its pictures made (the HLG signal's and the tone-mapped one). */
    private fun withHold(grabbed: Boolean = false): Pair<Snapshot, Pair<File, File>> {
        val s0 = snapshot()
        val q = s0.sequence!!
        val s = s0.copy(sequence = q.copy(video = q.video.mapIndexed { i, t -> if (i == 0) t.copy(clips = t.clips.map { c -> if (c.id == 11L) c.copy(hold = 1.0) else c }) else t }))
        val u = uriOf(1)!!
        // (the frame chosen as playback shows it, 521: the plan's pick)
        val pick = se.gendut.klipp.engine.HoldPicks.of(s).getValue(11L)
        val signal = FrameHolds.fullFor(u, 1.0, FrameHolds.HLG, pick)!!.also { FrameHolds.storeChain(frame(), it, if (grabbed) HoldImage.FROM_GRABBER or HoldImage.TONE_MAPPED else HoldImage.FROM_CHAIN) }
        val toned = FrameHolds.fullFor(u, 1.0, gl, pick)!!.also { FrameHolds.storeChain(frame(), it, HoldImage.FROM_CHAIN or HoldImage.TONE_MAPPED, gl) }
        assertNotEquals(signal, toned)
        return s to (signal to toned)
    }

    private fun field(e: LayerFxEffect, name: String) = LayerFxEffect::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Test fun aFreezeFrameGoesTheWayItsClipGoes() {
        val (s, pics) = withHold()
        val (signal, toned) = pics
        fun used(c: androidx.media3.transformer.Composition) =
            effectsOf(c, Uri.fromFile(signal)).singleOrNull()?.let { "signal" to it } ?: effectsOf(c, Uri.fromFile(toned)).single().let { "toned" to it }
        // ungraded: its HLG signal, nothing converted
        used(build(s, emptyMap())).let { (pic, fx) -> assertEquals("signal", pic); assertTrue(fx.none { it is SdrHlg.Effect || isToHlg(it) }) }
        // graded the HDR way, with a key: its HLG signal to SDR values and back; the key decides on the signal as the
        // moving clip's does (it was the tone-mapped picture before, keyed on SDR values)
        val keyed = node(sat).copy(layer = LayerFx(key = ChromaKey()))
        used(build(s, mapOf(11L to keyed))).let { (pic, fx) ->
            assertEquals("signal", pic)
            assertEquals(2, fx.count { it is SdrHlg.Effect })
            val key = fx.filterIsInstance<LayerFxEffect>().first { field(it, "part").getInt(it) == LayerFxEffect.KEY }
            assertTrue(field(key, "hlgSignal").getBoolean(key))
            assertEquals(HdrKeep.HLG_WHITE, field(key, "hdrWhite").getFloat(key), 0f)
        }
        // tone mapped before its grade (a film; floating point off): the tone-mapped picture – never the signal's
        for (setup in listOf<() -> Map<Long, ClipGrade>>({ mapOf(11L to node(film)) }, { androidx.media3.effect.KlippPrecision.highPrecision = false; mapOf(11L to node(sat)) })) {
            val grades = setup()
            val (_, pics2) = withHold() // (the key holds the precision: the pictures again for it)
            val notes = HlgBuildNotes()
            val c = build(s, grades, notes)
            val fx = effectsOf(c, Uri.fromFile(pics2.second)).single()
            assertTrue(effectsOf(c, Uri.fromFile(pics2.first)).isEmpty())
            assertTrue(fx.none { (it is SdrHlg.Effect && it.toSdr) || it is androidx.media3.effect.KlippHlgPass })
            assertTrue(fx.any(::isToHlg))
            assertTrue(11L in notes.toneMapped)
            androidx.media3.effect.KlippPrecision.highPrecision = true
        }
    }

    @Test fun onlyAGrabbedFreezeFrameTheExportUsesIsSaid() {
        // the HDR way uses the signal's picture: grabbed → said
        val (s, pics) = withHold(grabbed = true)
        HlgBuildNotes().also { n -> build(s, emptyMap(), n); assertEquals(setOf(pics.first), n.holdPictures.toSet()); assertEquals(1, n.grabbed()) }
        // tone mapped (a film): the other picture, made by the chain – the grabbed one is only in the cache: not said
        HlgBuildNotes().also { n -> build(s, mapOf(11L to node(film)), n); assertEquals(setOf(pics.second), n.holdPictures.toSet()); assertEquals(0, n.grabbed()) }
        // an SDR export notes nothing
        HlgBuildNotes().also { n -> CompositionBuilder.build(s, uriOf, hdrMode = gl, output = ExportSettings(), hlgNotes = n); assertTrue(n.holdPictures.isEmpty() && n.toneMapped.isEmpty()) }
    }

    @Test fun anHdrProxyCarriesItsToneMappingAndColourVersion() {
        // SDR proxies as before; an HDR one with the tone mapping asked and the colour version – its headroom still read
        assertEquals("1440-2-10", Proxies.sig(1440, 2, 10, headroom = false))
        val hdr = Proxies.sig(1080, 1, 10, headroom = true, tone = gl)
        assertEquals("1080-1-10h~glc" + Proxies.HDR_COLOUR_VERSION + VideoPipeline.curveTag, hdr)
        assertNotEquals(hdr, Proxies.sig(1080, 1, 10, headroom = true, tone = codec))
        assertTrue(Proxies.headroomOf(hdr))
        assertFalse(Proxies.headroomOf(Proxies.sig(1080, 1, 10, headroom = false, tone = gl)))
        assertTrue(Proxies.fileName("content://x/1", hdr).endsWith(".h.mp4"))
    }

    private fun waitAndIdle() {
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        val until = System.currentTimeMillis() + 5000
        while (looper.isIdle && System.currentTimeMillis() < until) Thread.sleep(5)
        looper.idle()
    }

    @Test fun anHdrProxyIsMadeAgainForANewToneMappingButNotForItsFallback() {
        val c = ctx
        val u = Uri.parse("file:///m/hdr_proxy.mp4")
        Perf.hdrForTest(u, true)
        VideoPipeline.depthReader = { _, _ -> 10 }
        val tone = VideoPipeline.hdrToneMap
        val media = listOf(u to MediaInfo(1, "hdr", null, 10.0, true, false, 3840, 2160, 30.0, null, null))
        Proxies.init(c)
        Proxies.setFormat(c, quality = 1, bits = 0)
        Proxies.hold(true)
        try {
            Proxies.ensure(c, media)
            waitAndIdle()
            val asked = Proxies.queuedSigs().single { "~" in it }
            val askedTone = VideoPipeline.toneMapMode(true, false)
            val other = VideoPipeline.toneMapMode(true, true)
            assertNotEquals(askedTone, other)
            // made with the other path (the asked one failed): under the asked signature – not made again for the difference
            val f = File(c.filesDir, "proxies/test_hdr.mp4").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }
            Proxies.putReadyForTest(u, f, asked, madeTone = other)
            Proxies.setFormat(c, quality = 1, bits = 0)
            waitAndIdle()
            assertTrue(Proxies.queuedSigs().toString(), Proxies.queuedSigs().none { "~" in it })
            // kept in the index with the path it was made with
            Proxies.saveForTest(c)
            val saved = JSONObject(File(c.filesDir, "proxies/index.json").readText())
            assertEquals(other, saved.keys().asSequence().map { saved.getJSONObject(it) }.single { it.getString("s") == asked }.getInt("t"))
            assertEquals(other, Proxies.entryForTest(u)?.madeTone)
            // the setting changed: made again the new way
            VideoPipeline.setHdrToneMap(c, 1 - tone)
            waitAndIdle()
            val again = Proxies.queuedSigs().single { "~" in it }
            assertNotEquals(asked, again)
        } finally {
            VideoPipeline.setHdrToneMap(c, tone)
            Proxies.clear(c)
            Proxies.hold(false)
            Perf.hdrForTest(u, null)
        }
    }

    @Test fun aBitDepthReadWhileTheFileWasReplacedIsKeptAsTheOldFiles() {
        val c = ctx
        val u = Uri.parse("file:///m/depth.mp4")
        SourceIds.resetForTest()
        var cheap = 5L to 1L
        SourceIds.cheapForTest = { cheap }
        SourceIds.checkCheap(c, u)
        // replaced while it is read: what was read is the old file's
        VideoPipeline.depthReader = { cc, uu -> cheap = 6L to 2L; SourceIds.checkCheap(cc, uu); 10 }
        assertEquals(10, VideoPipeline.bitDepth(c, u))
        assertNull("the new file's depth isn't known", VideoPipeline.cachedBitDepth(u))
        VideoPipeline.depthReader = { _, _ -> 8 }
        assertEquals(8, VideoPipeline.bitDepth(c, u))
        assertEquals(8, VideoPipeline.cachedBitDepth(u))
    }

    @Test fun aFreezeFramesReadStartsWhereItIsTold() {
        // (which frame is decided before the read, from the file's frame times – HoldPickTest; the read fetches it)
        // a still read from 1 ms early, 300 ms
        assertEquals(1_499_000L to 1_799_000L, VideoStill.window(1.5))
        assertEquals(0L to 300_000L, VideoStill.window(0.0005))
        // a freeze frame: from just after the frame before the one it wants
        assertEquals(1_480_001L to 1_780_001L, VideoStill.window(1.5, 1_480_001L))
    }

    @Test fun onlyTheLastOpenDrtRendersHlg() {
        // an OpenDRT, a node after it, the grade's own OpenDRT last: the first renders its SDR picture as in the preview
        val g = node(GradeNode(1, drt = Drt()), GradeNode(2, sat = 1.2f), GradeNode(3, drt = Drt()))
        assertEquals(HlgRoute.OWN, HlgRoute.of(g))
        val fx = g.effects(hlg = true).filterIsInstance<GradeNodeEffect>()
        assertEquals(3, fx.size)
        assertSame(g.chain[0].params(false), fx[0].p)
        assertSame(g.chain[1].params(false), fx[1].p)
        assertSame(g.chain[2].params(true), fx[2].p)
        assertNotSame(g.chain[2].params(false), fx[2].p)
        // a neutral node after the last OpenDRT: that OpenDRT is still the one that renders HLG
        val h = node(GradeNode(1, drt = Drt()), GradeNode(2))
        assertSame(h.chain[0].params(true), h.effects(hlg = true).filterIsInstance<GradeNodeEffect>().single().p)
        // no HLG asked: none renders it
        assertSame(g.chain[2].params(false), g.effects(hlg = false).filterIsInstance<GradeNodeEffect>()[2].p)
    }

    /** A test clip from resources/hdr (64×64 HEVC 10-bit made with ffmpeg) copied to a file of its own. */
    private fun clip(name: String, `as`: String = name): Uri =
        Uri.fromFile(File(hlgFile.parentFile, `as`).apply { writeBytes(this@HlgRouteTest.javaClass.classLoader!!.getResource("hdr/$name")!!.readBytes()) })

    @Test fun hdrIsMedia3sReadingAndUnknownIsNotSdr() {
        val c = ctx
        // Media3's extractors, the render's reader: the colr box, else the HEVC stream's own colour description (no colr
        // box at all); a video track saying BT.709 is SDR
        for ((name, kind) in listOf("hlg_colr.mp4" to se.gendut.klipp.engine.VideoHdr.Kind.HLG, "hlg_vui.mp4" to se.gendut.klipp.engine.VideoHdr.Kind.HLG,
                "pq.mov" to se.gendut.klipp.engine.VideoHdr.Kind.PQ, "sdr.mp4" to null)) {
            val u = clip(name)
            Perf.hdrForTest(u, null)
            assertEquals(name, kind != null, Perf.isHdr(c, u))
            assertEquals(name, kind, Perf.hdrKind(c, u))
            assertEquals(name, kind != null, Perf.cachedHdr(u))
            Perf.hdrForTest(u, null)
        }
        // bytes that can be read but hold no video track: unknown, not SDR, and nothing kept (519 kept SDR for them)
        val junk = clip("junk.mp4")
        assertNull(Perf.isHdr(c, junk))
        assertNull(Perf.cachedHdr(junk))
        // a description with only a colour box and no track: no video Media3 reads – unknown (519: HDR by the box)
        val boxOnly = File(hlgFile.parentFile, "box.mov").apply {
            val colr = byteArrayOf(0, 0, 0, 19) + "colr".toByteArray() + "nclx".toByteArray() + byteArrayOf(0, 9, 0, 18, 0, 9, 0)
            writeBytes(byteArrayOf(0, 0, 0, (8 + colr.size).toByte()) + "moov".toByteArray() + colr)
        }.let(Uri::fromFile)
        assertNull(Perf.isHdr(c, boxOnly))
        // a file that isn't there: unknown
        val gone = Uri.fromFile(File(hlgFile.parentFile, "gone.mov"))
        assertNull(Perf.isHdr(c, gone))
        assertNull(Perf.cachedHdr(gone))
        // a picture: SDR, without a video track
        val pic = Uri.fromFile(File(hlgFile.parentFile, "still.png").apply { writeBytes(byteArrayOf(1, 2, 3)) })
        assertEquals(false, Perf.isHdr(c, pic))
        Perf.hdrForTest(pic, null)
        // the export asks every clip, not only up to the first HDR one, and names the ones it can't tell
        val s = snapshot()
        val hlg = uriOf(1)!!
        val map: (Long) -> Uri? = { if (it == 1L) hlg else gone }
        Perf.hdrForTest(hlg, null)
        assertTrue(CompositionBuilder.anyHdr(c, s, probe = true, uriOf = map))
        assertEquals(true, Perf.cachedHdr(hlg))
        val names = CompositionBuilder.hdrUnknownNames(c, s, map)
        assertTrue(names.toString(), names.isNotEmpty())
        // (junk too: readable bytes are no answer)
        assertTrue(CompositionBuilder.hdrUnknownNames(c, s) { if (it == 1L) hlg else junk }.isNotEmpty())
        val sdr = clip("sdr.mp4")
        val sdrMap: (Long) -> Uri? = { if (it == 1L) hlg else sdr }
        // (past the first HDR clip too: the SDR one after it has its answer kept for the build and the receipt)
        Perf.hdrForTest(hlg, null); Perf.hdrForTest(sdr, null)
        assertTrue(CompositionBuilder.anyHdr(c, s, probe = true, uriOf = sdrMap))
        assertEquals(false, Perf.cachedHdr(sdr))
        assertTrue(CompositionBuilder.hdrUnknownNames(c, s, sdrMap).isEmpty())
        // and the dialog counts as the render does, from the same answer – its facts by the export's own functions
        Perf.hdrForTest(hlg, null)
        assertEquals(true, hlgInputs(c, s, emptyMap(), sdrMap).hdrIn)
        Perf.hdrForTest(hlg, null); Perf.hdrForTest(sdr, null)
        val f = exportHdrFacts(c, s, emptyMap(), "key 1", sdrMap)
        assertEquals("key 1", f.key)
        assertTrue(f.anyHdr)
        assertTrue(f.unknown.isEmpty())
        assertEquals(CompositionBuilder.sdrVideoNames(c, s, probe = true, uriOf = sdrMap), f.sdrVideo)
        assertTrue(f.sdrVideo.isNotEmpty())
        assertTrue(exportHdrFacts(c, s, emptyMap(), "key 2", map).unknown.isNotEmpty())
        Perf.hdrForTest(sdr, null)
    }

    /** The transfer kept: the bottom seen track's first HDR clip's, as Media3 reads it (PQ from a PQ file). */
    @Test fun theKeptTransferIsMedia3sReadingOfTheFirstHdrClip() {
        val c = ctx
        val s = snapshot()
        val pq = clip("pq.mov")
        val hlg = uriOf(1)!!
        Perf.hdrForTest(pq, null); Perf.hdrForTest(hlg, null)
        assertTrue(HdrKeep.keepsPq(c, s) { pq })
        assertFalse(HdrKeep.keepsPq(c, s) { hlg })
        Perf.hdrForTest(pq, null)
    }

    /** An answer is kept for the content it was read from: a file replaced (a new generation) is read again. */
    @Test fun anHdrAnswerBelongsToTheContentItWasReadFrom() {
        val c = ctx
        SourceIds.resetForTest(c.filesDir)
        try {
            val u = clip("hlg_colr.mp4", "replaced.mp4")
            SourceIds.accept(c, u, "first")
            Perf.hdrForTest(u, null)
            assertEquals(true, Perf.isHdr(c, u))
            // the same name, other content: a new generation – asked again, SDR now
            File(u.path!!).writeBytes(javaClass.classLoader!!.getResource("hdr/sdr.mp4")!!.readBytes())
            assertEquals(2, SourceIds.accept(c, u, "second"))
            assertNull(Perf.cachedHdr(u))
            assertEquals(false, Perf.isHdr(c, u))
            assertNull(Perf.hdrKind(c, u))
            Perf.hdrForTest(u, null)
        } finally {
            SourceIds.resetForTest()
        }
    }

    /** Test builds: Media3 finds no encoder that keeps HDR – it falls back to tone mapping (what the export refuses). */
    @Test fun theNoHdrEncoderTestPointMakesMedia3FallBack() {
        val hlgColor = androidx.media3.common.ColorInfo.Builder().setColorSpace(androidx.media3.common.C.COLOR_SPACE_BT2020)
            .setColorRange(androidx.media3.common.C.COLOR_RANGE_LIMITED).setColorTransfer(androidx.media3.common.C.COLOR_TRANSFER_HLG).build()
        androidx.media3.transformer.KlippHdrOutput.noHdrEncoderForTest = true
        try {
            val r = androidx.media3.transformer.TransformerUtil.getOutputMimeTypeAndHdrModeAfterFallback(
                androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR, androidx.media3.common.MimeTypes.VIDEO_H265, hlgColor)
            assertEquals(gl, r.second)
        } finally {
            androidx.media3.transformer.KlippHdrOutput.noHdrEncoderForTest = false
        }
    }

    @Test fun aRequestedProxyOfAnHdrFileIsSignedAsAnHdrOne() {
        val c = ctx
        val u = Uri.parse("file:///m/hdr_request.mp4")
        Perf.hdrForTest(u, true)
        VideoPipeline.depthReader = { _, _ -> 10 }
        Proxies.init(c)
        Proxies.setFormat(c, quality = 1, bits = 0)
        Proxies.hold(true)
        try {
            // (what an earlier format change queued is left out: only this request's job)
            waitAndIdle()
            Proxies.clear(c)
            Proxies.request(c, u)
            val until = System.currentTimeMillis() + 5000
            while (Proxies.queuedSigs().isEmpty() && System.currentTimeMillis() < until) waitAndIdle()
            val sig = Proxies.queuedSigs().single()
            assertTrue(sig, "~" in sig)
            val base = sig.substringBefore("~") + "~glc" + Proxies.HDR_COLOUR_VERSION + VideoPipeline.curveTag
            assertEquals(base, sig)
        } finally {
            Proxies.clear(c)
            Proxies.hold(false)
            Perf.hdrForTest(u, null)
        }
    }
}
