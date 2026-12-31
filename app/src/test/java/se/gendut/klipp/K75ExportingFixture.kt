package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.media.MediaCodecInfo
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ListenerSet
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EncoderUtil
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.KlippLastFrame
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.TransformationRequest
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import se.gendut.klipp.engine.*
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Media3's transcoder with the encoding taken out: it is built, started and listened to for real, [K75ExportingEncoder] says how it ends. */
@Implements(value = Transformer::class, isInAndroidSdk = false)
class K75ExportingTransformerShadow {
    @RealObject lateinit var real: Transformer

    @Implementation fun start(composition: Composition, path: String) = K75ExportingEncoder.started(real, composition, path)

    @Implementation fun getProgress(progressHolder: ProgressHolder): Int = K75ExportingEncoder.progressOf(progressHolder)

    @Implementation fun cancel() = K75ExportingEncoder.cancelled(real)
}

/** Android's file reader: every file has [tracks]. */
@Implements(MediaExtractor::class)
class K75ExportingExtractorShadow {
    @Implementation fun setDataSource(context: Context, uri: Uri, headers: Map<String, String>?) = Unit

    @Implementation fun setDataSource(source: MediaDataSource) = Unit

    @Implementation fun getTrackCount(): Int = tracks.size

    @Implementation fun getTrackFormat(index: Int): MediaFormat = tracks[index]

    @Implementation fun release() = Unit

    companion object {
        @Volatile var tracks: List<MediaFormat> = emptyList()
    }
}

/** What the transcoder does with each composition it is given. */
internal object K75ExportingEncoder {
    /** One start of the transcoder; its end is told on the main thread, as Media3 does. */
    class Attempt(val transformer: Transformer, val composition: Composition, val path: String, val number: Int) {
        @Volatile var cancelled = false

        private fun tell(event: (Transformer.Listener) -> Unit) {
            Handler(Looper.getMainLooper()).post {
                if (cancelled) return@post
                @Suppress("UNCHECKED_CAST")
                val listeners = read(transformer, "listeners") as ListenerSet<Transformer.Listener>
                listeners.sendEvent(C.INDEX_UNSET) { event(it) }
            }
        }

        fun finish(width: Int = 1280, height: Int = 720, bitrate: Int = 5_000_000, bytes: ByteArray = FILM) {
            File(path).writeBytes(bytes)
            val result = ExportResult.Builder().setWidth(width).setHeight(height).setAverageVideoBitrate(bitrate).setVideoEncoderName("klipp.test").build()
            tell { it.onCompleted(composition, result) }
        }

        fun fail(e: ExportException) {
            File(path).writeBytes(byteArrayOf(0))
            tell { it.onError(composition, ExportResult.Builder().build(), e) }
        }

        fun fallBack(from: Int, to: Int) {
            fun request(mode: Int) = TransformationRequest.Builder().setHdrMode(mode).build()
            tell { it.onFallbackApplied(composition, request(from), request(to)) }
        }

        /** The factory as given to Media3, also when Klipp's own wraps it. */
        val givenFactory: Any get() = read(transformer, "encoderFactory")!!
        val factory: DefaultEncoderFactory get() = givenFactory as? DefaultEncoderFactory ?: read(givenFactory, "base") as DefaultEncoderFactory
        val video: VideoEncoderSettings get() = read(factory, "requestedVideoEncoderSettings") as VideoEncoderSettings
        val request: TransformationRequest get() = read(transformer, "transformationRequest") as TransformationRequest
    }

    val FILM = ByteArray(200_000) { (it % 251).toByte() }

    val cancelLoopers = mutableListOf<Looper?>()
    var cancelThrows = false
    val attempts = ArrayList<Attempt>()
    val cancels: Int get() = attempts.count { it.cancelled }

    /** How each start ends; nothing called on it: the encoder goes on for ever. */
    var plan: (Attempt) -> Unit = { it.finish() }

    /** What the progress poll is told; null: not known yet. */
    var percent: Int? = null

    fun reset() { cancelLoopers.clear(); cancelThrows = false; attempts.clear(); plan = { it.finish() }; percent = null }

