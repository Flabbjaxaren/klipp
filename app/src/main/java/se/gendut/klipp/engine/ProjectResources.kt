package se.gendut.klipp.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * The LUTs and fonts a project uses that exist only as this app's files (imported by the user). A project names them
 * and holds nothing more: LUTs in the side file ("lut" of the timeline's look and of every grade node), fonts in the
 * engine's project (a caption track's "font", a title's look string "klipp:…;font=…", and the look a caption track
 * keeps while a preset is in use, inside its name). A package without the files opened elsewhere without the LUT – or
 * with another one of the same name – and with plain sans for the text, while it said it was complete. A package
 * carries them ([files], [ProjectPackage.write]); an import puts them in place beside what is here, never over a
 * different file of the same name ([install]), and the project then names what it got ([renameLuts], [renameFonts]).
 * The built-in LUTs and the phone's and the app's own fonts are not files of the project and are never packed.
 */
object ProjectResources {
    const val LUT = "lut"
    const val FONT = "font"
    private const val TITLE = "klipp:"

    /** The names of the imported LUTs and fonts a project uses. */
    data class Refs(val luts: Set<String>, val fonts: Set<String>)

    /**
     * The LUTs and fonts [project] (the engine's project file) and [side] (Klipp's side file) use, but for the
     * built-in ones ([builtInLut], [builtInFont]): those come with every Klipp.
     */
    fun referenced(
        project: ByteArray, side: JSONObject,
        builtInLut: (String) -> Boolean = LutStore::isBuiltIn,
        builtInFont: (String) -> Boolean = { it in Fonts.builtIn || it in Fonts.bundled },
    ): Refs {
        val luts = LinkedHashSet<String>()
        walk(side) { key, v -> if (key == "lut" && v.isNotBlank() && !builtInLut(v)) luts += v; null }
        val fonts = LinkedHashSet<String>()
        strings(String(project, Charsets.UTF_8)) { key, v ->
            for (f in fontsIn(key, v)) if (f.isNotBlank() && !builtInFont(f)) fonts += f
            null
        }
        return Refs(luts, fonts)
    }

    /**
     * What a package carries for [refs]: each LUT from [lutDir] ("Group/Name" is the file Name.cube in the folder
     * Group, as [LutStore] keeps it), each font from [fontDir] (.ttf, else .otf – as [Fonts.typeface] looks). A name
     * with no file here (or one that would lead out of its folder) can't be read: the package lists it as missing.
     */
    fun files(refs: Refs, lutDir: File, fontDir: File): List<ProjectPackage.Resource> =
        refs.luts.map { resource(LUT, it, lutFile(lutDir, it)) } + refs.fonts.map { resource(FONT, it, fontFile(fontDir, it)) }

    private fun resource(kind: String, name: String, f: File?) =
        ProjectPackage.Resource(kind, name, f?.extension?.lowercase().orEmpty(), f?.length() ?: 0L) { f?.takeIf { it.isFile }?.inputStream() }

    internal fun lutFile(dir: File, name: String): File? = File(dir, "$name.cube").takeIf { it.isFile && inside(dir, it) }

    internal fun fontFile(dir: File, name: String): File? =
        if ('/' in name || '\\' in name) null else listOf("ttf", "otf").map { File(dir, "$name.$it") }.firstOrNull { it.isFile && inside(dir, it) }

    private fun inside(dir: File, f: File) = f.canonicalPath.startsWith(dir.canonicalPath + File.separator)

    /** The font names in one of the engine project's strings ([key]: the key it is the value of). */
    private fun fontsIn(key: String?, v: String): List<String> {
        val out = ArrayList<String>(1)
        if (key == "font") out += v
        if (v.startsWith(TITLE)) v.removePrefix(TITLE).split(';').lastOrNull { it.startsWith("font=") }?.let { out += it.removePrefix("font=") }
        if (CaptionStyle.WORD_TAG in v) keptLook(v)?.let { look -> (look["font"] as? String)?.let { out += it } }
        return out
    }

