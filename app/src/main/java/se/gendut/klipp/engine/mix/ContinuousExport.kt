package se.gendut.klipp.engine.mix

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.FrameSnap
import se.gendut.klipp.engine.MediaProbe
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.playable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * F68 step 5: the export's sound through the continuous core – rendered in order, before the export, into one WAV of the
 * timeline's exact length at the project's rate (32-bit float, stereo), published only when whole; the export's
 * composition then plays that WAV as its only sound (the mono fold and the output rate after it, as before). A project
 * the core can't play ([ContinuousOrder.Unsupported]) is exported the old way, with the reason noted – decided before,
 * never as a fallback after a failure: a failure fails the export.
 */
object ContinuousExport {
    /** The export's mixed sound: [uri] of the WAV, or null – the project has no sound to play (as the old path: no sound). */
    class Mix(val uri: Uri?, val file: File?, val frames: Long, val rate: Int)

    /**
     * The mix for snapshot [s] (as the export takes it), or null if the old path plays it (the reason noted). Waits for
     * nothing: the export has awaited its reversals, stand-ins, renders and verdicts. Cancellable; on a failure or a
     * cancellation nothing is left behind.
     */
    suspend fun render(context: Context, s: Snapshot, uriOf: (Long) -> Uri?, master: Float, rate: Int, note: (String) -> Unit): Mix? = withContext(Dispatchers.Default) {
        val ctx = coroutineContext
        val cancel = { ctx.ensureActive() }
        // (the composition's own steps: playable, the in points on their frames, the files' lengths by the player's reader)
        val sp = FrameSnap.snapshot(s.playable(), uriOf)
        val durs = sp.media.associate { it.id to it.duration.takeIf { d -> d > 0 } }
        val order = ContinuousPlanner.plan(
            sp, rate, master,
            md = { MediaProbe.length(uriOf(it), durs[it]) },
            resolve = { CompositionBuilder.playedPick(it, uriOf, strict = true) },
            source = { pick, start, speed, frames, fmt ->
                val guard = DecodeGuard(cancel)
                ClipAudioSource(MediaPcmDecoder(context, pick.uri, guard), start, speed, pick.picks, fmt, frames, guard)
            },
            chain = { effects, fmt -> NativeDsp.of(effects, fmt) },
        )
        when (order) {
            is ContinuousOrder.Unsupported -> { note("continuous audio: ${order.reason} – the old path"); null }
            is ContinuousOrder.Ready -> {
                val plan = order.plan
                if (plan.tracks.isEmpty() || plan.totalFrames == 0L) Mix(null, null, 0, rate)
                else {
                    val dir = File(context.cacheDir, "continuous").apply { mkdirs() }
                    val out = File(dir, "mix_${System.nanoTime()}.wav")
                    writeWav(plan, out, cancel)
                    Mix(Uri.fromFile(out), out, plan.totalFrames, rate)
                }
            }
        }
    }

    /**
     * [plan] rendered from the start into [out]: written as a part file and renamed when whole (never a half file under
     * the name). 32-bit float WAV, exactly [MixPlan.totalFrames] frames.
     */
    internal fun writeWav(plan: MixPlan, out: File, checkCancelled: () -> Unit, block: Int = 4096) {
        val ch = plan.format.channels
        val bytes = plan.totalFrames * ch * 4
        require(bytes + 36 <= 0xFFFFFFFFL) { "the mix is too long for one WAV" }
        val part = File(out.path + ".part")
        try {
            RandomAccessFile(part, "rw").use { f ->
                f.setLength(0)
                val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                h.put("RIFF".toByteArray()).putInt((36 + bytes).toInt()).put("WAVE".toByteArray())
                    .put("fmt ".toByteArray()).putInt(16).putShort(3).putShort(ch.toShort()).putInt(plan.format.sampleRate)
                    .putInt(plan.format.sampleRate * ch * 4).putShort((ch * 4).toShort()).putShort(32)
                    .put("data".toByteArray()).putInt(bytes.toInt())
                f.write(h.array())
                val buf = FloatArray(block * ch)
                val bb = ByteBuffer.allocate(block * ch * 4).order(ByteOrder.LITTLE_ENDIAN)
                MixSession.open(plan, checkCancelled = checkCancelled, maxBlockFrames = block).use { s ->
                    var at = 0L
                    while (at < plan.totalFrames) {
                        val n = minOf(block.toLong(), plan.totalFrames - at).toInt()
                        s.render(at, n, buf)
                        bb.clear(); bb.asFloatBuffer().put(buf, 0, n * ch)
                        f.write(bb.array(), 0, n * ch * 4)
                        at += n
                    }
                }
                check(f.length() == 44 + bytes) { "the mix's file isn't its length" }
            }
            check(part.renameTo(out)) { "the mix's file couldn't be published" }
        } catch (e: Throwable) {
            part.delete(); out.delete()
            throw e
        }
    }
}
