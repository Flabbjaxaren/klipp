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
 *
 * The file always has one owner: [render] until it hands the [Mix] over (it deletes the file on any failure or
 * cancellation, also one that comes after the file is published but before the result is returned), the export after
 * ([discard]). Every file in use is claimed in [MixFiles] from before it is made until it is deleted; the sweep deletes
 * only files nobody in this (the app's only) process has claimed – those a process that died left behind. A file's age
 * says nothing about whether it is still in use.
 */
object ContinuousExport {
    /** The export's mixed sound: [uri] of the WAV, or null – the project has no sound to play (as the old path: no sound). */
    class Mix(val uri: Uri?, val file: File?, val frames: Long, val rate: Int)

    /** Space kept free beside the mix (the export's own file and the system need room too). */
    private const val RESERVE_BYTES = 256L * 1024 * 1024


    /** The disk hasn't room for the mix: [needed] bytes (the mix and a reserve), [usable] free. */
    class NoRoom(val needed: Long, val usable: Long) :
        java.io.IOException("not enough space for the export's sound: ${needed / 1_048_576} MB needed, ${usable / 1_048_576} MB free")

    /**
     * The mix for snapshot [s] (as the export takes it), or null if the old path plays it (the reason noted). Waits for
     * nothing: the export has awaited its reversals, stand-ins, renders and verdicts. Cancellable; on a failure or a
     * cancellation nothing is left behind. [progress]: the share rendered (0–1).
     */
    suspend fun render(
        context: Context, s: Snapshot, uriOf: (Long) -> Uri?, master: Float, rate: Int, note: (String) -> Unit,
        progress: (Float) -> Unit = {},
        /** The normalization's raise past the peaks, with the mix's limiter (see [ContinuousPlanner.plan]). */
        boostDb: Float = 0f,
    ): Mix? {
        val dir = File(context.cacheDir, "continuous")
        return renderPlanned(dir, rate, progress, note) { cancel ->
            // (the composition's own steps: playable, the in points on their frames, the files' lengths by the player's reader)
            val sp = FrameSnap.snapshot(s.playable(), uriOf)
            val durs = sp.media.associate { it.id to it.duration.takeIf { d -> d > 0 } }
            ContinuousPlanner.plan(
                sp, rate, master,
                md = { MediaProbe.length(uriOf(it), durs[it]) },
                resolve = { CompositionBuilder.playedPick(it, uriOf, strict = true) },
                source = { pick, start, speed, frames, fmt ->
                    val guard = DecodeGuard(cancel)
                    ClipAudioSource(MediaPcmDecoder(context, pick.uri, guard), start, speed, pick.picks, fmt, frames, guard, layout = pick.layout)
                },
                chain = { effects, fmt -> NativeDsp.of(effects, fmt) },
                boostDb = boostDb,
            )
        }
    }

    /**
     * The steps of [render] after the planning ([order]), into [dir]: the sweep, the space check, the WAV, the handover.
     * [afterPublish] (tests): called once the file is whole, before the result is handed over.
     */
    internal suspend fun renderPlanned(
        dir: File, rate: Int, progress: (Float) -> Unit, note: (String) -> Unit,
        afterPublish: () -> Unit = {}, order: (cancel: () -> Unit) -> ContinuousOrder,
    ): Mix? {
        var made: File? = null
        try {
            return withContext(Dispatchers.Default) {
                val ctx = coroutineContext
                val cancel = { ctx.ensureActive() }
                when (val o = order(cancel)) {
                    is ContinuousOrder.Unsupported -> { note("continuous audio: ${o.reason} – the old path"); null }
                    is ContinuousOrder.Ready -> {
                        val plan = o.plan
                        if (plan.tracks.isEmpty() || plan.totalFrames == 0L) Mix(null, null, 0, rate)
                        else if (sampleBytes(plan) == null) { note("continuous audio: the mix is too long for one WAV – the old path"); null }
                        else {
                            dir.mkdirs()
                            sweep(dir)
                            val out = File(dir, "mix_${System.nanoTime()}.wav")
                            MixFiles.claim(out)
                            made = out
                            checkRoom(dir, wavBytes(plan))
                            writeWav(plan, out, cancel, progress = progress)
                            afterPublish()
                            Mix(Uri.fromFile(out), out, plan.totalFrames, rate)
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            made?.let { f -> f.delete(); File(f.path + ".part").delete(); MixFiles.release(f) }
            throw e
        }
    }

    /** The export is done with [mix]: its file deleted and its claim released. */
    fun discard(mix: Mix?) {
        val f = mix?.file ?: return
        f.delete()
        MixFiles.release(f)
    }

    /** The WAV's size in bytes for [plan] at [bytesPerSample] (header included), overflow-safe. */
    internal fun wavBytes(plan: MixPlan, bytesPerSample: Int = sampleBytes(plan) ?: 4): Long =
        Math.addExact(44L, Math.multiplyExact(Math.multiplyExact(plan.totalFrames, plan.format.channels.toLong()), bytesPerSample.toLong()))

    /**
     * The mix's sample size in the WAV: 32-bit float, or – a mix too long for that in one WAV (4 GiB: about 3 h 6 min of
     * 48 kHz stereo, F99) – 16-bit, twice as long; null: too long for that too (the old path exports it).
     */
    internal fun sampleBytes(plan: MixPlan): Int? = listOf(4, 2).firstOrNull { b ->
        runCatching { Math.addExact(44L, Math.multiplyExact(Math.multiplyExact(plan.totalFrames, plan.format.channels.toLong()), b.toLong())) - 8 <= 0xFFFFFFFFL }.getOrDefault(false)
    }

    /** Room in [dir] for [bytes] and the reserve, or [NoRoom]. */
    internal fun checkRoom(dir: File, bytes: Long, usable: Long = dir.usableSpace) {
        val needed = Math.addExact(bytes, RESERVE_BYTES)
        if (usable < needed) throw NoRoom(needed, usable)
    }

    /** Mix files and their parts in [dir] that no one has claimed ([MixFiles]): left by a process that died. */
    internal fun sweep(dir: File) {
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith("mix_") && (f.name.endsWith(".wav") || f.name.endsWith(".wav.part")) && !MixFiles.claimed(f)) f.delete()
        }
    }

    /**
     * [plan] rendered from the start into [out]: written as a part file and renamed when whole (never a half file under
     * the name). 32-bit float WAV ([sampleBytes]: 16-bit for a very long one), exactly [MixPlan.totalFrames] frames.
     * [progress]: the share written (0–1).
     */
    internal fun writeWav(plan: MixPlan, out: File, checkCancelled: () -> Unit, block: Int = 4096, progress: (Float) -> Unit = {},
                          bytesPerSample: Int = sampleBytes(plan) ?: throw IllegalArgumentException("the mix is too long for one WAV")) {
        val ch = plan.format.channels
        val bps = bytesPerSample
        require(bps == 4 || bps == 2)
        val total = wavBytes(plan, bps)
        require(total - 8 <= 0xFFFFFFFFL) { "the mix is too long for one WAV" }
        val bytes = total - 44
        val part = File(out.path + ".part")
        try {
            RandomAccessFile(part, "rw").use { f ->
                f.setLength(0)
                val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                h.put("RIFF".toByteArray()).putInt((36 + bytes).toInt()).put("WAVE".toByteArray())
                    .put("fmt ".toByteArray()).putInt(16).putShort(if (bps == 4) 3 else 1).putShort(ch.toShort()).putInt(plan.format.sampleRate)
                    .putInt(plan.format.sampleRate * ch * bps).putShort((ch * bps).toShort()).putShort((bps * 8).toShort())
                    .put("data".toByteArray()).putInt(bytes.toInt())
                f.write(h.array())
                val buf = FloatArray(block * ch)
                val bb = ByteBuffer.allocate(block * ch * bps).order(ByteOrder.LITTLE_ENDIAN)
                MixSession.open(plan, checkCancelled = checkCancelled, maxBlockFrames = block).use { s ->
                    var at = 0L
                    var shown = -1
                    while (at < plan.totalFrames) {
                        val n = minOf(block.toLong(), plan.totalFrames - at).toInt()
                        s.render(at, n, buf)
                        bb.clear()
                        if (bps == 4) bb.asFloatBuffer().put(buf, 0, n * ch)
                        else { val sb = bb.asShortBuffer(); for (i in 0 until n * ch) sb.put(Math.round(buf[i].coerceIn(-1f, 1f) * 32767f).toShort()) }
                        f.write(bb.array(), 0, n * ch * bps)
                        at += n
                        val pc = (at * 100 / plan.totalFrames).toInt()
                        if (pc != shown) { shown = pc; progress(at.toFloat() / plan.totalFrames) }
                    }
                }
                check(f.length() == total) { "the mix's file isn't its length" }
            }
            check(part.renameTo(out)) { "the mix's file couldn't be published" }
        } catch (e: Throwable) {
            part.delete(); out.delete()
            throw e
        }
    }
}

/**
 * The mix files in use in this process – a render's, an export's – each claimed before it is made and released once
 * deleted. The sweep never touches a claimed one, however old (a long render);
 * the app runs in one process, so a file no one here has claimed was left by one that died.
 */
internal object MixFiles {
    private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun claim(f: File) { active += f.absolutePath }
    fun release(f: File) { active -= f.absolutePath }
    /** [f] or its part file is claimed. */
    fun claimed(f: File): Boolean = active.contains(f.absolutePath) || active.contains(f.absolutePath.removeSuffix(".part"))
}
