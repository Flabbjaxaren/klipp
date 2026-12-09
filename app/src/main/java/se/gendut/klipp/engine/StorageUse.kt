package se.gendut.klipp.engine

import android.content.Context
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File

/**
 * What Klipp's own files take on the phone (proxies, node cache, renders, freeze frames, reversed clips and ProRes
 * conversions, MotionCam develops), and a warning when they pass a size the user sets (Settings → Playback; 20 GB by
 * default, 0 = off) – said when a project is opened.
 */
object StorageUse {
    /**
     * [proxies], [cache], [renders] and [other] (freeze frames, reversed clips, ProRes intermediates, motion analyses, rendered audio effects, the
     * app's temporary files) are made again when needed; [mcraw] are MotionCam develops (made again from their RAW video);
     * [kept] is everything else of the app's – the projects, their own media (an imported package's, pictures, CRAW
     * develops), voice-overs, speech, LUTs, fonts, sound packs: the user's, never cleared (the alpha.14 review's B13: these
     * weren't counted at all).
     */
    class Use(val proxies: Long, val cache: Long, val renders: Long, val other: Long, val mcraw: Long, val free: Long, val kept: Long = 0) {
        val total get() = proxies + cache + renders + other + mcraw + kept
    }

    /** The app's folders that hold only what is made again (counted as proxies, cache, renders, other or MotionCam). */
    private val REMADE = setOf("proxies", "nodecache", "render", "holds", "reversed", "prores", "flow", "mcraw")

    /** Rendered audio effects ([AudioRenders]: "afx-v<version>-d4") – made again, counted as other (the alpha.15 review's F37). */
    private fun remade(f: File) = f.name in REMADE || f.name.startsWith("afx-v")

    /** Blocking (reads the folders). */
    fun use(c: Context): Use {
        fun size(f: File) = f.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        fun dirSize(name: String) = size(File(c.filesDir, name))
        // (every folder counted once: the made-again ones by name, the rest of the app's files as kept)
        val files = c.filesDir.listFiles().orEmpty()
        val kept = files.filter { !remade(it) }.sumOf { size(it) }
        val audioFx = files.filter { it.name.startsWith("afx-v") }.sumOf { size(it) }
        val remadeLeft = dirSize("proxies") - Proxies.size(c) + dirSize("nodecache") - NodeCache.size(c) + dirSize("render") - RenderCache.bytes()
        return Use(
            Proxies.size(c), NodeCache.size(c), RenderCache.bytes(),
            dirSize("holds") + dirSize("reversed") + dirSize("prores") + dirSize("flow") + audioFx + remadeLeft.coerceAtLeast(0) + size(c.cacheDir),
            dirSize("mcraw"),
            runCatching { android.os.StatFs(c.filesDir.path).availableBytes }.getOrDefault(0L),
            kept,
        )
    }

    val LIMITS_GB = listOf(0, 5, 10, 20, 50)
    private fun p(c: Context) = c.getSharedPreferences("klipp", Context.MODE_PRIVATE)
    fun limitGb(c: Context): Int = p(c).getInt("storageWarnGb", 20)
    fun setLimitGb(c: Context, gb: Int) { p(c).edit().putInt("storageWarnGb", gb).apply() }

    /** The warning when Klipp's files take more than the limit, else null. Blocking. */
    fun check(c: Context): String? = warning(limitGb(c), use(c))

    internal fun warning(limitGb: Int, u: Use): String? {
        if (limitGb <= 0 || u.total < limitGb * 1_000_000_000L) return null
        fun gb(b: Long) = b / 1e9
        return Str.t(R.string.storage_warning, gb(u.total), limitGb, gb(u.proxies), gb(u.cache), gb(u.renders), gb(u.mcraw + u.other), gb(u.kept))
    }
}
