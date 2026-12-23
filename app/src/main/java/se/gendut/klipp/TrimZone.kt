package se.gendut.klipp

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtMost
import androidx.compose.ui.unit.dp

/**
 * How much of a clip's ends trims it. The middle [MOVE] always moves the clip: a finger put on a small clip takes hold of
 * the clip, never of an edge. The edges share what is left, and a clip too small for edges one can hit has none (zoomed
 * in, it gets them back).
 */
internal object TrimZone {
    val MOVE = 32.dp
    private val LEAST = 6.dp

    /** The zone inside each end of a clip [width] wide, at most [most]; 0 = the clip only moves. */
    fun inside(width: Dp, most: Dp): Dp = ((width - MOVE) / 2).coerceAtMost(most).let { if (it < LEAST) 0.dp else it }
}
