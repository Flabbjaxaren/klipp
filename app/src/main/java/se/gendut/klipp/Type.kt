package se.gendut.klipp

import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import androidx.compose.ui.unit.sp

/**
 * The interface's type. One plain face for everything (Google Sans Flex), one very heavy face for the large headings
 * (Roboto Flex at weight 1000) and a monospaced one for timecodes (JetBrains Mono, already among the title fonts).
 *
 * The screens were laid out for the phone's own face, and a text must be as wide here as it was there – a wider face
 * cuts labels, breaks rows and pushes the last line out of a dialog. So the plain face is set a little narrower per
 * weight ([Type.flex]): measured over all of the app's strings its text is within a percent or two of the same text
 * in the phone's face, and every size and weight the screens ask for is kept as it is. The heavy face is wider than
 * what it replaces; a heading on one line shrinks to its room instead of being cut ([Text]).
 *
 * The screens keep writing `Text(…, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)`: the [Text] below is the one
 * they call, and it gives the text the interface's face. A caller that gives its own font (a title font's preview)
 * is left exactly as it is.
 */
object Type {
    /**
     * The plain face at the weight the screens call [weight]: the font's own weight [wght] and width [wdth] that make
     * the text as wide as the phone's face at that weight (tools/fonts/make_ui_fonts.py keeps both axes).
     */
    private fun flex(weight: Int, wght: Int, wdth: Float) = Font(
        R.font.google_sans_flex, FontWeight(weight),
        variationSettings = FontVariation.Settings(FontVariation.weight(wght), FontVariation.width(wdth)),
    )

    /** Text, labels and buttons. */
    val Plain: FontFamily = FontFamily(flex(400, 400, 96f), flex(500, 500, 93f), flex(600, 580, 90f), flex(700, 650, 86f))

    /** The same choice for text drawn straight on a canvas: `paint.fontVariationSettings = Type.variation(500)`. */
    fun variation(weight: Int): String = when {
        weight >= 650 -> "'wght' 650, 'wdth' 86"
        weight >= 550 -> "'wght' 580, 'wdth' 90"
        weight >= 450 -> "'wght' 500, 'wdth' 93"
        else -> "'wght' 400, 'wdth' 96"
    }

    /** The large headings: screen and sheet titles, section headings. One weight, the heaviest. */
    val Heavy: FontFamily = FontFamily(Font(R.font.roboto_flex_black, FontWeight.Black))

    /** Timecodes, the ruler, track names. The phone's monospaced face until [init] has run (and in tests). */
    var Mono: FontFamily = FontFamily.Monospace
        private set

    /** The typeface behind [Mono] for text drawn straight on a canvas (the ruler); null = the phone's. */
    var monoTypeface: android.graphics.Typeface? = null
        private set

    /**
     * The typeface behind [Plain], for text drawn straight on a canvas (caption chips in the timeline); the paint picks
     * the weight with [variation]. Null where the font can't be read (then the phone's).
     */
    fun plainTypeface(context: android.content.Context): android.graphics.Typeface? =
        runCatching { context.resources.getFont(R.font.google_sans_flex) }.getOrNull()

    fun init(context: android.content.Context) {
        runCatching {
            val path = "fonts/JetBrainsMono/Regular.ttf"
            fun mono(weight: Int) = Font(
                path, context.assets, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
            )
            context.assets.open(path).close()
            Mono = FontFamily(mono(400), mono(500), mono(700))
            monoTypeface = android.graphics.Typeface.Builder(context.assets, path).setFontVariationSettings("'wght' 500").build()
        }
    }

