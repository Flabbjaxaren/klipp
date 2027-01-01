package se.gendut.klipp.engine

/**
 * How a save turned out: [SAVED]; [SKIPPED] – nothing to save (an empty project), a project being opened, or a damaged
 * one held back from being written over; [FAILED] – not written, or only in part: the work is in memory only.
 */
enum class SaveOutcome { SAVED, SKIPPED, FAILED }

/**
 * The file operations a project's pair needs, in one place so a test can make each fail. They throw on a read or write
 * error – never answer as if a file were absent.
 */
internal interface PairIo {
    fun exists(f: java.io.File): Boolean = f.isFile
    fun readText(f: java.io.File): String
    fun readBytes(f: java.io.File): ByteArray = f.readBytes()
    fun hash(f: java.io.File): String
    /** [from] to [to] through a temporary file and an atomic move (never half a file at [to]). */
    fun copy(from: java.io.File, to: java.io.File)
    /** [text] as [f], through a temporary file synced to storage and an atomic move (never half a file at [f]). */
    fun writeText(f: java.io.File, text: String)
    /** The files and folders in the folder [dir]; throws when it can't be listed (never an empty list for that). */
    fun list(dir: java.io.File): List<java.io.File> = dir.listFiles()?.toList() ?: throw java.io.IOException("can't list $dir")
}

