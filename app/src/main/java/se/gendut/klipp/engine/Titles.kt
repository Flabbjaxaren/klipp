package se.gendut.klipp.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.annotation.StringRes
import se.gendut.klipp.R
import se.gendut.klipp.Str
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

// Project data can contain NaN or overflow to infinity even when float parsing succeeds.
private fun String.finiteFloatOrNull(): Float? = toFloatOrNull()?.takeIf { it.isFinite() }

/** Title templates (from the design draft). [key] is persisted; [label] is the display name. */
enum class TitleTemplate(val key: String, @StringRes private val labelRes: Int) {
    LOWER_THIRD("namnskylt", R.string.titles_template_lower_third),
    CHAPTER("kapitel", R.string.titles_template_chapter),
    ROLL("rulltext", R.string.titles_template_roll),
    FREE("fri", R.string.titles_template_free);

    val label: String get() = Str.t(labelRes)
}

/** How the title enters the frame. [key] is persisted; [label] is the display name. */
enum class TitleAnim(val key: String, @StringRes private val labelRes: Int) {
    SLIDE("glid", R.string.titles_anim_slide),
    BOUNCE("studs", R.string.titles_anim_bounce),
    SCALE("skala", R.string.titles_anim_scale),
    FADE("tona", R.string.titles_anim_fade),
    NONE("ingen", R.string.titles_anim_none);

    val label: String get() = Str.t(labelRes)
}

/**
 * A drop shadow behind the title's text: [color] (RGB), [opacity] 0..1, [angle] in degrees (the direction the light
 * throws it: 90 = straight down, clockwise), [distance], [blur] and [spread] as fractions of the text size.
 */
data class TitleShadow(
    val on: Boolean = true,
    val color: Int = 0x000000,
    val opacity: Float = 0.55f,
    val angle: Float = 90f,
    val distance: Float = 0.03f,
    val blur: Float = 0.06f,
    val spread: Float = 0f,
) {
    fun encode() = if (!on) "0" else "1,%06x,%.3f,%.1f,%.4f,%.4f,%.4f".format(java.util.Locale.ROOT, color and 0xFFFFFF, opacity, angle, distance, blur, spread)

    companion object {
        /** The soft shadow the templates had before it could be set (lower third: none, it has its plate). */
        fun default(t: TitleTemplate) = if (t == TitleTemplate.LOWER_THIRD) TitleShadow(on = false) else TitleShadow()
        val OFF = TitleShadow(on = false)

        fun parse(s: String): TitleShadow? {
            if (s == "0") return OFF
            val p = s.split(',')
            if (p.size < 7 || p[0] != "1") return null
            return runCatching {
                TitleShadow(true, p[1].toInt(16),
                    (p[2].finiteFloatOrNull() ?: return null).coerceIn(0f, 1f),
                    (p[3].finiteFloatOrNull() ?: return null),
                    (p[4].finiteFloatOrNull() ?: return null).coerceAtLeast(0f),
                    (p[5].finiteFloatOrNull() ?: return null).coerceAtLeast(0f),
                    (p[6].finiteFloatOrNull() ?: return null).coerceAtLeast(0f))
            }.getOrNull()
        }
    }
}

/**
 * The plate behind a title's text: [color] (RGB), [opacity] 0..1, [radius] and [padding] as fractions of the text size,
 * and the [accent] colored edge or line of the templates that have one.
 */
data class TitlePlate(
    val on: Boolean = false,
    val color: Int = 0x000000,
    val opacity: Float = 0.63f,
    val radius: Float = 0.16f,
    val padding: Float = 0.38f,
    val accentOn: Boolean = false,
    val accent: Int = 0xFFB77C,
) {
    fun encode() = "%d,%06x,%.3f,%.3f,%.3f,%d,%06x".format(java.util.Locale.ROOT, if (on) 1 else 0, color and 0xFFFFFF, opacity, radius, padding, if (accentOn) 1 else 0, accent and 0xFFFFFF)

    companion object {
        /** What the templates had before the plate could be set. */
        fun default(t: TitleTemplate) = when (t) {
            TitleTemplate.LOWER_THIRD -> TitlePlate(on = true, accentOn = true)
            TitleTemplate.CHAPTER -> TitlePlate(on = true, opacity = 0.51f, accentOn = true)
            else -> TitlePlate()
        }

        fun parse(s: String): TitlePlate? {
            val p = s.split(',')
            if (p.size < 7) return null
            return runCatching {
                TitlePlate(p[0] == "1", p[1].toInt(16),
                    (p[2].finiteFloatOrNull() ?: return null).coerceIn(0f, 1f),
                    (p[3].finiteFloatOrNull() ?: return null).coerceAtLeast(0f),
                    (p[4].finiteFloatOrNull() ?: return null).coerceAtLeast(0f),
                    p[5] == "1", p[6].toInt(16))
            }.getOrNull()
        }
    }
}

