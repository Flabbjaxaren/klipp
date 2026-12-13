package se.gendut.klipp

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.Film

/** A preview frame for the film browser: the clip's frame with [film] in place of the node's film. */
typealias FilmPreview = suspend (film: Film) -> ImageBitmap?

/** One card of the film browser: what it shows ([film]), its name, a line under it, the group's name over the first. */
class FilmCardItem(val key: String, val label: String, val sub: String?, val film: Film, val group: String?)

/**
 * A strip of cards like the LUT browser – each the current frame through that film (or paper), made in the
 * background as the cards come into view. Tap = use it; hold = see it on the big picture while the finger is down
 * ([onHold] with the film, then null on release), without changing the grade.
 */
@Composable
fun FilmBrowser(
    items: List<FilmCardItem>,
    selected: String?,
    preview: FilmPreview?,
    onPick: (FilmCardItem) -> Unit,
    onHold: (Film?) -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
    /**
     * This many cards across the strip's width, edge to edge (the color page's film tool: three, as the LUT grid): the
     * names centered, the ring alone marking the one in use, each group's name in the text's own gray.
     */
    across: Int? = null,
) {
    val start = items.indexOfFirst { it.key == selected }.coerceAtLeast(0)
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (start - 1).coerceAtLeast(0))
    val grouped = items.any { it.group != null }
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxWidth()) {
        val gap = if (across != null) 6.dp else 10.dp
        val w = if (across != null) (maxWidth - gap * (across - 1)) / across else 112.dp
        Column {
            // across: the name of the group the first card in view belongs to, over the strip (it follows the scrolling)
            if (across != null && grouped) {
                val at by androidx.compose.runtime.remember(items) {
                    androidx.compose.runtime.derivedStateOf { (list.firstVisibleItemIndex downTo 0).firstNotNullOfOrNull { items.getOrNull(it)?.group }.orEmpty().replaceFirstChar { c -> c.uppercase() } }
                }
                Text(at, color = K.OnSurfaceVar, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 6.dp).testTag("$tag:group"))
            }
            LazyRow(
                Modifier.fillMaxWidth().testTag(tag), state = list, contentPadding = PaddingValues(horizontal = if (across != null) 0.dp else 14.dp),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                items(items.size, key = { items[it].key }) { i ->
                    val it = items[i]
                    FilmCard(it, it.key == selected, preview, { onPick(it) }, onHold, "$tag:${it.key}", w, plain = across != null, groupLine = across == null)
                }
            }
        }
    }
}

@Composable
private fun FilmCard(
    item: FilmCardItem, on: Boolean, preview: FilmPreview?, onTap: () -> Unit, onHold: (Film?) -> Unit, tag: String,
    width: androidx.compose.ui.unit.Dp = 112.dp,
    /** The color page's look: the name centered, no check on the one in use, the group's name gray. */
    plain: Boolean = false,
    /** The line for the group's name over the card (left out when no card of the strip has a group). */
    groupLine: Boolean = true,
) {
    val haptics = rememberHaptics()
    val img by produceState<ImageBitmap?>(null, item.film, preview) { value = preview?.invoke(item.film) }
    // (the latest callbacks: the gesture detector lives on with the card)
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val film by rememberUpdatedState(item.film)
    val shape = RoundedCornerShape(if (plain) 12.dp else 10.dp)
    // held: the film is only being tried on the big picture – a dashed frame and a "Preview" mark, unlike the chosen
    // card's solid one
    var holding by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Column(Modifier.width(width)) {
        if (groupLine) Text(
            item.group ?: "", color = K.Primary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false,
            overflow = TextOverflow.Visible, modifier = Modifier.fillMaxWidth().padding(start = 2.dp, bottom = 3.dp),
        )
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(shape).background(K.SurfaceHigh)
                .then(if (on && !holding) Modifier.border(2.dp, K.Primary, shape) else Modifier)
                .then(if (holding) Modifier.drawWithContent {
                    drawContent()
                    val w = 2.5.dp.toPx()
                    drawRoundRect(androidx.compose.ui.graphics.Color.White, topLeft = androidx.compose.ui.geometry.Offset(w / 2, w / 2),
                        size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w), cornerRadius = androidx.compose.ui.geometry.CornerRadius(10.dp.toPx()),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(w, pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 4.dp.toPx()))))
                } else Modifier)
                .pointerInput(Unit) {
                    var held = false
                    detectTapGestures(
                        onPress = {
                            held = false
                            tryAwaitRelease()
                            if (held) { held = false; holding = false; hold(null) }
                        },
                        onLongPress = { held = true; holding = true; haptics.tick(); hold(film) },
                        onTap = { tap() },
                    )
                }
                .testTag(tag),
            contentAlignment = Alignment.Center,
        ) {
            val i = img
            if (i != null) Image(i, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(item.label, color = K.OnSurfaceVar, fontSize = 11.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(6.dp))
            if (holding) Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).clip(RoundedCornerShape(8.dp)).background(K.Bg.copy(alpha = 0.75f))
                    .padding(horizontal = 6.dp, vertical = 2.dp).testTag("$tag:preview"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Ic.Eye, null, tint = androidx.compose.ui.graphics.Color.White, modifier = Modifier.size(12.dp))
                Text(androidx.compose.ui.res.stringResource(R.string.film_card_preview), color = androidx.compose.ui.graphics.Color.White, fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(start = 3.dp))
            }
            if (on && !holding && !plain) Box(
                Modifier.align(Alignment.TopEnd).padding(4.dp).size(18.dp).clip(RoundedCornerShape(9.dp)).background(K.Primary),
                contentAlignment = Alignment.Center,
            ) { Icon(Ic.Check, null, tint = K.Surface, modifier = Modifier.size(12.dp)) }
        }
        val align = if (plain) TextAlign.Center else TextAlign.Start
        Text(
            item.label, color = if (on) K.OnSurface else K.OnSurfaceVar, fontSize = if (plain) 11.sp else 12.sp, fontWeight = if (on) (if (plain) FontWeight.Bold else FontWeight.SemiBold) else FontWeight.Normal,
            maxLines = if (plain) 2 else 1, overflow = TextOverflow.Ellipsis, textAlign = align, modifier = Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp),
        )
        if (item.sub != null) Text(
            item.sub, color = K.Outline, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = align,
            modifier = Modifier.fillMaxWidth().padding(start = 2.dp, end = 2.dp),
        )
    }
}

/**
 * The film browser's card pictures, kept for the session (about 24 MB): a strip closed and opened again, another
 * tab or the editor reopened show them at once while the frame (clip and playhead to ½ s), the rest of the grade and the
 * film stay the same. Before, every card was baked again (one at a time) each time the strip came back.
 */
object FilmPreviewCache {
    data class Key(val where: String, val base: se.gendut.klipp.engine.ClipGrade, val node: Int, val film: Film, val detail: Boolean)

    private val cache = object : android.util.LruCache<Key, ImageBitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: Key, value: ImageBitmap) = value.width * value.height * 4
    }

    fun get(k: Key): ImageBitmap? = cache.get(k)
    fun put(k: Key, v: ImageBitmap) { cache.put(k, v) }
}
