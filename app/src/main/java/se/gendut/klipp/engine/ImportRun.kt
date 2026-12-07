package se.gendut.klipp.engine

/**
 * One package import's clean-up: what it makes is registered as it is made ([made]) and removed if the import fails
 * before its project is in place ([inPlace]). From then on the project is the user's: nothing that goes wrong after
 * it (the message, the list's refresh, a cancellation landing as the work hands back) removes anything – and the
 * import isn't told as failed, as it was with its project there.
 */
internal class ImportRun {
    private val made = ArrayList<() -> Unit>()
    @Volatile var isInPlace = false
        private set

    /** [remove] takes away something the import made, should it fail. */
    fun made(remove: () -> Unit) { synchronized(made) { made += remove } }

    /** The project is in place. */
    fun inPlace() { isInPlace = true }

    /**
     * The import stopped on an error or a cancellation: true when it failed – what it made is then removed, the last
     * made first –, false when its project is in place.
     */
    fun failed(): Boolean {
        if (isInPlace) return false
        synchronized(made) { made.asReversed().forEach { runCatching(it) }; made.clear() }
        return true
    }
}
