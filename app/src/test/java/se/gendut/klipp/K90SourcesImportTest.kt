package se.gendut.klipp

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.McrawConvert
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.Placeholder
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.RawJobs
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** RAW videos picked for import: their placeholders, what takes their places, and what is said when one can't be made. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaMcrawShadow::class, K75MediaCodecShadow::class, K75MediaMuxerShadow::class, K75MediaExtractorShadow::class,
    K75MediaEglShadow::class, K75MediaEglExtShadow::class, K75MediaGlShadow::class])
class K90SourcesImportTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val take = K75MediaRawTake
    private val hevc = "k75.hevc"
    private val aac = "audio/mp4a-latm"
    private val relinkWas = McrawStore.relink
    private val hasWas = McrawStore.has
    private val removeWas = McrawStore.remove
    private val kickWas = McrawStore.kick
    private lateinit var dir: File

    private val given = CopyOnWriteArrayList<List<Uri>>()
    private val said = CopyOnWriteArrayList<String>()
    private val relinked = CopyOnWriteArrayList<Pair<Uri, Uri>>()
    private val removed = CopyOnWriteArrayList<Pair<Uri, String>>()
    @Volatile private var kicks = 0

    @Before fun setUp() {
        K75MediaPlatform.reset(); take.reset(); RawJobs.resetForTest()
        McrawStore.clearAll(ctx)
        dir = File(ctx.cacheDir, "k90-import").apply { deleteRecursively(); mkdirs() }
        K75MediaPlatform.addHevc(hevc)
        McrawFolder.setEi(ctx, 800); McrawFolder.setQuick(ctx, true); McrawFolder.setHigh(ctx, false); McrawFolder.setOut(ctx, OpenDrt.Input.SLOG3.key)
        McrawStore.relink = { a, b -> relinked += a to b }
        McrawStore.has = { true }
        McrawStore.remove = { u, why -> removed += u to why }
        McrawStore.kick = { kicks++ }
    }

    @After fun tearDown() {
        McrawStore.relink = relinkWas; McrawStore.has = hasWas; McrawStore.remove = removeWas; McrawStore.kick = kickWas
        Proxies.clear(ctx); McrawStore.drafts = 0; Proxies.hold(false)
        McrawStore.clearAll(ctx); K90SourcesDocs.forget()
        RawJobs.resetForTest(); K75MediaPlatform.reset(); take.reset(); dir.deleteRecursively()
    }

    private fun file(name: String) = Uri.fromFile(File(dir, name).apply { writeText("raw $name") })

    private fun import(vararg picked: Uri, onStatus: (String) -> Unit = {}) = K75MediaPlatform.offMain {
        runBlocking { importMcraw(ctx, picked.toList(), { given += it }) { said += it; onStatus(it) } }
        assertFalse("the import is over", McrawStore.importing)
    }

    private fun placeholders() = McrawStore.dir(ctx).list()!!.filter { Placeholder.MARK in it }

    @Test fun filesWithoutRawVideoGoStraightIn() {
        Robolectric.setupContentProvider(K90SourcesDocs::class.java, K90SourcesDocs.AUTHORITY)
        K90SourcesDocs.add("primary:Raw", "film.mp4"); K90SourcesDocs.add("primary:Raw", null, id = "primary:Raw/unnamed")
        val picked = arrayOf(K90SourcesDocs.uri("primary:Raw", "primary:Raw/film.mp4"), K90SourcesDocs.uri("primary:Raw", "primary:Raw/unnamed"),
            K90SourcesDocs.uri("primary:Raw", "primary:Raw/gone"), Uri.parse("content://${K90SourcesDocs.AUTHORITY}"), file("photo.jpg"))
        import(*picked)
        assertEquals(listOf(picked.toList()), given.toList())
        assertTrue("$said", said.isEmpty())
        assertEquals("nothing was developed, nothing to finish", 0, kicks)
    }

    @Test fun aRawVideoIsAPlaceholderFirstThenItsDevelopTakesThePlace() {
        val plain = file("film.mp4")
        var asked = 0
        // (the project takes the placeholder in a moment after it was handed over)
        McrawStore.has = { ++asked > 2 }
        import(plain, file("Sommar.mcraw"))
        val (first, stand) = given.single()
        assertEquals(plain, first)
        assertTrue("$stand", Placeholder.isDraft(stand))
        assertEquals("Sommar", Placeholder.clipName(stand))
        assertEquals("as long as the take", 5, K75MediaMovie.of(File(stand.path!!)).times("video").size)
        val (old, new) = relinked.single()
        assertEquals(stand, old)
        assertEquals("waited until the project had it", 3, asked)
        assertTrue("a quick develop", McrawStore.isDraft(ctx, new) && File(new.path!!).length() > 0)
        assertEquals(800, McrawStore.infoOf(ctx, new)!!.ei)
        val label = OpenDrt.Input.SLOG3.label
        assertEquals(Str.p(R.plurals.mcraw_preparing, 1, 1), said[0])
        assertEquals(Str.t(R.string.mcraw_developing, "Sommar.mcraw", label, 1), said[1])
        assertEquals(Str.t(R.string.mcraw_developing_quick, "Sommar.mcraw", label, 100, 1), said.last())
        assertEquals(1, kicks)
    }

    /** With no project listening (closed meanwhile) the develop is still made and kept for when it opens again. */
    @Test fun aFullDevelopIsMadeWithoutAnOpenProject() {
        McrawStore.has = null; McrawStore.relink = null; McrawStore.kick = null
        McrawFolder.setQuick(ctx, false); McrawFolder.setHigh(ctx, true)
        val src = file("Sommar.mcraw")
        import(src)
        val stand = given.single().single()
        assertTrue(Placeholder.isPlaceholder(stand) && !Placeholder.isDraft(stand))
        assertTrue(McrawStore.infoOf(ctx, stand)!!.high)
        assertTrue(McrawStore.fileFor(ctx, src, "Sommar.mcraw", 800, high = true).length() > 0)
        assertEquals(Str.t(R.string.mcraw_developing_progress, "Sommar.mcraw", OpenDrt.Input.SLOG3.label, 100, 1), said.last())
    }

    @Test fun whatGoesWrongWithOneTakeIsSaidAndTheOthersGoOn() {
        take.rate = 48_000; take.sound = ShortArray(9600) { 7 }
        import(file("damaged.mcraw"), file("refused.mcraw"), file("silent.mcraw")) { s ->
            when {
                "damaged.mcraw" in s -> take.unreadable = (0..4).toSet()
                "refused.mcraw" in s -> { take.unreadable = emptySet(); K75MediaPlatform.behaviour(hevc).configureError = IllegalArgumentException("not this size") }
                "silent.mcraw" in s -> { K75MediaPlatform.behaviour(hevc).configureError = null; take.onSoundRead = { error("the sound is gone") } }
            }
        }
        val (damaged, refused, silent) = given.single()
        assertEquals("a file that can't be read goes from the project", listOf(damaged), removed.map { it.first })
        assertTrue(removed.single().second, "damaged.mcraw" in removed.single().second && "5 of 5 frames" in removed.single().second)
        assertEquals("only the develop that was made takes its place", listOf(silent), relinked.map { it.first })
        assertTrue("the refused one's placeholder stays, to be tried again", File(refused.path!!).exists() && McrawStore.infoOf(ctx, refused) != null)
        assertTrue("$said", Str.t(R.string.mcraw_not_developed, "refused.mcraw", "Conversion failed: not this size") in said)
        assertEquals(Str.t(R.string.mcraw_developed_no_sound, "silent.mcraw", Str.t(R.string.mcraw_sound_failed, "the sound is gone")), said.last())
        assertEquals("the sound is gone", McrawStore.infoOf(ctx, relinked.single().second)!!.soundLost!!.detail)
        assertEquals(1, kicks)
    }

    /** The second placeholder can't be noted (the index can't be read any more): none goes in, the files follow as their develops are done. */
    @Test fun withoutAllPlaceholdersTheDevelopsGoInOneByOne() {
        McrawFolder.setQuick(ctx, false)
        // (a quick develop of another project still waits: the proxies stay held)
        McrawStore.drafts = 1
        val a = file("a.mcraw"); val plain = file("film.mp4"); val b = file("b.mcraw"); val c = file("c.mcraw")
        val index = File(McrawStore.dir(ctx), "index.json")
        // (each placeholder opens its take twice: the fourth is the second one's last)
        take.onClosed = { h -> if (h == 4L) { index.delete(); index.mkdirs() } }
        import(a, plain, b, c) { s -> if ("c.mcraw" in s) K75MediaPlatform.behaviour(hevc).configureError = IllegalArgumentException("not this size") }
        assertEquals("no placeholder is left lying", emptyList<String>(), placeholders())
        val devA = Uri.fromFile(McrawStore.fileFor(ctx, a, "a.mcraw", 800)); val devB = Uri.fromFile(McrawStore.fileFor(ctx, b, "b.mcraw", 800))
        assertEquals("the first one goes in at once", listOf(devA), given.first())
        assertEquals("in the order picked, without the one that failed", listOf(devA, plain, devB), given.flatten())
        assertTrue(relinked.isEmpty() && removed.isEmpty())
        assertEquals(Str.t(R.string.mcraw_not_developed, "c.mcraw", "Conversion failed: not this size"), said.last())
        K75MediaPlatform.until("the develops' proxies are asked for") { Proxies.isPending(devA) && Proxies.isPending(devB) }
        assertFalse(Proxies.isPending(plain))
    }

    @Test fun aPhoneThatCantEncodeSoundImportsWithoutItAndSaysSo() {
        take.rate = 48_000; take.sound = ShortArray(9600) { 7 }
        K75MediaPlatform.behaviour(aac).configureError = IllegalStateException("no sound codec")
        import(file("a.mcraw"))
        val dev = given.single().single()
        assertTrue("no placeholder: the quick develop itself", McrawStore.isDraft(ctx, dev))
        assertFalse("a quick develop gets no proxy", Proxies.isPending(dev))
        assertEquals(Str.t(R.string.mcraw_developed_no_sound, "a.mcraw", Str.t(R.string.mcraw_sound_failed, "no sound codec")), said.last())
        assertNull(developedNote("a", McrawConvert.Result(dev, "", "")))
    }
}
