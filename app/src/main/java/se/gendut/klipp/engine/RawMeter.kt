package se.gendut.klipp.engine

import java.nio.ShortBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/** The exposure of a RAW frame, as a light meter would set it. */
internal object RawMeter {
    /** EIs Auto picks from (one-third stops) – up to 3200, which every output curve holds. */
    private val EIS = listOf(100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200)

    /**
     * The EI that brings the frame's average (the log average of its green sites) to 18 % grey:
     * linear = raw × 0.18 × EI / 25, so EI = 25 / average. null: no sites to measure.
     *
     * [raw]: the sensor's values, [width] a row; only the first [rows] are picture. [pattern]: the colors of a 2×2 block
     * ("RGGB"). [black]: the black level of each of the block's four sites; [white]: the sensor's clip.
     */
    fun ei(raw: ShortBuffer, width: Int, rows: Int, pattern: String, black: List<Double>, white: Double): Int? {
        val green = pattern.indexOf('G')
        val dx = green and 1; val dy = green shr 1
        val bl = black[green]
        var sum = 0.0; var count = 0
        // every 8th row and column: even, so the site has the same color in each
        for (y in 0 until rows - 1 step 8) for (x in 0 until width - 1 step 8) {
            val v = ((raw.get((y + dy) * width + x + dx).toInt() and 0xFFFF) - bl) / (white - bl)
            sum += ln(v.coerceIn(1.0 / 4096, 1.0)); count++
        }
        if (count == 0) return null
        val ei = 25.0 / exp(sum / count)
        return EIS.minByOrNull { abs(ln(it / ei)) }
    }
}
