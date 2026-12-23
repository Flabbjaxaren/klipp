package se.gendut.klipp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** An edit point with a + : the two clips that meet there and when. */
internal data class PlusCut(val left: Long, val right: Long, val track: Int, val time: Float)

/**
 * How visible the + of each edit point is. It fades in and out; an edit that gives a clip a new id, or moves the edit
 * point, is still the same + (it doesn't blink). Those on the timeline from the start are there at once.
 */
internal class PlusFades {
    private class Entry(val cut: PlusCut, val alpha: Animatable<Float, *>, val shown: Boolean)
    private var entries by mutableStateOf<List<Entry>?>(null)

    private fun find(c: PlusCut): Entry? = entries?.let { all ->
        all.firstOrNull { it.cut.left == c.left && it.cut.right == c.right }
            ?: all.firstOrNull { it.cut.track == c.track && (it.cut.right == c.right || kotlin.math.abs(it.cut.time - c.time) < 0.02f) }
    }

    fun alpha(c: PlusCut): Float = find(c)?.alpha?.value ?: 0f

    /** [cuts]: every edit point there is, and whether its + is to be seen now. */
    fun update(cuts: Map<PlusCut, Boolean>, scope: CoroutineScope) {
        val first = entries == null
        val used = HashSet<Any>()
        entries = cuts.map { (c, show) ->
            val old = find(c)?.takeIf { used.add(it) }
            val a = old?.alpha ?: Animatable(if (first && show) 1f else 0f)
            if (old?.shown != show) scope.launch { a.animateTo(if (show) 1f else 0f, tween(if (show) 180 else 90)) }
            Entry(c, a, show)
        }
    }
}
