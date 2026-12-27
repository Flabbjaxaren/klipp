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
import se.gendut.klipp.engine.Matte
import se.gendut.klipp.engine.ProjectMatte

/**
 * The layers the app lays over the main player: pictures with transparency, titles and captions read from the screen, and
 * the layers' own players by what they tell the monitor. The clock is stepped by hand – a layer's loop runs every frame.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [K75LayersStills::class, ProjectCoverageEngineShadow::class])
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
}
