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
 * Every size the interface asks for lands on the Material 3 type scale – 11, 12, 14 and 16 sp for text and labels,
 * 22, 24, 28 and 45 sp for headings – with the scale's weights and letter spacing ([Type.role]).
 *
 * The screens keep writing `Text(…, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)`: the [Text] below is the one
 * they call, and it puts the text on the scale. A caller that gives its own font (a title font's preview) is left
 * exactly as it is.
 */
object Type {
    private fun flex(weight: Int) = Font(
        R.font.google_sans_flex, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
    )

    /** Text, labels and buttons. */
    val Plain: FontFamily = FontFamily(flex(400), flex(500), flex(600), flex(700))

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
     * the weight with `fontVariationSettings = "'wght' 500"`. Null where the font can't be read (then the phone's).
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

    /** Where a text lands on the scale: its size, weight and letter spacing, and the line height the scale gives it. */
    class Role(val size: Float, val line: Float, val tracking: Float, val weight: FontWeight)

    /**
     * The scale's role for a text asked for at [size] sp and [weight]: 16 (title medium / body large), 14 (label large /
     * body medium), 12 (label medium / body small) or 11 (label small – nothing in the interface is smaller). Bold and
     * heavier are the scale's emphasized styles (700), medium and semibold its labels (500), the rest its body (400).
     */
    fun role(size: Float, weight: FontWeight?): Role {
        val w = weight?.weight ?: 400
        val label = w >= 500
        val to = if (w >= 700) FontWeight.Bold else if (label) FontWeight.Medium else FontWeight.Normal
        return when {
            size >= 15.5f -> Role(16f, 24f, if (label) 0.15f else 0.5f, to)
            size >= 12.5f -> Role(14f, 20f, if (label) 0.1f else 0.25f, to)
            size >= 11.5f -> Role(12f, 16f, if (label) 0.5f else 0.4f, to)
            else -> Role(11f, 16f, 0.5f, if (label) to else FontWeight.Medium)
        }
    }

    /** Sizes from here up are headings: they keep the size they were given. */
    const val HEADING_FROM = 19f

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

    /** What [Text] hands on: the caller's wishes put on the scale. */
    internal class Resolved(val size: TextUnit, val weight: FontWeight?, val family: FontFamily?, val tracking: TextUnit, val line: TextUnit)

    internal fun resolve(size: TextUnit, weight: FontWeight?, family: FontFamily?, tracking: TextUnit, line: TextUnit): Resolved {
        // a face of the caller's own (a title font shown in itself): nothing is changed
        if (family != null && family !== FontFamily.Monospace && family !== Heavy && family !== Plain && family !== Mono)
            return Resolved(size, weight, family, tracking, line)
        val sp = if (size.type == TextUnitType.Sp) size.value else Float.NaN
        if (family === FontFamily.Monospace || family === Mono) {
            // figures and codes: the monospaced face, never smaller than the scale's smallest
            val s = if (!sp.isNaN() && sp < 11f) 11.sp else size
            return Resolved(s, weight, Mono, tracking, line)
        }
        if (family === Heavy) return Resolved(size, FontWeight.Black, Heavy, tracking, line)
        if (sp.isNaN() || sp >= HEADING_FROM) return Resolved(size, weight, family, tracking, line)
        val r = role(sp, weight)
        return Resolved(
            r.size.sp, r.weight, family,
            if (tracking.type == TextUnitType.Unspecified) r.tracking.sp else tracking,
            // the scale's line height only where the caller set one (text meant to run over several lines); single-line
            // labels keep the height of their letters, as the layouts around them expect
            if (line.type == TextUnitType.Sp) r.line.sp else line,
        )
    }
}

/** The interface's text: Material's [androidx.compose.material3.Text] with the size, weight and spacing put on the scale. */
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
    val r = Type.resolve(fontSize, fontWeight, fontFamily, letterSpacing, lineHeight)
    androidx.compose.material3.Text(
        text = text, modifier = modifier, color = color, fontSize = r.size, fontStyle = fontStyle, fontWeight = r.weight,
        // (a style of the caller's own that names no face – only "tabular figures", say – still gets the interface's)
        fontFamily = r.family ?: if (style.fontFamily == null) Type.Plain else null, letterSpacing = r.tracking, textDecoration = textDecoration, textAlign = textAlign,
        lineHeight = r.line, overflow = overflow, softWrap = softWrap, maxLines = maxLines, minLines = minLines,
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
    val r = Type.resolve(fontSize, fontWeight, fontFamily, letterSpacing, lineHeight)
    androidx.compose.material3.Text(
        text = text, modifier = modifier, color = color, fontSize = r.size, fontStyle = fontStyle, fontWeight = r.weight,
        // (a style of the caller's own that names no face – only "tabular figures", say – still gets the interface's)
        fontFamily = r.family ?: if (style.fontFamily == null) Type.Plain else null, letterSpacing = r.tracking, textDecoration = textDecoration, textAlign = textAlign,
        lineHeight = r.line, overflow = overflow, softWrap = softWrap, maxLines = maxLines, minLines = minLines,
        inlineContent = inlineContent, onTextLayout = onTextLayout, style = style,
    )
}