    /** Material's own styles (dialog titles, text fields, buttons that set no size) in the interface's faces. */
    val typography: Typography = Typography().run {
        copy(
            displayLarge = displayLarge.copy(fontFamily = Heavy, fontWeight = FontWeight.Black),
            displayMedium = displayMedium.copy(fontFamily = Heavy, fontWeight = FontWeight.Black),
            displaySmall = displaySmall.copy(fontFamily = Heavy, fontWeight = FontWeight.Black),
            headlineLarge = headlineLarge.copy(fontFamily = Heavy, fontWeight = FontWeight.Black),
            headlineMedium = headlineMedium.copy(fontFamily = Heavy, fontWeight = FontWeight.Black),
            headlineSmall = headlineSmall.copy(fontFamily = Heavy, fontWeight = FontWeight.Black),
            titleLarge = titleLarge.copy(fontFamily = Heavy, fontWeight = FontWeight.Black),
            titleMedium = titleMedium.copy(fontFamily = Plain),
            titleSmall = titleSmall.copy(fontFamily = Plain),
            bodyLarge = bodyLarge.copy(fontFamily = Plain),
            bodyMedium = bodyMedium.copy(fontFamily = Plain),
            bodySmall = bodySmall.copy(fontFamily = Plain),
            labelLarge = labelLarge.copy(fontFamily = Plain),
            labelMedium = labelMedium.copy(fontFamily = Plain),
            labelSmall = labelSmall.copy(fontFamily = Plain),
        )
    }

    /** What [Text] hands on: the face for the caller's text, and for a one-line heading the sizes it may shrink through. */
    internal class Resolved(val weight: FontWeight?, val family: FontFamily?, val shrink: androidx.compose.foundation.text.TextAutoSize?)

    internal fun resolve(size: TextUnit, weight: FontWeight?, family: FontFamily?, maxLines: Int, styleFamily: FontFamily?): Resolved = when {
        // a face of the caller's own (a title font shown in itself): nothing is changed
        family != null && family !== FontFamily.Monospace && family !== Heavy && family !== Plain && family !== Mono -> Resolved(weight, family, null)
        // figures and codes: the interface's monospaced face (as wide as the phone's)
        family === FontFamily.Monospace || family === Mono -> Resolved(weight, Mono, null)
        // a heading in the heavy face is wider than the bold one the screens were laid out for: on one line it shrinks
        // to the room it has (down to two thirds) before the caller's own rule (ellipsis, clip) cuts it
        family === Heavy -> Resolved(
            FontWeight.Black, Heavy,
            if (maxLines == 1 && size.type == TextUnitType.Sp)
                androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = (size.value * 0.66f).coerceAtLeast(12f).sp, maxFontSize = size, stepSize = 0.5.sp)
            else null,
        )
        // (a style of the caller's own that names no face – only "tabular figures", say – still gets the interface's)
        else -> Resolved(weight, family ?: if (styleFamily == null) Plain else null, null)
    }
}

/** The interface's text: Material's [androidx.compose.material3.Text] in the interface's face. */
@Composable
fun Text(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    onTextLayout: ((TextLayoutResult) -> Unit)? = null,
    style: TextStyle = LocalTextStyle.current,
) {
    val r = Type.resolve(fontSize, fontWeight, fontFamily, maxLines, style.fontFamily)
    androidx.compose.material3.Text(
        text = text, modifier = modifier, color = color, autoSize = r.shrink, fontSize = fontSize, fontStyle = fontStyle, fontWeight = r.weight,
        fontFamily = r.family, letterSpacing = letterSpacing, textDecoration = textDecoration, textAlign = textAlign,
        lineHeight = lineHeight, overflow = overflow, softWrap = softWrap, maxLines = maxLines, minLines = minLines,
        onTextLayout = onTextLayout, style = style,
    )
}

/** As [Text], for text with spans. */
@Composable
fun Text(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontStyle: FontStyle? = null,
    fontWeight: FontWeight? = null,
    fontFamily: FontFamily? = null,
    letterSpacing: TextUnit = TextUnit.Unspecified,
    textDecoration: TextDecoration? = null,
    textAlign: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    minLines: Int = 1,
    inlineContent: Map<String, InlineTextContent> = mapOf(),
    onTextLayout: (TextLayoutResult) -> Unit = {},
    style: TextStyle = LocalTextStyle.current,
) {
    val r = Type.resolve(fontSize, fontWeight, fontFamily, maxLines, style.fontFamily)
    androidx.compose.material3.Text(
        text = text, modifier = modifier, color = color, autoSize = r.shrink, fontSize = fontSize, fontStyle = fontStyle, fontWeight = r.weight,
        fontFamily = r.family, letterSpacing = letterSpacing, textDecoration = textDecoration, textAlign = textAlign,
        lineHeight = lineHeight, overflow = overflow, softWrap = softWrap, maxLines = maxLines, minLines = minLines,
        inlineContent = inlineContent, onTextLayout = onTextLayout, style = style,
    )
}
