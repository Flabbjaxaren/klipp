package se.gendut.klipp

import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.graphics.ImageBitmap
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class K90PictureCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun field(name: String): Any =
        PictureOverlays::class.java.getDeclaredField(name).apply { isAccessible = true }.get(PictureOverlays)!!
    @Suppress("UNCHECKED_CAST")
    private fun cache() = field("cache") as MutableMap<String, Any>
    private fun loading() = field("loading") as MutableSet<*>
    private fun worker() = field("worker") as ExecutorService

    private fun drain() {
        worker().submit(Runnable {}).get(5, SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Before @After fun reset() {
        drain()
        cache().clear()
        loading().clear()
        // Saknas före ändringen.
        if (PictureOverlays::class.java.declaredFields.any { it.name == "failed" })
            (field("failed") as MutableMap<*, *>).clear()
    }

    private fun get(f: File) = PictureOverlays.get(RuntimeEnvironment.getApplication(), f, 64, 36)

    /** One draw; true if it queued a new attempt. */
    private fun draw(f: File): Boolean {
        val gate = CountDownLatch(1)
        worker().execute { gate.await(5, SECONDS) }
        val queued = try {
            get(f)
            loading().isNotEmpty()
        } finally { gate.countDown() }
        drain()
        return queued
    }

    private fun broken(name: String) = tmp.newFile(name).apply { writeText("not a png") }
    private fun repair(f: File) {
        val b = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        f.outputStream().use { assertTrue(b.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        b.recycle()
    }
    private fun later() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5001))

    @Test fun fiftyDrawsTryABrokenOrMissingFileOnce() {
        for (f in listOf(broken("bad.png"), File(tmp.root, "missing.png"))) {
            val before = PictureOverlays.revision
            assertEquals(1, (1..50).count { draw(f) })
            assertEquals(before + 1, PictureOverlays.revision)
        }
    }

    @Test fun otherPicturesLoadAndARepairedOneReturnsOnALaterDraw() {
        val bad = broken("bad.png")
        val good = tmp.newFile("good.png").also(::repair)
        draw(bad)
        draw(good)
        assertNotNull(get(good))
        val before = PictureOverlays.revision

        later()
        assertTrue(loading().isEmpty()) // no timer retry
        assertTrue(draw(bad))
        assertEquals(before, PictureOverlays.revision) // repeated miss is quiet

        repair(bad)
        assertFalse(draw(bad))
        later()
        assertEquals(before, PictureOverlays.revision)
        assertTrue(draw(bad))
        assertNotNull(get(bad))
        assertEquals(before + 1, PictureOverlays.revision)
    }

    @Test fun failedKeysAreBounded() {
        repeat(129) { draw(File(tmp.root, "missing$it.png")) }
        assertEquals(128, (field("failed") as Map<*, *>).size)
    }

    @Test fun trimKeepsWhatFitsAndWhatIsOnScreen() {
        val made = Class.forName(PictureOverlays::class.java.name + "\$Made")
            .declaredConstructors.first { it.parameterTypes.size == 2 }.apply { isAccessible = true }
        fun image() = java.lang.reflect.Proxy.newProxyInstance(
            ImageBitmap::class.java.classLoader, arrayOf(ImageBitmap::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getWidth" -> 2048
                "getHeight" -> 4096
                else -> error(method.name)
            }
        } as ImageBitmap
        val saved = LinkedHashMap(cache())
        try {
            cache().clear()
            for ((key, at) in listOf("old" to 1L, "older-fit" to 2L, "screen" to 10L))
                cache()[key] = made.newInstance(image(), at)
            PictureOverlays::class.java.getDeclaredMethod("trim", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(PictureOverlays, 10L)
            assertEquals(setOf("older-fit", "screen"), cache().keys)
            cache()["screen2"] = made.newInstance(image(), 11L)
            cache()["screen3"] = made.newInstance(image(), 12L)
            PictureOverlays::class.java.getDeclaredMethod("trim", Long::class.javaPrimitiveType)
                .apply { isAccessible = true }.invoke(PictureOverlays, 10L)
            assertEquals(setOf("screen", "screen2", "screen3"), cache().keys)
        } finally {
            cache().clear()
            cache().putAll(saved)
        }
    }
}
