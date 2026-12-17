package se.gendut.klipp.engine

import android.media.MediaFormat
import org.json.JSONObject

/**
 * The export's video encoder format, right before the encoder is made: logged (KlippEnc), and in test builds keys to
 * try on it. (The operating rate is set in the vendored DefaultEncoderFactory: klippOperatingRate.)
 */
object EncoderTuning {
    /** Test build only (the bridge's encoder_keys): extra keys tried on the next exports' encoders; null = none. */
    @Volatile var testKeys: JSONObject? = null

    fun apply(encoder: String, format: MediaFormat, st: ExportSettings) {
        testKeys?.let { keys ->
            keys.keys().forEach { k ->
                when (val v = keys.get(k)) {
                    is Int -> format.setInteger(k, v)
                    is Long -> format.setLong(k, v)
                    is Double -> format.setFloat(k, v.toFloat())
                    is String -> format.setString(k, v)
                    else -> {}
                }
            }
        }
        android.util.Log.i("KlippEnc", "$encoder ${st.codec} $format")
    }
}
