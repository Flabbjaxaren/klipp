package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File

/** A caption track's SRT written to the place picked for it ([ProjectController.srtPicked]). */
internal object SrtSave {
    /** The picked document, through the content resolver ([Resolver]; tests put in their own). */
    interface Io {
        fun write(uri: Uri, bytes: ByteArray)
        /** Its length in bytes; -1 when the provider can't tell. */
        fun length(uri: Uri): Long
        fun read(uri: Uri): ByteArray
        fun delete(uri: Uri)
    }

    class Resolver(private val c: Context) : Io {
        override fun write(uri: Uri, bytes: ByteArray) { c.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) } }
        override fun length(uri: Uri) = runCatching { c.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1L
        override fun read(uri: Uri) = c.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        override fun delete(uri: Uri) { android.provider.DocumentsContract.deleteDocument(c.contentResolver, uri) }
    }

    /**
     * The SRT waiting in [record] written to [uri] (null: no place picked) whole – read back for its length, or for its
     * bytes when the provider can't tell the length – or the document just made for it removed (R08: a write that
     * failed left an empty or half file). What to say, or null. The record goes once it is saved or its failure said;
     * a cancel in the write (the project closed) removes the document and leaves the SRT waiting. (A15-F35: the cancel
     * left the half document and took the record, nothing said; an unknown length was taken at its word.)
     */
    suspend fun picked(record: File, uri: Uri?, io: Io): String? {
        if (!record.exists()) return null
        if (uri == null) { record.delete(); return null }
        val o = runCatching { JSONObject(record.readText()) }.getOrNull() ?: run { record.delete(); return null }
        val bytes = o.optString("text").toByteArray(Charsets.UTF_8)
        val n = o.optInt("n")
        try {
            withContext(Dispatchers.IO) {
                io.write(uri, bytes)
                val len = io.length(uri)
                if (len < 0) check(io.read(uri).contentEquals(bytes)) { "the file read back isn't what was written" }
                else check(len == bytes.size.toLong()) { "the file is $len bytes, not ${bytes.size}" }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { io.delete(uri) } }
            throw e
        } catch (e: Exception) {
            // (the document is the one the picker just made for this file: nothing else is in it)
            runCatching { io.delete(uri) }
            record.delete()
            return Str.t(R.string.projectcontroller_captions_srt_failed, e.message.orEmpty())
        }
        record.delete()
        return Str.p(R.plurals.projectcontroller_captions_srt_saved, n, n)
    }
}
