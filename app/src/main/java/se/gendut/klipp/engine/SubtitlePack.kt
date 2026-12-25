package se.gendut.klipp.engine

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The download is a pinned F16 checkpoint. Only its locally quantized, separately verified form goes to Whisper. */
data class SubtitlePack(val recipe: String, val installedBytes: Long, val installedHash: String) {
    internal suspend fun install(context: Context, model: SpeechModel, file: File, report: (Float) -> Unit) =
        withContext(Dispatchers.IO) {
            check(Whisper.available)
            val source = File(file.path + ".source")
            val partial = File(source.path + ".part")
            val temp = File(file.path + ".converting")
            temp.delete()
            val resume = (source.length() + partial.length()).coerceAtMost(model.bytes)
            check(file.parentFile!!.usableSpace >= model.bytes - resume + installedBytes + (16L shl 20)) {
                "Insufficient space for the speech model"
            }
            val scope = currentCoroutineContext()
            val download = Download(model.url, model.sha256, model.bytes, source)
            // A cancelled conversion may have left a complete checkpoint behind.
            if (source.exists() && (source.length() != model.bytes || SpeechModels.sha256(source) != model.sha256)) source.delete()
            download.run { report(0.85f * it / model.bytes) }
            scope.ensureActive()
            try {
                val plan = context.assets.open("subtitle/$recipe.recipe").use { it.readBytes() }
                check(Whisper.nativeConvert(source.path, temp.path, plan) {
                    scope.ensureActive()
                    report(0.85f + 0.14f * it / 100)
                }) { "Model conversion failed" }
                check(temp.length() == installedBytes && SpeechModels.sha256(temp) == installedHash) {
                    "Unexpected converted model"
                }
                scope.ensureActive()
                check(temp.renameTo(file)) { "Could not save model" }
                source.delete()
                report(1f)
            } finally {
                temp.delete()
            }
        }
}