    fun started(t: Transformer, c: Composition, path: String) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "the transcoder is started on the main thread" }
        val a = Attempt(t, c, path, attempts.size + 1)
        attempts += a
        plan(a)
    }

    fun progressOf(holder: ProgressHolder): Int {
        val p = percent ?: return Transformer.PROGRESS_STATE_WAITING_FOR_AVAILABILITY
        holder.progress = p
        return Transformer.PROGRESS_STATE_AVAILABLE
    }

    fun cancelled(t: Transformer) {
        cancelLoopers += Looper.myLooper()
        attempts.filter { it.transformer === t }.forEach { it.cancelled = true }
        if (cancelThrows) error("cancel failed")
    }

    fun read(o: Any, field: String): Any? =
        generateSequence<Class<*>>(o.javaClass) { it.superclass }.firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == field } }
            .apply { isAccessible = true }.get(o)

    // ------------------------------------------------------------------ Media3's errors

    fun codecError(code: Int, cause: Throwable = IllegalStateException("codec")): ExportException =
        ExportException.createForCodec(cause, code, ExportException.CodecInfo("test", true, false, "klipp.test"))

    fun readError(): ExportException = ExportException.createForAssetLoader(java.io.IOException("read"), ExportException.ERROR_CODE_IO_UNSPECIFIED)

    /** The encoder gave fewer frames than it got. */
    fun lostFrames(): ExportException {
        val long = Long::class.javaPrimitiveType
        val made = ExportException.MissingVideoFrames::class.java.getDeclaredConstructor(long, long, long, long).apply { isAccessible = true }
            .newInstance(50L, 48L, 1_880_000L, 1_960_000L)
        return codecError(ExportException.ERROR_CODE_ENCODING_FAILED, made)
    }
}

/** MediaStore with one folder of its own: what is saved, published and removed. */
class K75ExportingMediaProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        if (refuseInsert) return null
        val id = rows.size + 1L
        rows[id] = Row(ContentValues(values!!),File.createTempFile("k75movie", ".mp4").apply { deleteOnExit() })
        return ContentUris.withAppendedId(uri, id)
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int {
        val row = rows[ContentUris.parseId(uri)] ?: return 0
        if (refusePublish) return 0
        row.values.putAll(values!!)
        return 1
    }

    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int {
        val row = rows[ContentUris.parseId(uri)] ?: return 0
        row.deleted = true
        return 1
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val row = rows.getValue(ContentUris.parseId(uri))
        if (mode.startsWith("r") && cutShort) row.file.writeBytes(row.file.readBytes().copyOf(10))
        return ParcelFileDescriptor.open(row.file, ParcelFileDescriptor.parseMode(mode))
    }

    class Row(val values: ContentValues, val file: File, var deleted: Boolean = false) {
        val pending: Int? get() = values.getAsInteger(MediaStore.Video.Media.IS_PENDING)
        val name: String? get() = values.getAsString(MediaStore.Video.Media.DISPLAY_NAME)
    }

    companion object {
        val rows = LinkedHashMap<Long, Row>()
        var refuseInsert = false
        var refusePublish = false
        var cutShort = false
        fun reset() { rows.clear(); refuseInsert = false; refusePublish = false; cutShort = false }
    }
}

/** The phone the export tests run on, and a way to run a suspending export to its end. */
internal object K75Exporting {
    val ctx: Context get() = RuntimeEnvironment.getApplication()