/**
 * Template + animation + type; stored as `klipp:mall=…;in=…` in the text layer's name in the engine. [bold] = the
 * main line in bold (the templates' look), [caps] = all capitals, [shadow] null = the template's own.
 */
data class TitleLook(
    val template: TitleTemplate = TitleTemplate.FREE,
    val anim: TitleAnim = TitleAnim.NONE,
    val font: String = "Inter",
    val bold: Boolean = true,
    val italic: Boolean = false,
    val caps: Boolean = false,
    val shadow: TitleShadow? = null,
    /** Null = the template's own. */
    val plate: TitlePlate? = null,
    val opacity: Float = 1f,
    /** The outline's width as a fraction of the text size; 0 = none. */
    val stroke: Float = 0f,
    val strokeColor: Int = 0x000000,
    /** Extra letter spacing in em. */
    val tracking: Float = 0f,
    /** Line spacing relative to the template's. */
    val leading: Float = 1f,
    /** Free titles: "l", "c" or "r". */
    val align: String = "c",
) {
    /** The shadow drawn: the one set, else the template's. */
    val shadowOrDefault: TitleShadow get() = shadow ?: TitleShadow.default(template)
    val plateOrDefault: TitlePlate get() = plate ?: TitlePlate.default(template)

    fun encode() = "klipp:mall=${template.key};in=${anim.key}" + (if (font != "Inter") ";font=${font.replace(Regex("[;=]"), "_")}" else "") +
        (if (!bold) ";b=0" else "") + (if (italic) ";i=1" else "") + (if (caps) ";caps=1" else "") + (shadow?.let { ";sh=${it.encode()}" } ?: "") +
        (plate?.let { ";pl=${it.encode()}" } ?: "") + (if (opacity < 1f) ";op=%.3f".format(java.util.Locale.ROOT, opacity) else "") +
        (if (stroke > 0f) ";st=%.4f,%06x".format(java.util.Locale.ROOT, stroke, strokeColor and 0xFFFFFF) else "") +
        (if (tracking != 0f) ";tr=%.3f".format(java.util.Locale.ROOT, tracking) else "") +
        (if (leading != 1f) ";le=%.3f".format(java.util.Locale.ROOT, leading) else "") + (if (align != "c") ";al=$align" else "")

    companion object {
        fun parse(name: String): TitleLook {
            if (!name.startsWith("klipp:")) return TitleLook()
            val kv = name.removePrefix("klipp:").split(';').mapNotNull { p -> p.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
            return TitleLook(
                TitleTemplate.entries.firstOrNull { it.key == kv["mall"] } ?: TitleTemplate.FREE,
                TitleAnim.entries.firstOrNull { it.key == kv["in"] } ?: TitleAnim.NONE,
                kv["font"]?.takeIf { it.isNotBlank() } ?: "Inter",
                bold = kv["b"] != "0",
                italic = kv["i"] == "1",
                caps = kv["caps"] == "1",
                shadow = kv["sh"]?.let { TitleShadow.parse(it) },
                plate = kv["pl"]?.let { TitlePlate.parse(it) },
                opacity = kv["op"]?.finiteFloatOrNull()?.coerceIn(0f, 1f) ?: 1f,
                stroke = kv["st"]?.substringBefore(',')?.finiteFloatOrNull()?.coerceAtLeast(0f) ?: 0f,
                strokeColor = kv["st"]?.substringAfter(',', "")?.toIntOrNull(16) ?: 0x000000,
                tracking = kv["tr"]?.finiteFloatOrNull() ?: 0f,
                leading = kv["le"]?.finiteFloatOrNull()?.coerceIn(0.5f, 3f) ?: 1f,
                align = kv["al"]?.takeIf { it == "l" || it == "r" } ?: "c",
            )
        }
    }
}

/**
 * Where the title sits and how it moves at time t (seconds into the clip), in NDC (−1..1, y up).
 * The same values are used by the Media3 overlay and by the in-app preview.
 *
 * @param anchor the point in the image that is scaled/rotated around (NDC in the overlay's own image)
 * @param dx offset in NDC
 */
data class TitlePose(val anchorX: Float, val anchorY: Float, val dx: Float, val dy: Float, val scale: Float, val alpha: Float)

object TitleMotion {
    const val IN = 0.8
    const val OUT = 0.35

    /** Damped spring 0 → 1 (like the Compose springs in the UI). */
    private fun spring(p: Double, damping: Double, freq: Double): Double =
        1 - exp(-damping * p) * cos(freq * p)

    /** [rollHeight]: how far down its picture a credits roll's text reaches ([TitleArt.rollTextHeight]). */
    fun pose(look: TitleLook, t: Double, dur: Double, w: Int, h: Int, rollHeight: Int = h): TitlePose {
        val anchor = anchorOf(look.template, w, h)
        // the exit fades only with an entrance animation ("none" = the title is simply there, start to end)
        val outA = if (look.anim != TitleAnim.NONE && dur > IN + OUT && t > dur - OUT) ((dur - t) / OUT).coerceIn(0.0, 1.0).toFloat() else 1f
        if (look.template == TitleTemplate.ROLL) {
            // the credits roll glides from below the frame to above it over the whole clip: its first line comes in as the
            // clip starts and its last line leaves as the clip ends
            val p = (t / max(dur, 0.01)).coerceIn(0.0, 1.0).toFloat()
            val travel = 2f + 2f * rollHeight / h
            return TitlePose(0f, 1f, 0f, -1f + p * travel - 1f, 1f, 1f)
        }
        val p = (t / IN).coerceIn(0.0, 1.0)
        return when (look.anim) {
            TitleAnim.NONE -> TitlePose(anchor.first, anchor.second, 0f, 0f, 1f, outA)
            TitleAnim.FADE -> TitlePose(anchor.first, anchor.second, 0f, 0f, 1f, min(1f, (p * 1.6).toFloat()) * outA)
            TitleAnim.SLIDE -> {
                val e = 1 - (1 - p) * (1 - p) * (1 - p)
                TitlePose(anchor.first, anchor.second, (-(1 - e) * 0.5).toFloat(), 0f, 1f, min(1f, (p * 2).toFloat()) * outA)
            }
            TitleAnim.BOUNCE -> {
                val e = spring(p * 1.0, 5.0, 11.0)
                TitlePose(anchor.first, anchor.second, 0f, (-(1 - e) * 0.3).toFloat(), 1f, min(1f, (p * 3).toFloat()) * outA)
            }
            TitleAnim.SCALE -> {
                val e = spring(p, 6.0, 9.0)
                TitlePose(anchor.first, anchor.second, 0f, 0f, (0.4 + 0.6 * e).toFloat(), min(1f, (p * 3).toFloat()) * outA)
            }
        }
    }

    /** The template's "corner" in the frame (where it grows from), NDC. */
    fun anchorOf(t: TitleTemplate, w: Int, h: Int): Pair<Float, Float> = when (t) {
        TitleTemplate.LOWER_THIRD -> (0.06f * 2 - 1) to (1 - 0.86f * 2)
        else -> 0f to 0f
    }
}

/** Draws titles per template. Lines: first = main text, the rest = subtitle/lines. */
object TitleArt {
    /** The height of a credits roll's lines, from the top of its picture. */
    fun rollTextHeight(t: TextSnap, w: Int, h: Int): Int {
        val size = rollSize(t, h)
        return (t.text.split('\n').size * size * 1.5f * t.look.leading + size).toInt()
    }

    /**
     * The size a credits roll's text is drawn at – its picture and its scrolling go by the same (counted at most a fifth
     * of the frame, a larger text ran past its picture and the last names were gone). A roll that would be taller than
     * [ROLL_FRAMES] frames at more than that fifth is drawn smaller instead: a picture has to fit in memory.
     */
    internal fun rollSize(t: TextSnap, h: Int): Float {
        val size = t.size.toFloat().coerceIn(4f, h * 2f)
        val perSize = t.text.split('\n').size * 1.5f * t.look.leading + 1f
        return min(size, max(h * ROLL_FRAMES / perSize, h * 0.2f))
    }
    /** The tallest picture a phone's GPU takes, with a margin, and the most pixels a roll is drawn with (4K: 6 frames, 190 MB). */
    private const val ROLL_SIDE = 16_000f
    private const val ROLL_PIXELS = 48_000_000f
    private const val ROLL_FRAMES = 5f

    /** The height of a credits roll's picture: its lines, and never less than the frame. */
    fun rollHeight(t: TextSnap, w: Int, h: Int): Int = max(h, rollTextHeight(t, w, h))

    fun draw(t: TextSnap, w: Int, h: Int): Bitmap = draw(t, w, h, 1f, null)

    /**
     * The part of the title's own picture that is drawn, as fractions of the [w]×[h] frame ([FRAME] = the frame), and
     * the resolution [k] it is drawn at. Text that goes past the frame (a big title, then scaled down) is drawn too:
     * a frame-size picture lost it before the clip's scale, so the scaled title showed cut edges. At most one frame more
     * on each side, and at most [MAX_PIXELS] frames of pixels (larger regions are drawn at a lower resolution).
     */
    data class Region(val left: Float, val top: Float, val right: Float, val bottom: Float, val k: Float) {
        val isFrame get() = this == FRAME
        fun rect(w: Int, h: Int) = RectF(left * w, top * h, right * w, bottom * h)
        companion object { val FRAME = Region(0f, 0f, 1f, 1f, 1f) }
    }

    private const val MAX_PIXELS = 2f
    private val regions = object : LinkedHashMap<Triple<TextSnap, Int, Int>, Region>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<TextSnap, Int, Int>, Region>?) = size > 32
    }

    fun region(t: TextSnap, w: Int, h: Int): Region {
        if (w <= 0 || h <= 0) return Region.FRAME
        if (t.look.template == TitleTemplate.ROLL) {
            // (a roll's picture is as tall as its lines; one too tall is drawn at a lower resolution, not in smaller text –
            // in a 4K project a long roll's couldn't be drawn at all)
            val bh = rollHeight(t, w, h).toFloat()
            val k = min(1f, min(ROLL_SIDE / bh, kotlin.math.sqrt(ROLL_PIXELS / (w * bh))))
            // draw rounds the scaled height up. A Float quotient can put it a fraction over the limit.
            return Region.FRAME.copy(k = if (bh * k > ROLL_SIDE) Math.nextDown(k) else k)
        }
        val key = Triple(t, w, h)
        synchronized(regions) { regions[key] }?.let { return it }
        // the text's extent: drawn small over 3 × 3 frames and measured
        val k = min(1f, kotlin.math.sqrt(400_000f / (9f * w * h)))
        val probe = draw(t, w, h, k, RectF(-w.toFloat(), -h.toFloat(), 2f * w, 2f * h))
        val m = TitleBounds.measure(probe)
        probe.recycle()
        val pad = 2f / k
        val r = if (m == null) Region.FRAME else {
            val l = ((m.left - pad) / k - w) / w
            val tp = ((m.top - pad) / k - h) / h
            val rt = ((m.right + pad) / k - w) / w
            val bt = ((m.bottom + pad) / k - h) / h
            if (l >= 0f && tp >= 0f && rt <= 1f && bt <= 1f) Region.FRAME else {
                val box = Region(min(0f, l).coerceAtLeast(-1f), min(0f, tp).coerceAtLeast(-1f), max(1f, rt).coerceAtMost(2f), max(1f, bt).coerceAtMost(2f), 1f)
                val area = (box.right - box.left) * (box.bottom - box.top)
                box.copy(k = min(1f, kotlin.math.sqrt(MAX_PIXELS / area)))
            }
        }
        synchronized(regions) { regions[key] = r }
        return r
    }

    /** Which [Region] each picture from [drawRegion] shows (by identity), so a preview places it right. */
    private val shown = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Bitmap, Region>())
    fun regionOf(b: Bitmap): Region = shown[b] ?: Region.FRAME

    /** The size of [t]'s picture as [r] ([drawRegion]), in frames: width to [w], height to [h]. */
    fun sizeOf(t: TextSnap, r: Region, w: Int, h: Int): Pair<Float, Float> =
        if (t.look.template == TitleTemplate.ROLL) r.k to r.k * rollHeight(t, w, h) / h
        else (r.right - r.left) * r.k to (r.bottom - r.top) * r.k

    /** The title's picture with all of its text ([region]) – the frame-size picture when the text fits in the frame. */
    fun drawRegion(t: TextSnap, w: Int, h: Int): Bitmap {
        val r = region(t, w, h)
        if (r.isFrame) return draw(t, w, h)
        return draw(t, w, h, r.k, if (t.look.template == TitleTemplate.ROLL) RectF(0f, 0f, w.toFloat(), rollHeight(t, w, h).toFloat()) else r.rect(w, h)).also { shown[it] = r }
    }

    /**
     * Only the part [crop] (pixels of the [w]×[h] image) of the title, drawn [k] times larger – sharp text where a
     * pinned title is drawn bigger than its own size (see PinArt). Null crop = the whole image at its size.
     */
    fun draw(t: TextSnap, w: Int, h: Int, k: Float, crop: RectF?): Bitmap {
        val look = t.look
        val bh = if (look.template == TitleTemplate.ROLL) rollHeight(t, w, h) else h
        val bmp = if (crop == null) Bitmap.createBitmap(w, bh, Bitmap.Config.ARGB_8888)
            else Bitmap.createBitmap(kotlin.math.ceil(crop.width() * k).toInt().coerceAtLeast(1), kotlin.math.ceil(crop.height() * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.TRANSPARENT)
        val cv = Canvas(bmp)
        if (crop != null) { cv.scale(k, k); cv.translate(-crop.left, -crop.top) }
        val c = t.color
        val fill = Color.argb((c[3] * 255).toInt(), (c[0] * 255).toInt(), (c[1] * 255).toInt(), (c[2] * 255).toInt())
        val size = if (look.template == TitleTemplate.ROLL) rollSize(t, h) else t.size.toFloat().coerceIn(4f, h * 2f)
        val lines = t.text.split('\n')
        val main = lines.firstOrNull().orEmpty()
        val rest = lines.drop(1)
        fun paint(sz: Float, bold: Boolean, color: Int, align: Paint.Align) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sz
            // the main line follows the bold setting; the other lines are regular as before
            typeface = Fonts.typeface(look.font, bold && look.bold, look.italic)
            textAlign = align
            this.color = Color.argb((Color.alpha(color) * look.opacity).toInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
            letterSpacing = look.tracking
        }
        val sh = look.shadowOrDefault
        val plate = look.plateOrDefault
        fun argb(rgb: Int, a: Float) = Color.argb((a * 255).toInt().coerceIn(0, 255), Color.red(rgb), Color.green(rgb), Color.blue(rgb))
        val plateFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = argb(plate.color, plate.opacity) }
        val accent = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = argb(plate.accent, 1f) }
        // text with the title's shadow under it (the template's plates and lines get none)
        fun text(s: String, x: Float, y: Float, p: Paint) {
            val str = if (look.caps) s.uppercase() else s
            if (sh.on && sh.opacity > 0.003f) {
                val a = Math.toRadians(sh.angle.toDouble())
                val d = sh.distance * p.textSize
                val sp = Paint(p).apply {
                    clearShadowLayer()
                    shader = null
                    color = Color.argb((sh.opacity * Color.alpha(p.color)).toInt().coerceIn(0, 255), Color.red(sh.color), Color.green(sh.color), Color.blue(sh.color))
                    if (sh.spread > 0f) { style = Paint.Style.FILL_AND_STROKE; strokeWidth = sh.spread * p.textSize * 2f; strokeJoin = Paint.Join.ROUND }
                    val r = sh.blur * p.textSize
                    if (r > 0.3f) maskFilter = android.graphics.BlurMaskFilter(r, android.graphics.BlurMaskFilter.Blur.NORMAL)
                }
                cv.drawText(str, x + (cos(a) * d).toFloat(), y + (kotlin.math.sin(a) * d).toFloat(), sp)
            }
            if (look.stroke > 0f) cv.drawText(str, x, y, Paint(p).apply {
                clearShadowLayer(); style = Paint.Style.STROKE; strokeWidth = look.stroke * p.textSize * 2f; strokeJoin = Paint.Join.ROUND
                color = Color.argb(Color.alpha(p.color), Color.red(look.strokeColor), Color.green(look.strokeColor), Color.blue(look.strokeColor))
            })
            cv.drawText(str, x, y, Paint(p).apply { clearShadowLayer() })
        }
        when (look.template) {
            TitleTemplate.LOWER_THIRD -> {
                // lower third: dark plate at bottom left with an accent edge, name + role
                val pMain = paint(size, true, fill, Paint.Align.LEFT)
                val pSub = paint(size * 0.58f, false, Color.argb(235, 226, 226, 233), Paint.Align.LEFT)
                val pad = size * plate.padding
                val edge = if (plate.accentOn) size * 0.18f else 0f
                fun cs(s: String) = if (look.caps) s.uppercase() else s
                val tw = max(pMain.measureText(cs(main)), rest.maxOfOrNull { pSub.measureText(cs(it)) } ?: 0f)
                val th = size * 1.05f + rest.size * pSub.textSize * 1.3f * look.leading
                val left = w * 0.06f
                val bottom = h * 0.86f
                val box = RectF(left, bottom - th - pad * 2, left + tw + pad * 2 + edge, bottom)
                if (plate.on) cv.drawRoundRect(box, size * plate.radius, size * plate.radius, plateFill)
                if (plate.accentOn) cv.drawRoundRect(RectF(box.left, box.top, box.left + size * 0.12f, box.bottom), size * 0.06f, size * 0.06f, accent)
                val x = box.left + edge + pad
                var y = box.top + pad + size * 0.85f
                text(main, x, y, pMain)
                for (r in rest) { y += pSub.textSize * 1.3f * look.leading; text(r, x, y, pSub) }
            }
            TitleTemplate.CHAPTER -> {
                // chapter card: centered, soft dark shade behind, thin accent line between heading and subheading
                val shade = Paint().apply {
                    shader = LinearGradient(0f, h * 0.25f, 0f, h * 0.75f, intArrayOf(argb(plate.color, 0f), argb(plate.color, plate.opacity), argb(plate.color, 0f)), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
                }
                if (plate.on) cv.drawRect(0f, h * 0.25f, w.toFloat(), h * 0.75f, shade)
                val pMain = paint(size * 1.15f, true, fill, Paint.Align.CENTER).apply { letterSpacing += 0.04f }
                val pSub = paint(size * 0.55f, false, Color.argb(235, 226, 226, 233), Paint.Align.CENTER).apply { letterSpacing += 0.2f }
                val cy = h / 2f
                text(main, w / 2f, cy - size * 0.1f, pMain)
                val lw = min(pMain.measureText(if (look.caps) main.uppercase() else main) * 0.5f, w * 0.3f)
                if (plate.accentOn) cv.drawRect(w / 2f - lw / 2, cy + size * 0.22f, w / 2f + lw / 2, cy + size * 0.27f, accent)
                var y = cy + size * 0.95f
                for (r in rest) { text(r.uppercase(), w / 2f, y, pSub); y += pSub.textSize * 1.4f * look.leading }
            }
            TitleTemplate.ROLL -> {
                // credits roll: centered lines; lines ending in ":" become small headings
                var y = size
                for (r in lines) {
                    val head = r.trimEnd().endsWith(":")
                    val p = if (head) paint(size * 0.6f, false, Color.argb(220, 255, 183, 124), Paint.Align.CENTER) else paint(size, true, fill, Paint.Align.CENTER)
                    text(r, w / 2f, y, p)
                    y += size * 1.5f * look.leading
                }
            }
            TitleTemplate.FREE -> {
                val p = paint(size, true, fill, when (look.align) { "l" -> Paint.Align.LEFT; "r" -> Paint.Align.RIGHT; else -> Paint.Align.CENTER })
                val x = (t.x ?: (w / 2.0)).toFloat()
                var y = (t.y ?: (h / 2.0)).toFloat()
                val step = p.textSize * 1.2f * look.leading
                if (plate.on) {
                    val tw = lines.maxOf { p.measureText(if (look.caps) it.uppercase() else it) }
                    val l = when (look.align) { "l" -> x; "r" -> x - tw; else -> x - tw / 2 }
                    val pad = size * plate.padding
                    cv.drawRoundRect(RectF(l - pad, y - size * 0.95f - pad * 0.5f, l + tw + pad, y + step * (lines.size - 1) + size * 0.3f + pad * 0.5f), size * plate.radius, size * plate.radius, plateFill)
                }
                for (line in lines) {
                    text(line, x, y, p)
                    y += step
                }
            }
        }
        return bmp
    }
}
