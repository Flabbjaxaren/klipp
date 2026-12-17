package se.gendut.klipp.engine

import android.media.MediaCodec
import java.nio.ByteBuffer

/**
 * A decoder's input through a buffer of our own: the extractor reads a sample into [buffer], and [queue] copies it into
 * the decoder's input buffer – asked for again right then – and queues it.
 *
 * The extractor wrote straight into the decoder's memory before. A decoder that failed meanwhile had already freed it
 * (the OnePlus's ALAC decoder fails at its first frame and releases itself): the extractor's copy hit freed memory and
 * the app died in native code (SIGSEGV in MediaExtractor.readSampleData, drawing a waveform). Asked for again, the
 * buffer of a decoder that has stopped is refused with an exception – the caller's own failure path – and the window
 * left is one short copy instead of a file read.
 */
class CodecInput(private val codec: MediaDecoder) {
    constructor(codec: MediaCodec) : this(MediaDecoder.Device(codec))

    private var own: ByteBuffer? = null

    /** A buffer of ours as large as the decoder's input buffer [index], empty, for the extractor to read into. */
    fun buffer(index: Int): ByteBuffer {
        val cap = (codec.getInputBuffer(index) ?: throw IllegalStateException("the decoder has no input buffer $index")).capacity()
        val b = own?.takeIf { it.capacity() >= cap } ?: ByteBuffer.allocateDirect(cap).also { own = it }
        b.clear(); b.limit(cap)
        return b
    }

    /** The first [size] bytes of [buffer] into the decoder's input buffer [index], queued at [timeUs] with [flags]. */
    fun queue(index: Int, size: Int, timeUs: Long, flags: Int) {
        if (size > 0) {
            val src = (own ?: throw IllegalStateException("nothing read")).duplicate()
            src.position(0); src.limit(size)
            val dst = codec.getInputBuffer(index) ?: throw IllegalStateException("the decoder has no input buffer $index")
            dst.clear(); dst.put(src)
        }
        codec.queueInputBuffer(index, 0, size, timeUs, flags)
    }
}
