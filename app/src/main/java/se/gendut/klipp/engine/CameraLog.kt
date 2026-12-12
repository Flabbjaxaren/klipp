package se.gendut.klipp.engine

import android.net.Uri
import java.util.concurrent.ConcurrentHashMap

/**
 * The log curve a camera says it recorded in – read from the metadata it leaves in the file ([QtBoxes]), because the
 * container's colour tags often say BT.709 for log footage (a Panasonic S5II's ProRes: BT.709 tags, V-Log in its
 * com.panasonic.SemiPro.metadata.xml). Used only as a suggestion: a new OpenDRT or film node starts from it, and the
 * node's panel offers it when another input is chosen (ColorTools) – nothing is graded by it on its own.
 *
 * Known: Panasonic's XML (<CaptureGamma>V-Log</CaptureGamma>, <CaptureGamut>V-Gamut</CaptureGamut>), Sony's
 * NonRealTimeMeta (CaptureGammaEquation s-log3 / s-log3-cine with CaptureColorPrimaries S-Gamut3 / S-Gamut3.Cine) and
 * DJI's QuickTime key com.dji.camera.ColorGammaSxS ("D-Log", "D-Log2"; "D-Log M" has no published curve – nothing is
 * suggested for it). DJI's colour tags say BT.709 whatever was recorded.
 */
object CameraLog {
    private val byUri = ConcurrentHashMap<String, OpenDrt.Input>()

    /** The detected input for a file (the original or its intermediate), null = nothing known. */
    fun of(uri: Uri?): OpenDrt.Input? = uri?.let { byUri[it.toString()] ?: if (it.toString() in xiaomi) xiaomiInput else null }

    // a Xiaomi log clip (com.xiaomi.record_log = 1) says nothing about its curve – stock is Mi-Log, George
    // Kiarie's camera mod records S-Log3 – so it takes the one picked in Settings → Video pipeline (S-Log3 by default)
    private val xiaomi = ConcurrentHashMap.newKeySet<String>()
    @Volatile var xiaomiInput: OpenDrt.Input = OpenDrt.Input.SLOG3
    fun rememberXiaomi(uri: Uri) { xiaomi += uri.toString() }

    fun remember(uri: Uri, input: OpenDrt.Input?) {
        if (input != null) byUri[uri.toString()] = input
    }

    /** Copies what is known about [from] to [to] (an intermediate file stands in for its original). */
    fun alias(from: Uri, to: Uri) { byUri[from.toString()]?.let { byUri[to.toString()] = it }; if (from.toString() in xiaomi) xiaomi += to.toString() }

    private fun tag(xml: String, name: String): String? =
        Regex("<$name>\\s*([^<]+?)\\s*</$name>", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)