internal object DiskPairIo : PairIo {
    override fun readText(f: java.io.File): String = f.readText()
    override fun hash(f: java.io.File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
    override fun copy(from: java.io.File, to: java.io.File) {
        val tmp = java.io.File(to.path + ".tmp")
        try {
            // (synced as [writeText] is: the last whole pair must be on storage before the project file is written over)
            java.io.FileOutputStream(tmp).use { o -> from.inputStream().use { it.copyTo(o) }; o.fd.sync() }
            java.nio.file.Files.move(tmp.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            // (a copy a full storage stopped halfway stayed, and kept the last of the room)
            tmp.delete()
        }
    }
    override fun writeText(f: java.io.File, text: String) {
        val tmp = java.io.File(f.path + ".tmp")
        try {
            java.io.FileOutputStream(tmp).use { o -> o.write(text.toByteArray(Charsets.UTF_8)); o.fd.sync() }
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
    }
}

/**
 * One save of the project's two files, in order: the last whole pair kept ([ProjectPair.beforeSave]), the engine's
 * project file, then the side file. A step that fails stops the ones after it: the project file is never written over
 * when what it replaces couldn't be kept – the earlier pair's project file might be gone, and a side file failing next
 * left no whole pair to open. The open project and its changes stay in memory either way ([SaveOutcome.FAILED]).
 */
internal object SaveSteps {
    enum class Stop {
        /** The project file on disk couldn't be told or kept: nothing was written. */
        PREVIOUS,
        /** The engine couldn't write the project file. */
        PROJECT_FILE,
        /** The side file couldn't be written (the project file is new; the earlier pair is kept – see [ProjectPair]). */
        SIDE_FILE,
    }

    class Result(val outcome: SaveOutcome, val stop: Stop? = null, val detail: String? = null)

    suspend fun run(
        keepPrevious: suspend () -> ProjectPair.Prepared,
        writeProject: suspend () -> kotlin.Result<*>,
        writeSide: suspend () -> Unit,
    ): Result {
        if (keepPrevious() == ProjectPair.Prepared.FAILED) return Result(SaveOutcome.FAILED, Stop.PREVIOUS)
        writeProject().exceptionOrNull()?.let { return Result(SaveOutcome.FAILED, Stop.PROJECT_FILE, it.message) }
        try {
            writeSide()
        } catch (e: java.io.IOException) {
            return Result(SaveOutcome.FAILED, Stop.SIDE_FILE, e.message)
        }
        return Result(SaveOutcome.SAVED)
    }
}

/**
 * What a save does once its pair is whole on disk but no edit has to wait for: the projects page's thumbnail (a frame
 * decoded from the first clip – from a tenth of a second to over a second for a 4K or APV source). It ran inside the
 * save, so with the edit lock held, and every edit made meanwhile waited for the decode; the app's last save on close
 * spent its couple of seconds on it too. It is now started by [launch] after the save, off the lock, one at a time: a
 * save while one is still running starts none (the next save makes a newer one).
 */
internal class AfterSave(private val launch: (suspend () -> Unit) -> kotlinx.coroutines.Job) {
    @Volatile private var job: kotlinx.coroutines.Job? = null

    /** After a save that turned out [outcome]: [work] only after a whole pair ([SaveOutcome.SAVED]), never waited for. */
    fun saved(outcome: SaveOutcome, work: suspend () -> Unit) {
        if (outcome != SaveOutcome.SAVED) return
        if (job?.isActive == true) return
        job = launch(work)
    }

    /** Waits for the one running, if any (before a project's files are deleted, so it can't write one back). */
    suspend fun join() { job?.join() }
}

/**
 * The projects page's thumbnail `<id>.jpg`, written through a temporary file and an atomic move: a duplicate, a
 * package or a version restored while it is being written (it is written after the save, off the edit lock) never
 * reads half a JPEG, and an image that couldn't be made leaves the one before in place.
 */
internal object ThumbFile {
    /**
     * [encode] writes the image to the stream and says whether it made one. Nothing is kept when it made none or threw,
     * or when the project ([project], its project file) is gone meanwhile – a deleted project gets no image back.
     */
    fun write(f: java.io.File, project: java.io.File, encode: (java.io.OutputStream) -> Boolean): Boolean {
        val tmp = java.io.File(f.path + ".tmp")
        try {
            if (!tmp.outputStream().use(encode)) return false
            if (!project.exists()) return false
            java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            return true
        } finally {
            tmp.delete()
        }
    }
}

/** Leaving the open project (opening another, starting a new one). */
internal object ProjectSwitch {
    /**
     * Whether the open project may be left – thrown out of memory – after its save turned out [outcome]: not when the
     * save failed (the phone's storage full, a write refused), as the work since the last save is then in memory only.
     * The switch went on regardless, and those edits were gone with their undo history.
     */
    fun mayLeave(outcome: SaveOutcome) = outcome != SaveOutcome.FAILED
}

/** Copying a project (a duplicate, a package export, a backup). */
internal object ProjectCopy {
    /**
     * Whether project files may be copied after the open project's save turned out [outcome]: not when it failed – the
     * newest work is then in memory only, and the files on disk may be a new project file beside the side file of the
     * one before (a save stopped between the two). The copy went on regardless and was reported done.
     */
    fun mayCopy(outcome: SaveOutcome) = outcome != SaveOutcome.FAILED
}

/**
 * The side file's reserved version mark: [KEY], a whole number, is the oldest reader that may open and write the project.
 * Absent (every project so far) means 1. A later format that this reader would lose data from sets a higher number, and
 * must write it in every save – [READER] and below open as before. A mark that is higher, or no whole number from 1,
 * leaves the project closed and its files as they are. Copies pass the side file's JSON on, mark and all. (Builds from
 * before the mark don't know it.)
 */
internal object ProjectFormat {
    const val KEY = "minReader"
    const val READER = 1

    enum class Status { OK, NEWER, INVALID }

    fun status(side: org.json.JSONObject): Status {
        if (!side.has(KEY)) return Status.OK
        val v = side.opt(KEY)
        val n = if (v is Int || v is Long) (v as Number).toLong() else return Status.INVALID
        return when {
            n < 1 -> Status.INVALID
            n > READER -> Status.NEWER
            else -> Status.OK
        }
    }
}

/**
 * The two files of a project saved in an older engine format, kept as they were before the first save writes the new one:
 * `original-v<schema>-<hash>.fcproj` and `.media.json` in the project's versions folder. Not numbered as the versions
 * are, so they are neither listed nor pruned; they go with the project when it is deleted (recovery by hand).
 */
internal object MigrationOriginal {
    /** Both full digests in the shared name identify one generation. Never overwrite an existing original. */
    fun keep(dir: java.io.File, pf: java.io.File, mf: java.io.File, schema: Int, io: PairIo = DiskPairIo) {
        val side = when (SideFile.read(mf).second) {
            SideFile.Read.OK -> mf
            SideFile.Read.BACKUP -> SideFile.bakOf(mf)
            SideFile.Read.ABSENT -> null
            SideFile.Read.BROKEN -> throw java.io.IOException("Unreadable project metadata")
        }
        val projectHash = io.hash(pf)
        val sideHash = side?.let { io.hash(it) }
        val name = "original-v$schema-$projectHash-${sideHash ?: "none"}"
        if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("Cannot create original directory")
        fun preserve(source: java.io.File, suffix: String, expected: String) {
            val target = java.io.File(dir, name + suffix)
            fun verify(file: java.io.File) {
                if (io.hash(file) != expected) throw java.io.IOException("Original checksum mismatch")
            }
            if (io.exists(target)) return verify(target)
            val staged = java.io.File(dir, "$name.part$suffix")
            try {
                io.copy(source, staged)
                verify(staged)
                java.nio.file.Files.move(staged.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } finally {
                staged.delete()
            }
        }
        if (side != null) preserve(side, ".media.json", checkNotNull(sideHash))
        preserve(pf, ".fcproj", projectHash)
    }
}

/**
 * A saved project is two files: the engine's project file (`<id>.fcproj`, the timeline) and the app's side file
 * (`<id>.media.json`: the media's addresses, grades and the rest, keyed by the timeline's ids). They are written one
 * after the other, so an app stopped between the two left a new timeline beside the old side file – media without
 * their links, grades on clips that are other clips now. The side file is now stamped with the project file it was
 * written for ([KEY]: a hash of its bytes), and the project file it belongs to is kept until the new pair is complete
 * ([prevOf]): a project always opens as one generation ([settle]). Projects saved before the stamp open as before.
 */
internal object ProjectPair {
    const val KEY = "pair"

    /** The project file before the one being written: the one the side file on disk belongs to meanwhile. */
    fun prevOf(pf: java.io.File) = java.io.File(pf.path + ".prev")

    fun stampOf(side: org.json.JSONObject?): String? = side?.optJSONObject(KEY)?.optString("fcproj")?.takeIf { it.isNotEmpty() }

    /** Copies [from] to [to] through a temporary file and an atomic move (never half a file at [to]). */
    fun copyAtomic(from: java.io.File, to: java.io.File) = DiskPairIo.copy(from, to)

    /** What [beforeSave] found and did. */
    enum class Prepared {
        /** No project file yet (a first save): nothing to keep. */
        NOTHING,
        /**
         * The project file on disk – the side file's – is kept as [prevOf]. An older project's side file without a stamp
         * is stamped for that project file first (see [beforeSave]).
         */
        KEPT,
        /**
         * The project file on disk isn't the side file's (an earlier save stopped between the two files, or the file came
         * from elsewhere): [prevOf] – the last whole pair's, if any – stays as it is.
         */
        PREVIOUS_STAYS,
        /** It couldn't be told or kept – a read, a hash or the copy failed: the project file must not be written over. */
        FAILED,
    }

    /**
     * Before the engine writes [pf]: the project file now on disk is kept as [prevOf] – if it is the one the side file
     * [mf] belongs to. An earlier save that wrote a project file but not its side file leaves the last complete pair's
     * project file in place there. A side file that can't be read, a project file that can't be hashed or a copy that
     * fails is [Prepared.FAILED] – never taken as "no stamp" (that would copy a newer unpaired file over the last whole
     * pair's) or "not the side file's" (that would write over a paired file with nothing kept).
     *
     * An older project's side file (saved before the stamp) is stamped for the project file on disk first, the rest of
     * it as it was: without a stamp neither this nor [settle] could tell that whole older pair from a new project file
     * beside the older side file. The first save of such a project stopping between the two files (a full storage, the
     * app killed) then opened the new timeline with the older side file's links and grades, the older project file in
     * .prev unused – and a second such save copied the unpaired file over it, leaving no whole pair at all. Stamping
     * can't fail quietly either: an error there is [Prepared.FAILED], nothing written. A pair an older Klipp had already
     * left mixed is stamped as it is (it opened that way before too); the versions folder is the way back for those.
     * A damaged side file (not JSON) or none at all has nothing to stamp and is kept as it is, as before.
     */
    fun beforeSave(pf: java.io.File, mf: java.io.File, io: PairIo = DiskPairIo): Prepared {
        fun parsed(f: java.io.File): org.json.JSONObject? = if (!io.exists(f)) null
            else io.readText(f).let { t -> try { org.json.JSONObject(t) } catch (e: org.json.JSONException) { null } }
        val side: org.json.JSONObject?
        try {
            side = parsed(mf)
            // a side file for a newer Klipp (the backup, when it is the one an opening would read): nothing is written
            val read = side ?: parsed(SideFile.bakOf(mf))
            if (read != null && ProjectFormat.status(read) != ProjectFormat.Status.OK) return Prepared.FAILED
        } catch (e: Exception) {
            return Prepared.FAILED
        }
        if (!io.exists(pf)) return Prepared.NOTHING
        val stamp = stampOf(side)
        if (stamp != null) {
            val h = try { io.hash(pf) } catch (e: Exception) { return Prepared.FAILED }
            if (h != stamp) return Prepared.PREVIOUS_STAYS
        } else if (side != null) {
            try { io.writeText(mf, ProjectPair.stamp(side, pf, io).toString()) } catch (e: Exception) { return Prepared.FAILED }
        }
        return try { io.copy(pf, prevOf(pf)); Prepared.KEPT } catch (e: Exception) { Prepared.FAILED }
    }

    /**
     * The side file [side], stamped with the project file [pf] the engine has just written. A project file that can't be
     * read for its hash throws ([java.io.IOException]): the save then fails before the side file is written. It was
     * written without a stamp – opened as an older project, and the next save stopping between the two files then opened
     * that project file with this side file, the pair's check gone.
     */
    fun stamp(side: org.json.JSONObject, pf: java.io.File, io: PairIo = DiskPairIo): org.json.JSONObject {
        val h = try { io.hash(pf) } catch (e: java.io.IOException) { throw e } catch (e: Exception) { throw java.io.IOException(e.message, e) }
        return side.put(KEY, org.json.JSONObject().put("fcproj", h))
    }

    /**
     * An imported project's two files: the side file [side] – stamped for [project]'s bytes – through [writeSide], then
     * [project] as [pf] (through a temporary file synced to storage and an atomic move), checked to be those bytes. The
     * project file last: it is what lists a project, so an import is never listed (nor left, when the app dies between
     * the two) without its side file. A package's side
     * file carries the stamp of the project file it was packed with, but the import may change that file (fonts renamed
     * beside a different font of the same name): the side file then named bytes that were nowhere, the project opened as
     * a file from elsewhere, and its first save had no whole pair to keep – stopped between the two files, it opened the
     * new timeline with the older side file. Packages from before the stamp get one here too: the files written are
     * the pair. Throws on any failure (the import removes what it made).
     */
    fun writeImported(pf: java.io.File, mf: java.io.File, project: ByteArray, side: org.json.JSONObject,
                      writeSide: (java.io.File, String) -> Unit, io: PairIo = DiskPairIo) {
        val h = java.security.MessageDigest.getInstance("SHA-256").digest(project).joinToString("") { "%02x".format(it) }
        writeSide(mf, side.put(KEY, org.json.JSONObject().put("fcproj", h)).toString())
        val tmp = java.io.File(pf.path + ".tmp")
        try {
            java.io.FileOutputStream(tmp).use { o -> o.write(project); o.fd.sync() }
            java.nio.file.Files.move(tmp.toPath(), pf.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally {
            tmp.delete()
        }
        // (the stamp is the file's as written)
        val written = try { io.hash(pf) } catch (e: java.io.IOException) { throw e } catch (e: Exception) { throw java.io.IOException(e.message, e) }
        if (written != h) throw java.io.IOException("the project file wasn't written as it was given")
    }


    enum class Settled {
        /** The project file is the side file's. */
        PAIRED,
        /** The side file has no stamp (saved before it, or by an older Klipp): opened as it is. */
        NOT_STAMPED,
        /** The side file belongs to the previous project file: that one is put back, the newer one kept under [rescueOf]. */
        PREVIOUS,
        /** Neither matches (a project file written elsewhere, e.g. a package's): opened as it is. */
        UNMATCHED,
        /**
         * It couldn't be told or put back – a project file couldn't be hashed, or the copy back failed: the project is not
         * opened (as it is, it could be the wrong generation for its side file), and nothing was written over.
         */
        FAILED,
    }

    /** A project's two files as one generation, to be copied: [project]'s bytes and the side file [side] belongs to them. */
    class PairCopy(val project: ByteArray, val side: org.json.JSONObject, val how: Settled)

    fun sha256(b: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /**
     * The project file [pf] and its side file [side] (as read) as one generation, for a copy: what [settle] would open,
     * without touching the files. The project file is read once and its bytes – the ones returned – are what is checked
     * against the stamp: [Settled.PAIRED]; the side file belongs to [prevOf] (a save stopped between the two files, the
     * last whole pair is in .prev): those bytes, [Settled.PREVIOUS]; no stamp (older projects) or neither matches: the
     * project file as it is ([Settled.NOT_STAMPED], [Settled.UNMATCHED] – as such a project also opens). Copies read the
     * project file on disk beside the side file, whatever generation each was: a copy has no .prev, so a half-saved
     * project's copy opened as the newer timeline with the older side file's links and grades, unchecked. Throws on a
     * read error.
     */
    fun forCopy(pf: java.io.File, side: org.json.JSONObject, io: PairIo = DiskPairIo): PairCopy {
        val bytes = io.readBytes(pf)
        val want = stampOf(side) ?: return PairCopy(bytes, side, Settled.NOT_STAMPED)
        if (sha256(bytes) == want) return PairCopy(bytes, side, Settled.PAIRED)
        val prev = prevOf(pf)
        if (io.exists(prev)) {
            val p = io.readBytes(prev)
            if (sha256(p) == want) return PairCopy(p, side, Settled.PREVIOUS)
        }
        return PairCopy(bytes, side, Settled.UNMATCHED)
    }

    /** Where a project file that is put aside is kept (not a name the projects page lists). */
    fun rescueOf(pf: java.io.File, now: Long) = java.io.File(pf.path + ".unpaired-" + now)

    /** Before a project is opened: makes [pf] the project file its side file [side] was written for (see [Settled]). */
    fun settle(pf: java.io.File, side: org.json.JSONObject?, now: Long, io: PairIo = DiskPairIo): Settled {
        val want = stampOf(side) ?: return Settled.NOT_STAMPED
        val prev = prevOf(pf)
        return try {
            if (io.exists(pf) && io.hash(pf) == want) return Settled.PAIRED
            if (!io.exists(prev) || io.hash(prev) != want) return Settled.UNMATCHED
            if (io.exists(pf)) io.copy(pf, rescueOf(pf, now))
            io.copy(prev, pf)
            Settled.PREVIOUS
        } catch (e: Exception) {
            Settled.FAILED
        }
    }
}

/**
 * The side file (`<id>.media.json`) and its backup (`.bak`, the one before the last save): read with the backup as a
 * fall-back, written so that a damaged side file never replaces a whole backup, and – both damaged – kept under rescue
 * names before anything is written over them.
 */
internal object SideFile {
    enum class Read {
        OK,
        /** The side file was damaged; its backup was read. */
        BACKUP,
        /** Both damaged: nothing could be read (see [rescue]). */
        BROKEN,
        /** Neither exists (a project without media links yet). */
        ABSENT,
    }

    fun bakOf(f: java.io.File) = java.io.File(f.path + ".bak")

    /**
     * [f]'s JSON; null when it isn't there or isn't whole. A file that couldn't be read (an I/O error) throws: it is not
     * a damaged one – taken as one, the backup was read and the project went back a save.
     */
    private fun parse(f: java.io.File): org.json.JSONObject? {
        if (!f.isFile) return null
        val text = f.readText()
        return try { org.json.JSONObject(text) } catch (e: org.json.JSONException) { null }
    }

    /** Whether [f] holds a whole side file (false also when it can't be read). */
    fun whole(f: java.io.File) = runCatching { parse(f) }.getOrNull() != null

    /** Throws when a file that is there can't be read (see [parse]): nothing is chosen from a guess. */
    fun read(f: java.io.File): Pair<org.json.JSONObject, Read> {
        val bak = bakOf(f)
        if (!f.exists() && !bak.exists()) return org.json.JSONObject() to Read.ABSENT
        parse(f)?.let { return it to Read.OK }
        parse(bak)?.let { return it to Read.BACKUP }
        return org.json.JSONObject() to Read.BROKEN
    }

    /**
     * Before the side file [f] is replaced: the file there becomes the backup only if it is whole – a damaged one copied
     * over a good backup left no readable file at all – and through a temporary file, so the backup is never half written.
     */
    fun rotate(f: java.io.File) {
        if (f.exists() && whole(f)) ProjectPair.copyAtomic(f, bakOf(f))
    }

    /**
     * Both damaged: copies under names no project reads ([f]`.rescued-`[now], and its backup's), for recovery by hand. A
     * copy already kept with the same content is used – every reading made another – and half a copy is never left. A name
     * already taken (by another damaged file, kept at the same time) is never written over: the next free number is used.
     */
    fun rescue(f: java.io.File, now: Long): List<java.io.File> = listOf(f, bakOf(f)).filter { it.isFile }.mapNotNull { src ->
        runCatching { keptAs(src) ?: rescueCopy(src, now) }.getOrNull()
    }

    /** The rescue copy of [src] with the same content, if there is one (whole copies only: not a cut-short one's `.tmp`). */
    private fun keptAs(src: java.io.File): java.io.File? {
        val prefix = src.name + ".rescued-"
        return src.absoluteFile.parentFile?.listFiles { k -> k.name.startsWith(prefix) && k.name.removePrefix(prefix).toLongOrNull() != null }
            ?.firstOrNull { k -> runCatching { sameContent(src, k) }.getOrDefault(false) }
    }

    /** [src] copied to the first free rescue name from [now] on. The name is taken by creating it, so no two get the same. */
    private fun rescueCopy(src: java.io.File, now: Long): java.io.File {
        var n = now
        while (true) {
            val to = java.io.File(src.path + ".rescued-" + n++)
            if (!to.createNewFile()) continue
            try { DiskPairIo.copy(src, to) } catch (e: Throwable) { to.delete(); throw e }
            return to
        }
    }

    /** Compared as streams, never whole in memory (Files.mismatch needs Android 14). */
    private fun sameContent(a: java.io.File, b: java.io.File): Boolean {
        if (!b.isFile || a.length() != b.length()) return false
        a.inputStream().buffered().use { x ->
            b.inputStream().buffered().use { y ->
                while (true) {
                    val c = x.read()
                    if (c != y.read()) return false
                    if (c < 0) return true
                }
            }
        }
    }
}

/**
 * What media the saved projects refer to, for the code that deletes media files the app keeps (a sound pack's sounds,
 * ProRes intermediates, MotionCam develops). A side file that couldn't be read, or a folder that couldn't be listed,
 * was skipped as if it referred to nothing, and the list looked whole: a closed project's only link to a pack sound
 * (the engine's project file holds only the handle it was read through) then let removing the pack delete that sound.
 * Now the inventory says whether it is whole, and what can't be told is kept.
 */
object MediaRefs {
    /**
     * [uris]: the addresses the readable side files name. [damaged]: the text of side files that read but aren't whole
     * JSON (cut short), searched by name – with the `\/` JSON writes read back as `/`. [unreadable]: files or
     * folders that couldn't be read or listed – the inventory isn't [complete] then, and nothing is deleted on it. A side
     * file that is unreadable garbage (zeros after a power loss) names nothing: only the backup and the versions cover that.
     */
    class Inventory(val uris: Set<String>, val damaged: List<String> = emptyList(), val unreadable: List<java.io.File> = emptyList()) {
        val complete get() = unreadable.isEmpty()

        /** Whether a project may use [uri]: named in a whole side file, or its address or file name is in a damaged one. */
        fun mayUse(uri: String): Boolean {
            if (uri in uris) return true
            if (damaged.isEmpty()) return false
            // (the name as the address writes it – percent-encoded, as in the side file)
            val name = uri.trimEnd('/').substringAfterLast('/')
            return damaged.any { it.contains(uri) || (name.isNotEmpty() && it.contains(name)) }
        }

        /** Whether a project may use a file in the folder at [dirUri]: named under it, or the folder's address is in a damaged side file. */
        fun mayUseUnder(dirUri: String): Boolean {
            val d = dirUri.trimEnd('/')
            return uris.any { it.startsWith("$d/") } || damaged.any { it.contains(d) }
        }

        operator fun plus(more: Collection<String>) = Inventory(uris + more, damaged, unreadable)

        companion object {
            /** A whole inventory of just [uris] (no project uses anything else). */
            fun of(uris: Set<String>) = Inventory(uris)
            /** Nothing could be looked at: nothing is deleted. */
            val UNKNOWN = Inventory(emptySet(), unreadable = listOf(java.io.File("?")))
        }
    }

    /**
     * Whether the media folder at [dirUri] (a project's own: the files unpacked from its package, its develops) must stay
     * when its project is deleted: a project – another one's side file, backup, version or rescued copy, or the [open]
     * project's links – may use a file in it, or that can't be told. Each side file was searched as text for the folder's
     * address, but JSON writes `/` as `\/`, so no side file ever matched it, and the backup a project with a cut-short
     * side file opens from wasn't searched at all: a copy of an imported project lost its media with the original.
     */
    internal fun keepsFolder(projectDir: java.io.File, dirUri: String, open: Collection<String> = emptyList(), io: PairIo = DiskPairIo): Boolean {
        val inv = collect(projectDir, io) + open
        return !inv.complete || inv.mayUseUnder(dirUri)
    }

    /**
     * The media folders under [mediaRoot] – other than project [id]'s own – that [id]'s side files (its side file, backup,
     * rescued copies and versions) link and whose own project is gone ([exists] false): an imported project's folder
     * that stayed when that project was deleted, because a copy of it still linked it. Read before [id]'s files are
     * deleted; once they are, each one [keepsFolder] no longer keeps goes with [id]. Only [id]'s own folder was
     * looked at, so deleting the last copy left the imported media on the phone for good. A folder whose project is
     * there (or is being imported: no side file links it yet) is never one of these.
     *
     * The candidates are found by the folder's address anywhere in the side files' text, but whether a folder is kept
     * ([keepsFolder], [collect]) counts only `media[].uri` – and a damaged side file's text. Today no other field
     * names a file under the media folders. A field that does (added later) must be read in [collect] as well:
     * otherwise a folder this finds is deleted although that field still uses it.
     */
    internal fun foldersLeftTo(id: String, projectDir: java.io.File, mediaRoot: java.io.File, uriOf: (java.io.File) -> String,
                               exists: (String) -> Boolean, io: PairIo = DiskPairIo): List<java.io.File> {
        val own = { f: java.io.File ->
            f.name.startsWith("$id.media.json") ||
                (f.name.endsWith(".media.json") && f.parentFile?.name == id && f.parentFile?.parentFile?.name == "versions")
        }
        val texts = readAll(projectDir, 3, own, io).first.map { it.second.replace("\\/", "/") }
        if (texts.isEmpty()) return emptyList()
        val dirs = try { io.list(mediaRoot) } catch (e: Exception) { return emptyList() }
        return dirs.filter { d ->
            d.isDirectory && d.name != id && !exists(d.name) && uriOf(d).trimEnd('/').let { u -> texts.any { it.contains("$u/") } }
        }
    }

    /**
     * Whether the media file at [uri] (a project's own: a MotionCam develop replaced by a new one) must stay: a project –
     * a side file, backup, version or live rescued copy of any project, or the [open] project's links – may use it, or
     * that can't be told. The develop was kept only if a side file's text contained its address, but JSON writes `/` as
     * `\/`, so no side file ever matched it, and backups and rescued copies weren't searched: developing again deleted
     * the file a copy of the project, or one of its versions, still played.
     */
    internal fun keepsFile(projectDir: java.io.File, uri: String, open: Collection<String> = emptyList(), io: PairIo = DiskPairIo): Boolean {
        val inv = collect(projectDir, io) + open
        return !inv.complete || inv.mayUse(uri)
    }

    private val SIDE = Regex("""(.+)\.media\.json(\.bak)?(\.rescued-\d+)?""")

    /**
     * Whether [f] is a side file (or its backup) whose links count: a project's, an earlier version's, or one kept under a
     * rescue name ([SideFile.rescue], for recovery by hand – its media must still be there then) while its project exists.
     */
    internal fun isSideFile(f: java.io.File): Boolean {
        val m = SIDE.matchEntire(f.name) ?: return false
        return m.groupValues[3].isEmpty() || isLiveRescue(f)
    }

    /** A file kept under a rescue name ([SideFile.rescue]) whose project is still there: one deleted pins nothing. */
    internal fun isLiveRescue(f: java.io.File): Boolean {
        val id = f.name.substringBefore(".media.json", "").ifEmpty { return false }
        return java.io.File(f.parentFile, "$id.fcproj").exists()
    }

    /**
     * Every saved project's side files under [projectDir] – theirs, their backups, their versions' and rescued ones.
     * What a project uses is its `media[].uri`: a new field that names media files must be counted here too (see
     * [foldersLeftTo]). [take]: which of the side files (all of them, unless a caller asks for some projects' only).
     */
    internal fun collect(projectDir: java.io.File, io: PairIo = DiskPairIo, take: (java.io.File) -> Boolean = ::isSideFile): Inventory {
        val (texts, unreadable) = readAll(projectDir, 3, take, io)
        val uris = HashSet<String>()
        val damaged = ArrayList<String>()
        for ((_, text) in texts) {
            val a = try {
                org.json.JSONObject(text).optJSONArray("media")
            } catch (e: org.json.JSONException) {
                damaged += text.replace("\\/", "/"); continue
            } ?: continue
            for (i in 0 until a.length()) a.optJSONObject(i)?.optString("uri")?.takeIf { it.isNotEmpty() }?.let { uris += it }
        }
        return Inventory(uris, damaged, unreadable)
    }

    /**
     * The text of each file [take] accepts under [root], down to [depth] folders (1: the root's own files), and what
     * couldn't be read or listed. A file or folder gone meanwhile (a version pruned, a project deleted) is simply not
     * there; the root missing counts as unreadable – no projects to look at is not the same as none using anything.
     */
    internal fun readAll(root: java.io.File, depth: Int, take: (java.io.File) -> Boolean, io: PairIo = DiskPairIo): Pair<List<Pair<java.io.File, String>>, List<java.io.File>> {
        val texts = ArrayList<Pair<java.io.File, String>>()
        val unreadable = ArrayList<java.io.File>()
        eachText(root, depth, take, io) { f, text -> if (text != null) texts += f to text else unreadable += f; true }
        return texts to unreadable
    }

    /**
     * [readAll] one file at a time: [each] gets each file's text, or null for a file or folder that couldn't be read or
     * listed (gone meanwhile is simply not there, as in [readAll]), and answers whether to go on. Only the text in hand is
     * kept, so a caller looking for a few names can stop once it has them.
     */
    internal fun eachText(root: java.io.File, depth: Int, take: (java.io.File) -> Boolean, io: PairIo = DiskPairIo, each: (java.io.File, String?) -> Boolean) {
        // false once [each] said stop
        fun walk(d: java.io.File, depth: Int, isRoot: Boolean): Boolean {
            val kids = try { io.list(d) } catch (e: Exception) { return if (isRoot || d.exists()) each(d, null) else true }
            for (f in kids) {
                if (f.isDirectory) { if (depth > 1 && !walk(f, depth - 1, false)) return false; continue }
                if (!take(f)) continue
                val text = try { io.readText(f) } catch (e: Exception) { if (f.exists() && !each(f, null)) return false; continue }
                if (!each(f, text)) return false
            }
            return true
        }
        walk(root, depth, true)
    }
}

/** When an autosave runs. */
internal object SavePacing {
    /** A save waits for this long a pause in the changes (every change asks again)… */
    const val QUIET_MS = 1200L
    /** …but never longer than this after the first change not yet saved. */
    const val MAX_WAIT_MS = 5000L

    /**
     * How long a save asked for at [now] waits, the first change not yet saved having come at [firstPending]. Each
     * change put the save off by the whole pause again, so changes coming faster than that (a long grading drag, a run
     * of edits) saved nothing at all until they stopped – and a crash meanwhile took all of it.
     */
    fun delayMs(now: Long, firstPending: Long): Long = minOf(QUIET_MS, (firstPending + MAX_WAIT_MS - now).coerceAtLeast(0L))
}

internal fun SequenceSnap.thumbnailClip(): ClipSnap? = video.asSequence().filter { it.enabled }
    .firstNotNullOfOrNull { track ->
        track.clips.filter { it.enabled && it.item > 0 && it.text == null }.minByOrNull { it.start }
    }
