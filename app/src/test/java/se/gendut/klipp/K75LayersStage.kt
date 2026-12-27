package se.gendut.klipp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.Stills
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Android's frame grabber for the files [K75LayersStage.film] makes: every frame is one colour that tells which file it is
 * from (red) and which 25 fps frame it is (green), so a test reads from the screen what was asked for. Any other file
 * can't be opened, as a damaged one.
 */
@Implements(MediaMetadataRetriever::class)
class K75LayersFrameGrabber {
    private var file = 0

    @Implementation fun setDataSource(context: Context, uri: Uri) {
        val text = File(requireNotNull(uri.path)).readText()
        require(text.startsWith(FILM)) { "not a film: $uri" }
        file = text.removePrefix(FILM).toInt()
    }

    @Implementation fun getScaledFrameAtTime(timeUs: Long, option: Int, width: Int, height: Int): Bitmap = frame(timeUs)
    @Implementation fun getFrameAtTime(timeUs: Long, option: Int): Bitmap = frame(timeUs)
    @Implementation fun extractMetadata(key: Int): String? = null
    @Implementation fun release() { file = 0 }

    private fun frame(timeUs: Long): Bitmap = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
        .apply { eraseColor(colorOf(file, Math.round(timeUs / 40_000.0).toInt())) }

    companion object {
        const val FILM = "k75film:"
        fun colorOf(file: Int, frame: Int) = Color.rgb(file * 60, frame, 0)
    }
}

/**
 * [Stills.thumbnail] for the real PNG and JPEG files [K75LayersStage.picture] writes: Robolectric's ImageDecoder can't open
 * a file, its BitmapFactory can. The rest of [Stills] and everything above it ([Frames], its worker and its cache) is the
 * app's own. As there, the picture is at most `size` on its long side, and a damaged file gives null. EXIF turns aren't
 * read (the stage writes none). Used through @Config(shadows = [K75LayersStills::class]), with native graphics.
 */
@Implements(value = Stills::class, isInAndroidSdk = false)
class K75LayersStills {
    @Implementation fun thumbnail(context: Context, uri: Uri, size: Int): Bitmap? {
        val path = uri.path
        check(uri.scheme == "file" && path != null && !path.endsWith(".tif") && !path.endsWith(".tiff")) { "K75LayersStills can't read $uri" }
        val b = BitmapFactory.decodeFile(path) ?: return null
        val long = maxOf(b.width, b.height)
        if (long <= size) return b
        val k = size.toDouble() / long
        return Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true)
    }
}

/**
 * A project opened through the real controller with files made here, and a small monitor to show it on: 320×180 px for the
 * 1280×720 frame. What lies behind the layers ([BEHIND]) stands for the main player's picture.
 */
internal class K75LayersStage(private val rule: ComposeContentTestRule, private val p: ProjectCoverageFixture) {
    private val dir: File get() = File(p.context.filesDir, "k75-layers").apply { mkdirs() }