    /** The look a caption track keeps in its name (the "c=" part after the word tag), null without one. */
    private fun keptLook(name: String): Map<String, Any>? =
        name.substringAfter(CaptionStyle.WORD_TAG).split(';').drop(1).lastOrNull { it.startsWith("c=") }?.let { CaptionPresets.decode(it.removePrefix("c=")) }

    // ------------------------------------------------------------------ installing (an import)

    /** What [install] did: per kind, the name in the package → the name here; [created] the files and folders it made. */
    class Installed(val luts: Map<String, String>, val fonts: Map<String, String>, val created: List<File>,
        /** Resources that were not put in place (not a valid LUT or font). */
        val failed: Int)

    /**
     * Puts [res] (an import's unpacked resources) in [lutDir] and [fontDir]. A name not here is written (through a
     * temporary file, renamed into place); one here with the same content is used as it is; one here with other
     * content is never written over – the package's file goes in as "Name - 12ab34cd" (its content's fingerprint),
     * and the project is to name that ([renameLuts], [renameFonts] with the maps returned). [valid] checks a file is a
     * LUT or a font before it goes in. On a failure, what this call made is removed again and the error thrown.
     */
    fun install(res: List<ProjectPackage.UnpackedResource>, lutDir: File, fontDir: File,
                valid: (kind: String, file: File) -> Boolean = { _, _ -> true }): Installed {
        val luts = LinkedHashMap<String, String>()
        val fonts = LinkedHashMap<String, String>()
        val created = ArrayList<File>()
        var failed = 0
        try {
            for (r in res) {
                val got = when (r.kind) {
                    LUT -> if (r.file.extension.equals("cube", true) && valid(LUT, r.file)) installLut(r, lutDir, created) else null
                    FONT -> if (r.file.extension.lowercase() in setOf("ttf", "otf") && valid(FONT, r.file)) installFont(r, fontDir, created) else null
                    else -> continue
                }
                if (got == null) failed++ else (if (r.kind == LUT) luts else fonts)[r.name] = got
            }
        } catch (e: Throwable) {
            remove(created)
            throw e
        }
        return Installed(luts, fonts, created, failed)
    }

    /**
     * Whether a package's [file] is a LUT ([kind] "lut") or a font this phone reads – what [install] puts in place on
     * an import. A font is checked as the ordinary font import checks it ([Fonts.readableFont]): Typeface.createFromFile
     * gives the default typeface for any file that exists instead of failing, so any bytes went in as a font, counted
     * as brought, and the text drew in plain sans.
     */
    fun valid(kind: String, file: File): Boolean = runCatching {
        when (kind) {
            LUT -> file.inputStream().use { LutStore.readCapped(it) }?.let { CubeLut.parseCube(file.nameWithoutExtension, it) } != null
            FONT -> Fonts.readableFont(file)
            else -> false
        }
    }.getOrDefault(false)

    /** Removes what [install] made (files, then the folders it made, if empty). */
    fun remove(created: List<File>) {
        for (f in created.asReversed()) runCatching { f.delete() }
    }

    /** A name part as [LutStore] and [Fonts] make them on import (no folders, no leading dots, 40 characters). */
    private fun clean(s: String) = LutStore.clean(s)

    /**
     * The names to try for [base]: itself, then with the content's fingerprint (40 characters at the most). A made
     * name is one [clean] keeps as it is ("Brand - 12ab34cd"): the project names it, its package carries it, and an
     * import of that package on this phone finds the same file under it. The fingerprint in brackets that imports
     * made before ("Brand (12ab34cd)") was cleaned to another name the next time, so the same file went in again.
     */
    private fun candidates(base: String, sha: String): Sequence<String> = sequence {
        yield(base)
        val tag = sha.take(8)
        yield("${base.take(40 - tag.length - 3).trimEnd()} - $tag")
        for (k in 2..99) yield("${base.take(40 - tag.length - 4 - k.toString().length).trimEnd()} - $tag-$k")
    }

    private val STORED = Regex("[\\p{L}\\p{N} _.()-]{1,40}")

