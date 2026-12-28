package se.gendut.klipp

import android.graphics.Color
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.ChromaKey
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.CoverSizes
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.Look
import se.gendut.klipp.engine.Matte
import se.gendut.klipp.engine.ProjectMatte
import se.gendut.klipp.engine.StackCover
import se.gendut.klipp.engine.TICKS_PER_SECOND
import se.gendut.klipp.engine.Wheel

/** The program picture the app draws itself while the finger moves, read from the screen: which clips, where, and how. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [ProjectCoverageEngineShadow::class, K75LayersStills::class])
class K75LayersPreviewTest {
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }

    private var force by mutableStateOf(false)
    private var playerShowing by mutableStateOf(false)
    private var surfaceHeld by mutableStateOf(false)
    private var surfaceWaits by mutableStateOf(false)
    private var look by mutableStateOf(Look.NONE)

    @After fun matteOff() { ProjectMatte.value = null }

    private fun preview(gs: GradeState? = null) = stage.show {
        LivePreview(p.controller, p.state, gs = gs, look = look, force = force, playerShowing = playerShowing, surfaceHeld = surfaceHeld, surfaceWaits = surfaceWaits)
    }

    private fun scrubTo(t: Float) { p.state.scrubbing = true; p.state.playhead = t }

    /** Red on V1 all along, and [top] over it on V2 (1–3 s). */
    private fun redUnder(top: android.net.Uri, vararg values: Pair<String, Any>) =
        stage.open(mapOf(1L to stage.plain(Color.RED), 2L to top), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.clip(102, 2, 1.0, 2.0, *values)))

    // ---------------------------------------------------------------- when it shows, and which clip

    @Test fun atRestThePlayersPictureIsLeftAlone() {
        redUnder(stage.plain(Color.BLUE))
        stage.go(2f)
        preview()
        rule.waitForIdle()
        assertFalse(stage.shown("livepreview"))
        stage.assertColor("the player", K75LayersStage.BEHIND)
        assertFalse(p.state.previewCovers)
    }

    @Test fun theScrubbedPictureIsTheClipUnderThePlayheadAndGoesWhenTheFingerIsLifted() {
        stage.open(mapOf(1L to stage.plain(Color.RED), 2L to stage.plain(Color.GREEN)),
            listOf(stage.clip(100, 1, 0.0, 2.0), stage.clip(101, 2, 2.0, 3.0)))
        preview()
        scrubTo(1f)
        stage.untilColor(Color.RED)
        // the cut's own slot is the incoming clip's, the one before it the outgoing's
        scrubTo(2f)
        stage.untilColor(Color.GREEN)
        scrubTo(1.96f)
        stage.untilColor(Color.RED)
        assertTrue(p.state.previewCovers)
        p.state.scrubbing = false
        stage.untilColor(K75LayersStage.BEHIND)
        assertFalse(p.state.previewCovers)
        assertNull(p.state.pictureAt)
    }

    @Test fun anEmptyStretchIsBlackNotTheClipBeforeIt() {
        stage.open(mapOf(1L to stage.plain(Color.RED), 2L to stage.plain(Color.GREEN)),
            listOf(stage.clip(100, 1, 0.0, 1.0), stage.clip(101, 2, 2.0, 2.0)))
        preview()
        scrubTo(0.48f)
        stage.untilColor(Color.RED)
        scrubTo(1.48f)
        stage.untilColor(Color.BLACK)
        scrubTo(2.48f)
        stage.untilColor(Color.GREEN)
    }

    @Test fun pastTheEndTheLastClipStands() {
        stage.open(mapOf(1L to stage.plain(Color.RED), 2L to stage.plain(Color.GREEN)),
            listOf(stage.clip(100, 1, 0.0, 1.0), stage.clip(101, 2, 1.0, 1.0)))
        preview()
        scrubTo(2f)
        stage.untilColor(Color.GREEN)
        scrubTo(3f)
        stage.untilColor(Color.GREEN)
    }

    @Test fun anotherProjectsClipWithTheSameIdIsNeverShownTheOldPicture() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 4.0)), id = "one")
        preview()
        scrubTo(1f)
        stage.untilColor(Color.RED)
        stage.open(mapOf(1L to stage.damaged()), listOf(stage.clip(100, 1, 0.0, 4.0)), id = "two")
        scrubTo(1f)
        stage.untilColor(K75LayersStage.BEHIND)
        stage.frames(20)
        stage.assertColor("the old project's picture is gone", K75LayersStage.BEHIND)
    }

    // ---------------------------------------------------------------- where the pictures lie

    @Test fun aLayerLiesWhereItsClipIsPlacedOverTheOneBelow() {
        redUnder(stage.plain(Color.BLUE), "scale" to 50.0, "x" to 320.0, "y" to 180.0)
        preview()
        scrubTo(2f)
        stage.untilColor(Color.BLUE, 0.25f, 0.25f)
        stage.assertColor("just inside its corner", Color.BLUE, 0.48f, 0.47f)
        stage.assertColor("just outside it", Color.RED, 0.52f, 0.47f)
        stage.assertColor("below it", Color.RED, 0.25f, 0.53f)
        // before its clip begins there is only the one below
        scrubTo(0.96f)
        stage.untilColor(Color.RED, 0.25f, 0.25f)
    }

    @Test fun opacityMixesTheLayerWithTheOneBelow() {
        redUnder(stage.plain(Color.BLUE), "opacity" to 50.0)
        preview()
        scrubTo(2f)
        stage.untilColor(Color.rgb(128, 0, 128))
    }

    @Test fun keyframesAreReadAtThePlayhead() {
        fun key(sec: Double, v: Double) = JSONObject().put("mt", Math.round(sec * TICKS_PER_SECOND)).put("v", JSONArray().put(v)).put("interp", "Linear")
        redUnder(stage.plain(Color.BLUE), "kf" to JSONObject().put("opacity", JSONArray(listOf(key(1.0, 0.0), key(3.0, 100.0)))))
        preview()
        scrubTo(1f)
        stage.untilColor(Color.RED)
        scrubTo(2f)
        stage.untilColor(Color.rgb(128, 0, 128))
        scrubTo(2.96f)
        stage.untilColor(Color.BLUE)
    }

    @Test fun rotationTurnsThePictureClockwise() {
        redUnder(stage.picture { x, _ -> if (x < 32) Color.BLUE else Color.GREEN }, "rotation" to 90.0)
        preview()
        scrubTo(2f)
        stage.untilColor(Color.BLUE, 0.5f, 0.25f)
        stage.assertColor("its right half is now the lower", Color.GREEN, 0.5f, 0.75f)
        stage.assertColor("beside the upright picture", Color.RED, 0.1f, 0.5f)
    }

    @Test fun aPortraitPictureIsFittedBetweenBlackSides() {
        stage.open(mapOf(1L to stage.picture(36, 64) { _, _ -> Color.GREEN }), listOf(stage.clip(100, 1, 0.0, 4.0)))
        preview()
        scrubTo(1f)
        stage.untilColor(Color.GREEN)
        // 9:16 in 16:9 takes 0.316 of the width
        stage.assertColor("its edge", Color.GREEN, 0.36f)
        stage.assertColor("the left side", Color.BLACK, 0.32f)
        stage.assertColor("the right side", Color.BLACK, 0.68f)
    }

    @Test fun aHiddenTrackIsNotInThePicture() {
        stage.open(mapOf(1L to stage.plain(Color.RED), 2L to stage.plain(Color.BLUE)), listOf(stage.clip(100, 1, 0.0, 4.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0))) { it.getJSONArray("video").getJSONObject(1).put("enabled", false) }
        preview()
        scrubTo(2f)
        stage.untilColor(Color.RED)
    }

    // ---------------------------------------------------------------- what is waited for

    @Test fun aPictureThatIsCoveredIsNotWaitedFor() {
        val top = stage.plain(Color.BLUE, "jpg")
        CoverSizes.putForTest(top, StackCover.Picture(1280, 720))
        stage.open(mapOf(1L to stage.damaged(), 2L to top), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.clip(102, 2, 1.0, 2.0)))
        preview(GradeState())
        scrubTo(2f)
        stage.untilColor(Color.BLUE)
        // uncovered, the clip that can't be read is needed: the player's picture is left rather than half of one shown
        scrubTo(0.48f)
        stage.frames(20)
        assertEquals(0, stage.count { it == Color.BLACK })
    }

    @Test fun aHalfPictureIsNeverShownOverThePlayers() {
        stage.open(mapOf(1L to stage.damaged(), 2L to stage.plain(Color.BLUE)), listOf(stage.clip(100, 1, 0.0, 4.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0, "scale" to 50.0)))
        preview()
        scrubTo(2f)
        stage.frames(40)
        assertFalse(stage.shown("livepreview"))
        stage.assertColor("the player", K75LayersStage.BEHIND)
        assertFalse(p.state.previewCovers)
    }

    @Test fun aForcedPreviewPaintsOnlyWhenThePlayerHasNothing() {
        stage.open(mapOf(1L to stage.damaged()), listOf(stage.clip(100, 1, 0.0, 4.0)))
        stage.go(1f)
        force = true; playerShowing = true
        preview()
        stage.frames(5)
        stage.assertColor("the player's frame stays", K75LayersStage.BEHIND)
        playerShowing = false; surfaceHeld = true
        stage.frames(5)
        stage.assertColor("the surface's last frame stays", K75LayersStage.BEHIND)
        surfaceHeld = false
        stage.untilColor(Color.BLACK)
        force = false
        stage.untilColor(K75LayersStage.BEHIND)
    }

    // ---------------------------------------------------------------- key, mask, crop and blend modes

    @Test fun aMaskShowsTheLayerInsideItAndInvertedOutsideIt() {
        redUnder(stage.plain(Color.BLUE))
        val gs = GradeState()
        fun mask(m: LayerMask) = gs.set(102, ClipGrade(layer = LayerFx(mask = m)), record = false)
        mask(LayerMask(w = 0.5f, h = 0.5f, feather = 0f))
        preview(gs)
        scrubTo(2f)
        stage.untilColor(Color.BLUE)
        stage.assertColor("outside the mask", Color.RED, 0.1f, 0.1f)
        mask(LayerMask(w = 0.5f, h = 0.5f, feather = 0f, invert = true))
        stage.untilColor(Color.RED)
        stage.assertColor("outside the inverted mask", Color.BLUE, 0.1f, 0.1f)
        // an ellipse leaves the corners of the same box
        mask(LayerMask(shape = LayerMask.ELLIPSE, w = 0.8f, h = 0.8f, feather = 0f))
        stage.untilColor(Color.BLUE)
        stage.assertColor("the box's corner", Color.RED, 0.14f, 0.14f)
    }

    @Test fun aCroppedAwayPartShowsTheClipBelowAtTheLayersOpacity() {
        redUnder(stage.plain(Color.BLUE), "opacity" to 50.0)
        val gs = GradeState()
        gs.set(102, ClipGrade(layer = LayerFx(crop = LayerMask(cx = 0.25f, cy = 0.5f, w = 0.5f, h = 1f, feather = 0f))), record = false)
        preview(gs)
        scrubTo(2f)
        stage.untilColor(Color.rgb(128, 0, 128), 0.25f)
        stage.assertColor("the part cropped away", Color.RED, 0.75f)
    }

    @Test fun theGreenScreenIsTakenOutAndTheSubjectStays() {
        redUnder(stage.picture { x, _ -> if (x < 32) ChromaKey.GREEN else Color.BLUE })
        val gs = GradeState()
        gs.set(102, ClipGrade(layer = LayerFx(key = ChromaKey())), record = false)
        preview(gs)
        scrubTo(2f)
        stage.untilColor(Color.RED, 0.2f)
        stage.assertColor("the subject", Color.BLUE, 0.8f)
    }

    @Test fun eachBlendModeMixesTheTwoPicturesByItsOwnRule() {
        val below = Color.rgb(100, 200, 150)
        val above = Color.rgb(200, 100, 50)
        stage.open(mapOf(1L to stage.plain(below), 2L to stage.plain(above)), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.clip(102, 2, 1.0, 2.0)))
        val gs = GradeState()
        preview(gs)
        scrubTo(2f)
        stage.untilColor(above)
        val expected = mapOf(
            BlendMode.MULTIPLY to Color.rgb(78, 78, 29), BlendMode.SCREEN to Color.rgb(222, 222, 171), BlendMode.ADD to Color.rgb(255, 255, 200),
            BlendMode.DARKEN to Color.rgb(100, 100, 50), BlendMode.LIGHTEN to Color.rgb(200, 200, 150), BlendMode.DIFFERENCE to Color.rgb(100, 100, 100),
        )
        for ((mode, color) in expected) {
            gs.set(102, ClipGrade(layer = LayerFx(blend = mode)), record = false)
            try { stage.untilColor(color) } catch (e: AssertionError) { throw AssertionError("$mode: ${e.message}", e) }
        }
        // the lowest clip has nothing to blend with: its own colours
        gs.set(100, ClipGrade(layer = LayerFx(blend = BlendMode.MULTIPLY)), record = false)
        scrubTo(0.48f)
        stage.untilColor(below)
    }

    @Test fun aMaskedLayerBlendsOnlyInsideItsMask() {
        stage.open(mapOf(1L to stage.plain(Color.rgb(200, 100, 50)), 2L to stage.plain(Color.rgb(100, 200, 150))), listOf(stage.clip(100, 1, 0.0, 4.0)),
            listOf(stage.clip(102, 2, 1.0, 2.0)))
        val gs = GradeState()
        gs.set(102, ClipGrade(layer = LayerFx(mask = LayerMask(w = 0.5f, h = 0.5f, feather = 0f), blend = BlendMode.MULTIPLY)), record = false)
        preview(gs)
        scrubTo(2f)
        stage.untilColor(Color.rgb(78, 78, 29))
        stage.assertColor("outside the mask", Color.rgb(200, 100, 50), 0.1f, 0.1f)
    }

    // ---------------------------------------------------------------- grades and the look

    private val dark = ClipGrade(listOf(GradeNode(1, gain = Wheel(master = -0.5f))))
    private val bright = ClipGrade(listOf(GradeNode(1, gain = Wheel(master = 0.5f))))
    private fun level(x: Float = 0.5f) = Color.green(stage.at(x, 0.5f))

    @Test fun aGradedClipIsNeverShownUngradedAndFollowsItsGrade() {
        stage.open(mapOf(1L to stage.plain(Color.GRAY)), listOf(stage.clip(100, 1, 0.0, 4.0)))
        val gs = GradeState()
        gs.set(100, dark, record = false)
        preview(gs)
        scrubTo(1f)
        // (from the first frame drawn: the player's or the graded one, not the file's gray)
        stage.until("the graded picture") {
            val c = stage.at(0.5f, 0.5f)
            assertFalse("the ungraded picture was shown", K75LayersStage.near(c, Color.GRAY, 3))
            Color.green(c) < 100 && c != K75LayersStage.BEHIND
        }
        gs.set(100, bright, record = false)
        stage.until("the brighter grade") { level() > 150 }
        gs.set(100, ClipGrade(), record = false)
        stage.untilColor(Color.GRAY)
    }

    /**
     * Another log profile in the film panel is saved without live values: the player alone shows it. When the player is
     * rebuilt later (a finished pre-render), the still kept from the profile before must not go over its picture.
     */
    @Test fun aRebuildNeverBringsBackTheGradeBefore() {
        stage.open(mapOf(1L to stage.plain(Color.GRAY)), listOf(stage.clip(100, 1, 0.0, 4.0)))
        stage.go(1f)
        val gs = GradeState()
        gs.set(100, dark, record = false)
        // the project opens: the preview's own still stands until the player's first frame
        force = true
        preview(gs)
        stage.until("the first grade") { stage.shown("livepreview") && level() in 1..100 }
        force = false; playerShowing = true; surfaceHeld = true
        stage.untilColor(K75LayersStage.BEHIND)
        gs.set(100, bright, record = false)
        stage.frames(5)
        stage.assertColor("the player shows the new grade itself", K75LayersStage.BEHIND)
        // the rebuild, with the grading of the new still held up: the surface's last frame is all there is to show
        val gate = java.util.concurrent.CountDownLatch(1)
        GradeWorker.dispatcher.executor.execute { gate.await() }
        try {
            force = true; playerShowing = false
            repeat(20) {
                stage.frames(1)
                stage.assertColor("frame $it of the rebuild", K75LayersStage.BEHIND)
            }
        } finally { gate.countDown() }
        stage.until("the new grade's still") {
            val c = stage.at(0.5f, 0.5f)
            assertTrue("the grade before was shown", c == K75LayersStage.BEHIND || Color.green(c) > 150)
            c != K75LayersStage.BEHIND
        }
    }

    /** The grade is the same at the rebuild: its kept still stands at once, however long the next grading takes. */
    @Test fun aRebuildWithTheSameGradeShowsTheKeptStillAtOnce() {
        stage.open(mapOf(1L to stage.plain(Color.GRAY)), listOf(stage.clip(100, 1, 0.0, 4.0)))
        stage.go(1f)
        val gs = GradeState()
        gs.set(100, dark, record = false)
        force = true
        preview(gs)
        stage.until("the graded still") { stage.shown("livepreview") && level() in 1..100 }
        force = false; playerShowing = true; surfaceHeld = true
        stage.untilColor(K75LayersStage.BEHIND)
        stage.frames(5)
        val gate = java.util.concurrent.CountDownLatch(1)
        GradeWorker.dispatcher.executor.execute { gate.await() }
        try {
            force = true; playerShowing = false
            repeat(20) {
                // (halfway the surface is lost too: nothing under the still to fall back on)
                if (it == 10) surfaceHeld = false
                stage.frames(1)
                assertTrue("frame $it: ${K75LayersStage.hex(stage.at(0.5f, 0.5f))}", stage.shown("livepreview") && level() in 1..100)
            }
        } finally { gate.countDown() }
    }

    /** The preview's still of a gray file graded dark, [file] and a rebuild (the surface held). */
    private fun gradedGray(file: android.net.Uri) {
        stage.open(mapOf(1L to file), listOf(stage.clip(100, 1, 0.0, 4.0)))
        stage.go(1f)
        val gs = GradeState()
        gs.set(100, dark, record = false)
        force = true; surfaceHeld = true
        preview(gs)
        stage.until("the graded gray") { stage.shown("livepreview") && level() in 1..100 }
    }

    /** [change] with the grading held up: nothing but the surface is seen; then the blue file's graded still, never the gray one's. */
    private fun showsOnlyTheBlueFileAfter(change: () -> Unit) {
        val gate = java.util.concurrent.CountDownLatch(1)
        GradeWorker.dispatcher.executor.execute { gate.await() }
        try {
            change()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            repeat(20) {
                stage.frames(1)
                stage.assertColor("frame $it after the change", K75LayersStage.BEHIND)
            }
        } finally { gate.countDown() }
        stage.until("the new file's still") {
            val c = stage.at(0.5f, 0.5f)
            val blue = Color.blue(c) > Color.red(c) + 30 && Color.blue(c) > Color.green(c) + 30
            assertTrue("the file before was shown: ${K75LayersStage.hex(c)}", c == K75LayersStage.BEHIND || blue)
            blue
        }
    }

    /** The clip's item gets another file: the clip, its times and its grade are what they were. */
    private fun relink(file: android.net.Uri) {
        @Suppress("UNCHECKED_CAST")
        val uris = p.controller.javaClass.getDeclaredField("uris").apply { isAccessible = true }.get(p.controller) as MutableMap<Long, android.net.Uri>
        uris[1L] = file
        p.call { refresh(force = true) }
        assertEquals(file, p.controller.uriOf(1L))
    }

    /** Relinked at rest: the graded still kept from the file before has the same grade and source time. */
    @Test fun aRebuildAfterARelinkNeverShowsTheFileBefore() {
        gradedGray(stage.plain(Color.GRAY))
        force = false; playerShowing = true
        stage.untilColor(K75LayersStage.BEHIND)
        relink(stage.plain(Color.BLUE))
        stage.frames(5)
        showsOnlyTheBlueFileAfter { force = true; playerShowing = false }
    }

    /** Relinked while the preview is up: its ungraded still and the picture drawn last are the old file's too. */
    @Test fun aRelinkUnderThePreviewDropsTheFileBefore() {
        gradedGray(stage.plain(Color.GRAY))
        showsOnlyTheBlueFileAfter { relink(stage.plain(Color.BLUE)) }
    }

    @Test fun aFileReplacedUnderItsAddressIsReadAnew() {
        val file = stage.plain(Color.GRAY)
        gradedGray(file)
        // (only the preview is tried here: the project's own handling of the change is left out; the fixture puts it back)
        se.gendut.klipp.engine.SourceIds.onProjectSource = null
        se.gendut.klipp.engine.SourceIds.accept(p.context, file, "gray")
        showsOnlyTheBlueFileAfter {
            java.io.File(stage.plain(Color.BLUE).path!!).copyTo(java.io.File(file.path!!), overwrite = true)
            se.gendut.klipp.engine.SourceIds.accept(p.context, file, "blue")
        }
    }

    /** An undo rebuilds the paused player: its surface goes to the new grade by itself, without a still in between. */
    @Test fun aNewGradeOfTheSamePlaceIsLeftToTheSurface() {
        stage.open(mapOf(1L to stage.plain(Color.GRAY)), listOf(stage.clip(100, 1, 0.0, 4.0)))
        stage.go(1f)
        val gs = GradeState()
        gs.set(100, dark, record = false)
        playerShowing = true; surfaceHeld = true
        preview(gs)
        rule.waitForIdle()
        gs.set(100, bright, record = false)
        force = true; playerShowing = false; surfaceWaits = true
        repeat(40) {
            stage.frames(1)
            stage.assertColor("frame $it of the rebuild", K75LayersStage.BEHIND)
        }
        assertFalse(p.state.previewCovers)
        // the player can't deliver after all: the still, with the new grade
        surfaceWaits = false
        stage.until("the new grade's still") { stage.at(0.5f, 0.5f).let { it != K75LayersStage.BEHIND && Color.green(it) > 150 } }
        // once in sight it stays until the player has its frame: under it is the grade before
        surfaceWaits = true
        repeat(10) {
            stage.frames(1)
            assertTrue("frame $it: the still stays", stage.shown("livepreview") && level() > 150)
        }
        force = false; playerShowing = true
        stage.untilColor(K75LayersStage.BEHIND)
    }

    @Test fun aDragOverAWaitingSurfaceShowsItsStill() {
        stage.open(mapOf(1L to stage.plain(Color.GRAY)), listOf(stage.clip(100, 1, 0.0, 4.0)))
        stage.go(1f)
        val gs = GradeState()
        force = true; surfaceHeld = true; surfaceWaits = true
        preview(gs)
        stage.frames(5)
        stage.assertColor("the surface", K75LayersStage.BEHIND)
        gs.setLive(100, bright)
        stage.until("the drag's picture") { stage.at(0.5f, 0.5f).let { it != K75LayersStage.BEHIND && Color.green(it) > 150 } }
    }

    @Test fun aDraggedWheelShowsAtOnceAndLeavesNothingBehind() {
        stage.open(mapOf(1L to stage.plain(Color.GRAY)), listOf(stage.clip(100, 1, 0.0, 4.0)))
        stage.go(1f)
        val gs = GradeState()
        preview(gs)
        rule.waitForIdle()
        assertFalse(stage.shown("livepreview"))
        gs.setLive(100, bright)
        stage.until("the drag's picture") { stage.at(0.5f, 0.5f).let { it != K75LayersStage.BEHIND && Color.green(it) > 150 } }
        gs.setLive(100, dark)
        stage.until("the drag's later picture") { stage.shown("livepreview") && level() in 1..100 }
        gs.dropLive()
        stage.untilColor(K75LayersStage.BEHIND)
        assertNull("nothing was saved", gs.grades[100L])
    }

    @Test fun theLookIsOnEveryClipAndNotOnTheKey() {
        stage.open(mapOf(1L to stage.plain(Color.GRAY)), listOf(stage.clip(100, 1, 0.0, 4.0)))
        look = Look(exposure = -1f)
        val gs = GradeState()
        preview(gs)
        scrubTo(1f)
        stage.until("the look's darker picture") { stage.shown("livepreview") && level() in 1..100 }
        look = Look.NONE
        stage.untilColor(Color.GRAY)
        // the node's key, all of the picture without a window or a qualifier: white, whatever the look
        look = Look(exposure = -1f)
        gs.active = true
        gs.set(100, dark, record = false)
        gs.showKey = 100L to 1
        stage.untilColor(Color.WHITE)
        // it belongs to the color page
        gs.active = false
        stage.until("the picture again") { level() in 1..100 }
    }

    // ---------------------------------------------------------------- values being dragged

    @Test fun aClipsLiveValuesShowBeforeTheyAreSaved() {
        redUnder(stage.plain(Color.BLUE))
        stage.go(2f)
        preview()
        rule.waitForIdle()
        p.state.live = ClipProps(102, "clip 102", isAudio = false, x = 960f, y = 540f, scale = 50f)
        stage.untilColor(Color.BLUE, 0.75f, 0.75f)
        stage.assertColor("where it was", Color.RED, 0.25f, 0.25f)
        p.state.live = ClipProps(102, "clip 102", isAudio = false, x = 960f, y = 540f, scale = 50f, opacity = 0f)
        stage.untilColor(Color.RED, 0.75f, 0.75f)
        assertEquals("the clip itself is as it was", 100.0, p.clip(102).scale, 0.0)
        p.state.live = null
        stage.untilColor(K75LayersStage.BEHIND)
    }

    @Test fun aClipBeingChangedIsShownAlsoWhenThePlayheadIsBesideIt() {
        redUnder(stage.plain(Color.BLUE))
        stage.go(0.48f)
        preview()
        p.state.live = ClipProps(102, "clip 102", isAudio = false, x = null, y = null, scale = 50f)
        stage.untilColor(Color.BLUE)
        stage.assertColor("around it", Color.RED, 0.1f, 0.1f)
    }

    @Test fun aSoundsLiveValuesChangeNoPicture() {
        redUnder(stage.plain(Color.BLUE))
        stage.go(2f)
        preview()
        p.state.live = ClipProps(110, "sound", isAudio = true, x = null, y = null)
        stage.frames(20)
        assertFalse(stage.shown("livepreview"))
    }

    // ---------------------------------------------------------------- titles, captions and the matte

    @Test fun aTitleIsDrawnOverThePictureDuringItsOwnTime() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.title(103, "HEJ", 1.0, 2.0)))
        preview()
        scrubTo(2f)
        stage.until("the title") { stage.shown("livepreview") && stage.count(K75LayersStage::white) > 100 }
        stage.assertColor("beside it the picture", Color.RED, 0.02f, 0.95f)
        scrubTo(3.48f)
        stage.untilColor(Color.RED)
        assertEquals(0, stage.count(K75LayersStage::white))
    }

    @Test fun aTitlesLiveColourAndTextShow() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.title(103, "HEJ", 1.0, 2.0)))
        stage.go(2f)
        preview()
        fun green(c: Int) = Color.green(c) > 170 && Color.red(c) < 90 && Color.blue(c) < 90
        fun drag(text: String) = ClipProps(103, "title", isAudio = false, x = null, y = null, title = text, textSize = 240f, textColor = 0x00FF00)
        p.state.live = drag("I")
        stage.until("the green title") { stage.count(::green) > 30 }
        val narrow = stage.count(::green)
        p.state.live = drag("MMM")
        stage.until("the longer text") { stage.count(::green) > narrow * 2 }
        assertEquals("HEJ", p.clip(103).text!!.text)
    }

    @Test fun captionsFollowTheirTrack() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 4.0)), captions = true)
        preview()
        scrubTo(0.48f)
        stage.until("the caption") { stage.shown("livepreview") && stage.count(K75LayersStage::white) > 20 }
        assertEquals("only in the lower half", 0, stage.shot().let { b -> (0 until b.height / 2).sumOf { y -> (0 until b.width).count { x -> K75LayersStage.white(b.getPixel(x, y)) } } })
        scrubTo(1.48f)
        stage.until("no caption between them") { stage.shown("livepreview") && stage.count(K75LayersStage::white) == 0 }
        stage.assertColor("the picture alone", Color.RED, 0.5f, 0.9f)
    }

    @Test fun theSpokenWordIsMarkedInItsColour() {
        fun yellow(c: Int) = Color.red(c) > 140 && Color.green(c) > 140 && Color.blue(c) < 100
        fun open(id: String, name: String) = stage.open(mapOf(1L to stage.plain(Color.BLACK)), listOf(stage.clip(100, 1, 0.0, 4.0)), id = id, captions = true) {
            it.getJSONArray("captionTracks").getJSONObject(0).put("name", name)
        }
        open("plain", "Captions")
        preview()
        scrubTo(0.2f)
        stage.until("the caption") { stage.shown("livepreview") && stage.count(K75LayersStage::white) > 20 }
        assertEquals(0, stage.count(::yellow))
        open("marked", "Captions;klipp:word=#ffff00;n=0;zoom=1")
        scrubTo(0.2f)
        stage.until("the marked word") { stage.count(::yellow) > 5 }
        assertTrue("the other words keep the style's colour", stage.count(K75LayersStage::white) > 5)
    }

    @Test fun theMatteLiesOverThePictureAndUnderTheTitle() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 4.0)), listOf(stage.title(103, "HEJ", 1.0, 2.0)))
        // 3.2:1 in 16:9 keeps 0.556 of the height; it opens from 3 s on
        ProjectMatte.value = Matte(3.2f, Matte.OPEN, at = 3.0, dur = 0.5)
        preview()
        scrubTo(0.48f)
        stage.untilColor(Color.RED)
        stage.assertColor("the upper bar", Color.BLACK, 0.5f, 0.1f)
        stage.assertColor("the lower bar", Color.BLACK, 0.5f, 0.9f)
        scrubTo(2f)
        stage.until("the title") { stage.count(K75LayersStage::white) > 100 }
        scrubTo(3.6f)
        stage.untilColor(Color.RED, 0.5f, 0.1f)
    }

    // ---------------------------------------------------------------- the player's own scrubbing, and the landing

    @Test fun thePlayersOwnScrubKeepsThePreviewOffItAndTellsTheStillsTimes() {
        redUnder(stage.plain(Color.BLUE))
        val gs = GradeState()
        p.state.playerScrub = true
        preview(gs)
        scrubTo(2f)
        stage.until("the clips' source times") { gs.stillTimes.isNotEmpty() }
        assertEquals(mapOf(100L to 3.0, 102L to 2.0), gs.stillTimes)
        stage.assertColor("the player", K75LayersStage.BEHIND)
        assertFalse(p.state.previewCovers)
        gs.active = false
        stage.until("none outside the color page") { gs.stillTimes.isEmpty() }
    }

    @Test fun theLastPictureStandsWhileTheSeekLands() {
        redUnder(stage.plain(Color.BLUE))
        preview()
        scrubTo(2f)
        stage.untilColor(Color.BLUE)
        p.state.landing = 2.0
        stage.frames(3)
        assertTrue(stage.shown("livepreview"))
        assertTrue(p.state.previewCovers)
        assertEquals(2f, p.state.pictureAt)
        // the player has landed: its picture, and the titles by the playhead again
        p.state.landing = null
        p.state.scrubbing = false
        stage.untilColor(K75LayersStage.BEHIND)
        assertNull(p.state.pictureAt)
        assertFalse(p.state.previewCovers)
    }

    @Test fun aHeldStillStaysWithoutTheFinger() {
        redUnder(stage.plain(Color.BLUE))
        stage.go(2f)
        p.state.holdStill = true
        preview()
        stage.untilColor(Color.BLUE)
        p.state.holdStill = false
        stage.untilColor(K75LayersStage.BEHIND)
    }
}
