package se.gendut.klipp.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Backups to a folder the user picked once (Storage Access Framework). Each backup is a NEW file in it (the project's
 * name and the time): nothing is renamed or replaced, so an interrupted backup never touches an earlier one – document
 * providers differ in what they can rename or swap atomically, and none of that is assumed.
 *
 * What was backed up when is kept here (not in the project), with a fingerprint of the project's content, so the
 * projects page can say whether the project has changed since.
 */
object Backups {
    private fun prefs(c: Context) = c.getSharedPreferences("backups", Context.MODE_PRIVATE)

    /** The chosen folder (a tree URI), or null. */
    fun folder(c: Context): Uri? = prefs(c).getString("folder", null)?.let(Uri::parse)

    /** Remembers [tree] and keeps the permission to it across restarts, where the provider allows that. */
    fun setFolder(c: Context, tree: Uri) {
        runCatching { c.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        prefs(c).edit().putString("folder", tree.toString()).apply()
    }

    /**
     * Forgets the folder (it couldn't be reached): the next backup asks for one again. Its grant is not let go – it is
     * the app's, and the same folder may be the export folder, the MotionCam folder or one media were linked again
     * from; a folder that was only away for a while (an SD card taken out) works for those again when it is back.
     */
    fun clearFolder(c: Context) {
        prefs(c).edit().remove("folder").apply()
    }

    /** The folder's name as the provider shows it ("Klipp", "Download" …). */
    fun folderName(c: Context, tree: Uri): String = runCatching {
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        c.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: tree.lastPathSegment?.substringAfterLast(':')?.ifBlank { null } ?: "…"

    /** A new, empty file [name] in the folder. Throws (SecurityException …) when the folder can't be reached any more. */
    fun createIn(c: Context, tree: Uri, name: String): Uri {
        val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        return DocumentsContract.createDocument(c.contentResolver, dir, "application/octet-stream", name)
            ?: throw java.io.IOException("the folder refused a new file")
    }

    /** The last backup of a project: when, its file's name, the project's fingerprint then, and whether all media were in it. */
    data class Last(val time: Long, val file: String, val fingerprint: String, val complete: Boolean)

    fun last(c: Context, id: String): Last? = prefs(c).getString("p:$id", null)?.let { s ->
        runCatching { JSONObject(s).let { Last(it.getLong("time"), it.optString("file"), it.optString("fp"), it.optBoolean("complete", true)) } }.getOrNull()
    }

    fun record(c: Context, id: String, last: Last) {
        prefs(c).edit().putString("p:$id", JSONObject().put("time", last.time).put("file", last.file).put("fp", last.fingerprint).put("complete", last.complete).toString()).apply()
    }

    fun forget(c: Context, id: String) { prefs(c).edit().remove("p:$id").apply() }

    /**
     * An imported LUT or font a project uses, as the fingerprint takes it: its kind ([ProjectResources.LUT] or
     * [ProjectResources.FONT]), its name in the project and its content's SHA-256 (null: no file of that name here).
     */
    data class Resource(val kind: String, val name: String, val sha256: String?)

    /**
     * The imported LUTs and fonts [project] (the engine's project file) and [side] use, each with the fingerprint of
     * its file in [lutDir] or [fontDir] – what a backup packs ([ProjectResources.files]). A LUT or font is the
     * project's look and a backup holds its bytes, but a project names it only: importing another file under the same
     * name changes the look with neither project file changing. [packed] (kind to name → SHA-256) are the bytes a
     * backup actually holds ([ProjectPackage.Written.resourceSha]); they stand for the file here.
     */
    fun resources(project: ByteArray, side: JSONObject?, lutDir: File, fontDir: File,
                  packed: Map<Pair<String, String>, String> = emptyMap()): List<Resource> {
        val refs = ProjectResources.referenced(project, side ?: JSONObject())
        fun of(kind: String, name: String, f: File?) = Resource(kind, name, packed[kind to name] ?: f?.let { sha(it) })
        return refs.luts.map { of(ProjectResources.LUT, it, ProjectResources.lutFile(lutDir, it)) } +
            refs.fonts.map { of(ProjectResources.FONT, it, ProjectResources.fontFile(fontDir, it)) }
    }

    /**
     * Files' fingerprints by path, file, size and time of change: the projects page asks for every project's status at
     * once, and a LUT can be tens of megabytes. (A LUT imported again is written in place; a font is moved in as a new
     * file.)
     */
    private val shas = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 128
    }

    private fun sha(f: File): String? = runCatching {
        val a = java.nio.file.Files.readAttributes(f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
        val key = "${f.absolutePath}|${a.fileKey()}|${a.size()}|${a.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS)}"
        synchronized(shas) { shas[key] }?.let { return@runCatching it }
        ProjectResources.sha256(f).also { synchronized(shas) { shas[key] = it } }
    }.getOrNull()

    /**
     * The project's content as a fingerprint: the engine's project file, the side file without its "meta" (the
     * name and the time of the last save change on every save, even without an edit), and the content of each
     * imported LUT and font it uses ([resources]; by kind and name, so the order they are found in doesn't matter).
     */
    fun fingerprint(project: File, side: JSONObject?, resources: List<Resource> = emptyList()): String {
        val md = MessageDigest.getInstance("SHA-256")
        if (project.exists()) project.inputStream().use { i -> val b = ByteArray(1 shl 16); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return finish(md, side, resources)
    }

    /**
     * The same fingerprint of a project file's bytes as read for a backup ([ProjectPair.forCopy]) – what the backup
     * holds, not the files on disk again (a save between the two reads, or a half-saved project, made them differ).
     */
    fun fingerprint(project: ByteArray, side: JSONObject?, resources: List<Resource> = emptyList()): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(project)
        return finish(md, side, resources)
    }

    private fun finish(md: MessageDigest, side: JSONObject?, resources: List<Resource>): String {
        side?.let { s -> md.update(JSONObject(s.toString()).apply { remove("meta") }.toString().toByteArray(Charsets.UTF_8)) }
        // (nothing for a project without any: its fingerprint is what it was before LUTs and fonts were counted)
        for (r in resources.sortedWith(compareBy({ it.kind }, { it.name }))) {
            md.update("\u0000${r.kind}\u0000${r.name}\u0000${r.sha256 ?: "-"}".toByteArray(Charsets.UTF_8))
        }
        return md.digest().joinToString("") { "%02x".format(it) }.take(32)
    }

    /** What to say about a project's backups. */
    enum class Status { NEVER, CURRENT, CHANGED }

    fun status(last: Last?, fingerprintNow: String): Status = when {
        last == null -> Status.NEVER
        last.fingerprint == fingerprintNow -> Status.CURRENT
        else -> Status.CHANGED
    }
}
