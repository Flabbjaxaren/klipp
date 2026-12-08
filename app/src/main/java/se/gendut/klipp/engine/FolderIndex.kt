package se.gendut.klipp.engine

/**
 * The files of a folder the user picked, by name (lower case), to find missing files in: every file of a name – two
 * subfolders may each hold a C0001.MP4 – with where it lies under the folder and its size. The walk goes a few folder
 * levels down and stops after [LIMIT] entries, counted one by one (one big folder stops it too), and [alive] is asked
 * between folders (it throws when the search is called off).
 */
object FolderIndex {
    const val LIMIT = 20_000
    const val DEPTH = 4

    /** One entry of a folder as listed: its id (to list it, or to make its address), name, whether a folder, size. */
    class Entry(val id: String, val name: String, val dir: Boolean, val size: Long?)

    /** A file found: its id, its path under the picked folder ("Day 2/A001/C0001.MP4") and its size when known. */
    data class Found(val id: String, val path: String, val size: Long?)

    /**
     * Walks the folder [root] breadth first. [list] lists one folder, giving each entry to its callback until that
     * answers false (it stops reading the folder there).
     */
    fun build(
        root: String,
        limit: Int = LIMIT,
        depth: Int = DEPTH,
        alive: () -> Unit = {},
        list: (folder: String, each: (Entry) -> Boolean) -> Unit,
    ): Map<String, List<Found>> = walk(root, limit, depth, alive, list).files

    /**
     * What a walk found and how far it got: [atLimit] – it stopped after [LIMIT] entries; [tooDeep] – folders below
     * [DEPTH] levels were left out. Either way a missing file may lie where it didn't look – said, not taken for
     * "not there" (the alpha.14 review's F04).
     */
    class Walk(val files: Map<String, List<Found>>, val entries: Int, val atLimit: Boolean, val tooDeep: Boolean)

    /** As [build], with how far the walk got. */
    fun walk(
        root: String,
        limit: Int = LIMIT,
        depth: Int = DEPTH,
        alive: () -> Unit = {},
        list: (folder: String, each: (Entry) -> Boolean) -> Unit,
    ): Walk {
        val out = LinkedHashMap<String, MutableList<Found>>()
        val todo = ArrayDeque<Triple<String, String, Int>>().apply { add(Triple(root, "", 0)) }
        var seen = 0
        var atLimit = false
        var tooDeep = false
        while (todo.isNotEmpty()) {
            if (seen >= limit) { atLimit = true; break }
            alive()
            val (folder, under, d) = todo.removeFirst()
            list(folder) { e ->
                if (seen >= limit) { atLimit = true; return@list false }
                seen++
                if (e.dir) { if (d < depth) todo.add(Triple(e.id, under + e.name + "/", d + 1)) else tooDeep = true }
                else out.getOrPut(e.name.lowercase()) { mutableListOf() } += Found(e.id, under + e.name, e.size)
                true
            }
        }
        return Walk(out, seen, atLimit, tooDeep)
    }

    /**
     * The files that may be a missing file of these [names] (as it was imported, as it is named in the project): every
     * file of either name, those of the file's own [size] first – the engine's check reads each one's start and end.
     */
    fun candidates(index: Map<String, List<Found>>, names: List<String>, size: Long?): List<Found> =
        names.map { it.lowercase() }.distinct().flatMap { index[it].orEmpty() }.distinctBy { it.id }
            .sortedBy { if (size != null && it.size == size) 0 else 1 }
}

/**
 * A missing file the picked folder had only other files of the same name for – none passed the engine's check that it
 * is the file the project was made with (its content's fingerprint, length, picture size and rate). Asked: one of
 * [files] linked anyway (a converted copy of the same take), or the file left missing.
 */
data class RelinkDoubt(
    val item: Long, val name: String, val size: Long?, val duration: Double, val files: List<Pair<FolderIndex.Found, android.net.Uri>>,
    /** The project load it was found in (ProjectController.projectEpoch): another project's item numbers are other media. */
    val epoch: Long = 0,
)