    /**
     * [part] (a package's name for a LUT, its group, or a font) when it can be a name this phone stored that [clean]
     * would change: one an earlier import made with the fingerprint in brackets ("Brand (12ab34cd)"), or one the LUT and
     * font imports kept with a space or dot at its ends ("Look ", " Acme", ".x"). The project names it and its file is
     * here under it, so the identical file is used as it is; nothing is ever written under such a name. Null for a name
     * with other characters or of dots and spaces only ("." and ".." are folders).
     */
    private fun stored(part: String): String? = part.takeIf { STORED.matches(it) && it.any { c -> c != '.' && c != ' ' } }

    /** True when [f] is a file with [sha] (that resource's file, already here). */
    private fun same(f: File, sha: String) = f.isFile && sha256(f) == sha

    private fun installLut(r: ProjectPackage.UnpackedResource, dir: File, created: MutableList<File>): String? {
        val parts = r.name.split('/')
        val group = if (parts.size >= 2) clean(parts[parts.size - 2]) else ""
        val base = clean(parts.last()).ifEmpty { "LUT" }
        val folder = if (group.isEmpty()) dir else File(dir, group)
        if (parts.size <= 2) {
            val g = if (parts.size == 2) stored(parts[0]) else ""
            val c = stored(parts.last())
            if (g != null && c != null && same(File(if (g.isEmpty()) dir else File(dir, g), "$c.cube"), r.sha256)) return r.name
        }
        for (c in candidates(base, r.sha256)) {
            val target = File(folder, "$c.cube")
            if (target.exists()) {
                if (target.isFile && sha256(target) == r.sha256) return if (group.isEmpty()) c else "$group/$c"
                continue
            }
            if (!folder.isDirectory) {
                if (!folder.mkdirs()) throw java.io.IOException("cannot make ${folder.name}")
                created += folder
            }
            put(r.file, target, created)
            return if (group.isEmpty()) c else "$group/$c"
        }
        return null
    }

    private fun installFont(r: ProjectPackage.UnpackedResource, dir: File, created: MutableList<File>): String? {
        val base = clean(r.name).ifEmpty { "Font" }
        val ext = r.file.extension.lowercase()
        stored(r.name)?.let { c -> if (listOf("ttf", "otf").map { File(dir, "$c.$it") }.firstOrNull { it.exists() }?.let { same(it, r.sha256) } == true) return c }
        for (c in candidates(base, r.sha256)) {
            // the file Fonts.typeface would take for the name (.ttf before .otf)
            val here = listOf("ttf", "otf").map { File(dir, "$c.$it") }.firstOrNull { it.exists() }
            if (here != null) {
                if (here.isFile && sha256(here) == r.sha256) return c
                continue
            }
            if (!dir.isDirectory) {
                if (!dir.mkdirs()) throw java.io.IOException("cannot make ${dir.name}")
                created += dir
            }
            put(r.file, File(dir, "$c.$ext"), created)
            return c
        }
        return null
    }

    /** [from] copied to [to] through a temporary file beside it: [to] is either not there or whole. */
    private fun put(from: File, to: File, created: MutableList<File>) {
        val tmp = File(to.parentFile, ".${to.name}.${System.nanoTime()}.part")
        try {
            java.io.FileOutputStream(tmp).use { o -> from.inputStream().use { it.copyTo(o, 1 shl 16) }; o.fd.sync() }
            if (to.exists() || !tmp.renameTo(to)) throw java.io.IOException("cannot write ${to.name}")
            created += to
        } finally {
            tmp.delete()
        }
    }

    /** The side file's LUT names changed as [map] says (in [side] itself). */
    fun renameLuts(side: JSONObject, map: Map<String, String>) {
        if (map.all { it.key == it.value }) return
        walk(side) { key, v -> if (key == "lut") map[v]?.takeIf { it != v } else null }
    }

