package se.gendut.klipp

import android.graphics.Color
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.media3.common.Player
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock
import se.gendut.klipp.engine.LiveCuts
import se.gendut.klipp.engine.Occlusion

/**
 * A playing layer whose own segments stay while the rest of the plan changes: its sync loop runs on (the same player, no
 * seek) and goes by the new plan.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class, ProjectCoverageEngineShadow::class, K90LayersPlayerBuilder::class, K90LayersSurface::class])
class LayerSyncPlanTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }
    private val built get() = K90LayersPlayerBuilder.built
    private val top get() = built.last()
    private val main = K90LayersPlayer().apply { state = Player.STATE_READY }

    @Before fun byHand() { rule.mainClock.autoAdvance = false; reset(); ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1)) }
    @After fun reset() { built.clear(); K90LayersSurface.stamp = 0L; LiveCuts.oneRenderer = true; Occlusion.clear(); SyncStats.reset() }

    private fun play(ticks: Int) = repeat(ticks) {
        main.position += 16
        for (l in built) if (l.player.isPlaying) l.position += Math.round(16 * l.speed)
        stage.frames(1)
    }

    /** A film on V2 (1–5 s) over the picture [under] (clip 100), playing from 2 s. */
    private fun playOver(under: android.net.Uri, width: Int = 1280, height: Int = 720) {
        stage.open(mapOf(1L to under, 2L to stage.film(2)), listOf(stage.clip(100, 1, 0.0, 10.0)),
            listOf(stage.clip(102, 2, 1.0, 4.0))) { it.put("duration", 10.0).put("width", width).put("height", height) }
        stage.go(2f)
        stage.show { UpperLayers(p.controller, p.state, main.player) }
        stage.until("the paused frame sought") { built.size == 1 && top.position == 1001L && top.state == Player.STATE_READY }
        main.position = 2000; main.play = true; p.state.playing = true
        stage.frames(5)
        top.shape(1280, 720)
        play(30)
    }

    @Test fun aPlayingLayerHidesTheClipThatIsUnderItNow() {
        playOver(stage.plain(Color.RED, "jpg"))
        stage.until("the clip under it is skipped") { Occlusion.hidden(100) }
        val seeks = top.seeks.size
        p.run { split(100, 0.5f) }
        val now = p.controller.snapshot.sequence!!.video[0].clips.maxByOrNull { it.start }!!.id
        assertTrue("the clip under the layer is another one", now != 100L)
        stage.frames(5)
        Occlusion.clear()
        play(5)
        stage.until("the new clip under it is skipped") { Occlusion.hidden(now, SystemClock.uptimeMillis()) }
        assertFalse("the clip that was there before", Occlusion.hidden(100))
        assertEquals("the same player", 1, built.size)
        assertEquals("not sought", seeks, top.seeks.size)
    }

    @Test fun aPlayingLayerCoversByTheFrameSizeThatAppliesNow() {
        // a portrait picture: it fills a portrait frame, where the film is only a band across it
        playOver(stage.picture(36, 64) { _, _ -> Color.RED }, width = 720, height = 1280)
        assertFalse("seen above and below the film", Occlusion.hidden(100))
        p.run { setSequenceSettings(1280, 720, 25.0, null) }
        assertEquals(1280, p.controller.snapshot.sequence!!.width)
        stage.frames(5)
        play(5)
        stage.until("covered in the wide frame") { Occlusion.hidden(100) }
        assertEquals("the same player", 1, built.size)
    }
}
