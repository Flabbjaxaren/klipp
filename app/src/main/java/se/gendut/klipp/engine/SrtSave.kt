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
        fun matches(uri: Uri, bytes: ByteArray): Boolean
        fun delete(uri: Uri)
    }

    class Resolver(private val c: Context) : Io {
        override fun write(uri: Uri, bytes: ByteArray) { c.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) } }
        override fun length(uri: Uri) = runCatching { c.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1L
        override fun matches(uri: Uri, bytes: ByteArray): Boolean {
            val stream = c.contentResolver.openInputStream(uri) ?: throw java.io.IOException("No SRT input stream")
            return stream.use { input ->
                val buffer = ByteArray(8192)
                var offset = 0
                while (offset < bytes.size) {
                    val n = input.read(buffer, 0, minOf(buffer.size, bytes.size - offset))
                    if (n <= 0) return@use false
                    for (i in 0 until n) if (buffer[i] != bytes[offset + i]) return@use false
                    offset += n
                }
                input.read() == -1
            }
        }
        override fun delete(uri: Uri) { android.provider.DocumentsContract.deleteDocument(c.contentResolver, uri) }
    }

    /**
     * The file name proposed for a caption track: "project – track.srt". What a file system or another computer takes as a
     * path or refuses is "_" (a backslash went through), no dots or spaces at its ends (a dot first hides the file), at
     * most 100 characters before the ending, a pair of surrogates (an emoji) never cut in half.
     */
    fun fileName(project: String, track: String): String = listOf(project, track).filter { it.isNotBlank() }.joinToString(" – ")
        .map { if (it.isISOControl() || it in "/\\:*?\"<>|") '_' else it }.joinToString("")
        .trim(' ', '.').take(100).dropLastWhile { it.isHighSurrogate() }.trimEnd(' ', '.').ifBlank { "captions" } + ".srt"

    /**
     * The SRT waiting in [record] written to [uri] (null: no place picked) whole – read back byte for byte when readable,
     * otherwise checked by length – or the document just made for it removed (R08: a write that
     * failed left an empty or half file). What to say, or null. The record goes once it is saved or its failure said;
     * a cancel in the write (the project closed) removes the document and leaves the SRT waiting. (A15-F35: the cancel
     * left the half document and took the record, nothing said; an unknown length was taken at its word.)
     */
    suspend fun picked(record: File, uri: Uri?, io: Io): String? {
        if (uri == null) {
            withContext(Dispatchers.IO) { record.delete() }
            return null
        }
        val n = try {
            withContext(Dispatchers.IO) {
                val o = JSONObject(record.readText())
                val bytes = (o.get("text") as String).toByteArray(Charsets.UTF_8)
                val count = o.getInt("n")
                require(count > 0 && bytes.isNotEmpty()) { "Invalid SRT data" }
                io.write(uri, bytes)
                val len = io.length(uri)
                if (len >= 0) check(len == bytes.size.toLong()) { "the file is $len bytes, not ${bytes.size}" }
                // A provider can report the expected length while returning stale content.
                // Write-only destinations still require a matching length.
                val matches = try { io.matches(uri, bytes) } catch (e: SecurityException) {
                    if (len < 0) throw e
                    null
                } catch (e: java.io.IOException) {
                    if (len < 0) throw e
                    null
                }
                check(matches != false) { "the file read back isn't what was written" }
                count
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { io.delete(uri) } }
            throw e
        } catch (e: Exception) {
            // (the document is the one the picker just made for this file: nothing else is in it)
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { io.delete(uri) }
                record.delete()
            }
            return Str.t(R.string.projectcontroller_captions_srt_failed, e.message.orEmpty())
        }
        withContext(NonCancellable + Dispatchers.IO) { record.delete() }
        return Str.p(R.plurals.projectcontroller_captions_srt_saved, n, n)
    }
}