    /**
     * The engine project's font names changed as [map] says: a "font" value, the font of a title's look string and
     * of a caption track's kept look – nothing else of the file is touched (it is the same bytes when nothing changes).
     */
    fun renameFonts(project: ByteArray, map: Map<String, String>): ByteArray {
        if (map.all { it.key == it.value }) return project
        val text = String(project, Charsets.UTF_8)
        val out = strings(text) { key, v ->
            when {
                key == "font" -> map[v]
                v.startsWith(TITLE) -> TITLE + v.removePrefix(TITLE).split(';').joinToString(";") { p ->
                    if (p.startsWith("font=")) map[p.removePrefix("font=")]?.let { "font=" + it.replace(Regex("[;=]"), "_") } ?: p else p
                }
                CaptionStyle.WORD_TAG in v -> {
                    val head = v.substringBefore(CaptionStyle.WORD_TAG)
                    val tag = v.substringAfter(CaptionStyle.WORD_TAG).split(';')
                    head + CaptionStyle.WORD_TAG + tag.mapIndexed { i, p ->
                        if (i == 0 || !p.startsWith("c=")) p else {
                            val look = CaptionPresets.decode(p.removePrefix("c="))
                            val f = look?.get("font") as? String
                            val to = f?.let { map[it] }
                            if (look == null || to == null) p else "c=" + CaptionPresets.encode(look + ("font" to to))
                        }
                    }.joinToString(";")
                }
                else -> null
            }
        }
        return if (out === text) project else out.toByteArray(Charsets.UTF_8)
    }

    // ------------------------------------------------------------------ JSON walking

    /** Every string in [o] (in objects and arrays below it), with the key it is the value of; [f] may replace it. */
    private fun walk(o: JSONObject, f: (key: String?, value: String) -> String?) {
        for (k in o.keys().asSequence().toList()) when (val v = o.opt(k)) {
            is String -> f(k, v)?.let { o.put(k, it) }
            is JSONObject -> walk(v, f)
            is JSONArray -> walk(v, f)
        }
    }

    private fun walk(a: JSONArray, f: (key: String?, value: String) -> String?) {
        for (i in 0 until a.length()) when (val v = a.opt(i)) {
            is String -> f(null, v)?.let { a.put(i, it) }
            is JSONObject -> walk(v, f)
            is JSONArray -> walk(v, f)
        }
    }

    /**
     * Every string value in the JSON [text], with the key it is the value of (null in an array); [f] may give a new
     * value. Only those strings are written anew – the rest of the text stays as it was, byte for byte (parsing and
     * writing the whole project would change its numbers: org.json reads the engine's large ids as doubles). The same
     * [text] when nothing changed.
     */
    internal fun strings(text: String, f: (key: String?, value: String) -> String?): String {
        var out: StringBuilder? = null
        var copied = 0
        var prev = ' '
        var key: String? = null
        val n = text.length
        var i = 0
        while (i < n) {
            val c = text[i]
            if (c != '"') {
                if (!c.isWhitespace()) prev = c
                i++
                continue
            }
            val start = i
            val sb = StringBuilder()
            i++
            while (i < n && text[i] != '"') {
                if (text[i] == '\\' && i + 1 < n) {
                    when (val e = text[i + 1]) {
                        'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                        'u' -> { sb.append(text.substring(i + 2, minOf(n, i + 6)).toIntOrNull(16)?.toChar() ?: '?'); i += 4 }
                        else -> sb.append(e)
                    }
                    i += 2
                } else {
                    sb.append(text[i]); i++
                }
            }
            val end = minOf(i, n - 1)
            i++
            val s = sb.toString()
            var j = i
            while (j < n && text[j].isWhitespace()) j++
            if (j < n && text[j] == ':') { key = s; prev = '"'; continue }
            val r = f(if (prev == ':') key else null, s)
            prev = '"'
            if (r != null && r != s) {
                val o = out ?: StringBuilder(text.length + 64).also { out = it }
                o.append(text, copied, start).append(quote(r))
                copied = end + 1
            }
        }
        val o = out ?: return text
        o.append(text, copied, n)
        return o.toString()
    }

    private fun quote(s: String): String {
        val b = StringBuilder(s.length + 2).append('"')
        for (c in s) when {
            c == '"' -> b.append("\\\"")
            c == '\\' -> b.append("\\\\")
            c == '\n' -> b.append("\\n")
            c == '\r' -> b.append("\\r")
            c == '\t' -> b.append("\\t")
            c < ' ' -> b.append("\\u%04x".format(c.code))
            else -> b.append(c)
        }
        return b.append('"').toString()
    }

    fun sha256(f: File): String = f.inputStream().use { sha256(it) }

    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        return hex(md.digest())
    }

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
