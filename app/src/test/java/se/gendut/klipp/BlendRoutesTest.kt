package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.*

/** F0928: Normal and Difference pressed again and again change neither the players nor the surface. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BlendRoutesTest {
    private val difference = ClipGrade(layer = LayerFx(blend = BlendMode.DIFFERENCE))
    private val blended = mapOf(PHOTO to difference)
    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///media/$it.mp4") }

    @Before fun sizes() { for (i in 1L..2L) CoverSizes.putForTest(uriOf(i)!!, StackCover.Picture(1280, 720)) }
    @After fun forget() { for (i in 1L..2L) CoverSizes.putForTest(uriOf(i)!!, null) }

    private fun track(id: Long, clip: Long, item: Long) = JSONObject()
        .put("id", id).put("name", "V$id").put("enabled", true).put("locked", false).put("muted", false).put("solo", false)
        .put("pan", 0.0).put("volumeDb", 0.0).put("transitions", JSONArray())
        .put("clips", JSONArray(listOf(JSONObject().put("id", clip).put("item", item).put("start", 0.0).put("duration", 4.0)
            .put("sourceIn", 1.0).put("speed", 1.0).put("name", "c$clip").put("opacity", 100.0).put("rotation", 0.0)
            .put("scale", 100.0).put("x", 640.0).put("y", 360.0).put("enabled", true))))

    /** A street with [uppers] full pictures over it, the photo at the top. */
    private fun snap(uppers: Int = 1): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        val media = JSONArray()
        for (id in 1L..2L) media.put(JSONObject().put("id", id).put("name", "m$id.mp4").put("path", "/media/$id.mp4").put("duration", 10.0)
            .put("fps", 25.0).put("hasAudio", false).put("hasVideo", true).put("width", 1280).put("height", 720).put("codec", "H.264"))
        o.put("media", media)
        o.getJSONObject("sequence").put("width", 1280).put("height", 720).put("duration", 4.0).put("captions", JSONArray()).put("audio", JSONArray())
            .put("video", JSONArray(listOf(track(1, 100, 1)) + (1..uppers).map { track(1L + it, if (it == uppers) PHOTO else 200L + it, 2) }))
        return Snapshot.parse(o)
    }

    private fun plans(grades: Map<Long, ClipGrade>, apart: Set<Long>, live: Set<Long> = emptySet(), s: Snapshot = snap(),
                      stacksLive: Boolean = true, ready: Boolean = false) =
        PlaybackPlans.routed(s, uriOf, uriOf, grades, apart, live, { ready }, stacksLive)

    @Test fun normalAndDifferencePlayTheSameLayers() {
        val normal = plans(emptyMap(), setOf(PHOTO)).play!!
        val diff = plans(blended, setOf(PHOTO)).play!!
        assertEquals(2, diff.layers.size)
        assertEquals(StackCover.shape(diff), StackCover.shape(normal))
        assertEquals(diff, normal)
        // a clip that never had a blend mode is still played by the main player alone
        assertEquals(1, plans(emptyMap(), emptySet()).play!!.layers.size)
    }

    /** One mode is pre-rendered, the other not: while they are tried out both play live. */
    @Test fun aReadyRenderWaitsUntilTheChoiceHasRested() {
        val live = plans(emptyMap(), setOf(PHOTO), setOf(PHOTO), ready = true)
        assertEquals(plans(blended, setOf(PHOTO)).play, live.play)
        assertEquals("", live.usedFiles)
        val rested = plans(emptyMap(), setOf(PHOTO), ready = true).play!!
        assertTrue(RenderCache.isChunk(rested.layers.single().segs.first().src.item))
        // going between the two is covered: the layer would be gone before the render's first frame
        assertTrue(PictureSwitch.needed(live.play, rested, 1.0, false))
        assertTrue(PictureSwitch.needed(rested, live.play, 1.0, false))
        assertFalse(PictureSwitch.needed(rested, rested, 1.0, false))
    }

    /** Where layers can't play live they wait for their render as before. */
    @Test fun aStackThePhoneCannotPlayLiveIsLeftAsItWas() {
        val s = snap(RenderCache.liveUpperLayers + 1)
        for (p in listOf(plans(emptyMap(), setOf(PHOTO), setOf(PHOTO), s, ready = true),
            plans(emptyMap(), setOf(PHOTO), setOf(PHOTO), stacksLive = false, ready = true))) {
            assertEquals(emptySet<Long>(), p.apart)
            assertTrue(p.usedFiles.isNotEmpty())
        }
    }

    @Test fun aClipStaysApartAndLiveWhileItIsTriedOut() {
        val r = BlendRoutes()
        val clips = setOf(1L, PHOTO)
        r.update(emptyMap(), clips, 0, false)
        assertEquals(emptySet<Long>(), r.apart)
        r.update(blended, clips, 100, true)
        assertEquals(setOf(PHOTO), r.apart)
        assertEquals(setOf(PHOTO), r.live)
        r.update(emptyMap(), clips, 400, true)
        assertEquals(setOf(PHOTO), r.apart)
        // never swapped while playing, however long ago
        r.update(emptyMap(), clips, 60_000, true)
        assertEquals(setOf(PHOTO), r.live)
        r.update(emptyMap(), clips, 60_100, false)
        assertEquals(emptySet<Long>(), r.live)
        assertEquals(setOf(PHOTO), r.apart)
        r.update(emptyMap(), setOf(1L), 60_200, false)
        assertEquals(emptySet<Long>(), r.apart)
    }

    @Test fun aProjectOpenedWithABlendModeUsesItsRenders() {
        val r = BlendRoutes()
        r.update(blended, setOf(PHOTO), 0, false)
        assertEquals(setOf(PHOTO), r.apart)
        assertEquals(emptySet<Long>(), r.live)
    }

    @Test fun onlyTheBlendModeIsNoNewFrame() {
        assertTrue(BlendRoutes.samePicture(emptyMap(), blended))
        assertTrue(BlendRoutes.samePicture(blended, mapOf(PHOTO to ClipGrade(layer = LayerFx()))))
        assertFalse(BlendRoutes.samePicture(null, emptyMap()))
        assertFalse(BlendRoutes.samePicture(blended, mapOf(PHOTO to difference.copy(layer = LayerFx(mask = LayerMask())))))
        assertFalse(BlendRoutes.samePicture(blended, mapOf(PHOTO to ClipGrade(listOf(GradeNode(1, sat = 0.2f))))))
        // the main player's rebuild key: the same for every mode, another with a mask
        fun key(g: Map<Long, ClipGrade>) = LiveGrades.structureKey(BlendRoutes.withoutBlends(g))
        assertEquals(key(emptyMap()), key(blended))
        assertNotEquals(key(emptyMap()), key(mapOf(PHOTO to ClipGrade(layer = LayerFx(mask = LayerMask())))))
    }

    @Test fun theSurfaceStaysAndNothingIsCovered() {
        assertTrue(blendTexture(emptyMap(), setOf(PHOTO)))
        assertTrue(blendTexture(blended, emptySet()))
        assertFalse(blendTexture(emptyMap(), emptySet()))
        assertFalse(PictureSwitch.routeChanged(null, difference.layer, apart = true))
        assertFalse(PictureSwitch.routeChanged(difference.layer, null, apart = true))
        assertTrue(PictureSwitch.routeChanged(null, LayerFx(mask = LayerMask()), apart = true))
    }

    /** The first press on a photo made ready: the plan, the surface and the players' key are those of Normal. */
    @Test fun theFirstBlendModeOfAPreparedPhotoMovesNothing() {
        val clips = setOf(100L, PHOTO)
        val r = BlendRoutes()
        r.update(emptyMap(), clips, 0, false)
        val alone = plans(emptyMap(), r.apart).play!!
        r.prepare(PHOTO, 100)
        r.update(emptyMap(), clips, 100, false)
        assertEquals(setOf(PHOTO), r.live)
        val ready = plans(emptyMap(), r.apart, r.live)
        // (this change is the covered one)
        assertTrue(PictureSwitch.needed(alone, ready.play, 1.0, true))
        r.update(blended, clips, 5000, false)
        val pressed = plans(blended, r.apart, r.live)
        assertEquals(ready.play, pressed.play)
        assertEquals(ready.usedFiles, pressed.usedFiles)
        assertEquals(blendTexture(emptyMap(), ready.apart), blendTexture(blended, pressed.apart))
        // (as the monitor asks: each clip by its own grade before and after – the street under the photo has none)
        val before = emptyMap<Long, ClipGrade>()
        assertFalse(PictureSwitch.needed(ready.play, pressed.play, 1.0, false) { id ->
            PictureSwitch.routeChanged(before[id]?.layer, blended[id]?.layer, apart = id in ready.apart && id in pressed.apart)
        })
    }

    /** The blend modes left open: the background work goes on, but no ready render takes the prepared layer away. */
    @Test fun aPreparedPhotoStaysLiveUntilItsFirstBlendMode() {
        val clips = setOf(100L, PHOTO)
        val r = BlendRoutes()
        r.update(emptyMap(), clips, 0, false)
        r.prepare(PHOTO, 100)
        r.update(emptyMap(), clips, 100, false)
        assertTrue(r.trying)
        val ready = plans(emptyMap(), r.apart, r.live, ready = true)
        r.update(emptyMap(), clips, 60_000, false)
        assertFalse(r.trying)
        assertEquals(setOf(PHOTO), r.live)
        val rested = plans(emptyMap(), r.apart, r.live, ready = true)
        assertEquals("", rested.usedFiles)
        assertEquals(ready.play, rested.play)
        // with a blend mode the choice rests as any other, and its render is taken in
        r.update(blended, clips, 60_100, false)
        assertTrue(r.trying)
        assertEquals(setOf(PHOTO), r.live)
        r.update(blended, clips, 63_000, false)
        assertEquals(emptySet<Long>(), r.live)
    }

    /** F0928: the panel open 3.2 s before the first press – the proxies had begun again after 2.5 s, beside the press. */
    @Test fun theBackgroundWorkWaitsForTheFirstPressOfAPreparedPhoto() {
        val clips = setOf(100L, PHOTO)
        val r = BlendRoutes()
        r.update(emptyMap(), clips, 0, false)
        assertEquals(null, r.restsIn(0))
        r.prepare(PHOTO, 100)
        r.update(emptyMap(), clips, 100, false)
        r.update(emptyMap(), clips, 3300, false)
        assertTrue(r.trying)
        assertEquals(BlendRoutes.READY_MS - 3200, r.restsIn(3300))
        // pressed: from then on it rests as any other choice
        r.update(blended, clips, 3400, false)
        assertEquals(BlendRoutes.REST_MS, r.restsIn(3400))
        r.update(blended, clips, 3400 + BlendRoutes.REST_MS, false)
        assertFalse(r.trying)
        // never pressed: the panel left open doesn't keep the proxies waiting for good
        val open = BlendRoutes()
        open.update(emptyMap(), clips, 0, false)
        open.prepare(PHOTO, 100)
        open.update(emptyMap(), clips, 99 + BlendRoutes.READY_MS, false)
        assertTrue(open.trying)
        open.update(emptyMap(), clips, 100 + BlendRoutes.READY_MS, false)
        assertFalse(open.trying)
        assertEquals(null, open.restsIn(100 + BlendRoutes.READY_MS))
        // closed again: the short rest at once
        open.prepare(PHOTO, 50_000)
        open.update(emptyMap(), clips, 50_000, false)
        open.release()
        assertEquals(BlendRoutes.REST_MS, open.restsIn(50_000))
        open.update(emptyMap(), clips, 50_000 + BlendRoutes.REST_MS, false)
        assertFalse(open.trying)
    }

    @Test fun aPreparedPhotoGoesBackUnlessItGotABlendMode() {
        val clips = setOf(100L, PHOTO)
        val r = BlendRoutes()
        r.update(emptyMap(), clips, 0, false)
        assertFalse(r.release())
        r.prepare(PHOTO, 100)
        r.update(emptyMap(), clips, 100, false)
        assertEquals(setOf(PHOTO), r.apart)
        assertTrue(r.release())
        r.update(emptyMap(), clips, 5000, false)
        assertEquals(emptySet<Long>(), r.apart)
        assertEquals(emptySet<Long>(), r.live)
        r.prepare(PHOTO, 6000)
        r.update(blended, clips, 6000, false)
        r.release()
        r.update(emptyMap(), clips, 9000, false)
        assertEquals(setOf(PHOTO), r.apart)
        // a deleted clip is not kept
        r.prepare(100L, 9000)
        r.update(emptyMap(), setOf(PHOTO), 9000, false)
        assertFalse(r.release())
    }

    /** Only a photo, over a picture, with no other layer: never a second video decoder. */
    @Test fun onlyAPhotoOverOneVideoIsPrepared() {
        fun ok(s: Snapshot = snap(), id: Long = PHOTO, stacksLive: Boolean = true, still: (Long) -> Boolean = { it == 2L }) =
            BlendRoutes.preparable(id, plans(emptyMap(), emptySet(), s = s, stacksLive = stacksLive).play,
                plans(emptyMap(), setOf(id), s = s, stacksLive = stacksLive).play, still)
        assertTrue(ok())
        assertFalse(ok(still = { false }))
        // the bottom clip, a stack shown only from its render, a clip there isn't
        assertFalse(ok(id = 100L, still = { true }))
        assertFalse(ok(stacksLive = false))
        assertFalse(ok(id = 999L))
        // a layer over the street under the photo would come alive with it
        val now = plans(emptyMap(), emptySet()).play!!
        val next = plans(emptyMap(), setOf(PHOTO)).play!!
        val other = Layer("V9", next.layers.last().segs)
        assertFalse(BlendRoutes.preparable(PHOTO, now, next.copy(layers = listOf(next.layers.first(), other, next.layers.last()))) { it == 2L })
        // nothing under it: the main player would have nothing to play
        assertFalse(BlendRoutes.preparable(PHOTO, now, next.copy(layers = listOf(next.layers.first(), Layer("V1", emptyList())))) { it == 2L })
        assertFalse(BlendRoutes.preparable(PHOTO, null, next) { true })
    }

    private companion object { const val PHOTO = 101L }
}