    /** H.264 High level 3.1 (1280×720, 17.5 Mbit/s) and HEVC Main 10 with HDR editing. */
    private val probe = se.gendut.klipp.engine.FrameSnap.probe
    fun setUp() {
        // A synthetic file has an exact frame at each requested cut. No system extractor can read it.
        se.gendut.klipp.engine.FrameSnap.probe = { _, _, at -> at }
        ShadowMediaCodecList.reset()
        val p = { profile: Int, level: Int -> MediaCodecInfo.CodecProfileLevel().also { it.profile = profile; it.level = level } }
        encoder("klipp.test.avc", MimeTypes.VIDEO_H264, p(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, MediaCodecInfo.CodecProfileLevel.AVCLevel31))
        encoder("klipp.test.hevc", MimeTypes.VIDEO_H265,
            p(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, HEVC_LEVEL), p(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, HEVC_LEVEL),
            p(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10, HEVC_LEVEL))
        val aac = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createAudioFormat(MimeTypes.AUDIO_AAC, 48_000, 2)).setIsEncoder(true).build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName("klipp.test.aac").setIsEncoder(true).setCapabilities(aac).build())
        EncoderUtil.clearCachedEncoders()
        // (whether 10-bit buffers can be made is a phone's answer, asked once per process: given here)
        tenBitProfiles[MimeTypes.VIDEO_H265] = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 to HEVC_LEVEL
        forgetAvcHigh()

        K75ExportingEncoder.reset()
        K75ExportingMediaProvider.reset()
        K75ExportingExtractorShadow.tracks = listOf(MediaFormat.createVideoFormat(MimeTypes.VIDEO_H264, 1280, 720))
        Robolectric.setupContentProvider(K75ExportingMediaProvider::class.java, MediaStore.AUTHORITY)
        SourceIds.resetForTest()
        FrameHolds.init(ctx)
        // (made once per process: the one of an earlier test went with its folder)
        BlankFrame::class.java.getDeclaredField("f").apply { isAccessible = true }.set(null, null)
        KlippLastFrame.takeLost()
        VideoPipeline.depthReader = { _, _ -> 8 }
    }

    fun tearDown() {
        se.gendut.klipp.engine.FrameSnap.probe = probe
        se.gendut.klipp.engine.FrameSnap.clearForTest()
        ShadowMediaCodecList.reset()
        EncoderUtil.clearCachedEncoders()
        tenBitProfiles.clear()
        forgetAvcHigh()
        K75ExportingEncoder.reset()
        K75ExportingMediaProvider.reset()
        K75ExportingExtractorShadow.tracks = emptyList()
        VideoPipeline.depthReader = null
        FrameHolds.taker = null
        SourceIds.onProjectSource = null
        SourceIds.resetForTest()
        AudioStreams.timingForTest = null
        LiveCuts.oneRenderer = true
        TauTrace.stop()
        KlippLastFrame.takeLost()
    }

    private const val HEVC_LEVEL = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51

    @Suppress("UNCHECKED_CAST")
    private val tenBitProfiles: HashMap<String, Pair<Int, Int>?>
        get() = K75ExportingEncoder.read(VideoPipeline, "profileCache") as HashMap<String, Pair<Int, Int>?>

    /**
     * The Exporter asks once per process whether some encoder makes H.264 High, and keeps the answer – also one from
     * another test's phone, with other encoders or none. Its lazy value is put back to not asked: the Exporter's own code
     * looks again, at its next use, in the list of the phone there is then.
     */
    private fun forgetAvcHigh() {
        val kept = K75ExportingEncoder.read(Exporter, "avcHighSupported\$delegate")!!
        // (the lazy value lets go of its block once it has an answer; the block itself is a static method of the Exporter)
        val ask = Exporter::class.java.declaredMethods
            .single { "avcHighSupported" in it.name && it.parameterCount == 0 && java.lang.reflect.Modifier.isStatic(it.modifiers) }
            .apply { isAccessible = true }
        val unasked = lazy { ask.invoke(null) as Boolean }
        for (name in listOf("initializer", "_value"))
            kept.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(kept, K75ExportingEncoder.read(unasked, name))
    }

    private fun encoder(name: String, mime: String, vararg levels: MediaCodecInfo.CodecProfileLevel) {
        val format = MediaFormat.createVideoFormat(mime, 1280, 720)
        if (mime == MimeTypes.VIDEO_H265) format.setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing, true)
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder().setMediaFormat(format).setIsEncoder(true)
            .setProfileLevels(arrayOf(*levels)).setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)).build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(true).setCapabilities(caps).build())
    }

    // ------------------------------------------------------------------ sources

    private val made = AtomicInteger()

    /** A source in the app's own folder (not copied by the export), known as SDR or as HDR of [kind]. */
    fun source(kind: VideoHdr.Kind? = null, known: Boolean = true): Uri {
        val f = File(ctx.cacheDir, "k75/source${made.incrementAndGet()}.mp4").apply { parentFile!!.mkdirs(); writeText("source $name") }
        return Uri.fromFile(f).also { if (known) Perf.hdrForTest(it, kind != null, kind ?: VideoHdr.Kind.HLG) }
    }

    // ------------------------------------------------------------------ running

    fun <T> begin(block: suspend CoroutineScope.() -> T): Deferred<T> = CoroutineScope(SupervisorJob() + Dispatchers.Main).async(block = block)

    /** The main thread's work done, and background work waited for, until [done]. */
    fun drive(job: Deferred<*>, done: () -> Boolean = { job.isCompleted }) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (!done()) {
            check(System.nanoTime() < until) { "the export did not get there" }
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            if (!done()) runBlocking { withTimeoutOrNull(2) { job.join() } }
        }
    }

    fun <T> end(job: Deferred<T>): T { drive(job); return runBlocking { job.await() } }
    fun <T> run(block: suspend CoroutineScope.() -> T): T = end(begin(block))
}
