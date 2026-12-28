package se.gendut.klipp.engine

import java.io.File

/**
 * A project's kept versions on disk (versions/<id>/): each a pair, `<stamp>.media.json` (the side file) and
 * `<stamp>.fcproj` (the project file). A version is listed by its project file, and only with its side file beside it:
 * a version without its side restores without its media links and the app's own data (the alpha.14 review's B02 – the
 * project file was copied to its final name first, the side after, so a failure or a death between left one listed).
 *
 * Kept: both copied to part files, checked for their length, the side published first and the project file last – a
 * death at any point leaves no listed version that isn't whole, and the next keep clears what one left. Older versions
 * are pruned only after the new one is published.
 */
internal object VersionFiles {
    private const val PROJECT = ".fcproj"
    private const val SIDE = ".media.json"
    private const val PART = ".part"

    /** (tests: a copy that fails partway) */
    @Volatile internal var copy: (File, File) -> Unit = { from, to -> from.copyTo(to, overwrite = true) }

    /**
     * Keeps [pf] and [mf] as version [now] in [dir] when the newest is at least [every] ms old; at most [kept] versions
     * are left. True when a version was made. Throws on a failure – nothing of it is left behind then.
     *
     * Versions stamped after [now] (made while the phone's clock was ahead) don't count as the newest, and are the first
     * to go: they stopped every new version until the clock had caught up with them.
     */
    fun keep(dir: File, pf: File, mf: File, now: Long, every: Long, kept: Int): Boolean {
        if (!pf.exists() || !mf.exists()) return false
        if (now - (stamps(dir).filter { it <= now }.maxOrNull() ?: 0L) < every) return false
        dir.mkdirs()
        clean(dir)
        val side = File(dir, "$now$SIDE"); val proj = File(dir, "$now$PROJECT")
        val sideTmp = File(dir, "$now$SIDE$PART"); val projTmp = File(dir, "$now$PROJECT$PART")
        try {
            copy(mf, sideTmp)
            copy(pf, projTmp)
            check(sideTmp.length() == mf.length() && projTmp.length() == pf.length()) { "a version's copy isn't whole" }
            check(sideTmp.renameTo(side)) { "the version's side file couldn't be published" }
            // (the project file last: it is what lists the version)
            check(projTmp.renameTo(proj)) { "the version's project file couldn't be published" }
        } catch (e: Throwable) {
            sideTmp.delete(); projTmp.delete()
            if (!proj.exists()) side.delete()
            throw e
        }
        for (old in stamps(dir).sortedWith(compareBy<Long> { it > now }.thenByDescending { it }).drop(kept)) { File(dir, "$old$PROJECT").delete(); File(dir, "$old$SIDE").delete() }
        return true
    }

    /** The whole versions in [dir] (a project file with its side file), any order. */
    fun stamps(dir: File): List<Long> = dir.listFiles { f -> f.name.endsWith(PROJECT) }.orEmpty().mapNotNull { f ->
        f.name.removeSuffix(PROJECT).toLongOrNull()?.takeIf { File(dir, "$it$SIDE").exists() }
    }

    /** What a cut-short keep left: part files, and side files whose project file never came. */
    private fun clean(dir: File) {
        dir.listFiles()?.forEach { f ->
            if (f.name.endsWith(PART)) f.delete()
            else if (f.name.endsWith(SIDE) && !File(dir, f.name.removeSuffix(SIDE) + PROJECT).exists()) f.delete()
        }
    }
}