    private fun item(xml: String, name: String): String? =
        Regex("<Item\\s+name=\"$name\"\\s+value=\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)

    private fun norm(s: String?) = s?.lowercase()?.replace(Regex("[^a-z0-9]"), "")

    /** The log input the camera metadata names – [meta]: named values (QuickTime keys), [texts]: XML documents – or null. */
    fun detect(texts: List<String>, meta: Map<String, String> = emptyMap()): OpenDrt.Input? {
        // Apple's own log tag (iPhone, MotionCam's Apple Log export): com.apple.proapps.customgamma =
        // "com.apple.apple-wide-gamut.apple-log" for Apple Log 2 (seen in MotionCam's Apple Log 2 export), Apple Log otherwise
        meta.entries.firstOrNull { it.key.lowercase().endsWith("customgamma") }?.value?.lowercase()?.let { v ->
            if ("apple" in v && "log" in v) return if ("wide-gamut" in v) OpenDrt.Input.APPLE2 else OpenDrt.Input.APPLE
        }
        meta.entries.firstOrNull { it.key.lowercase().endsWith("colorgammasxs") }?.let { e ->
            when (norm(e.value)) {
                "dlog" -> return OpenDrt.Input.DLOG
                "dlog2" -> return OpenDrt.Input.DLOG2
            }
        }
        for (t in texts) {
            if ('<' !in t) continue
            val gamma = norm(tag(t, "CaptureGamma") ?: item(t, "CaptureGammaEquation"))
            val gamut = norm(tag(t, "CaptureGamut") ?: item(t, "CaptureColorPrimaries"))
            when {
                gamma == null -> continue
                // V-Log is only ever recorded with V-Gamut
                gamma == "vlog" && (gamut == null || gamut == "vgamut") -> return OpenDrt.Input.VLOG
                gamma == "slog3cine" -> return OpenDrt.Input.SLOG3
                gamma == "slog3" -> return when (gamut) {
                    "sgamut3cine" -> OpenDrt.Input.SLOG3
                    "sgamut3" -> OpenDrt.Input.SLOG3SG
                    // (S-Log3 without a stated gamut: the Cine variant is what Sony's cameras default to)
                    else -> OpenDrt.Input.SLOG3
                }
            }
        }
        return null
    }

    /**
     * A MotionCam export in log names its curve and gamut only at the end of the file's [name]
     * ("261201_191151_VIDEO_24mm_PANASONIC VLOG_PANASONIC-WG.mov"); the colour tags say BT.2020 whatever the gamut and the
     * transfer is left unspecified. Only a file MotionCam made ([meta] make = MotionCam), and only the pairs of a curve and
     * its own gamut seen in MotionCam's exports that are inputs here.
     */
    fun motionCam(name: String, meta: Map<String, String>): OpenDrt.Input? {
        if (meta.none { it.key.lowercase().endsWith("make") && it.value.trim().equals("MotionCam", ignoreCase = true) }) return null
        val n = name.uppercase()
        return MOTIONCAM.entries.firstOrNull { "_" + it.key in n }?.value
    }

    /**
     * The curve and gamut a MotionCam export names after its lens ("…_VIDEO_24mm_BT.709_DAVINCI-WG.mov") when
     * they are not one of the pairs Klipp reads ([motionCam]) - e.g. a curve exported with another curve's gamut. Null for
     * a known pair, or a file that isn't a MotionCam export or names none.
     */
    fun motionCamUnknown(name: String, meta: Map<String, String>): String? {
        if (meta.none { it.key.lowercase().endsWith("make") && it.value.trim().equals("MotionCam", ignoreCase = true) }) return null
        val n = name.uppercase().substringBeforeLast('.')
        if (MOTIONCAM.keys.any { "_$it" in n }) return null
        val pair = Regex("""_VIDEO_\d+MM_(.+)$""").find(n)?.groupValues?.get(1)?.takeIf { '_' in it } ?: return null
        return pair.substringBeforeLast('_').replace('_', ' ') + " / " + pair.substringAfterLast('_')
    }

    private val MOTIONCAM = mapOf(
        "SONY S-LOG3_S-GAMUT3C" to OpenDrt.Input.SLOG3,
        "APPLE LOG_APPLE-LOG2" to OpenDrt.Input.APPLE2,
        "PANASONIC VLOG_PANASONIC-WG" to OpenDrt.Input.VLOG,
        "LOGC3_ARRI-WG3" to OpenDrt.Input.LOGC3,
        "DAVINCI_DAVINCI-WG" to OpenDrt.Input.DI,
        "ACES CCT_ACES-AP1" to OpenDrt.Input.ACESCCT,
    )

    /** How much of a file's end [insta] needs (Insta360's trailer is a couple of kilobytes). */
    const val INSTA_TAIL = 64 * 1024

    private val INSTA_END = "8db42d694ccc418790edff439fe026bf".toByteArray()
    private val INSTA_MODEL = "Insta360 ".toByteArray()
    // (the colour profile: protobuf field 22, length 5, "I_Log" – "standard" for the normal profile)
    private val INSTA_ILOG = byteArrayOf(0xb2.toByte(), 0x01, 0x05) + "I_Log".toByteArray()

    /** [tail] ends with an Insta360 trailer – the camera's own file, which names its colour profile. */
    fun instaTrailer(tail: ByteArray): Boolean =
        tail.size >= INSTA_END.size && tail.copyOfRange(tail.size - INSTA_END.size, tail.size).contentEquals(INSTA_END)

    /**
     * A GoPro camera's colour profile - the "PTCL" setting in the GPMF box it keeps in the file's description
     * (moov / udta), a string: "GPLOG2" for GP-Log2 (seen on a MISSION 1 Pro), "FLAT", "NATURAL"... GP-Log2 is the only
     * GoPro log Klipp has the curve for (GP-Log, base 400, is another curve). A clip re-saved by another app (Gyroflow,
     * GoPro Player) has no GPMF box - nothing is suggested for it.
     */
    fun goproColor(b: ByteArray): String? {
        var i = find(b, PTCL, 0, b.size)
        while (i >= 0) {
            // KLV: key, type 'c', size, repeat (big-endian), then the characters
            if (i + 8 <= b.size && b[i + 4] == 'c'.code.toByte()) {
                val n = (b[i + 5].toInt() and 0xff) * (((b[i + 6].toInt() and 0xff) shl 8) or (b[i + 7].toInt() and 0xff))
                if (n in 1..64) {
                    val s = String(b, i + 8, minOf(n, b.size - i - 8), Charsets.US_ASCII).substringBefore('\u0000').trim()
                    if (s.isNotEmpty() && s.all { it in 'A'..'Z' || it in '0'..'9' || it == '_' }) return s
                }
            }
            i = find(b, PTCL, i + 4, b.size)
        }
        return null
    }

    fun gopro(b: ByteArray): OpenDrt.Input? = if (goproColor(b) == "GPLOG2") OpenDrt.Input.GPLOG2 else null
    private val PTCL = "PTCL".toByteArray(Charsets.US_ASCII)

    /**
     * The log curve an Insta360 camera (X6 seen) names in the trailer it writes at a file's end ([tail]: the last bytes,
     * see [INSTA_TAIL]) – the trailer's end mark, the camera's model and right after it the colour profile, "I_Log" for
     * Insta360 I-Log. The colour tags say BT.709 either way. A clip exported by Insta360's app (a reframed 360) has no
     * trailer – nothing is suggested for it.
     */
    fun insta(tail: ByteArray): OpenDrt.Input? {
        val n = tail.size
        if (n < INSTA_END.size || !tail.copyOfRange(n - INSTA_END.size, n).contentEquals(INSTA_END)) return null
        val model = find(tail, INSTA_MODEL, 0, n)
        if (model < 0) return null
        return if (find(tail, INSTA_ILOG, model, minOf(n, model + 512)) >= 0) OpenDrt.Input.ILOG else null
    }

    private fun find(a: ByteArray, b: ByteArray, from: Int, to: Int): Int {
        var i = from
        while (i + b.size <= to) {
            var k = 0
            while (k < b.size && a[i + k] == b[k]) k++
            if (k == b.size) return i
            i++
        }
        return -1
    }

    internal fun clearForTest() = byUri.clear()
}
