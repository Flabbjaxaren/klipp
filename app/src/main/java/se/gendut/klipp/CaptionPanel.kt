package se.gendut.klipp

import androidx.compose.animation.core.animate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * The captions as one panel. Write lies in the edit page, the other parts in a docked sheet over it – and only one of the
 * two is there at a time. Going from one part to another the new host therefore begins with its upper edge where the old
 * one had its own, and moves it to where it belongs: nothing comes in from the screen's foot, and the timeline isn't seen
 * in between. What is in the panel comes in a little from the side it lies on in the row of tabs. The part that is left
 * goes at once: two parts that can be edited are never there together.
 */

/** How far from the side a part comes in. */
internal val PANEL_TURN = 28.dp

/** What is left of the way from [from] to [to] at [f] (0..1): exact at both ends. */
internal fun panelWay(from: Float, to: Float, f: Float): Float = if (f >= 1f) 0f else (from - to) * (1f - f.coerceAtLeast(0f))

/** How much of a part is seen as it comes in: all of it well before it stands still. */
internal fun turnAlpha(f: Float): Float = (f * 1.5f).coerceIn(0f, 1f)

/** From which side a part comes in: 1 = from the right, where the later parts of the row are. */
internal fun turnSide(from: CaptionsPart, to: CaptionsPart): Int = if (to.ordinal >= from.ordinal) 1 else -1

/** The one panel the captions' five parts are seen as; see the top of the file. */
internal class CaptionPanel(private val state: EditorState) {
    /** The edit page, whose top is Write's upper edge, and the sheet with the other parts, while they are there. */
    var page: LayoutCoordinates? = null
    var sheet: LayoutCoordinates? = null
    /** The sheet's handle (px): its tabs begin under it, Write's at the edge itself. */
    var handlePx = 0f
    /** The part the sheet shows. */
    var part: CaptionsPart = CaptionsPart.EXISTING

    /** Where the edge was (px from the window's top) as Write took over, and the handle under it. */
    private class Edge(val top: Float, val handle: Float, val below: Boolean)
    private var from by mutableStateOf<Edge?>(null)
    /** Write took over from the sheet: it is there at once, and its edge moves. Else it comes up from the page's foot. */
    var joined by mutableStateOf(false)
        private set
    /** How far (0..1) the part shown has come in – and with it the edge, for Write. */
    var seen by mutableFloatStateOf(1f)
        private set
    /** Counts the changes of part: each is run once, by the host that is there. */
    var turns by mutableIntStateOf(0)
        private set
    var side by mutableIntStateOf(1)
        private set
    /** Where a sheet that takes over from Write begins: its height as a part of the window's. */
    private var start: Float? = null

    private fun top(c: LayoutCoordinates?): Float? = c?.takeIf { it.isAttached }?.positionInRoot()?.y

    /** Write's edge is on its way from the sheet's. */
    val joining: Boolean get() = joined && seen < 1f && from != null && (state.captionWriteShown || state.captionWriteLeaving)
    /** On its way up from a lower sheet: what the page has over the edge is still seen. */
    val rising: Boolean get() = joining && from?.below == true

    /** The panel's edge, and its tabs, from Write's own place (px, + = under it). Read in layout and drawing only. */
    fun edge(): Float = if (!joining) 0f else top(page)?.let { panelWay(from!!.top, it, seen) } ?: 0f
    fun tabs(): Float = if (!joining) 0f else edge() + from!!.handle * (1f - seen)

    /** How far over its place Write is, under tabs on their way down from a higher sheet (px). */
    val lifted: Float get() = if (state.captionWriteShown) (-tabs()).coerceAtLeast(0f) else 0f

    /** Another part in the same host. */
    fun turn(from: CaptionsPart, to: CaptionsPart) {
        if (from == to) return
        side = turnSide(from, to)
        seen = 0f
        turns++
    }

    /** Write is about to open. [direct]: a text right from the timeline, which has a way in of its own. */
    fun toWrite(direct: Boolean) {
        if (state.captionWriteShown) return
        start = null
        val at = top(sheet)
        val to = top(page)
        joined = !direct && state.writeMotion.page && at != null && to != null
        if (joined) {
            from = Edge(at!!, handlePx, below = at > to!! + 1f)
            turn(part, CaptionsPart.WRITE)
        } else seen = 1f
    }

