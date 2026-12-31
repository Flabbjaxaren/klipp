package se.gendut.klipp.engine

import android.media.*
import android.view.Surface
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class K90eCodecInputTest {
    private class Stub : MediaDecoder() {
        var input: ByteBuffer? = ByteBuffer.allocateDirect(16)
        var lost = false
        var queued: List<Any>? = null
        var bytes = emptyList<Byte>()
        override val name = "stub"
        override val outputFormat: MediaFormat get() = error("unused")
        override fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {}
        override fun start() {}
        override fun flush() {}
        override fun stop() {}
        override fun release() {}
        override fun dequeueInputBuffer(timeoutUs: Long) = 0
        override fun getInputBuffer(index: Int): ByteBuffer? { check(!lost); return input }
        override fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
            queued = listOf<Any>(index, offset, size, presentationTimeUs, flags)
            if (size > 0) input!!.duplicate().let { d -> d.flip(); bytes = List(d.remaining()) { d.get() } }
        }
        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long) = -1
        override fun getOutputBuffer(index: Int): ByteBuffer? = null
        override fun releaseOutputBuffer(index: Int, render: Boolean) {}
    }
    private val codec = Stub()
    private val subject = CodecInput(codec)

    @Test fun ownsBufferAndQueuesIntoFreshDecoderBuffer() {
        val own = subject.buffer(0)
        assertNotSame(codec.input, own)
        own.put(byteArrayOf(1, 2, 3, 4))
        codec.input = ByteBuffer.allocateDirect(16)
        subject.queue(0, 3, 1234L, 1)
        assertEquals(listOf<Byte>(1, 2, 3), codec.bytes)
        assertEquals(listOf<Any>(0, 0, 3, 1234L, 1), codec.queued)
    }
    @Test fun reusesUntilLargerCapacityIsNeeded() {
        val first = subject.buffer(0)
        codec.input = ByteBuffer.allocateDirect(8)
        first.position(3)
        assertSame(first, subject.buffer(0))
        assertEquals(0, first.position()); assertEquals(8, first.limit())
        codec.input = ByteBuffer.allocateDirect(32)
        val larger = subject.buffer(0)
        assertNotSame(first, larger); assertEquals(32, larger.capacity())
    }
    @Test fun emptyEndOfStreamNeedsNoBuffer() {
        codec.input = null
        subject.queue(0, 0, 99L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        assertEquals(listOf<Any>(0, 0, 0, 99L, MediaCodec.BUFFER_FLAG_END_OF_STREAM), codec.queued)
    }
    @Test fun lostDecoderIsNotQueued() {
        subject.buffer(0)
        codec.lost = true
        assertThrows(IllegalStateException::class.java) { subject.queue(0, 1, 0L, 0) }
        assertNull(codec.queued)
    }
    @Test fun dataCannotBeQueuedBeforeTheFirstRead() {
        assertThrows(IllegalStateException::class.java) { subject.queue(0, 1, 0L, 0) }
        assertNull(codec.queued)
    }
    @Test fun missingBufferIsRejected() {
        subject.buffer(0)
        codec.input = null
        assertThrows(IllegalStateException::class.java) { subject.buffer(0) }
        assertThrows(IllegalStateException::class.java) { subject.queue(0, 1, 0L, 0) }
        assertNull(codec.queued)
    }
}