    /** A picture file; [paint] gives the colour of each pixel. A .jpg has no transparency, a .png keeps it. */
    fun picture(w: Int = 64, h: Int = 36, type: String = "png", paint: (x: Int, y: Int) -> Int): Uri {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) for (x in 0 until w) b.setPixel(x, y, paint(x, y))
        val f = File(dir, "${UUID.randomUUID()}.$type")
        f.outputStream().use { check(b.compress(if (type == "png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 100, it)) }
        return Uri.fromFile(f)
    }

    fun plain(color: Int, type: String = "png"): Uri = picture(type = type) { _, _ -> color }

    /** A film only [K75LayersFrameGrabber] can read, number [file] (1–4). */
    fun film(file: Int): Uri = Uri.fromFile(File(dir, "${UUID.randomUUID()}.mp4").apply { writeText(K75LayersFrameGrabber.FILM + file) })

    /** A file named as a picture that holds none. */
    fun damaged(type: String = "jpg"): Uri = Uri.fromFile(File(dir, "${UUID.randomUUID()}.$type").apply { writeText("no picture") })

    fun clip(id: Long, item: Long, start: Double, seconds: Double, vararg values: Pair<String, Any>): JSONObject =
        JSONObject().put("id", id).put("item", item).put("name", "clip $id").put("start", start).put("duration", seconds)
            .put("sourceIn", 1.0).put("speed", 1.0).also { for ((k, v) in values) it.put(k, v) }

    fun title(id: Long, text: String, start: Double, seconds: Double, vararg values: Pair<String, Any>): JSONObject =
        clip(id, 0, start, seconds, *values).put("sourceIn", 0.0)
            .put("text", JSONObject().put("text", text).put("size", 240.0).put("x", 640.0).put("y", 420.0))

    /** Opens a project of [files] (item → file) with these clips on V1 and V2, silent; [change] may alter its sequence. */
    fun open(
        files: Map<Long, Uri>, v1: List<JSONObject>, v2: List<JSONObject> = emptyList(), id: String = "layers",
        captions: Boolean = false, change: (JSONObject) -> Unit = {},
    ) {
        p.engine.answer("media.relink") { JSONObject() }
        val links = JSONArray()
        for ((item, uri) in files) links.put(JSONObject().put("item", item).put("uri", uri.toString()))
        p.write(id, id, links) { o ->
            o.put("media", JSONArray(files.map { (item, uri) ->
                JSONObject().put("id", item).put("name", uri.lastPathSegment).put("duration", 10.0).put("hasVideo", true).put("hasAudio", false)
                    .put("width", 1280).put("height", 720).put("fps", 25.0).put("kind", if (uri.toString().endsWith("mp4")) "movie" else "still")
                    .put("path", JSONObject.NULL)
            }))
            val q = o.getJSONObject("sequence")
            q.getJSONArray("video").getJSONObject(0).put("clips", JSONArray(v1))
            q.getJSONArray("video").getJSONObject(1).put("clips", JSONArray(v2))
            for (i in 0 until q.getJSONArray("audio").length()) q.getJSONArray("audio").getJSONObject(i).put("clips", JSONArray())
            if (!captions) q.put("captions", JSONArray())
            change(q)
        }
        p.run { openProject(id) }
        check(p.controller.currentId == id && p.controller.snapshot.sequence != null) { "the project didn't open: ${p.messages}" }
        for (item in files.keys) check(p.controller.uriOf(item) == files[item]) { "file $item isn't linked: ${p.messages}" }
    }

    /** The playhead at [t], the picture with it (nothing of an earlier place is still shown). */
    fun go(t: Float) { p.state.playhead = t; p.state.pictureAt = null }

    fun show(behind: Int = BEHIND, content: @Composable () -> Unit) {
        rule.setContent {
            Box(Modifier.size(320.dp, 180.dp).background(androidx.compose.ui.graphics.Color(behind)).testTag(TAG)) { content() }
        }
    }

    /** Inside [until]: the last picture taken, good until some state has changed. Null: the next one is taken anew. */
    private var kept: Bitmap? = null
    private var waiting = false

    fun shot(): Bitmap {
        kept?.let { return it }
        return rule.onNodeWithTag(TAG).captureToImage().asAndroidBitmap().also { if (waiting) kept = it }
    }

    /** The colour at [x], [y] of the monitor (0..1). */
    fun at(x: Float, y: Float): Int = shot().let { it.getPixel((it.width * x).toInt(), (it.height * y).toInt()) }

    /** How many of the monitor's pixels are as [which] says. */
    fun count(which: (Int) -> Boolean): Int = shot().let { b ->
        IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }.count(which)
    }

    fun shown(tag: String): Boolean = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /**
     * Display frames go by, and what background threads have handed over is taken in, until [ok]; given up after
     * [WAIT_S] s (and [MIN_FRAMES] frames, should the machine be slow). Taking the monitor's picture is the slow part: it is
     * taken again only when some state has changed, every [RETAKE]th frame, and before giving up.
     */
    fun until(what: String, ok: () -> Boolean) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_S)
        val changed = AtomicBoolean()
        val observer = Snapshot.registerApplyObserver { _, _ -> changed.set(true) }
        waiting = true
        kept = null
        try {
            var n = 0
            while (!ok()) {
                val last = n >= MIN_FRAMES && System.nanoTime() > limit
                frames(1)
                n++
                if (changed.getAndSet(false) || last || n % RETAKE == 0) kept = null
                if (last) {
                    if (ok()) return
                    throw AssertionError("never: $what")
                }
                Thread.yield()
            }
        } finally {
            waiting = false
            kept = null
            observer.dispose()
        }
    }

    fun frames(n: Int) = repeat(n) {
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
    }

    /** Waits for [color] at [x], [y], and says what was there instead. */
    fun untilColor(color: Int, x: Float = 0.5f, y: Float = 0.5f, tol: Int = 6) {
        var last = 0
        try {
            until("") { at(x, y).also { last = it }.let { near(it, color, tol) } }
        } catch (e: AssertionError) {
            throw AssertionError("at $x, $y: ${hex(last)}, not ${hex(color)}", e)
        }
    }

    fun assertColor(what: String, color: Int, x: Float = 0.5f, y: Float = 0.5f, tol: Int = 6) {
        val c = at(x, y)
        assertTrue("$what at $x, $y: ${hex(c)}, not ${hex(color)}", near(c, color, tol))
    }

    companion object {
        const val TAG = "k75stage"
        const val BEHIND = 0xFFFF00FF.toInt()
        private const val WAIT_S = 2L
        private const val MIN_FRAMES = 20
        private const val RETAKE = 10
        fun near(a: Int, b: Int, tol: Int = 6) =
            abs(Color.red(a) - Color.red(b)) <= tol && abs(Color.green(a) - Color.green(b)) <= tol && abs(Color.blue(a) - Color.blue(b)) <= tol
        fun white(c: Int) = Color.red(c) > 170 && Color.green(c) > 170 && Color.blue(c) > 170
        fun hex(c: Int) = "#%08x".format(c)
    }
}
