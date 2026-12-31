package se.gendut.klipp

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.SourceWatch
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90eSourceChangeTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(base.cacheDir, "k90e-${System.nanoTime()}")
    private val ctx = object : ContextWrapper(base) { override fun getFilesDir() = dir }
    private val a = Uri.parse("content://media/external/video/media/1")
    private val b = Uri.parse("content://media/external/video/media/2")
    private val x = Uri.parse("content://media/external/video/media/3")
    private val d = Uri.parse("content://media/external/video/media/4")
    private val all = listOf(a, b, x, d)
    private val meta = mutableMapOf<String, Pair<Long, Long>>()
    private val bytes = mutableMapOf<String, String>()
    private val hashed = mutableListOf<String>()
    private var cheapCalls = 0

    @Before fun setUp() {
        assertTrue(dir.mkdirs())
        SourceIds.resetForTest(dir)
        SourceIds.onProjectSource = null
        SourceIds.cheapForTest = { cheapCalls++; meta[it.toString()] }
        SourceIds.hashForTest = { hashed += it.toString(); bytes[it.toString()] }
        for (u in all) { meta["$u"] = 100L to 200L; bytes["$u"] = "old" }
    }
    @After fun tearDown() {
        SourceIds.onProjectSource = null
        for (u in all) while (SourceIds.beingHandled(u)) SourceIds.handled(u)
        SourceIds.resetForTest()
        Reversals.clearForTest()
        dir.deleteRecursively()
    }
    private fun before(vararg u: Uri) = linkedMapOf(*u.map { it to 1 }.toTypedArray())

    @Test fun exportReportsChangedMissingAndUnreadableInOrder(): Unit = runBlocking {
        assertEquals(all.associateWith { 1 }, SourceIds.verified(ctx, all))
        assertNull(SourceIds.afterExport(ctx, before(d, a, b, x)))
        bytes["$a"] = "new"; meta.remove("$b"); bytes.remove("$x"); hashed.clear()
        assertEquals(listOf(a, b, x), SourceIds.changedSince(ctx, before(d, a, b, x)))
        assertEquals(listOf("$d", "$a", "$x"), hashed)
        assertEquals(listOf(2, 1, 1, 1), all.map { SourceIds.gen(it) })
        assertEquals(b to true, SourceIds.afterExport(ctx, before(d, b, a)))
        assertEquals(x to true, SourceIds.afterExport(ctx, before(d, x, a)))
        assertEquals(a to false, SourceIds.afterExport(ctx, before(d, a, b)))
    }
    @Test fun failedVerificationStopsWithoutNewGeneration(): Unit = runBlocking {
        meta.remove("$b")
        assertNull(SourceIds.verified(ctx, listOf(a, b, d)))
        assertEquals(listOf("$a"), hashed)
        SourceIds.hashForTest = { throw java.io.IOException("read failed") }
        assertNull(SourceIds.verified(ctx, listOf(d)))
        assertEquals(1, SourceIds.gen(d))
    }
    @Test fun metadataAppearingOrDisappearingIsNotAChange(): Unit = runBlocking {
        meta["$a"] = -1L to -1L
        assertNotNull(SourceIds.verified(ctx, listOf(a)))
        for (m in listOf(100L to -1L, 100L to 200L, -1L to 200L, -1L to -1L)) {
            meta["$a"] = m
            assertEquals(false, SourceIds.checkCheap(ctx, a))
            assertEquals(SourceIds.Record(m.first, m.second, "old", 1), SourceIds.record(a))
        }
    }
    @Test fun oldAndIncompleteRecordsLoadFromDisk(): Unit = runBlocking {
        File(dir, "source-ids.json").writeText("""{"$a":{"size":100,"time":200,"sha":"old","gen":4},"$b":{},"$x":{"size":100},"$d":3}""")
        SourceIds.ensureLoaded(ctx)
        assertEquals(SourceIds.Record(100, 200, "old", 4), SourceIds.record(a))
        assertEquals(SourceIds.Record(-1, -1, null, 1), SourceIds.record(b))
        assertEquals(SourceIds.Record(100, -1, null, 1), SourceIds.record(x))
        assertNull(SourceIds.record(d))
        assertEquals(mapOf(a to 4, b to 1, x to 1), SourceIds.verified(ctx, listOf(a, b, x)))
        SourceIds.reloadForTest(ctx)
        assertEquals(SourceIds.Record(100, 200, "old", 1), SourceIds.record(b))
        assertEquals(4, SourceIds.gen(a))
    }
    @Test fun twoPendingNotificationsNeedTwoHandled() {
        val told = mutableListOf<Uri>()
        SourceIds.onProjectSource = { told += it }
        SourceIds.ensureLoaded(ctx)
        for (size in 100L..102L) { meta["$a"] = size to 200L; SourceIds.checkCheap(ctx, a) }
        assertEquals(listOf(a, a), told)
        SourceIds.handled(a)
        assertTrue(SourceIds.beingHandled(a))
        SourceIds.handled(a)
        assertFalse(SourceIds.beingHandled(a))
    }
    @Test fun emptyWatchAndNameWithoutPath() {
        val watch = SourceWatch(ctx, emptyList(), 1)
        try { watch.look(); assertNull(watch.changed()) } finally { watch.stop() }
        assertEquals(0, cheapCalls)
        assertEquals("content://media", SourceIds.nameOf(Uri.parse("content://media")))
    }
}
