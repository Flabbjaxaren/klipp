package se.gendut.klipp.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import se.gendut.klipp.R
import se.gendut.klipp.Str

/**
 * Where exports are saved: Movies/Klipp (null) or a folder the user chose with the system's folder picker (a document
 * tree this app holds a lasting write grant for). One place for every project, kept in the preferences.
 */
object ExportPlace {
    private const val KEY = "tree"
    private fun prefs(c: Context) = c.getSharedPreferences("export_place", Context.MODE_PRIVATE)

    /** The chosen folder, or null for Movies/Klipp (observable: the export dialog shows it). */
    var tree by mutableStateOf<Uri?>(null)
        private set
    private var loaded = false

    fun load(c: Context): Uri? {
        if (!loaded) { loaded = true; tree = prefs(c).getString(KEY, null)?.let(Uri::parse) }
        return tree
    }

    /**
     * [uri] (a tree from the folder picker) becomes the place, or Movies/Klipp again when null. The old folder's grant
     * is kept: a lasting grant belongs to the app, not to this choice, and the same folder may be the backup folder,
     * the MotionCam folder, one media were linked again from, or where an export is being written right now – letting
     * it go took all of those away. The grant is taken first: when that fails, the place stays as it was.
     */
    fun choose(c: Context, uri: Uri?) {
        load(c)
        if (uri != null) c.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        prefs(c).edit().apply { if (uri == null) remove(KEY) else putString(KEY, uri.toString()) }.apply()
        tree = uri
    }

    /** The chosen folder if it can still be written to (the grant kept: not taken back, the card not gone). */
    fun usable(c: Context): Uri? {
        val t = load(c) ?: return null
        return t.takeIf { c.contentResolver.persistedUriPermissions.any { p -> p.uri == t && p.isWritePermission } }
    }

    /** The folder as people know it: "Movies/Klipp", "DCIM/Exports", an SD card's "1A2B-3C4D/Film" … */
    fun label(c: Context, uri: Uri? = load(c)): String {
        if (uri == null) return Str.t(R.string.exportui_place_default)
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        if (uri.authority == "com.android.externalstorage.documents" && id != null) {
            val volume = id.substringBefore(':')
            val path = id.substringAfter(':', "").trim('/')
            return when {
                volume == "primary" -> path.ifEmpty { Str.t(R.string.exportui_place_phone) }
                else -> if (path.isEmpty()) volume else "$volume/$path"
            }
        }
        // A cloud document provider may block indefinitely. The export receipt
        // must never wait for it on the UI thread.
        // A worker can replace both entries between two getString calls.
        val cached = prefs(c).all
        val name = if (cached["labelTree"] == uri.toString()) cached["label"] as? String else null
        return name ?: id ?: uri.toString()
    }

    /** Resolve the friendly name from the picker on an IO worker. */
    internal fun resolveLabel(c: Context, uri: Uri?): String {
        if (uri == null || uri.authority == "com.android.externalstorage.documents") return label(c, uri)
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return label(c, uri)
        val resolved = runCatching {
            val doc = DocumentsContract.buildDocumentUriUsingTree(uri, id)
            c.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return label(c, uri)
        if (tree == uri) prefs(c).edit().putString("labelTree", uri.toString()).putString("label", resolved).apply()
        return resolved
    }

    /**
     * Where a saved export's file is (its uri), for "Saved to …": the folder it lies in, from its own address – it was
     * named by the place chosen now, which may have changed since the file was made (A15-F38).
     */
    fun labelOf(c: Context, file: Uri?): String {
        if (file != null && file.authority == android.provider.MediaStore.AUTHORITY && "audio" in file.pathSegments)
            return Str.t(R.string.sound_place)
        if (file == null || file.authority == android.provider.MediaStore.AUTHORITY) return Str.t(R.string.exportui_place_default)
        val doc = runCatching { DocumentsContract.getDocumentId(file) }.getOrNull()
        // the phone's storage and SD cards: the document's own path, less its name
        if (file.authority == "com.android.externalstorage.documents" && doc != null && ':' in doc) {
            val folder = doc.substringBefore(':') + ":" + doc.substringAfter(':').substringBeforeLast('/', "")
            return label(c, DocumentsContract.buildTreeDocumentUri(file.authority, folder))
        }
        // another provider: the folder chosen when it was made (the document was made in the tree's own folder)
        val tree = runCatching { DocumentsContract.getTreeDocumentId(file) }.getOrNull() ?: return label(c)
        return label(c, DocumentsContract.buildTreeDocumentUri(file.authority, tree))
    }
}
