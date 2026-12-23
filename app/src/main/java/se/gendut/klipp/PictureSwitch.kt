package se.gendut.klipp

import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerPlan

internal object PictureSwitch {
    fun routeChanged(a: LayerFx?, b: LayerFx?): Boolean =
        (a?.hasAlpha == true) != (b?.hasAlpha == true) ||
            ((a?.blend ?: BlendMode.NORMAL) == BlendMode.NORMAL) != ((b?.blend ?: BlendMode.NORMAL) == BlendMode.NORMAL)

    // Compare both plans at the same instant. Walking across a cut is not an edit.
    fun needed(old: LayerPlan?, next: LayerPlan?, at: Double, surfaceChanges: Boolean,
               changed: (Long) -> Boolean = { false }): Boolean {
        if (old == null || next == null) return false
        // Another blend elsewhere can keep the same texture through this change.
        if (surfaceChanges || old.layers.any { it.at(at)?.clip?.id?.let(changed) == true }) return true
        fun moved(a: LayerPlan, b: LayerPlan): Boolean {
            val id = a.layers.lastOrNull()?.at(at)?.clip?.id ?: return false
            return (0 until b.layers.lastIndex).any { b.layers[it].at(at)?.clip?.id == id } ||
                b.overlays.any { it.clip?.id == id && it.shows(at, 5e-4) }
        }
        return moved(old, next) || moved(next, old)
    }

    // Allow a submitted buffer to reach the display. Start over if any layer falls behind.
    class Gate {
        private var frames = 0
        fun done(elapsedMs: Long, moved: Boolean, main: Boolean, layers: Boolean): Boolean {
            frames = if (main && layers) frames + 1 else 0
            return moved || elapsedMs >= 1500 || frames >= 3
        }
    }
}
