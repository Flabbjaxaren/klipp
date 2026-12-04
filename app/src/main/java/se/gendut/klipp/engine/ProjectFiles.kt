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
        from.copyTo(tmp, overwrite = true)
        java.nio.file.Files.move(tmp.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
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
        if (!io.exists(pf)) return Prepared.NOTHING
        val side = try {
            if (!io.exists(mf)) null
            else io.readText(mf).let { t -> try { org.json.JSONObject(t) } catch (e: org.json.JSONException) { null } }
        } catch (e: Exception) {
            return Prepared.FAILED
        }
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

    private fun parse(f: java.io.File): org.json.JSONObject? = if (!f.isFile) null else runCatching { org.json.JSONObject(f.readText()) }.getOrNull()

    /** Whether [f] holds a whole side file. */
    fun whole(f: java.io.File) = parse(f) != null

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

    /** Both damaged: copies under names no project reads ([f]`.rescued-`[now], and its backup's), for recovery by hand. */
    fun rescue(f: java.io.File, now: Long): List<java.io.File> = listOf(f, bakOf(f)).filter { it.isFile }.map { src ->
        java.io.File(src.path + ".rescued-" + now).also { runCatching { src.copyTo(it, overwrite = true) } }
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
