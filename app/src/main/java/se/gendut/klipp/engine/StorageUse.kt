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
    class Use(val proxies: Long, val cache: Long, val renders: Long, val other: Long, val mcraw: Long, val free: Long) {
        val total get() = proxies + cache + renders + other + mcraw
    }

    /** Blocking (reads the folders). */
    fun use(c: Context): Use {
        fun dirSize(name: String) = File(c.filesDir, name).walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        return Use(
            Proxies.size(c), NodeCache.size(c), RenderCache.bytes(),
            dirSize("holds") + dirSize("reversed") + dirSize("prores"),
            dirSize("mcraw"),
            runCatching { android.os.StatFs(c.filesDir.path).availableBytes }.getOrDefault(0L),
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
        return Str.t(R.string.storage_warning, gb(u.total), limitGb, gb(u.proxies), gb(u.cache), gb(u.renders), gb(u.mcraw + u.other))
    }
}
