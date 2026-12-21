package se.gendut.klipp

import android.content.Context
import android.media.MediaRecorder
import java.io.File

/**
 * Records voice-over from the microphone to an AAC file in the app's files (the file is kept so the project
 * can be opened again). 48 kHz mono, 128 kbit/s.
 */
class VoiceOverRecorder(private val context: Context) {
    private var rec: MediaRecorder? = null
    var file: File? = null
        private set

    fun start(): File {
        stopQuietly()
        val dir = File(context.filesDir, "voiceover").apply { mkdirs() }
        val f = claim(dir, java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT).format(java.util.Date()))
        file = null
        var opened: MediaRecorder? = null
        try {
            val r = if (android.os.Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
            opened = r
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(48000)
            r.setAudioChannels(1)
            r.setAudioEncodingBitRate(128_000)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            // microphone busy, no permission …: leave nothing behind after the attempt (the file is this take's own)
            runCatching { opened?.release() }
            f.delete()
            throw e
        }
        rec = opened
        file = f
        return f
    }

    /** Stops; returns the file if anything was recorded. */
    fun stop(): File? {
        val r = rec ?: return null
        rec = null
        val ok = runCatching { r.stop() }.isSuccess
        runCatching { r.release() }
        val f = file
        return if (ok && f != null && f.length() > 0) f else { f?.delete(); null }
    }

    fun stopQuietly() { runCatching { stop() } }

    companion object {
        /**
         * A new file of its own for a take in [dir]: named by the local time [stamp], with _2, _3 … when that name is
         * taken. A name was the time to the second alone, and the clock can show a time again – the hour that repeats
         * when summer time ends, another time zone, a clock set back – so a new take was written over an older one
         * that may lie in a project, or a failed start deleted it. The file is made here (atomically), so it is this
         * take's: deleting it after a failed start removes nothing else.
         */
        internal fun claim(dir: File, stamp: String): File {
            for (n in 1..10_000) {
                val f = File(dir, "voiceover_$stamp" + (if (n == 1) "" else "_$n") + ".m4a")
                if (f.createNewFile()) return f
            }
            throw java.io.IOException("no free name for a voice-over in $dir")
        }
    }
}
