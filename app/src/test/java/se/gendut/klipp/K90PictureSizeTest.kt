package se.gendut.klipp

import android.net.Uri
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.PictureSizes
import se.gendut.klipp.engine.SourceIds
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever as Mmr
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import se.gendut.klipp.engine.ProjectFit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class K90PictureSizeTest {
    @get:Rule val fx = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk

    @Before fun setUp() {
        desk = K75ControllerDesk(fx)
    }
    @After fun tearDown() = desk.close()

    private fun meta(w: String?, h: String?, rot: Int? = 0) {
        val src = DataSource.toDataSource(fx.context, desk.uri("beach.mp4"))
        listOf(Mmr.METADATA_KEY_VIDEO_WIDTH to w, Mmr.METADATA_KEY_VIDEO_HEIGHT to h,
            Mmr.METADATA_KEY_VIDEO_ROTATION to rot?.toString())
            .forEach { (k, v) -> if (v != null) ShadowMediaMetadataRetriever.addMetadata(src, k, v) }
    }
    private fun png(w: Int, h: Int) = desk.file("forest.mp4").outputStream().use {
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
    }
    private fun size(id: Long) = fx.call { clipPictureSize(id) }
    private fun clips() = (fx.seq.video + fx.seq.audio).flatMap { it.clips }
    private fun filling(block: () -> Unit) {
        val old = ProjectFit.fill
        ProjectFit.fill = true
        try { block() } finally { ProjectFit.fill = old }
    }
    private fun rotated(rot: Int, expected: Pair<Int, Int>) {
        desk.openFilm(); meta("1920", "1080", rot)
        assertEquals(expected, size(100))
    }

    @Test fun rotation90SwapsSides() = rotated(90, 1080 to 1920)
    @Test fun rotation270SwapsSides() = rotated(270, 1080 to 1920)
    @Test fun rotation180KeepsSides() = rotated(180, 1920 to 1080)

    @Test
    fun stillAndLargestPicture() {
        desk.openFilm(); meta("1920", "1080", 90); png(800, 600)
        assertEquals(800 to 600, size(101))
        assertEquals(1080 to 1920, fx.call { largestSource() })
        assertNull(size(110))
        assertNull(size(999))
    }

    private fun unknown(w: String?, h: String?) {
        desk.openFilm(); meta(w, h)
        assertNull(size(100))
    }
    @Test fun missingDimension() = unknown("1920", null)
    @Test fun brokenDimension() = unknown("abc", "1080")
    @Test fun zeroDimension() = unknown("0", "1080")

    @Test
    fun appendScalesOnlyNewVideoInOneStep() = filling {
        desk.openFilm(); meta("1920", "1080", 90); png(800, 600)
        val old = clips().associate { it.id to it.scale }
        fx.oneStep { appendToTimeline(listOf(2, 1)) }
        assertTrue(fx.engine.calls("klipp.beginGroup").any { it.optBoolean("withLast") })
        assertEquals(Str.t(R.string.projectcontroller_undo_add_to_timeline), fx.engine.labels.single())
        val all = clips().associateBy { it.id }
        old.forEach { (id, scale) -> assertEquals(scale, all.getValue(id).scale, 1e-6) }
        val video = fx.seq.video.flatMap { it.clips }.filter { it.id !in old }
        assertEquals(2, video.size)
        assertEquals(133.333, video.single { it.item == 2L }.scale, 0.01)
        assertEquals(316.049, video.single { it.item == 1L }.scale, 0.01)
        val audio = fx.seq.audio.flatMap { it.clips }.filter { it.id !in old }
        assertTrue(audio.isNotEmpty())
        audio.forEach { assertEquals(100.0, it.scale, 1e-6) }
    }

    private fun unscaled(w: String, h: String) = filling {
        desk.openFilm(); meta(w, h)
        val old = clips().map { it.id }.toSet()
        fx.oneStep { appendToTimeline(listOf(1)) }
        val new = fx.seq.video.flatMap { it.clips }.single { it.id !in old }
        assertEquals(100.0, new.scale, 1e-6)
    }
    @Test fun sameAspectIsNotScaled() = unscaled("1920", "1080")
    @Test fun unreadableSizeStillAppends() = unscaled("abc", "1080")

    private fun accept(u: Uri, hash: String) = SourceIds.accept(fx.context, u, hash)

    @Test fun newSizeUnderSameUri() {
        val u = desk.uri("beach.mp4")
        var size = 1920 to 1080
        val sizes = PictureSizes { size }
        accept(u, "beach-a")
        assertEquals(size, sizes.of(u))
        val old = SourceIds.gen(u)
        size = 1080 to 1920
        accept(u, "beach-b")
        assertNotEquals(old, SourceIds.gen(u))
        assertEquals(size, sizes.of(u))
    }

    @Test fun changeDuringLoad() {
        val u = desk.uri("forest.mp4")
        accept(u, "forest-a")
        var reads = 0
        val sizes = PictureSizes {
            if (++reads == 1) { accept(it, "forest-b"); 1920 to 1080 }
            else 1080 to 1920
        }
        assertEquals(1080 to 1920, sizes.of(u))
        assertEquals(1080 to 1920, sizes.of(u))
        assertEquals(2, reads)
    }

    @Test fun changingTheFirstFileWhileReadingTheSecondInvalidatesOnlyTheFirst() {
        val a = desk.uri("first")
        val b = desk.uri("second")
        accept(a, "old")
        val sizes = PictureSizes {
            if (it == b) accept(a, "new")
            1920 to 1080
        }
        val batch = sizes.ofAll(listOf(a, b, a))
        assertEquals(2, batch.size)
        assertNull(batch[a.toString()])
        assertEquals(1920 to 1080, batch[b.toString()])
    }

    @Test fun aFileChangingOnEveryReadIsNotCached() {
        val u = desk.uri("moving")
        accept(u, "old")
        var changes = 0
        var changing = true
        val sizes = PictureSizes {
            if (changing) { accept(it, "new-${++changes}"); 360 to 640 } else 640 to 360
        }
        assertNull(sizes.of(u))
        assertTrue(changes in 1..3)
        changing = false
        assertEquals(640 to 360, sizes.of(u))
    }

    private fun add(key: String, track: String): Long {
        val old = clips().map { it.id }
        val reply = fx.engine.execute("timeline.place", JSONObject().put("item", 1).put(key, track)
            .put("time", se.gendut.klipp.engine.secToTicks(5.0)).toString())
        assertTrue(reply, JSONObject(reply).getBoolean("ok"))
        fx.call { refresh() }
        return clips().single { it.id !in old }.id
    }
    private fun scale(id: Long) = clips().firstOrNull { it.id == id }?.scale
    @Test fun outsideVideoFillsAndUndoes() = filling {
        desk.openFilm(); meta("1080", "1920")
        val id = add("track", "V1")
        assertEquals(316.049, scale(id)!!, 0.01)
        fx.run { undo() }
        assertNull(scale(id))
        fx.run { redo() }
        assertEquals(316.049, scale(id)!!, 0.01)
    }
    @Test fun audioAloneIsNotScaled() = filling {
        desk.openFilm(); meta("1080", "1920")
        val audio = add("audioTrack", "A1")
        val video = add("track", "V1")
        assertEquals(316.049, scale(video)!!, 0.01)
        assertEquals(100.0, scale(audio)!!, 0.01)
    }
    @Test fun pastedManualScaleIsKept() = filling {
        desk.openFilm { K75ControllerDesk.clips(it, "video", 0).getJSONObject(0).put("scale", 150.0) }
        meta("1080", "1920")
        val pasted = HashMap<Long, Long>()
        fx.controller.onPasted = { pasted += it }
        fx.run { copyClips(listOf(100)) }
        fx.run { pasteClips(5.0, false) }
        assertEquals(150.0, scale(pasted.entries.single { it.value == 100L }.key)!!, 0.01)
    }
    @Test fun missingRotationIsUpright() {
        desk.openFilm(); meta("1920", "1080", null)
        assertEquals(1920 to 1080, size(100))
    }
    @Test fun zeroHeightHasNoSize() {
        desk.openFilm(); meta("1920", "0")
        assertNull(size(100))
    }
}
