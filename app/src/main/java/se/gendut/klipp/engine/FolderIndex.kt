package se.gendut.klipp.engine

/**
 * The files of a folder the user picked, by name (lower case), to find missing files in: every file of a name – two
 * subfolders may each hold a C0001.MP4 – with where it lies under the folder and its size. The walk goes a few folder
 * levels down and stops after [LIMIT] entries, counted one by one (one big folder stops it too), and [alive] is asked
 * between folders (it throws when the search is called off).
 */
internal object FolderIndex {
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
    ): Map<String, List<Found>> {
        val out = LinkedHashMap<String, MutableList<Found>>()
        val todo = ArrayDeque<Triple<String, String, Int>>().apply { add(Triple(root, "", 0)) }
        var seen = 0
        while (todo.isNotEmpty() && seen < limit) {
            alive()
            val (folder, under, d) = todo.removeFirst()
            list(folder) { e ->
                if (seen >= limit) return@list false
                seen++
                if (e.dir) { if (d < depth) todo.add(Triple(e.id, under + e.name + "/", d + 1)) }
                else out.getOrPut(e.name.lowercase()) { mutableListOf() } += Found(e.id, under + e.name, e.size)
                true
            }
        }
        return out
    }
}
