package se.gendut.klipp.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A project as one file (`.klipp`, a zip): the engine's project, Klipp's side file (media links, grades, names) and
 * the thumbnail, the imported LUTs and fonts the project uses ([ProjectResources]) – and, when chosen, the media files
 * themselves, so the project survives an uninstall or moves to another phone. `klipp.json` says what is inside.
 */
object ProjectPackage {
    const val FORMAT = 1
    const val EXT = "klipp"
    private const val MANIFEST = PackageZip.MANIFEST
    private const val PROJECT = PackageZip.PROJECT
    private const val SIDE = PackageZip.SIDE
    private const val THUMB = PackageZip.THUMB
    /** Free space left on the phone after unpacking (for saving projects and the rest of the app). */
    private const val RESERVE = 100L shl 20

    /** A media file to pack: the engine's item, its name and how to read it (null = not readable, left out). */
    class Media(val item: Long, val name: String, val open: () -> InputStream?)

    /**
     * An imported LUT or font the project uses ([ProjectResources.files]): its [kind] ("lut" or "font"), its [name]
     * in the project, the file's extension and size, and how to read it (null = not readable, left out).
     */
    class Resource(val kind: String, val name: String, val ext: String, val size: Long, val open: () -> InputStream?)

    /**
     * What [write] packed: the media items with their files, those that couldn't be read, and the names of the
     * LUTs and fonts that couldn't go in (no file, or too large for the package's limits), and the SHA-256 of each
     * LUT and font that went in (kind to name), as its bytes were written.
     */
    data class Written(val packed: List<Long>, val unreadable: List<Long>, val missingResources: List<String> = emptyList(),
                       val resourceSha: Map<Pair<String, String>, String> = emptyMap())

