package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/**
 * The color page as the app lays it out, without an engine: the top bar, the picture's card with the color page's
 * tools over it (and its scrub, kept inside the clip), the transport, the page, and undo and redo over the corner.
 */
@Composable
internal fun ColorScreen(st: EditorState, gs: GradeState, clips: List<ColorClip>, timeline: @Composable () -> Unit = { Text("tidslinje") }) {
    val dock = androidx.compose.runtime.remember { ColorDock() }
    Box(Modifier.fillMaxSize().background(K.Bg)) {
        Column {
            TopBar({ 1f }, {}, {}, {})
            Box(
                Modifier.fillMaxWidth().height(214.dp).padding(start = 8.dp, end = 8.dp, top = 4.dp).clipToBounds().background(Color.Black)
                    .monitorTouch(
                        st, enabled = gs.pick == null && gs.compare == null && gs.windowEdit == null, haptics = rememberHaptics(), onTier = {}, onDoubleTap = {},
                        within = { currentColorClip(clips, st)?.let { it.start..(it.end - 1f / FPS) } },
                    ).testTag("monitorArea"),
            ) { ColorViewerTools(st, gs, clips, se.gendut.klipp.engine.Look.NONE, onFullscreen = {}) }
            Transport(st)
            // (the bar lies over the page's bottom 84 dp, as in the app)
            CompositionLocalProvider(LocalBarSpace provides 84.dp, LocalColorDock provides dock) { ColorPage(st, gs, clips, timeline = timeline) }
        }
        // undo and redo with the dock beside them, where the selected tool's main control lies (as App puts them)
        androidx.compose.foundation.layout.Row(Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            // (beside the tools' rail while a node's tools show)
            if (dock.tools) androidx.compose.foundation.layout.Spacer(Modifier.width(ToolRailWidth))
            UndoRedo(st, {}, {}, inPanel = dock.tools)
            androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
            ColorDockContent(dock, Modifier.weight(1f))
        }
        // the scope floats over the whole screen, as App puts it
        if (gs.scopeKind > 0) currentColorClip(clips, st)?.let { c ->
            FloatingScope(gs.pictureBounds, ScopePlace.aspectOf(gs.scopeKind)) { m -> Scopes(c, st, gs, gs.scopeKind, se.gendut.klipp.engine.Look.NONE, m) }
        }
    }
}
