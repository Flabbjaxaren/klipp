package android.media

import java.nio.ByteBuffer

/**
 * An encoder's input picture in memory: 4:2:0 with interleaved chroma, 16-bit samples for P010 and 8-bit otherwise. In
 * Android's own package, as Image's constructor isn't open to others.
 */
class K75MediaImage(private val kind: Int, private val w: Int, private val h: Int, bytesPerSample: Int) : Image() {
    private class Part(private val data: ByteBuffer, private val row: Int, private val pixel: Int) : Image.Plane() {
        override fun getBuffer(): ByteBuffer = data
        override fun getRowStride(): Int = row
        override fun getPixelStride(): Int = pixel
    }

    private val parts: Array<Image.Plane> = arrayOf(
        Part(ByteBuffer.allocateDirect(w * h * bytesPerSample), w * bytesPerSample, bytesPerSample),
        Part(ByteBuffer.allocateDirect(w * h / 2 * bytesPerSample), w * bytesPerSample, 2 * bytesPerSample),
        Part(ByteBuffer.allocateDirect(w * h / 2 * bytesPerSample), w * bytesPerSample, 2 * bytesPerSample),
    )

    @Volatile var closed = false
        private set

    override fun getFormat(): Int = kind
    override fun getWidth(): Int = w
    override fun getHeight(): Int = h
    override fun getTimestamp(): Long = 0L
    override fun getPlanes(): Array<Image.Plane> = parts
    override fun close() { closed = true }
}