    /**
     * Writes the package to [out]. Media are stored without compression (video doesn't shrink, and it's faster);
     * [progress] gets the bytes written so far. Keeps to [PackageLimits] – what [read] and [verify] accept – and throws
     * [PackageTooLarge] before writing anything when the project can't fit (a thumbnail too large is left out).
     * [resources] (the LUTs and fonts the project uses) go in compressed, each with its size and fingerprint; one that
     * can't be read or doesn't fit in what the limits leave for the files that aren't media is left out and listed as
     * missing – the package is then not complete, but it is made (a large LUT never stops an export or a backup).
     */
    internal fun write(
        out: OutputStream, project: ByteArray, side: JSONObject, thumb: ByteArray?, media: List<Media>,
        app: String = "", limits: PackageLimits = PackageLimits(), resources: List<Resource> = emptyList(),
        progress: (Long) -> Unit = {},
    ): Written {
        val packed = ArrayList<Long>()
        val unreadable = ArrayList<Long>()
        var total = 0L
        val items = JSONArray()
        val sideBytes = side.toString().toByteArray(Charsets.UTF_8)
        val thumbIn = thumb?.takeIf { it.size <= limits.maxThumbBytes }
        if (project.size > limits.maxProjectBytes) throw PackageTooLarge("the project file is too large")
        if (sideBytes.size > limits.maxSideBytes) throw PackageTooLarge("the side file is too large")
        // the manifest: about 100 bytes and the name per media file, bounded below
        val rest = limits.maxMetadataBytes - project.size - sideBytes.size - (thumbIn?.size ?: 0)
        val manifestRoom = minOf(limits.maxManifestBytes, rest)
        val mediaNeed = 4096 + media.sumOf { 160L + it.name.length * 4 }
        if (manifestRoom < mediaNeed) throw PackageTooLarge("the project's files are too large")
        if (media.size + 4 > limits.maxEntries) throw PackageTooLarge("too many media files")
        // the LUTs and fonts: about 250 bytes and the name each in the manifest (packed or missing); their files share
        // what is left of the room for everything but media, and the entries
        val resNeed = resources.sumOf { 250L + it.name.length * 8 }
        val listed = manifestRoom >= mediaNeed + resNeed
        var budget = if (listed) rest - mediaNeed - resNeed else 0L
        var entriesLeft = limits.maxEntries - media.size - 4
        val resItems = JSONArray()
        val missingRes = ArrayList<Resource>()
        val resSha = LinkedHashMap<Pair<String, String>, String>()
        PackageOut(out.buffered(1 shl 16)).use { z ->
            fun entry(name: String, bytes: ByteArray) {
                z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry()
                total += bytes.size; progress(total)
            }
            entry(PROJECT, project)
            entry(SIDE, sideBytes)
            thumbIn?.let { entry(THUMB, it) }
            val buf = ByteArray(1 shl 16)
            for ((i, r) in resources.withIndex()) {
                val cap = minOf(limits.maxOtherEntryBytes, budget)
                val input = if (listed && entriesLeft > 0 && r.size in 0..cap) runCatching { r.open() }.getOrNull() else null
                if (input == null) { missingRes += r; continue }
                val path = "res/${r.kind}/${i}_${safeName(r.name)}" + (if (r.ext.isNotEmpty()) ".${r.ext}" else "")
                val md = java.security.MessageDigest.getInstance("SHA-256")
                var written = 0L
                input.use { s ->
                    z.putNextEntry(ZipEntry(path))
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        z.write(buf, 0, n); md.update(buf, 0, n)
                        written += n
                        // (a file that grew since it was measured: what is already written can't be taken back)
                        if (written > cap) throw PackageTooLarge("${r.name} changed while it was packed")
                        total += n; progress(total)
                    }
                    z.closeEntry()
                }
                budget -= written; entriesLeft--
                val sha = ProjectResources.hex(md.digest())
                resSha[r.kind to r.name] = sha
                resItems.put(JSONObject().put("kind", r.kind).put("name", r.name).put("file", path).put("size", written)
                    .put("sha256", sha))
            }
            z.level(Deflater.NO_COMPRESSION)
            for (m in media) {
                val input = runCatching { m.open() }.getOrNull()
                if (input == null) { unreadable += m.item; items.put(JSONObject().put("item", m.item).put("name", m.name)); continue }
                val path = "media/${m.item}_${safeName(m.name)}"
                var written = 0L
                input.use { i ->
                    z.putNextEntry(ZipEntry(path))
                    while (true) {
                        val n = i.read(buf)
                        if (n < 0) break
                        z.write(buf, 0, n)
                        written += n
                        total += n; progress(total)
                        if (total > limits.maxTotalBytes) throw PackageTooLarge("the media are too large")
                    }
                    z.closeEntry()
                }
                packed += m.item
                items.put(JSONObject().put("item", m.item).put("name", m.name).put("file", path).put("size", written))
            }
            z.level(Deflater.DEFAULT_COMPRESSION)
            // "complete": every media file the project uses is inside (only meaningful for a package with media), and
            // every imported LUT and font it uses
            val manifest = JSONObject().put("format", FORMAT).put("app", app).put("media", items)
                .put("withMedia", media.isNotEmpty()).put("complete", unreadable.isEmpty() && missingRes.isEmpty())
            if (unreadable.isNotEmpty()) manifest.put("missing", JSONArray(unreadable))
            if (resources.isNotEmpty()) manifest.put("resources", resItems)
            // the names of those left out only when they fit; their number always (a few bytes, in the 4096 the
            // manifest keeps beyond the media list), so an import still says how many weren't brought
            if (missingRes.isNotEmpty()) manifest.put("missingResourceCount", missingRes.size)
            if (missingRes.isNotEmpty() && listed) manifest.put("missingResources", JSONArray().also { a ->
                for (r in missingRes) a.put(JSONObject().put("kind", r.kind).put("name", r.name))
            })
            entry(MANIFEST, manifest.toString().toByteArray(Charsets.UTF_8))
        }
        return Written(packed, unreadable, missingRes.map { it.name }, resSha)
    }

    /**
     * The package's zip. A new compression level takes a compressor of its own: Android 11's zlib writes a damaged
     * stream when the level of one that has been used is changed ("invalid stored block lengths", also from the default
     * to the fastest level) – on the OnePlus 7 Pro every package with media failed its check (test 606's trial).
     */
    internal class PackageOut(out: OutputStream) : ZipOutputStream(out) {
        /** Between entries only: the entries after are written at [level]. */
        fun level(level: Int) {
            val used = def
            def = Deflater(level, true)
            used.end()
        }
    }

    /** A LUT or font unpacked from a package: its kind and name in the project, its file, its content's fingerprint. */
    class UnpackedResource(val kind: String, val name: String, val file: File, val sha256: String)

    /** A read package: the project, the side file, the thumbnail, and the unpacked media files per item. */
    class Unpacked(val project: ByteArray, val side: JSONObject, val thumb: ByteArray?, val media: Map<Long, File>,
        /** Media files that couldn't be read when the package was made (they are offline in the project). */
        val missing: Int = 0,
        /** The LUTs and fonts the package carries (unpacked only when asked for: [read]'s resDir). */
        val resources: List<UnpackedResource> = emptyList(),
        /** LUTs and fonts the project uses that the package doesn't carry (they couldn't be packed). */
        val missingResources: Int = 0)

    open class NotAPackage(msg: String) : Exception(msg)

    /** A package a newer Klipp made, in a format this one can't read. */
    class NewerFormat(val format: Int) : NotAPackage("made by a newer Klipp (format $format)")

    /**
     * Reads a package from [input]; media files go into [mediaDir] (created). Throws [NotAPackage] if the project,
     * the side file or the manifest is missing, or a media file the manifest lists is missing or not its size, and
     * [NewerFormat] for a format this app can't read (the checks [verify] makes, all but the zip's end record);
     * [PackageTooLarge] past [limits] (the format's, and what this phone's memory holds:
     * [PackageLimits.forHeap]), [NoSpace] when the phone would be left
     * with less than 100 MB free. Paths in the zip never leave [mediaDir], and a file already there is never
     * written over: two entries that come out as the same file name make the package refused. On any failure (or
     * [check] throwing, e.g. a cancelled coroutine) the files this call made are removed again – only those.
     * The LUTs and fonts the package carries go into [resDir] (created) when one is given – each checked against
     * the size and fingerprint the manifest gives – and are passed over otherwise; nothing here installs them
     * ([ProjectResources.install] does).
     */
    internal fun read(
        input: InputStream, mediaDir: File, limits: PackageLimits = PackageLimits.forHeap(),
        check: () -> Unit = {}, progress: (Long) -> Unit = {}, resDir: File? = null,
    ): Unpacked {
        var project: ByteArray? = null
        var side: JSONObject? = null
        var thumb: ByteArray? = null
        var manifest: JSONObject? = null
        val files = HashMap<String, File>()
        val resFiles = HashMap<String, Pair<File, String>>()
        val made = ArrayList<File>()
        var total = 0L
        val buf = ByteArray(1 shl 16)
        var done = false
        try {
            PackageZip(input, limits, check).use { z ->
                while (true) {
                    val e = z.next() ?: break
                    when {
                        e.isDirectory -> Unit
                        e.name == PROJECT -> project = z.readBytes()
                        e.name == SIDE -> side = json(z)
                        e.name == THUMB -> thumb = z.readBytes()
                        e.name == MANIFEST -> manifest = json(z)
                        e.name.startsWith("media/") -> {
                            val name = safeName(e.name.removePrefix("media/"))
                            if (name.isEmpty()) continue
                            if (!mediaDir.isDirectory && !mediaDir.mkdirs()) throw java.io.IOException("cannot make ${mediaDir.name}")
                            val f = File(mediaDir, name)
                            // never written over: Klipp's own packages give every file its item's number, so a name met twice (or one
                            // already in the folder) is not a package Klipp made
                            if (!f.createNewFile()) throw NotAPackage("the media file $name is there twice")
                            made += f
                            f.outputStream().buffered(1 shl 16).use { o ->
                                var sinceCheck = Long.MAX_VALUE
                                while (true) {
                                    // the free space, before the first bytes and every 16 MB after
                                    if (sinceCheck >= 16L shl 20) {
                                        if (mediaDir.usableSpace < RESERVE + buf.size) throw NoSpace()
                                        sinceCheck = 0L
                                    }
                                    val n = z.read(buf)
                                    if (n < 0) break
                                    o.write(buf, 0, n)
                                    sinceCheck += n
                                    total += n; progress(total)
                                }
                            }
                            files[e.name] = f
                        }
                        resDir != null && e.name.startsWith("res/") -> {
                            val name = safeName(e.name.removePrefix("res/").replace('/', '_'))
                            if (name.isEmpty()) continue
                            if (!resDir.isDirectory && !resDir.mkdirs()) throw java.io.IOException("cannot make ${resDir.name}")
                            if (resDir.usableSpace < RESERVE + buf.size) throw NoSpace()
                            val f = File(resDir, name)
                            if (!f.createNewFile()) throw NotAPackage("the file $name is there twice")
                            made += f
                            val md = java.security.MessageDigest.getInstance("SHA-256")
                            f.outputStream().buffered(1 shl 16).use { o ->
                                while (true) {
                                    val n = z.read(buf)
                                    if (n < 0) break
                                    o.write(buf, 0, n); md.update(buf, 0, n)
                                }
                            }
                            resFiles[e.name] = f to ProjectResources.hex(md.digest())
                        }
                        // anything else: passed over by the next z.next() (and counted there)
                    }
                }
            }
            val p = project ?: throw NotAPackage("no project in the file")
            val s = side ?: throw NotAPackage("no side file in the file")
            // Klipp writes the manifest last, after every media file: a zip cut short just past an entry reads to its
            // end without an error (the zip reader takes a cut local header for the end of the entries), and only the
            // missing manifest tells it from a whole package. A file cut later, in the zip's directory, holds every
            // entry and is read whole – its end is checked by [verify] (a write's proof), not here.
            val m = manifest ?: throw NotAPackage("no manifest (cut short, or not made by Klipp)")
            val format = m.optInt("format", 0)
            if (format > FORMAT) throw NewerFormat(format)
            val media = HashMap<Long, File>()
            m.optJSONArray("media")?.let { a ->
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    // a media file that couldn't be read when the package was made has no file (one of "missing")
                    val name = o.optString("file")
                    if (name.isEmpty()) continue
                    val f = files[name] ?: throw NotAPackage("a media file is missing: $name")
                    // (older format-1 manifests give no size)
                    if (o.has("size") && o.optLong("size") != f.length()) throw NotAPackage("a media file is cut short: $name")
                    media[o.optLong("item", -1L).takeIf { it >= 0 } ?: continue] = f
                }
            }
            // the LUTs and fonts: each one listed is there, whole (an older package lists none)
            val resources = ArrayList<UnpackedResource>()
            if (resDir != null) m.optJSONArray("resources")?.let { a ->
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    val name = o.optString("file")
                    if (name.isEmpty()) continue
                    val (f, sha) = resFiles[name] ?: throw NotAPackage("a LUT or font is missing: $name")
                    if (o.optLong("size", -1L) != f.length() || !o.optString("sha256").equals(sha, true)) throw NotAPackage("a LUT or font is damaged: $name")
                    val kind = o.optString("kind")
                    val n = o.optString("name")
                    if (n.isBlank() || n.length > 200 || (kind != ProjectResources.LUT && kind != ProjectResources.FONT)) continue
                    resources += UnpackedResource(kind, n, f, sha)
                }
            }
            done = true
            return Unpacked(p, s, thumb, media, m.optJSONArray("missing")?.length() ?: 0, resources,
                missingResourceCount(m))
        } finally {
            if (!done) for (f in made.asReversed()) runCatching { f.delete() }
        }
    }

    /**
     * How many LUTs and fonts the package couldn't carry: the count the manifest gives (written even when the names
     * didn't fit), or – in a package made before the count – the names it lists.
     */
    private fun missingResourceCount(m: JSONObject): Int =
        maxOf(m.optInt("missingResourceCount", 0), m.optJSONArray("missingResources")?.length() ?: 0).coerceAtLeast(0)

    /**
     * The current entry as JSON, null when it is none. Its bytes are let go before the text is parsed (the parse is
     * the part that takes the memory); text too large to hold or parse is a package too large for this phone.
     */
    private fun json(z: PackageZip): JSONObject? {
        val text = try { String(z.readBytes(), Charsets.UTF_8) } catch (e: OutOfMemoryError) { throw PackageTooLarge("too large for this phone's memory") }
        return try { JSONObject(text) } catch (e: OutOfMemoryError) { throw PackageTooLarge("too large for this phone's memory") } catch (e: Exception) { null } catch (e: StackOverflowError) { null }
    }

    /**
     * Whether the current entry is JSON (an object), read through without being kept: a check needs none of the
     * memory the parsed file takes.
     */
    private fun isJson(z: PackageZip): Boolean = try {
        android.util.JsonReader(z.stream().reader(Charsets.UTF_8)).let { r ->
            // (as forgiving as the parser that reads the file)
            r.isLenient = true
            (r.peek() == android.util.JsonToken.BEGIN_OBJECT).also { if (it) r.skipValue() }
        }
    } catch (e: PackageTooLarge) { throw e } catch (e: InterruptedIOException) { throw e } catch (e: java.io.IOException) { false } catch (e: IllegalStateException) { false }

    /** Not enough free space on the phone to unpack the package. */
    class NoSpace : java.io.IOException("not enough free space")

    /** What [verify] found: [ok], or the first [problem]; [complete] = no media file was missing when it was written. */
    data class Verified(val ok: Boolean, val problem: String? = null, val complete: Boolean = true, val format: Int = 0)

    /**
     * Reads a whole package without unpacking it and checks that it is whole: the project, side file and manifest are
     * there, the format is one this app can read, and every media file the manifest lists is there with its size.
     * A cut-off or damaged zip is not ok, nor one past the format's [PackageLimits] (which every [read] would refuse).
     * The side file is read through, not kept: checking a package takes no more memory for a large project.
     */
    internal fun verify(input: InputStream, limits: PackageLimits = PackageLimits(), check: () -> Unit = {}): Verified {
        var project = false
        var side = false
        var manifest: JSONObject? = null
        val sizes = HashMap<String, Long>()
        val buf = ByteArray(1 shl 16)
        // the zip's end record (the last 22 bytes – Klipp writes no comment): a file cut short after its last entry
        // still reads entry by entry, but has no end
        val tail = Tail(input)
        try {
            PackageZip(tail, limits, check).use { z ->
                while (true) {
                    val e = z.next() ?: break
                    var n = 0L
                    if (e.name == MANIFEST) {
                        manifest = json(z)
                    } else if (e.name == SIDE) {
                        side = isJson(z)
                    } else {
                        while (true) { val r = z.read(buf); if (r < 0) break; n += r }
                        if (e.name == PROJECT) project = n > 0
                        sizes[e.name] = n
                    }
                }
                // the rest (the zip's directory and end) straight from the source, past the zip reader's buffer
                while (tail.read(buf) >= 0) Unit
            }
        } catch (e: java.io.IOException) {
            return Verified(false, "damaged (${e.message ?: e.javaClass.simpleName})")
        }
        if (!tail.endsWithEndRecord()) return Verified(false, "cut short (no end of the zip)")
        val m = manifest ?: return Verified(false, "no manifest")
        if (!project) return Verified(false, "no project")
        if (!side) return Verified(false, "no side file")
        val format = m.optInt("format", 0)
        if (format > FORMAT) return Verified(false, "made by a newer Klipp (format $format)", format = format)
        val a = m.optJSONArray("media") ?: JSONArray()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val f = o.optString("file")
            if (f.isEmpty()) continue
            val got = sizes[f] ?: return Verified(false, "a media file is missing: $f", format = format)
            if (o.has("size") && o.optLong("size") != got) return Verified(false, "a media file is cut short: $f", format = format)
        }
        val r = m.optJSONArray("resources") ?: JSONArray()
        for (i in 0 until r.length()) {
            val o = r.optJSONObject(i) ?: continue
            val f = o.optString("file")
            if (f.isEmpty()) continue
            val got = sizes[f] ?: return Verified(false, "a LUT or font is missing: $f", format = format)
            if (o.optLong("size", -1L) != got) return Verified(false, "a LUT or font is cut short: $f", format = format)
        }
        return Verified(true, complete = m.optBoolean("complete", true), format = format)
    }

    /** Passes [src] through and keeps its last 22 bytes. */
    private class Tail(private val src: InputStream) : InputStream() {
        private val last = ByteArray(22)
        private var count = 0L
        private fun keep(b: Int) { last[(count % 22).toInt()] = b.toByte(); count++ }
        override fun read(): Int = src.read().also { if (it >= 0) keep(it) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = src.read(b, off, len).also { n -> for (i in 0 until n) keep(b[off + i].toInt() and 0xFF) }
        override fun close() = src.close()
        /** The last 22 bytes start with the end record's signature (50 4B 05 06). */
        fun endsWithEndRecord(): Boolean {
            if (count < 22) return false
            val start = (count % 22).toInt()
            fun at(i: Int) = last[(start + i) % 22].toInt() and 0xFF
            return at(0) == 0x50 && at(1) == 0x4B && at(2) == 0x05 && at(3) == 0x06
        }
    }

    /**
     * A file name without directories or odd characters (kept readable), at most 120 characters: a longer name is cut in
     * its stem, so its extension stays (the engine picks the reader for some sound formats by it).
     */
    fun safeName(name: String): String {
        val s = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^A-Za-z0-9._ ()åäöÅÄÖ-]"), "_").trimStart('.')
        if (s.length <= 120) return s
        val dot = s.lastIndexOf('.')
        val ext = if (dot > 0 && s.length - dot <= 9) s.substring(dot) else ""
        return s.take(120 - ext.length) + ext
    }

    /** The side file for the unpacked project: media links point to the unpacked files ([media], as URIs). */
    fun relinked(side: JSONObject, media: Map<Long, String>): JSONObject = relink(JSONObject(side.toString()), media)

    /**
     * [relinked] done in [side] itself (returned): an import has no use for the side file as it was packed, and a copy
     * is its text and its parsed form once more – for a large project the most memory the whole import takes.
     */
    fun relink(side: JSONObject, media: Map<Long, String>): JSONObject {
        val o = side
        val a = o.optJSONArray("media") ?: JSONArray()
        val seen = HashSet<Long>()
        for (i in 0 until a.length()) {
            val m = a.optJSONObject(i) ?: continue
            val id = m.optLong("item", -1L)
            media[id]?.let { m.put("uri", it); seen += id }
        }
        for ((id, u) in media) if (id !in seen) a.put(JSONObject().put("item", id).put("uri", u))
        o.put("media", a)
        return o
    }
}
