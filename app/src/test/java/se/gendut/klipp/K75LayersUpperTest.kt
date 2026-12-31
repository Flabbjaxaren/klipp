package se.gendut.klipp

import android.graphics.Color
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.LiveCuts
import se.gendut.klipp.engine.Matte
import se.gendut.klipp.engine.ProjectMatte

/**
 * The layers the app lays over the main player: pictures with transparency, titles and captions read from the screen, and
 * the layers' own players by what they tell the monitor. The clock is stepped by hand – a layer's loop runs every frame.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class, ProjectCoverageEngineShadow::class])
class K75LayersUpperTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }
    private var titles by mutableStateOf(true)
    private val behind = Color.rgb(200, 100, 50)

    @Before fun byHand() { rule.mainClock.autoAdvance = false }
    @After fun matteOff() { ProjectMatte.value = null }

    private fun layers(grades: GradeState? = null) = stage.show(behind) {
        CompositionLocalProvider(LocalGradeState provides grades) {
            UpperLayers(p.controller, p.state, gradeOf = { grades?.grades?.get(it) }, gradesKey = grades?.revision, titles = titles)
        }
    }

    private fun logo(vararg values: Pair<String, Any>, color: Int = Color.BLUE) =
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.plain(color)), listOf(stage.clip(100, 1, 0.0, 4.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0, *values)))

    // ---------------------------------------------------------------- pictures with transparency

    @Test fun aLogoLiesWhereItIsPlacedDuringItsClip() {
        logo("scale" to 50.0, "x" to 320.0, "y" to 180.0)
        stage.go(2f)
        layers()
        stage.untilColor(Color.BLUE, 0.25f, 0.25f)
        stage.assertColor("beside it the player", behind, 0.75f, 0.25f)
        stage.assertColor("below it the player", behind, 0.25f, 0.75f)
        stage.go(3f)
        stage.untilColor(behind, 0.25f, 0.25f)
        stage.go(1f)
        stage.untilColor(Color.BLUE, 0.25f, 0.25f)
        stage.go(0.96f)
        stage.untilColor(behind, 0.25f, 0.25f)
    }

    @Test fun itsTransparencyAndOpacityLetThePlayerThrough() {
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.picture(36, 36) { x, _ -> if (x < 18) 0 else Color.BLUE }),
            listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.clip(102, 2, 1.0, 2.0, "opacity" to 50.0)))
        stage.go(2f)
        layers()
        stage.untilColor(Color.rgb(100, 50, 153), 0.6f)
        stage.assertColor("its clear half", behind, 0.4f)
        stage.assertColor("beside the square picture", behind, 0.9f)
    }

    @Test fun itTurnsClockwiseAsThePreviewDoes() {
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.picture { x, _ -> if (x < 32) Color.BLUE else Color.GREEN }),
            listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.clip(102, 2, 1.0, 2.0, "rotation" to 90.0)))
        stage.go(2f)
        layers()
        stage.untilColor(Color.BLUE, 0.5f, 0.25f)
        stage.assertColor("the lower half", Color.GREEN, 0.5f, 0.75f)
        stage.assertColor("beside it", behind, 0.1f, 0.5f)
    }

    @Test fun itsBlendModeMixesItWithThePlayersPicture() {
        logo(color = Color.rgb(100, 200, 150))
        val gs = GradeState()
        gs.set(102, ClipGrade(layer = LayerFx(blend = BlendMode.MULTIPLY)), record = false)
        stage.go(2f)
        layers(gs)
        stage.untilColor(Color.rgb(78, 78, 29))
        gs.set(102, ClipGrade(), record = false)
        stage.untilColor(Color.rgb(100, 200, 150))
    }

    // SDK 30 renders the move with layer geometry. RuntimeShader on newer devices needs a GPU.
    private fun pushedLogo(reverse: Boolean, color: Int = Color.BLUE, vararg values: Pair<String, Any>) {
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.plain(color)),
            listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.clip(102, 2, 1.0, 2.0, *values))) { q ->
            fun edge(id: Int, start: Double, end: String) = org.json.JSONObject().put("id", id).put("effect", "push")
                .put("start", start).put("duration", 1.0).put(end, 102).put("reverse", reverse)
            q.getJSONArray("video").getJSONObject(1)
                .put("transitions", org.json.JSONArray().put(edge(900, 1.0, "to")).put(edge(901, 2.0, "from")))
        }
    }

    private fun checkPush(reverse: Boolean) {
        pushedLogo(reverse)
        stage.go(2f)
        layers()
        fun x(at: Float) = if (reverse) 1f - at else at
        stage.untilColor(Color.BLUE, x(0.1f))
        stage.assertColor("joined edges", Color.BLUE, x(0.9f))
        stage.go(1.08f)
        stage.untilColor(behind, x(0.1f))
        stage.assertColor("arriving", Color.BLUE, x(0.9f))
        stage.go(2.6f)
        stage.untilColor(Color.BLUE, x(0.1f))
        stage.assertColor("leaving", behind, x(0.9f))
        stage.go(3f)
        stage.untilColor(behind, x(0.1f))
        stage.go(1.08f)
        stage.untilColor(Color.BLUE, x(0.9f))
        stage.assertColor("after seeking back", behind, x(0.1f))
        stage.go(0.96f)
        stage.untilColor(behind, x(0.9f))
    }

    @Test @Config(sdk = [30]) fun pushEntersFromTheRightAndLeavesToTheLeft() = checkPush(false)

    @Test @Config(sdk = [30]) fun reversedPushChangesBothDirections() = checkPush(true)

    @Test @Config(sdk = [30]) fun aPlacedMultiplyPictureStaysMixedWhilePushed() {
        pushedLogo(false, Color.rgb(100, 200, 150), "scale" to 50.0, "x" to 640.0, "y" to 360.0)
        val gs = GradeState()
        gs.set(102, ClipGrade(layer = LayerFx(blend = BlendMode.MULTIPLY)), record = false)
        val mixed = Color.rgb(78, 78, 29)
        stage.go(2f)
        layers(gs)
        stage.untilColor(mixed, 0.32f)
        stage.go(1.08f)
        stage.untilColor(behind, 0.32f)
        stage.assertColor("still mixed", mixed, 0.65f)
        stage.assertColor("outside the logo", behind, 0.85f)
        stage.assertColor("above", behind, 0.65f, 0.1f)
        stage.assertColor("below", behind, 0.65f, 0.9f)
    }

    @Test fun aPictureOnTheLowestTrackIsThePlayersAndADamagedOneIsLeftOut() {
        stage.open(mapOf(1L to stage.plain(Color.BLUE)), listOf(stage.clip(100, 1, 0.0, 4.0)), id = "lowest")
        stage.go(2f)
        layers()
        stage.frames(20)
        stage.assertColor("the main player shows it, not the app", behind)
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.damaged("png")), listOf(stage.clip(100, 1, 0.0, 4.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0)), id = "damaged")
        stage.go(2f)
        val asked = PictureOverlays.revision
        stage.until("the damaged picture tried") { stage.shot(); PictureOverlays.revision > asked }
        stage.frames(5)
        stage.assertColor("the player's picture stays", behind)
    }

    // ---------------------------------------------------------------- titles, captions, matte

    @Test fun titlesAreDrawnInTheirTimeAndLeftToOthersWhenAsked() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.title(103, "HEJ", 1.0, 2.0)))
        ProjectMatte.value = Matte(3.2f)
        stage.go(2f)
        layers()
        stage.until("the title") { stage.count(K75LayersStage.Companion::white) > 100 }
        stage.assertColor("the matte", Color.BLACK, 0.02f, 0.1f)
        stage.go(3.48f)
        stage.until("the title gone") { stage.count(K75LayersStage.Companion::white) == 0 }
        stage.go(2f)
        titles = false
        stage.until("neither title nor matte") { stage.count(K75LayersStage.Companion::white) == 0 && K75LayersStage.near(stage.at(0.02f, 0.1f), behind) }
    }

    @Test fun aTitleFollowsThePictureShownNotThePlayhead() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.title(103, "HEJ", 1.0, 2.0)))
        stage.go(0.48f)
        layers()
        stage.frames(5)
        assertEquals(0, stage.count(K75LayersStage.Companion::white))
        // the playhead is moved onto the title: the picture is still the old place's
        p.state.playhead = 2f
        assertEquals(0.48f, p.state.pictureAt)
        stage.frames(5)
        assertEquals("no title over the old picture", 0, stage.count(K75LayersStage.Companion::white))
        p.state.pictureAt = null
        stage.until("the title with its picture") { stage.count(K75LayersStage.Companion::white) > 100 }
    }

    @Test fun titlesAloneAreDrawnWithoutTheLayers() {
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.plain(Color.BLUE)), listOf(stage.clip(100, 1, 0.0, 4.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0)), captions = true)
        stage.go(2.48f)
        stage.show(behind) { ProgramTitles(p.controller, p.state, { null }, null) }
        stage.until("the caption") { stage.shown("programTitles") && stage.count(K75LayersStage.Companion::white) > 20 }
        stage.assertColor("no picture", behind, 0.5f, 0.2f)
        p.run { deleteCaptionsOnDisk() }
        stage.until("nothing to draw") { !stage.shown("programTitles") }
    }

    /** The same project without its captions, opened as another. */
    private fun se.gendut.klipp.engine.ProjectController.deleteCaptionsOnDisk() {
        p.write("silent") { o -> o.getJSONObject("sequence").put("captions", org.json.JSONArray()) }
        openProject("silent")
    }

    // ---------------------------------------------------------------- the layers' own players

    /** A film no reader can open on V2 (1–3 s), over a picture. */
    private fun filmAbove(vararg values: Pair<String, Any>) =
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 6.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0, "scale" to 50.0, *values)))

    @Test fun aLayerWithoutItsFrameSaysSoOnlyWhereItCanBeSeen() {
        filmAbove()
        stage.go(2f)
        layers()
        stage.until("the layer's player") { "V2" in p.state.layersReady }
        val ready = p.state.layersReady.getValue("V2")
        val landed = p.state.layerAtTarget.getValue("V2")
        assertFalse("no frame on its surface", ready())
        assertFalse(landed())
        stage.go(0.48f)
        assertTrue("before its clip nothing is waited for", ready())
        assertTrue(landed())
        stage.go(3f)
        assertTrue("nor on the slot after it", ready() && landed())
        val drag = p.state.dragLayers.getValue("V2")
        assertEquals(false, drag(2.0))
        assertNull("not visible there", drag(3.0))
        val surface = p.state.dragSurfaces.getValue("V2")
        assertFalse("a frame never released is no frame of that slot", checkNotNull(surface(2.0))(123L))
        assertNull(surface(0.5))
    }

    /** Resized with the monitor, a paused player drew the next frame it held on its texture. */
    @Test fun aLayersTextureHasOneSizeHoweverLargeTheMonitorIs() {
        filmAbove()
        stage.go(2f)
        var width by mutableStateOf(320)
        var root: View? = null
        stage.show(behind) {
            root = LocalView.current
            Box(Modifier.size(width.dp, (width * 9 / 16).dp)) { UpperLayers(p.controller, p.state, buffer = IntSize(640, 360)) }
        }
        // The film can't be read: its player is made anew once (LayerFault), and the texture with it, with the monitor left
        // alone. That is waited out first – the one try the clip has is spent then, and nothing but the size changes below.
        val seen = LinkedHashSet<TextureView>()
        stage.until("the failed player's texture replaced, without a resize") { root?.let { seen += textures(it) }; seen.size == 2 }
        fun check(what: String) {
            val now = textures(root!!)
            assertEquals("$what: one texture", 1, now.size)
            assertSame("$what: the same one", seen.last(), now.single())
            assertEquals(what, IntSize(640, 360), IntSize(now.single().width, now.single().height))
        }
        stage.frames(60)
        check("left alone")
        for (w in listOf(96, 240, 320, 96, 320)) {
            width = w
            stage.frames(30)
            check("at $w dp")
        }
    }

    private fun textures(v: View): List<TextureView> = when (v) {
        is TextureView -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { textures(v.getChildAt(it)) }
        else -> emptyList()
    }

    @Test fun aLayerThatCantBeSeenIsNeverWaitedFor() {
        filmAbove("opacity" to 0.0)
        stage.go(2f)
        layers()
        stage.until("the layer's player") { "V2" in p.state.layersReady }
        assertTrue(p.state.layersReady.getValue("V2")())
        assertTrue(p.state.layerAtTarget.getValue("V2")())
        assertNull(p.state.dragLayers.getValue("V2")(2.0))
    }

    @Test fun theFilmsClockCountsFromWhereTheLayersFileIsOpened() {
        filmAbove()
        stage.go(0f)
        layers()
        // the item begins a millisecond before the in point (1 s): half a second into the clip is 501 ms into the item
        stage.until("the layer's items") { p.state.layerFilmUs["V2"]?.invoke(102, 1.5) == 501_000L }
        val film = p.state.layerFilmUs.getValue("V2")
        assertEquals(1_000L, film(102, 1.0))
        assertNull("another clip", film(100, 1.5))
        assertNull("outside the clip", film(102, 3.0))
    }

    @Test fun neighbouringClipsTakeTurnsOnTwoPlayersAndBothLeaveWithTheTrack() {
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg"), 2L to stage.film(2), 3L to stage.film(3)), listOf(stage.clip(100, 1, 0.0, 6.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0, "scale" to 50.0), stage.clip(103, 3, 3.0, 2.0, "scale" to 50.0)))
        stage.go(0f)
        layers()
        stage.until("both players") { p.state.layersReady.keys == setOf("V2", "V2 B") }
        val first = p.state.dragLayers.getValue("V2")
        val second = p.state.dragLayers.getValue("V2 B")
        assertNotNull(first(2.0)); assertNull(second(2.0))
        assertNull(first(3.0)); assertNotNull(second(3.0))
        stage.open(mapOf(1L to stage.plain(Color.RED, "jpg")), listOf(stage.clip(100, 1, 0.0, 6.0)), id = "alone")
        stage.until("both gone") { p.state.layersReady.isEmpty() }
        assertTrue(p.state.layerAtTarget.isEmpty())
        assertTrue(p.state.dragLayers.isEmpty())
        assertTrue(p.state.dragSurfaces.isEmpty())
        assertTrue(p.state.dragSeeks.isEmpty())
        assertTrue(p.state.layerFilmUs.isEmpty())
        assertTrue(p.state.layersPicking.isEmpty())
    }

    @Test fun playbackStopsAtALayerWhoseFileCantBeRead() {
        filmAbove()
        stage.go(2f)
        p.state.playing = true
        layers()
        // (tried once more with a new player first)
        stage.until("playback stopped") { !p.state.playing }
        assertEquals(2f, p.state.playhead)
        assertTrue("the layer is still there to be tried again", "V2" in p.state.layersReady)
    }

    @Test fun aDamagedLayerAheadOfThePlayheadStopsNothing() {
        filmAbove()
        stage.go(0.48f)
        p.state.playing = true
        layers()
        stage.until("the layer's player") { "V2" in p.state.layersReady }
        stage.frames(60)
        assertTrue(p.state.playing)
        p.state.playing = false
        stage.frames(2)
    }

    @Test fun straightCutsFollowTheRendererAndTheCurrentProjectsFiles() {
        val before = LiveCuts.oneRenderer
        var root: View? = null
        fun open(id: String, opacity: Double = 100.0, mark: (android.net.Uri) -> Unit = {}) {
            val a = stage.film(1)
            val b = stage.film(2)
            mark(b)
            stage.open(mapOf(1L to a, 2L to b),
                listOf(stage.clip(100, 1, 0.0, 3.0), stage.clip(101, 2, 3.0, 3.0, "opacity" to opacity)), id = id)
            stage.go(2.5f)
        }
        fun check(what: String, expected: Int) {
            stage.until(what) { root?.let { textures(it).size } == expected }
            stage.frames(6)
            assertEquals(what, expected, textures(checkNotNull(root)).size)
            assertTrue("the handoff never blocks the upper layers", p.state.layersReady.isEmpty())
            assertTrue(p.state.dragSeeks.isEmpty())
        }
        try {
            LiveCuts.oneRenderer = false
            open("cut-sdr")
            stage.show(behind) {
                root = LocalView.current
                UpperLayers(p.controller, p.state)
            }
            stage.until("handoff at a straight SDR cut") { root?.let { textures(it).size } == 1 }
            check("SDR", 1)
            LiveCuts.oneRenderer = true
            check("one renderer", 0)
            LiveCuts.oneRenderer = false
            check("back to two", 1)

            fun relink(file: android.net.Uri) {
                p.controller.projectSession.uris[2L] = file
                p.call { refresh(force = true) }
                assertEquals(file, p.controller.uriOf(2L))
            }
            val hdr = stage.film(3)
            Perf.hdrForTest(hdr, true)
            relink(hdr)
            check("same cut relinked to HDR", 0)
            relink(stage.film(4))
            check("relinked to SDR", 1)
            val outgoing = stage.film(1)
            Perf.hdrForTest(outgoing, true)
            p.controller.projectSession.uris[1L] = outgoing
            p.call { refresh(force = true) }
            check("outgoing HDR does not affect the incoming SDR surface", 1)

            // Same ids and times in all projects. The choice depends on the files linked now.
            open("cut-hdr") { u ->
                Perf.hdrForTest(u, true)
                assertEquals(true, Perf.cachedHdr(u))
            }
            check("HDR", 0)
            open("cut-light")
            check("light", 1)
            open("cut-prores") { u ->
                Perf.rememberCodec(u, Perf.Codec("video/prores", 20_000_000L, true))
                assertTrue(Perf.heavy(Perf.cachedCodec(u)))
            }
            check("ProRes even with a hardware decoder", 0)
            open("cut-light-again")
            check("light again", 1)
            open("cut-opacity", 50.0)
            check("translucent", 0)
        } finally {
            LiveCuts.oneRenderer = before
        }
    }

    @Test
    @Config(shadows = [K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class, ProjectCoverageEngineShadow::class, K90EngineExtractorShadow::class])
    fun aLateHdrProbeWithdrawsTheExtraPlayerWithoutAnotherEdit() {
        val before = LiveCuts.oneRenderer
        val b = stage.film(2)
        var root: View? = null
        try {
            LiveCuts.oneRenderer = false
            stage.open(mapOf(1L to stage.film(1), 2L to b),
                listOf(stage.clip(100, 1, 0.0, 3.0), stage.clip(101, 2, 3.0, 3.0)))
            stage.go(2.5f)
            stage.show(behind) {
                root = LocalView.current
                UpperLayers(p.controller, p.state)
            }
            stage.until("unprobed cut") { root?.let { textures(it).size } == 1 }
            assertNull(Perf.cachedHdr(b))
            val revision = p.controller.revision
            val format = android.media.MediaFormat.createVideoFormat("video/hevc", 1920, 1080)
            format.setInteger(android.media.MediaFormat.KEY_COLOR_TRANSFER, android.media.MediaFormat.COLOR_TRANSFER_HLG)
            K90EnginePhone.files[b.toString()] = listOf(format)
            kotlinx.coroutines.runBlocking { Perf.prefetchHdr(p.context, listOf(b)) }
            stage.until("HLG detected") { Perf.cachedHdr(b) == true }
            stage.until("no second decoder for HLG") { textures(checkNotNull(root)).isEmpty() }
            stage.frames(6)
            assertTrue(textures(checkNotNull(root)).isEmpty())
            assertEquals(revision, p.controller.revision)
        } finally {
            LiveCuts.oneRenderer = before
            K90EnginePhone.files.remove(b.toString())
        }
    }
}
