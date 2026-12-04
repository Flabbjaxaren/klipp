package se.gendut.klipp.engine

/**
 * How a save turned out: [SAVED]; [SKIPPED] – nothing to save (an empty project), a project being opened, or a damaged
 * one held back from being written over; [FAILED] – not written, or only in part: the work is in memory only.
 */
enum class SaveOutcome { SAVED, SKIPPED, FAILED }

/** Leaving the open project (opening another, starting a new one). */
internal object ProjectSwitch {
    /**
     * Whether the open project may be left – thrown out of memory – after its save turned out [outcome]: not when the
     * save failed (the phone's storage full, a write refused), as the work since the last save is then in memory only.
     * The switch went on regardless, and those edits were gone with their undo history.
     */
    fun mayLeave(outcome: SaveOutcome) = outcome != SaveOutcome.FAILED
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

    fun hashOf(f: java.io.File): String? = if (!f.isFile) null else runCatching {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    fun stampOf(side: org.json.JSONObject?): String? = side?.optJSONObject(KEY)?.optString("fcproj")?.takeIf { it.isNotEmpty() }

    private fun readJson(f: java.io.File): org.json.JSONObject? = if (!f.isFile) null else runCatching { org.json.JSONObject(f.readText()) }.getOrNull()

    /** Copies [from] to [to] through a temporary file and an atomic move (never half a file at [to]). */
    fun copyAtomic(from: java.io.File, to: java.io.File) {
        val tmp = java.io.File(to.path + ".tmp")
        from.copyTo(tmp, overwrite = true)
        java.nio.file.Files.move(tmp.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * Before the engine writes [pf]: the project file now on disk is kept as [prevOf] – if it is the one the side file
     * [mf] belongs to (or that one has no stamp). An earlier save that wrote a project file but not its side file leaves
     * the last complete pair's project file in place there.
     */
    fun beforeSave(pf: java.io.File, mf: java.io.File) {
        if (!pf.isFile) return
        val stamp = stampOf(readJson(mf))
        if (stamp == null || stamp == hashOf(pf)) copyAtomic(pf, prevOf(pf))
    }

    /** The side file [side], stamped with the project file [pf] the engine has just written. */
    fun stamp(side: org.json.JSONObject, pf: java.io.File): org.json.JSONObject {
        hashOf(pf)?.let { side.put(KEY, org.json.JSONObject().put("fcproj", it)) }
        return side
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
    }

    /** Where a project file that is put aside is kept (not a name the projects page lists). */
    fun rescueOf(pf: java.io.File, now: Long) = java.io.File(pf.path + ".unpaired-" + now)

    /** Before a project is opened: makes [pf] the project file its side file [side] was written for (see [Settled]). */
    fun settle(pf: java.io.File, side: org.json.JSONObject?, now: Long): Settled {
        val want = stampOf(side) ?: return Settled.NOT_STAMPED
        if (hashOf(pf) == want) return Settled.PAIRED
        val prev = prevOf(pf)
        if (hashOf(prev) != want) return Settled.UNMATCHED
        if (pf.isFile) copyAtomic(pf, rescueOf(pf, now))
        copyAtomic(prev, pf)
        return Settled.PREVIOUS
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
