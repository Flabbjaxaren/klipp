package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.DiskPairIo
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.MediaRefs
import se.gendut.klipp.engine.PairIo
import se.gendut.klipp.engine.ProRes
import se.gendut.klipp.engine.SoundFx
import java.io.File

/**
 * What the saved projects link, for the code that deletes media the app keeps (a pack's sounds, ProRes intermediates,
 * MotionCam develops): a side file that can't be read, or a folder that can't be listed, means "not known", and
 * nothing a project might use is deleted on it. Healthy projects and media no project uses still clean up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaRefsTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val projects = File.createTempFile("projects", "").apply { delete(); mkdirs() }

    @After fun tearDown() { projects.deleteRecursively() }

    /** Reads and lists through the disk, but for the files and folders named: those can't be read (or are gone first). */
    private class FaultyIo(val unreadable: Set<File> = emptySet(), val gone: Set<File> = emptySet(), val unlistable: Set<File> = emptySet()) : PairIo {
        override fun readText(f: File): String {
            if (f in gone) { f.delete(); throw java.io.FileNotFoundException("$f (No such file or directory)") }
            if (f in unreadable) throw java.io.IOException("$f: I/O error")
            return DiskPairIo.readText(f)
        }
        override fun list(dir: File): List<File> = if (dir in unlistable) throw java.io.IOException("can't list $dir") else super.list(dir)
        override fun hash(f: File) = DiskPairIo.hash(f)
        override fun copy(from: File, to: File) = DiskPairIo.copy(from, to)
        override fun writeText(f: File, text: String) = DiskPairIo.writeText(f, text)
    }

    private fun side(vararg uris: String) =
        JSONObject().put("media", JSONArray().apply { uris.forEachIndexed { i, u -> put(JSONObject().put("item", i + 1).put("uri", u)) } }).toString()

    /** A pack with a sound a closed project uses (door), one no project uses (bell), installed. */
    private fun pack(): Triple<SoundFx.Pack, File, File> {
        val pack = SoundFx.PACKS.first()
        val dir = File(SoundFx.dir(ctx), pack.id).apply { deleteRecursively(); mkdirs() }
        val door = File(dir, "door.wav").apply { writeText("riff") }
        File(dir, "door.json").writeText("{}")
        val bell = File(dir, "bell.wav").apply { writeText("riff") }
        File(dir, ".done").writeText("x")
        return Triple(pack, door, bell)
    }

    private fun project(id: String, text: String): File {
        File(projects, "$id.fcproj").writeText("/proc/self/fd/71.wav")
        return File(projects, "$id.media.json").apply { writeText(text) }
    }

    /** The only side file naming a sound couldn't be read: removing the pack keeps every sound, and says so. */
    @Test fun aSideFileThatCantBeReadKeepsThePacksSounds() {
        val (pack, door, bell) = pack()
        val p1 = project("p1", side(Uri.fromFile(door).toString()))
        val inv = MediaRefs.collect(projects, FaultyIo(unreadable = setOf(p1)))
        assertFalse("an unread side file: the inventory isn't whole", inv.complete)
        val r = SoundFx.remove(ctx, pack, inv)
        assertFalse("the removal says it couldn't check", r.checked)
        assertTrue("the sound the unread project links stays", door.exists())
        assertTrue("so does the rest – any of it might be linked", bell.exists())
        assertTrue("the pack stays installed", SoundFx.installed(ctx, pack))
        // read again, whole: the unused sound goes, the linked one stays
        val whole = MediaRefs.collect(projects)
        assertTrue(whole.complete)
        assertEquals(1, SoundFx.remove(ctx, pack, whole).kept)
        assertTrue(door.exists()); assertFalse(bell.exists()); assertFalse(SoundFx.installed(ctx, pack))
    }

    /** A versions folder that can't be listed hides what its versions link: not whole either. */
    @Test fun aFolderThatCantBeListedIsNotWhole() {
        project("p1", side("content://a/b.mov"))
        val versions = File(projects, "versions/p1").apply { mkdirs() }
        File(versions, "100.media.json").writeText(side("content://a/old.mov"))
        assertTrue(MediaRefs.collect(projects).let { it.complete && "content://a/old.mov" in it.uris })
        assertFalse(MediaRefs.collect(projects, FaultyIo(unlistable = setOf(versions))).complete)
        assertFalse("the projects' folder itself", MediaRefs.collect(projects, FaultyIo(unlistable = setOf(projects))).complete)
        assertFalse("or none at all", MediaRefs.collect(File(projects, "missing")).complete)
    }

    /** A side file cut short still keeps what it names – the address, as JSON wrote it, or the file's name. */
    @Test fun aDamagedSideFileStillProtectsByName() {
        val (pack, door, bell) = pack()
        project("p1", side(Uri.fromFile(door).toString()).let { it.substring(0, it.indexOf("door.wav") + 8) })
        val inv = MediaRefs.collect(projects)
        assertTrue("damaged but read: the inventory is whole", inv.complete)
        assertEquals(1, SoundFx.remove(ctx, pack, inv).kept)
        assertTrue("named in the damaged file: kept", door.exists())
        assertFalse("named nowhere: removed", bell.exists())
        // a ProRes source by its encoded name (the way the address writes it)
        val src = "content://com.android.externalstorage.documents/document/primary%3ADCIM%2Fa%20b.mov"
        project("p2", side(src, "content://x/y.mov").let { it.substring(0, it.indexOf("a%20b.mov") + 9) })
        val inv2 = MediaRefs.collect(projects)
        assertEquals(listOf("content://z/unused.mov"), ProRes.sweepable(listOf(src, "content://z/unused.mov"), inv2))
    }

    /** A side file gone between listing and reading (a version pruned, a project deleted) is simply not there. */
    @Test fun aSideFileGoneMeanwhileIsNotUnknown() {
        val (pack, door, bell) = pack()
        val p1 = project("p1", side(Uri.fromFile(door).toString()))
        val inv = MediaRefs.collect(projects, FaultyIo(gone = setOf(p1)))
        assertTrue(inv.complete)
        assertEquals(0, SoundFx.remove(ctx, pack, inv).kept)
        assertFalse(door.exists()); assertFalse(bell.exists())
    }

    /** A side file kept under a rescue name (for recovery by hand) keeps its media while its project is there. */
    @Test fun rescuedSideFilesCount() {
        project("p1", "{\"media\":[]}")
        File(projects, "p1.media.json.rescued-123").writeText(side("content://a/rescued.mov"))
        File(projects, "p1.media.json.bak.rescued-123").writeText(side("content://a/rescued-bak.mov"))
        File(projects, "p9.media.json.rescued-5").writeText(side("content://a/deleted.mov"))
        val inv = MediaRefs.collect(projects)
        assertTrue("content://a/rescued.mov" in inv.uris)
        assertTrue("content://a/rescued-bak.mov" in inv.uris)
        assertFalse("a deleted project's rescued file pins nothing", "content://a/deleted.mov" in inv.uris)
    }

    /** ProRes: nothing is swept on an inventory that isn't whole; on a whole one, what no project names goes. */
    @Test fun proResSweepsOnlyOnAWholeInventory() {
        val keys = listOf("content://a/used.mov", "content://a/unused.mov", "content://a/converting.mov")
        assertEquals(emptyList<String>(), ProRes.sweepable(keys, MediaRefs.Inventory.UNKNOWN))
        assertEquals(listOf("content://a/unused.mov"),
            ProRes.sweepable(keys, MediaRefs.Inventory.of(setOf("content://a/used.mov"))) { it.endsWith("converting.mov") })
    }

    /** What deleteProject does with [id]: the folders read before, [id]'s files deleted, then each no project keeps goes. */
    private fun deleteLikeTheController(id: String, media: File): List<File> {
        val left = MediaRefs.foldersLeftTo(id, projects, media, { Uri.fromFile(it).toString() }, { File(projects, "$it.fcproj").exists() })
        projects.listFiles { f -> f.name.startsWith("$id.") }!!.forEach { it.delete() }
        File(projects, "versions/$id").deleteRecursively()
        return left.filter { !MediaRefs.keepsFolder(projects, Uri.fromFile(it).toString()) }.onEach { it.deleteRecursively() }
    }

    /**
     * F89: an imported project (I) is deleted while its copy (C) links its media folder – the folder stays. Deleting C
     * then took only C's own folder into account, so I's media stayed on the phone for good. Now the folder goes with
     * the last project that links it – but never while another project (D) links it, never a folder whose project is
     * there, and never one no deleted project linked (an import being unpacked).
     */
    @Test fun aDeletedImportsFolderGoesWithTheLastCopyThatLinksIt() {
        val media = File(ctx.filesDir, "media").apply { deleteRecursively(); mkdirs() }
        val folder = File(media, "p1").apply { mkdirs(); File(this, "clip.mp4").writeText("x") }
        val clip = Uri.fromFile(File(folder, "clip.mp4")).toString()
        val unpacking = File(media, "p9").apply { mkdirs(); File(this, "half.mp4").writeText("x") }
        val other = File(media, "p5").apply { mkdirs(); File(this, "a.mp4").writeText("x") }
        project("p5", side(Uri.fromFile(File(other, "a.mp4")).toString()))
        // C (p2) links I's clip as the side file is written (JSON writes / as \/), I (p1) is already deleted
        project("p2", JSONObject().put("media", JSONArray().put(JSONObject().put("item", 1).put("uri", clip))).toString())
        // D (p3) links it too, through one of its versions only
        File(projects, "versions/p3").mkdirs()
        File(projects, "versions/p3/100.media.json").writeText(side(clip))
        project("p3", side())

        assertEquals("D still links it", emptyList<File>(), deleteLikeTheController("p2", media))
        assertTrue(folder.isDirectory)
        assertEquals("the last project linking it", listOf(folder), deleteLikeTheController("p3", media))
        assertFalse(folder.exists())
        assertTrue("an import being unpacked (no side file links it yet)", unpacking.isDirectory)
        assertTrue("a folder whose project is there", other.isDirectory)
        // the same with a side file that can't be read meanwhile: not known – kept
        val f2 = File(media, "p7").apply { mkdirs(); File(this, "c.mp4").writeText("x") }
        project("p8", side(Uri.fromFile(File(f2, "c.mp4")).toString()))
        val stuck = File(projects, "p4.media.json").apply { writeText(side()) }
        File(projects, "p4.fcproj").writeText("x")
        val left = MediaRefs.foldersLeftTo("p8", projects, media, { Uri.fromFile(it).toString() }, { File(projects, "$it.fcproj").exists() })
        assertEquals(listOf(f2), left)
        projects.listFiles { f -> f.name.startsWith("p8.") }!!.forEach { it.delete() }
        assertTrue("an inventory that isn't whole keeps it", MediaRefs.keepsFolder(projects, Uri.fromFile(f2).toString(), io = FaultyIo(unreadable = setOf(stuck))))
    }

    /**
     * A deleted project's media folder (an imported package's files, its developed files) stays while another project
     * links a file in it – a copy, through its side file as written (where JSON writes `/` as `\/`), or through the
     * backup it opens from when its side file is cut short – and goes when none does.
     */
    @Test fun aDeletedProjectsMediaFolderStaysWhileAnotherProjectLinksIt() {
        val folder = File(ctx.filesDir, "media/p1")
        val dirUri = Uri.fromFile(folder).toString()
        val clip = Uri.fromFile(File(folder, "clip.mp4")).toString()
        val copy = project("p2", side(clip))
        assertTrue("a copy of the project links it", MediaRefs.keepsFolder(projects, dirUri))
        // the copy's side file cut short before the link: it opens from its backup, which links the folder
        copy.writeText(side(clip).let { it.substring(0, it.indexOf("\"uri\"")) })
        File(projects, "p2.media.json.bak").writeText(side(clip))
        assertTrue("the backup the copy opens from links it", MediaRefs.keepsFolder(projects, dirUri))
        File(projects, "p2.media.json.bak").delete()
        copy.writeText(side(Uri.fromFile(File(ctx.filesDir, "media/p12/clip.mp4")).toString()))
        assertFalse("a folder no project links goes", MediaRefs.keepsFolder(projects, dirUri))
        assertTrue("not known: kept", MediaRefs.keepsFolder(projects, dirUri, io = FaultyIo(unreadable = setOf(copy))))
        assertTrue("the open project links it", MediaRefs.keepsFolder(projects, dirUri, open = listOf(clip)))
    }

    /**
     * A MotionCam develop replaced by a new one stays while a project links it: a copy of the project or one of its
     * versions, through the side file as written (JSON writes `/` as `\/`), a backup, a damaged text; and goes when none does.
     */
    @Test fun aReplacedDevelopStaysWhileAnotherProjectLinksIt() {
        val develop = Uri.fromFile(File(ctx.filesDir, "media/p1/0f3a.mp4")).toString()
        val fresh = Uri.fromFile(File(ctx.filesDir, "media/p1/9b2c.mp4")).toString()
        project("p1", side(fresh))
        val copy = project("p2", side(develop))
        assertTrue("a copy of the project, its side file as JSON writes it", MediaRefs.keepsFile(projects, develop))
        copy.writeText(side("content://a/other.mov"))
        assertFalse("named nowhere: goes", MediaRefs.keepsFile(projects, develop))
        val version = File(projects, "versions/p1").apply { mkdirs() }.let { File(it, "100.media.json") }
        version.writeText(side(develop))
        assertTrue("a kept version of the project links it", MediaRefs.keepsFile(projects, develop))
        version.delete()
        File(projects, "p2.media.json.bak").writeText(side(develop))
        assertTrue("the backup a copy opens from links it", MediaRefs.keepsFile(projects, develop))
        File(projects, "p2.media.json.bak").delete()
        copy.writeText(side(develop).let { it.substring(0, it.indexOf("0f3a.mp4") + 8) })
        assertTrue("a damaged side file names it", MediaRefs.keepsFile(projects, develop))
        copy.writeText(side("content://a/other.mov"))
        assertTrue("not known: kept", MediaRefs.keepsFile(projects, develop, io = FaultyIo(unreadable = setOf(copy))))
        assertTrue("the open project links it", MediaRefs.keepsFile(projects, develop, open = listOf(develop)))
        assertFalse(MediaRefs.keepsFile(projects, develop, open = listOf(fresh)))
    }

    /** MotionCam: a project file that can't be read keeps every older develop; read, the unused one goes. */
    @Test fun mcrawCleanKeepsDevelopsWhenAProjectCantBeRead() {
        val dir = McrawStore.dir(ctx).apply { listFiles()?.forEach { it.delete() } }
        val old = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
        val used = File(dir, "x.mp4").apply { writeText("v"); setLastModified(old) }
        val unused = File(dir, "y.mp4").apply { writeText("v"); setLastModified(old) }
        val p1 = File(projects, "p1.fcproj").apply { writeText("{\"path\":\"${used.path}\"}") }
        McrawStore.clean(ctx, projects, FaultyIo(unreadable = setOf(p1)))
        assertTrue("linked by the unread project", used.exists())
        assertTrue("nothing goes as unused while a project can't be read", unused.exists())
        McrawStore.clean(ctx, projects, FaultyIo(unlistable = setOf(projects)))
        assertTrue(unused.exists())
        McrawStore.clean(ctx, projects)
        assertTrue(used.exists()); assertFalse(unused.exists())
    }
}
