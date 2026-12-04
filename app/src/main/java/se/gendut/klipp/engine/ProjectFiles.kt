package se.gendut.klipp.engine

/**
 * How a save turned out: [SAVED]; [SKIPPED] – nothing to save (an empty project), a project being opened, or a damaged
 * one held back from being written over; [FAILED] – not written, or only in part: the work is in memory only.
 */
enum class SaveOutcome { SAVED, SKIPPED, FAILED }

/** Leaving the open project (opening another, starting a new one). */
internal object ProjectSwitch {
    /**
     * Whether the open project may be left – thrown out of memory – after its save turned out [outcome]: not when the
     * save failed (the phone's storage full, a write refused), as the work since the last save is then in memory only.
     * The switch went on regardless, and those edits were gone with their undo history.
     */
    fun mayLeave(outcome: SaveOutcome) = outcome != SaveOutcome.FAILED
}
