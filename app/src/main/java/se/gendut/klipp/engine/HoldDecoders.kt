package se.gendut.klipp.engine

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.Format
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.exoplayer.image.BitmapFactoryImageDecoder
import androidx.media3.exoplayer.image.ImageDecoder
import androidx.media3.exoplayer.image.ImageDecoderException
import androidx.media3.exoplayer.image.ImageOutputBuffer
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Where Media3 reads pictures, freeze frames ([HoldImage]) are read by Klipp ([HoldBitmaps]: half floats, the chain's own
 * values) and every other picture by Media3's own decoder as before:
 * - [Loader]: the Transformer's (export, pre-render, the freeze frames' videos – see [Perf.assetLoaderFactory]);
 * - [ImageFactory]: the preview player's (CompositionPlayer), read at most at the preview's size.
 * Read as an ordinary PNG a freeze frame would be its stored mapping (a washed-out 8-bit picture).
 */
@androidx.annotation.OptIn(UnstableApi::class)
object HoldDecoders {
    /**
     * The largest side Media3 decodes a picture at (its own GlUtil.MAX_BITMAP_DECODING_SIZE, which the transformer's and
     * the player's defaults use – kept to the library itself, so its value here).
     */
    private const val MAX_PICTURE_SIDE = 4096

    /** One thread for the freeze frames the loaders read (a 4K one is two 64 MB buffers for a moment: one at a time). */
    private val pool by lazy {
        MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor { r -> Thread(r, "hold-pictures").apply { isDaemon = true } })
    }

    /** Media3's loader with its own settings (DefaultAssetLoaderFactory's: sRGB, at most its largest size), made once. */
    @Volatile private var plain: BitmapLoader? = null

    /** The process's [Loader] (the delegate made once – Media3's makes a thread for every factory). */
    fun loader(context: Context): BitmapLoader = Loader(plain ?: synchronized(this) {
        plain ?: androidx.media3.datasource.DataSourceBitmapLoader.Builder(context.applicationContext)
            .setExecutorService(MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor { r -> Thread(r, "pictures").apply { isDaemon = true } }))
            .setBitmapFactoryOptions(android.graphics.BitmapFactory.Options().apply { inPreferredColorSpace = android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB) })
            .setMaximumOutputDimension(MAX_PICTURE_SIDE)
            .build().also { plain = it }
    })

    /** Whether [uri] is a freeze frame's picture (read from the file's first bytes). */
    private fun holdFile(uri: Uri): File? {
        val f = uri.takeIf { it.scheme == "file" }?.path?.let(::File) ?: return null
        if (!f.name.endsWith(".png")) return null
        return f.takeIf { runCatching { it.inputStream().use { s -> HoldImage.info(s) } }.getOrNull() != null }
    }

    /** The Transformer's image loader: freeze frames whole, in floating point; other pictures by [delegate]. */
    class Loader(private val delegate: BitmapLoader) : BitmapLoader {
        override fun supportsMimeType(mimeType: String): Boolean = delegate.supportsMimeType(mimeType)

        override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
            if (HoldImage.info(data) == null) delegate.decodeBitmap(data)
            else pool.submit(Callable { HoldBitmaps.read(data) ?: error("damaged freeze frame") })

        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
            val f = holdFile(uri) ?: return delegate.loadBitmap(uri)
            return pool.submit(Callable {
                f.inputStream().buffered(1 shl 16).use { HoldBitmaps.read(it) } ?: error("damaged freeze frame: ${f.name}")
            })
        }
    }

    /** The preview player's image decoders: [Decoder]. */
    class ImageFactory(context: Context) : ImageDecoder.Factory {
        private val plain = BitmapFactoryImageDecoder.Factory(context.applicationContext).setMaxOutputSize(MAX_PICTURE_SIDE)
        override fun supportsFormat(format: Format): Int = plain.supportsFormat(format)
        override fun createImageDecoder(): ImageDecoder = Decoder()
    }

    /**
     * Media3's BitmapFactoryImageDecoder (with CompositionPlayer's largest size) for every picture but freeze frames,
     * which come out in floating point, at most at the preview's size ([HoldBitmaps.factorFor]).
     */
    // (SimpleDecoder fills the arrays itself, as Media3's own decoders pass them: empty)
    @Suppress("UNCHECKED_CAST")
    class Decoder : SimpleDecoder<DecoderInputBuffer, ImageOutputBuffer, ImageDecoderException>(
        arrayOfNulls<DecoderInputBuffer>(1) as Array<DecoderInputBuffer>, arrayOfNulls<ImageOutputBuffer>(1) as Array<ImageOutputBuffer>,
    ), ImageDecoder {
        override fun getName(): String = "KlippHoldImageDecoder"

        override fun createInputBuffer(): DecoderInputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

        override fun createOutputBuffer(): ImageOutputBuffer = object : ImageOutputBuffer() {
            override fun release() { done(this) }
        }

        private fun done(b: ImageOutputBuffer) = releaseOutputBuffer(b)

        override fun createUnexpectedDecodeException(error: Throwable): ImageDecoderException = ImageDecoderException("Unexpected decode error", error)

        override fun decode(inputBuffer: DecoderInputBuffer, outputBuffer: ImageOutputBuffer, reset: Boolean): ImageDecoderException? {
            val data = inputBuffer.data ?: return ImageDecoderException("no data")
            if (!data.hasArray() || data.arrayOffset() != 0) return ImageDecoderException("unexpected buffer")
            val bytes = data.array()
            val len = data.remaining()
            try {
                val hold = HoldImage.info(bytes, len)
                outputBuffer.bitmap = if (hold == null) androidx.media3.datasource.BitmapUtil.decode(bytes, len, null, MAX_PICTURE_SIDE)
                    else HoldBitmaps.read(bytes, len, HoldBitmaps.factorFor(hold.width, hold.height, VideoPipeline.previewShort))
                        ?: return ImageDecoderException("damaged freeze frame")
            } catch (e: java.io.IOException) {
                return ImageDecoderException(e)
            } catch (e: RuntimeException) {
                return ImageDecoderException("damaged freeze frame", e)
            }
            outputBuffer.timeUs = inputBuffer.timeUs
            return null
        }
    }
}