    /** Write is about to give way to the sheet, on [part]. */
    fun toSheet(part: CaptionsPart) {
        val p = page?.takeIf { it.isAttached } ?: return
        if (!state.captionWriteShown || !state.writeMotion.page) return
        val window = p.findRootCoordinates().size.height
        if (window <= 0) return
        start = (1f - (p.positionInRoot().y + edge()) / window).coerceIn(0.05f, 1f)
        joined = false
        turn(CaptionsPart.WRITE, part)
    }

    /** The sheet opens: where it begins, or null – it comes up from the window's foot. */
    fun takeStart(): Float? = start.also { start = null }

    /** (goes on from where it is, should its host be made anew) */
    suspend fun run() {
        if (seen < 1f) animate(seen, 1f, animationSpec = writeMove()) { v, _ -> seen = v }
    }
}

/** The part shown, on its way in from its side. */
internal fun Modifier.turning(panel: CaptionPanel): Modifier = graphicsLayer {
    val f = panel.seen
    if (f < 1f) {
        translationX = panel.side * PANEL_TURN.toPx() * (1f - f)
        alpha = turnAlpha(f)
    }
}

private fun DrawScope.panelGround(color: Color, top: Float, bottom: Float) {
    if (bottom <= top) return
    val r = CornerRadius(minOf(28.dp.toPx(), bottom - top))
    drawPath(Path().apply { addRoundRect(RoundRect(0f, top, size.width, bottom, topLeftCornerRadius = r, topRightCornerRadius = r)) }, color)
}

/** Behind the edit page: the panel's ground up to its edge, while that is still over the page. */
internal fun Modifier.panelOver(panel: CaptionPanel, color: Color): Modifier = drawBehind {
    val top = panel.edge()
    // (down behind the page's own round corners)
    if (top < 0f) panelGround(color, top, 28.dp.toPx())
}

/** Behind the tabs: the panel's ground from its edge, while they are on their way. */
internal fun Modifier.panelHead(panel: CaptionPanel, color: Color): Modifier = drawBehind {
    if (panel.joining) panelGround(color, panel.edge() - panel.tabs(), size.height)
}

/** Under Write while it is over its place, still right under its tabs: the panel's ground, not the timeline. */
internal fun Modifier.panelFoot(panel: CaptionPanel, color: Color): Modifier = drawBehind {
    val up = panel.lifted
    // (a pixel more: Write is placed on whole ones)
    if (up > 0f) drawRect(color, Offset(0f, size.height - up - 1f), Size(size.width, up + 1f))
}

// ---------------------------------------------------------------- the style's height

/** Between the transport and the edit page: the handle that sets the picture's height. */
private val PAGE_GAP = 14.dp
/** The timeline's ruler, and the air between it and a panel under it. */
private val RULER = 28.dp
private val RULER_AIR = 8.dp
/** The picture gives up this much of its height at most for the ruler to be seen whole. */
private const val PICTURE_GIVES = 0.15f

/** How high the style's sheet is (the system bar under it not counted), and the picture over it at most. */
internal data class StylePlace(val sheet: Dp, val picture: Dp)

/**
 * The style's sheet never lies over a part of the ruler. There is room for all of it, with air under it – the picture may
 * give way a little for that – or the sheet goes up to the edit page's top, over its tools too: where Write's edge is.
 *
 * [room]: from the picture's top to the system bar at the foot; [set]: the picture's height without the sheet. A picture so
 * tall that the sheet already lies over the page's top leaves the sheet as it is.
 */
internal fun stylePlace(room: Dp, set: Dp, transport: Dp, least: Dp): StylePlace {
    val sheet = CAPTION_STYLE_SHEET
    val picture = minOf(set, room - 8.dp - sheet).coerceAtLeast(least)
    val page = picture + transport + PAGE_GAP
    val short = page + EDIT_ROW_H + RULER + RULER_AIR - (room - sheet)
    return when {
        short <= 0.dp -> StylePlace(sheet, picture)
        short <= picture * PICTURE_GIVES && picture - short >= least -> StylePlace(sheet, picture - short)
        else -> StylePlace(maxOf(sheet, room - page), picture)
    }
}
