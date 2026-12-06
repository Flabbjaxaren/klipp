package se.gendut.klipp.engine.mix

import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.Engine
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * F68 step 4: the engine's audio effects (rust/src/audio.rs FxChain → filmcraft-audio-dsp) as the continuous core's
 * [Dsp]. Unlike the old path's processor, nothing here fails quietly: a chain that can't be made – or is made without
 * every effect asked for (an unknown or unsupported effect, an unknown parameter, a DSP that couldn't be built) – a
 * library that isn't loaded, a call that fails: each throws, so a clip never plays dry or half-dry.
 *
 * The chain is a continuous one (nativeFxNewContinuous): an effect that learns (the noise reduction) warms up on a fixed
 * hold of its first frames, not on its first call's block, so the output doesn't depend on how the core cuts the audio
 * into calls (rust/src/tests.rs f68_*). It is configured once, for the timeline's rate, and never reset by its user.
 */

/** The native chains' calls (replaceable in tests – the real ones are [EngineNative]). */
internal interface NativeFx {
    fun loaded(): Boolean
    /** A continuous chain from the effects' JSON, every one of them or none (0). */
    fun create(json: String): Long
    fun latency(fx: Long, rate: Int): Int
    /** How many of the chain's effects have no DSP at [rate]. */
    fun missing(fx: Long, rate: Int): Int
    fun reset(fx: Long)
    /** [frames] interleaved float frames in place in the direct [buf]; false if it failed (the audio is then untouched). */
    fun process(fx: Long, buf: ByteBuffer, frames: Int, channels: Int, rate: Int): Boolean
    /** A parameter's value (effect slot [index]); NaN if there is none. */
    fun get(fx: Long, index: Int, param: String): Double
    fun set(fx: Long, index: Int, param: String, value: Double): Boolean
    fun free(fx: Long)
}

internal object EngineNative : NativeFx {
    override fun loaded() = Engine.nativeLoaded()
    override fun create(json: String) = Engine.nativeFxNewContinuous(json)
    override fun latency(fx: Long, rate: Int) = Engine.nativeFxLatency(fx, rate)
    override fun missing(fx: Long, rate: Int) = Engine.nativeFxMissing(fx, rate)
    override fun reset(fx: Long) = Engine.nativeFxReset(fx)
    override fun process(fx: Long, buf: ByteBuffer, frames: Int, channels: Int, rate: Int) =
        Engine.nativeFxProcessDirect(fx, buf, 0, frames, channels, true, rate)
    override fun get(fx: Long, index: Int, param: String) = Engine.nativeFxGet(fx, index, param)
    override fun set(fx: Long, index: Int, param: String, value: Double) = Engine.nativeFxSet(fx, index, param, value)
    override fun free(fx: Long) = Engine.nativeFxFree(fx)
}

/**
 * A clip's or a track's effect chain in the continuous core: the effects [effects] (only those [AfxSnap.on] count) in the
 * timeline's [format] (1 or 2 channels – the engine's chains take no more). Its latency is the chain's at the timeline's
 * rate. It holds state ([Dsp.stateful]). [setParam] addresses an effect by its rack slot ([AfxSnap.index]) and a parameter
 * by its engine name, and gives back the value it replaced (read from the chain), or null if there is no such one.
 */
internal class NativeDsp private constructor(
    private val native: NativeFx,
    private val fx: Long,
    private val format: TrackFormat,
    override val latency: Int,
) : Dsp {
    private var buf: ByteBuffer = ByteBuffer.allocateDirect(4096 * format.channels * 4).order(ByteOrder.nativeOrder())
    private var started = false
    private var closed = false

    companion object {
        /** The chain for [effects], or null if none of them is on. Throws if it can't be made. */
        fun of(effects: List<AfxSnap>, format: TrackFormat, native: NativeFx = EngineNative): NativeDsp? {
            val on = effects.filter { it.on }
            if (on.isEmpty()) return null
            require(format.channels in 1..2) { "the engine's effect chains take 1 or 2 channels, not ${format.channels}" }
            check(native.loaded()) { "the native library isn't loaded: effects can't be played" }
            val json = AfxSnap.chainJson(on)
            val fx = native.create(json)
            check(fx != 0L) { "the effect chain couldn't be made: $json" }
            try {
                // (configures the chain for the timeline's rate: from here on it is never reconfigured) – and every effect
                // asked for must have been built: a chain with some of them left out is no chain
                val latency = native.latency(fx, format.sampleRate)
                val missing = native.missing(fx, format.sampleRate)
                check(missing == 0) { "$missing of the chain's effects couldn't be built: $json" }
                check(latency in 0..format.sampleRate * 10) { "latency $latency" }
                return NativeDsp(native, fx, format, latency)
            } catch (e: Throwable) {
                runCatching { native.free(fx) }.onFailure { e.addSuppressed(it) }
                throw e
            }
        }
    }

    override val stateful: Boolean get() = true

    override fun process(samples: FloatArray, frames: Int) {
        check(!closed) { "chain closed" }
        if (frames == 0) return
        if (!started) {
            // (the configured values and the overrides given at registration glide from the defaults unless snapped:
            // the old path's processor was reset by Media3's flush before its first audio, this one is reset here once)
            native.reset(fx)
            started = true
        }
        val n = frames * format.channels
        if (buf.capacity() < n * 4) buf = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
        val f = buf.asFloatBuffer()
        f.put(samples, 0, n)
        check(native.process(fx, buf, frames, format.channels, format.sampleRate)) { "the effect chain failed" }
        f.rewind()
        f.get(samples, 0, n)
    }

    override fun setParam(effect: Int, param: String, value: Float): Float? {
        check(!closed) { "chain closed" }
        val before = native.get(fx, effect, param)
        if (before.isNaN()) return null
        if (!native.set(fx, effect, param, value.toDouble())) return null
        return before.toFloat()
    }

    override fun close() {
        if (closed) return
        closed = true
        native.free(fx)
    }
}
