package se.gendut.klipp

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.K75MediaImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaCrypto
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Looper
import android.view.Surface
import androidx.media3.common.util.ListenerSet
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.Buffer
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** How one encoder (by its name) behaves; as made, it encodes everything it is given. */
class K75MediaBehaviour {
    /** It can't be opened. */
    @Volatile var openError: IOException? = null
    /** It refuses the format. */
    @Volatile var configureError: RuntimeException? = null
    /** Its answer to the request for output number [failAtSample] (from 0). */
    @Volatile var outputError: RuntimeException? = null
    @Volatile var failAtSample = 0
    /** It takes input and gives nothing at all; each time it is asked, a second passes on Android's clock. */
    @Volatile var silent = false
    /** It never says that its stream ended. */
    @Volatile var noEnd = false
    @Volatile var noInputBuffer = false
    @Volatile var inputBusy = 0
    @Volatile var signals = intArrayOf()
    @Volatile var noOutput = false
    @Volatile var nullEos = false
    /** The picture (from 0) that never comes out. */
    @Volatile var loses = -1
    /** Where its parameter sets are: "format", "buffer" or "none". */
    @Volatile var csd = "format"
    /** The profile its output format states. */
    @Volatile var profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
    @Volatile var stride: Int? = null
    @Volatile var slice: Int? = null
    @Volatile var inputCapacity: Int? = null
    @Volatile var duplicateAt = -1
    @Volatile var partialAt = -1
    @Volatile var endAt = -1
    /** The format of its input pictures; null: it only has input buffers. */
    @Volatile var imageFormat: Int? = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
    /** stop() hangs until this opens. */
    @Volatile var stopLatch: CountDownLatch? = null
}

/** What the phone does in these tests: its encoders, muxers, readers, GPU and Media3's Transformer, all in memory. */
object K75MediaPlatform {
    private val behaviours = ConcurrentHashMap<String, K75MediaBehaviour>()
    val codecs = CopyOnWriteArrayList<K75MediaCodecShadow>()
    val muxers = CopyOnWriteArrayList<K75MediaMuxerShadow>()
    val transforms = CopyOnWriteArrayList<K75MediaTransformerShadow>()
    val openExtractors = AtomicInteger()
    val openContexts = AtomicInteger()
    val openSurfaces = AtomicInteger()
    val openDisplays = AtomicInteger()
    /** The uniforms each picture was drawn with, by name. */
    val draws = CopyOnWriteArrayList<Map<String, List<Float>>>()
    enum class Fault { NONE, CHOOSE_FALSE, CHOOSE_EMPTY, MAKE_CURRENT, LINK }
    @Volatile var muxerFault: (String) -> Unit = {}
    @Volatile var fault = Fault.NONE
    @Volatile var shadersCompile = true
    @Volatile var onTransform: (K75MediaTransformerShadow) -> Unit = {}
    /** The byte every read of the framebuffer gives, in turn. */
    val readBytes = CopyOnWriteArrayList<Byte>()
    val reads = AtomicInteger()

    internal val uniformNames = CopyOnWriteArrayList<String>()
    internal val uniforms = ConcurrentHashMap<String, List<Float>>()
    /** The encoder whose surface this thread draws into, and the time of what it is drawing. */
    internal val surfaceCodec = ThreadLocal<K75MediaCodecShadow>()
    internal val presentation = ThreadLocal<Long>()

    fun behaviour(name: String): K75MediaBehaviour = behaviours.getOrPut(name) { K75MediaBehaviour() }

    fun reset() {
        behaviours.clear(); codecs.clear(); muxers.clear(); transforms.clear(); draws.clear(); readBytes.clear()
        uniformNames.clear(); uniforms.clear()
        openExtractors.set(0); openDisplays.set(0); openContexts.set(0); openSurfaces.set(0); reads.set(0)
        muxerFault = {}
        fault = Fault.NONE
        shadersCompile = true
        onTransform = {}
        ShadowMediaCodecList.reset()
    }

    const val P010 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
    const val YUV8 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible

    /** The phone lists a hardware HEVC encoder [name]. */
    fun addHevc(name: String, tenBit: Boolean = true) {
        val level = MediaCodecInfo.CodecProfileLevel().apply {
            profile = if (tenBit) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
        }
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080)).setIsEncoder(true)
            .setProfileLevels(arrayOf(level)).setColorFormats(intArrayOf(if (tenBit) P010 else YUV8)).build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(true).setIsHardwareAccelerated(true).setCapabilities(caps).build())
    }

    fun addAac(name: String) {
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2)).setIsEncoder(true)
            .setProfileLevels(arrayOf(MediaCodecInfo.CodecProfileLevel().apply { profile = MediaCodecInfo.CodecProfileLevel.AACObjectLC }))
            .build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(true).setCapabilities(caps).build())
    }

    /** What a codec in its error state answers. */
    fun codecError(message: String) = IllegalStateException(message).apply {
        stackTrace = arrayOf(StackTraceElement("android.media.MediaCodec", "native_dequeueOutputBuffer", null, 1))
    }

    // ---------------------------------------------------------------- threads

    private val never = CountDownLatch(1)

    /** Runs what is posted to the main thread (this one) until [done]. */
    fun until(what: String, done: () -> Boolean) {
        val main = shadowOf(Looper.getMainLooper())
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (true) {
            main.idle()
            if (done()) break
            check(System.nanoTime() < end) { "after 30 s, still not: $what" }
            never.await(5, TimeUnit.MILLISECONDS)
        }
        main.idle()
    }

    fun <T> begin(block: () -> T): CompletableFuture<T> {
        val out = CompletableFuture<T>()
        Thread({ try { out.complete(block()) } catch (e: Throwable) { out.completeExceptionally(e) } }, "k75-media").apply { isDaemon = true }.start()
        return out
    }

    fun <T> end(f: CompletableFuture<T>): T {
        until("the work beside the main thread is done") { f.isDone }
        try { return f.get() } catch (e: ExecutionException) { throw e.cause ?: e }
    }

    /** [block] on a thread of its own, while the main thread does what it is asked to. */
    fun <T> offMain(block: () -> T): T = end(begin(block))
}

/** A film file as the muxer and the extractor of these tests write and read it. */
class K75MediaMovie(val rotation: Int, val tracks: List<Track>, val samples: List<Sample>) {
    class Track(val mime: String, val width: Int = 0, val height: Int = 0, val csd: Int = 1)
    class Sample(val track: Int, val ptsUs: Long, val size: Int, val flags: Int) {
        val end get() = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
    }

    fun track(kind: String): Int = tracks.indexOfFirst { it.mime.startsWith("$kind/") }
    /** The times of the [kind] track's samples, as written. */
    fun times(kind: String): List<Long> = track(kind).let { t -> samples.filter { it.track == t && !it.end }.map { it.ptsUs } }
    fun endOf(kind: String): Long? = track(kind).let { t -> samples.firstOrNull { it.track == t && it.end }?.ptsUs }

    fun bytes(): ByteArray = JSONObject().put("rotation", rotation)
        .put("tracks", JSONArray(tracks.map { JSONObject().put("mime", it.mime).put("w", it.width).put("h", it.height).put("csd", it.csd) }))
        .put("samples", JSONArray(samples.map { JSONArray(listOf(it.track, it.ptsUs, it.size, it.flags)) })).toString().toByteArray()

    companion object {
        fun of(f: File) = of(f.readBytes())
        fun of(b: ByteArray): K75MediaMovie = try {
            val o = JSONObject(String(b))
            val t = o.getJSONArray("tracks")
            val s = o.getJSONArray("samples")
            K75MediaMovie(o.getInt("rotation"),
                List(t.length()) { i -> t.getJSONObject(i).let { Track(it.getString("mime"), it.getInt("w"), it.getInt("h"), it.getInt("csd")) } },
                List(s.length()) { i -> s.getJSONArray(i).let { Sample(it.getInt(0), it.getLong(1), it.getInt(2), it.getInt(3)) } })
        } catch (e: org.json.JSONException) {
            throw IOException("not a film file", e)
        }

        /** A picture track with its frames at [times] (µs), a keyframe every [keyEvery]. */
        fun video(times: List<Long>, width: Int = 1280, height: Int = 720, csd: Int = 1, keyEvery: Int = 25) =
            K75MediaMovie(0, listOf(Track(MediaFormat.MIMETYPE_VIDEO_AVC, width, height, csd)),
                times.mapIndexed { i, t -> Sample(0, t, 10, if (i % keyEvery == 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0) })
    }
}

@Implements(MediaCodec::class)
class K75MediaCodecShadow {
    private class Out(val data: ByteArray, val ptsUs: Long, val flags: Int)

    @get:JvmName("getCodecName") var name = ""
        private set
    lateinit var format: MediaFormat
        private set
    @Volatile var stops = 0
        private set
    @Volatile var released = false
        private set
    /** The bytes queued to it. */
    @Volatile var inputBytes = 0L
        private set
    private val b get() = K75MediaPlatform.behaviour(name)
    private val outs = ArrayDeque<Out>()
    private val held = HashMap<Int, Out>()
    private var started = false
    internal var refused = 0
    internal var signalled = 0
    private var waits = 0
    private var formatSaid = false
    private var next = 0
    private var given = 0
    private var frames = 0
    private var input: ByteBuffer? = null

    private val video get() = format.getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
    private fun live() = check(started && !released) { "$name is not running" }

    private fun made(n: String) {
        K75MediaPlatform.behaviour(n).openError?.let { throw it }
        name = n
        K75MediaPlatform.codecs.addIfAbsent(this)
    }

    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean) = made(name)
    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean, pid: Int, uid: Int) = made(name)

    @Implementation fun getName(): String = name
    @Implementation fun getCodecInfo(): MediaCodecInfo = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first { it.name == name }

    @Implementation fun configure(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
        b.configureError?.let { throw it }
        check(flags == MediaCodec.CONFIGURE_FLAG_ENCODE) { "not configured as an encoder" }
        this.format = format!!
    }

    @Implementation fun createInputSurface(): Surface {
        K75MediaPlatform.surfaceCodec.set(this)
        return Surface(SurfaceTexture(1))
    }

    @Implementation fun start() {
        started = true
        if (video && (b.csd == "buffer" || b.csd == "both")) outs += Out(byteArrayOf(0, 0, 0, 1, 7), 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
    }

    @Implementation fun stop() {
        b.stopLatch?.await(20, TimeUnit.SECONDS)
        stops++
    }

    @Implementation fun release() { released = true }

    /** A picture drawn into the encoder's surface. */
    internal fun frame(ptsUs: Long) { live(); emit(ptsUs, 100) }

    private fun emit(ptsUs: Long, size: Int) {
        val n = frames++
        if (n == b.loses) return
        var flags = if (n == 0 || !video) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        if (n == b.partialAt) flags = flags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        if (n == b.endAt) flags = flags or MediaCodec.BUFFER_FLAG_END_OF_STREAM
        outs += Out(ByteArray(size), ptsUs, flags)
        if (n == b.duplicateAt) outs += Out(ByteArray(size), ptsUs, flags)
    }

    private fun ended(ptsUs: Long) { if (!b.noEnd) outs += Out(ByteArray(0), ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }

    @Implementation fun signalEndOfInputStream() { live(); ended(0) }

    @Implementation fun dequeueInputBuffer(timeoutUs: Long): Int {
        live()
        if (waits < b.inputBusy) { waits++; refused++; return MediaCodec.INFO_TRY_AGAIN_LATER }
        waits = 0
        if (input == null) {
            val size = if (video) format.getInteger(MediaFormat.KEY_WIDTH) * format.getInteger(MediaFormat.KEY_HEIGHT) * 3 else 8192
            input = ByteBuffer.allocateDirect(b.inputCapacity ?: size)
        }
        return 0
    }

    @Implementation fun getInputBuffer(index: Int): ByteBuffer? { live(); return if (b.noInputBuffer) null else input!!.apply { clear() } }

    @Implementation fun getInputImage(index: Int): Image? {
        live()
        val f = b.imageFormat ?: return null
        return K75MediaImage(f, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT), if (f == K75MediaPlatform.P010) 2 else 1)
    }

    @Implementation fun getInputFormat(): MediaFormat = format.apply {
        b.stride?.let { setInteger(MediaFormat.KEY_STRIDE, it) }
        b.slice?.let { setInteger(MediaFormat.KEY_SLICE_HEIGHT, it) }
    }

    @Implementation fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
        live()
        if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { ended(presentationTimeUs); return }
        check(size > 0 && size <= input!!.capacity()) { "$size bytes in a buffer of ${input!!.capacity()}" }
        inputBytes += size
        emit(presentationTimeUs, 100)
    }

    @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        live()
        if (b.silent) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            return MediaCodec.INFO_TRY_AGAIN_LATER
        }
        if (!formatSaid) { formatSaid = true; return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED }
        if (signalled < b.signals.size) return b.signals[signalled++]
        val o = outs.removeFirstOrNull() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
        if (given++ == b.failAtSample) b.outputError?.let { throw it }
        val i = next++
        held[i] = o
        info.set(0, o.data.size, o.ptsUs, o.flags)
        return i
    }

    @Implementation fun getOutputBuffer(index: Int): ByteBuffer? {
        val o = held.getValue(index)
        if (b.noOutput) return null
        return if (b.nullEos && o.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) null else ByteBuffer.wrap(o.data)
    }
    @Implementation fun releaseOutputBuffer(index: Int, render: Boolean) { checkNotNull(held.remove(index)) { "output $index isn't out" } }

    @Implementation fun getOutputFormat(): MediaFormat {
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        if (!video) return MediaFormat.createAudioFormat(mime, format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        return MediaFormat.createVideoFormat(mime, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT)).apply {
            setInteger(MediaFormat.KEY_PROFILE, b.profile)
            if (b.csd == "format" || b.csd == "both") setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, if (signalled > 0) 8 else 9)))
        }
    }
}

/** Writes a [K75MediaMovie] when it is stopped, and refuses what Android's muxer refuses. */
@Implements(MediaMuxer::class)
class K75MediaMuxerShadow {
    private var path: File? = null
    private var fd: FileDescriptor? = null
    private var rotation = 0
    private var started = false
    private val tracks = ArrayList<K75MediaMovie.Track>()
    private val samples = ArrayList<K75MediaMovie.Sample>()
    @Volatile var stopped = false
        private set
    @Volatile var released = false
        private set

    @Implementation fun __constructor__(path: String, format: Int) { this.path = File(path).apply { createNewFile() }; K75MediaPlatform.muxers += this }
    @Implementation fun __constructor__(fd: FileDescriptor, format: Int) { this.fd = fd; K75MediaPlatform.muxers += this }

    @Implementation fun setOrientationHint(degrees: Int) {
        require(degrees in listOf(0, 90, 180, 270)) { "Unsupported angle: $degrees" }
        check(!started) { "Can't set rotation degrees due to wrong state." }
        rotation = degrees
    }

    @Implementation fun addTrack(format: MediaFormat): Int {
        K75MediaPlatform.muxerFault("add:" + format.getString(MediaFormat.KEY_MIME))
        check(!started) { "Muxer is not initialized." }
        fun int(k: String) = if (format.containsKey(k)) format.getInteger(k) else 0
        tracks += K75MediaMovie.Track(format.getString(MediaFormat.KEY_MIME)!!, int(MediaFormat.KEY_WIDTH), int(MediaFormat.KEY_HEIGHT))
        return tracks.lastIndex
    }

    @Implementation fun start() { check(!started && tracks.isNotEmpty()) { "Can't start due to wrong state." }; started = true }

    @Implementation fun writeSampleData(track: Int, data: ByteBuffer, info: MediaCodec.BufferInfo) {
        check(started && !stopped) { "Can't write, muxer is not started" }
        K75MediaPlatform.muxerFault(
            if (info.size == 0 && info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) "eos"
            else "write:$track")
        require(track in tracks.indices) { "trackIndex is invalid" }
        require(info.size >= 0 && info.offset + info.size <= data.capacity() && info.presentationTimeUs >= 0) { "bufferInfo must specify a valid buffer offset, size and presentation time" }
        samples += K75MediaMovie.Sample(track, info.presentationTimeUs, info.size, info.flags)
    }

    @Implementation fun stop() {
        K75MediaPlatform.muxerFault("stop")
        check(started && !stopped) { "Can't stop due to wrong state." }
        stopped = true
        val out = K75MediaMovie(rotation, tracks, samples).bytes()
        path?.writeBytes(out) ?: FileOutputStream(fd!!).write(out)
    }

    @Implementation fun release() { released = true; K75MediaPlatform.muxerFault("release") }
}

/** Reads a [K75MediaMovie]. */
@Implements(MediaExtractor::class)
class K75MediaExtractorShadow {
    private var movie: K75MediaMovie? = null
    private var track = -1
    private var at = 0
    private val own get() = movie!!.samples.filter { it.track == track && !it.end }
    private val now get() = if (track < 0) null else own.getOrNull(at)

    private fun open(b: ByteArray) { movie = K75MediaMovie.of(b); K75MediaPlatform.openExtractors.incrementAndGet() }

    @Implementation fun setDataSource(path: String) = open(File(path).readBytes())
    @Implementation fun setDataSource(context: Context, uri: Uri, headers: Map<String, String>?) = open(File(uri.path!!).readBytes())
    @Implementation fun setDataSource(fd: FileDescriptor) = open(FileInputStream(fd).readBytes())
    @Implementation fun getTrackCount(): Int = movie?.tracks?.size ?: 0

    @Implementation fun getTrackFormat(index: Int): MediaFormat {
        val m = movie!!
        val t = m.tracks[index]
        val f = if (t.mime.startsWith("video/")) MediaFormat.createVideoFormat(t.mime, t.width, t.height) else MediaFormat.createAudioFormat(t.mime, 48_000, 2)
        val mine = m.samples.filter { it.track == index }
        f.setLong(MediaFormat.KEY_DURATION, mine.firstOrNull { it.end }?.ptsUs ?: ((mine.maxOfOrNull { it.ptsUs } ?: 0L) + 40_000))
        if (t.mime.startsWith("video/")) {
            f.setInteger(MediaFormat.KEY_ROTATION, m.rotation)
            f.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(t.csd.toByte())))
        }
        return f
    }

    @Implementation fun selectTrack(index: Int) { track = index; at = 0 }
    @Implementation fun getSampleTime(): Long = now?.ptsUs ?: -1L
    @Implementation fun getSampleSize(): Long = now?.size?.toLong() ?: -1L
    @Implementation fun getSampleFlags(): Int = now?.flags ?: -1
    @Implementation fun advance(): Boolean { at++; return now != null }
    @Implementation fun seekTo(timeUs: Long, mode: Int) {
        at = own.indexOfLast { it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 && it.ptsUs <= timeUs }.coerceAtLeast(0)
    }
    @Implementation fun readSampleData(buffer: ByteBuffer, offset: Int): Int {
        val s = now ?: return -1
        buffer.clear(); buffer.position(offset); buffer.limit(offset + s.size)
        return s.size
    }
    @Implementation fun release() { if (movie != null) { movie = null; K75MediaPlatform.openExtractors.decrementAndGet() } }
}

private inline fun <reified T : Any> handle(): T =
    ReflectionHelpers.callConstructor(T::class.java, ClassParameter.from(Long::class.javaPrimitiveType, 1L))

@Implements(EGL14::class)
class K75MediaEglShadow {
    companion object {
        @JvmStatic @Implementation fun eglGetDisplay(id: Int): EGLDisplay = handle()
        @JvmStatic @Implementation fun eglInitialize(d: EGLDisplay?, major: IntArray?, a: Int, minor: IntArray?, b: Int): Boolean {
            K75MediaPlatform.openDisplays.incrementAndGet(); return true
        }
        @JvmStatic @Implementation fun eglChooseConfig(d: EGLDisplay?, attrs: IntArray?, a: Int, configs: Array<EGLConfig?>?, c: Int, size: Int, num: IntArray?, n: Int): Boolean {
            val f = K75MediaPlatform.fault
            configs!![c] = handle()
            num!![n] = if (f == K75MediaPlatform.Fault.CHOOSE_EMPTY) 0 else 1
            return f != K75MediaPlatform.Fault.CHOOSE_FALSE
        }
        @JvmStatic @Implementation fun eglCreateContext(d: EGLDisplay?, c: EGLConfig?, share: EGLContext?, attrs: IntArray?, a: Int): EGLContext = handle<EGLContext>().also { K75MediaPlatform.openContexts.incrementAndGet() }
        @JvmStatic @Implementation fun eglCreateWindowSurface(d: EGLDisplay?, c: EGLConfig?, win: Any?, attrs: IntArray?, a: Int): EGLSurface = handle<EGLSurface>().also { K75MediaPlatform.openSurfaces.incrementAndGet() }
        @JvmStatic @Implementation fun eglDestroySurface(d: EGLDisplay?, surface: EGLSurface?): Boolean { K75MediaPlatform.openSurfaces.decrementAndGet(); return true }
        @JvmStatic @Implementation fun eglDestroyContext(d: EGLDisplay?, context: EGLContext?): Boolean { K75MediaPlatform.openContexts.decrementAndGet(); return true }
        @JvmStatic @Implementation fun eglMakeCurrent(d: EGLDisplay?, draw: EGLSurface?, read: EGLSurface?, c: EGLContext?): Boolean =
            K75MediaPlatform.fault != K75MediaPlatform.Fault.MAKE_CURRENT || draw === EGL14.EGL_NO_SURFACE
        @JvmStatic @Implementation fun eglSwapBuffers(d: EGLDisplay?, s: EGLSurface?): Boolean {
            K75MediaPlatform.surfaceCodec.get()!!.frame(K75MediaPlatform.presentation.get()!! / 1000)
            return true
        }
        @JvmStatic @Implementation fun eglTerminate(d: EGLDisplay?): Boolean { K75MediaPlatform.openDisplays.decrementAndGet(); return true }
    }
}

@Implements(EGLExt::class)
class K75MediaEglExtShadow {
    companion object {
        @JvmStatic @Implementation fun eglPresentationTimeANDROID(d: EGLDisplay?, s: EGLSurface?, time: Long): Boolean {
            K75MediaPlatform.presentation.set(time); return true
        }
    }
}

/** A GPU that compiles, remembers the values each picture is drawn with, and reads back [K75MediaPlatform.readBytes]. */
@Implements(GLES20::class)
class K75MediaGlShadow {
    companion object {
        private fun put(location: Int, vararg v: Number) {
            K75MediaPlatform.uniformNames.getOrNull(location)?.let { K75MediaPlatform.uniforms[it] = v.map { x -> x.toFloat() } }
        }
        private fun name(text: String, out: ByteArray, at: Int) { text.toByteArray().copyInto(out, at) }

        @JvmStatic @Implementation fun glCreateShader(type: Int): Int = 1
        @JvmStatic @Implementation fun glCreateProgram(): Int = 1
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = if (K75MediaPlatform.shadersCompile) 1 else 0 }
        @JvmStatic @Implementation fun glGetShaderInfoLog(shader: Int): String = "line 1: no"
        @JvmStatic @Implementation fun glGetProgramInfoLog(program: Int): String = ""
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) {
            if (what == GLES20.GL_LINK_STATUS && K75MediaPlatform.fault == K75MediaPlatform.Fault.LINK) {
                out[at] = 0
                return
            }
            out[at] = when (what) { GLES20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH, GLES20.GL_ACTIVE_UNIFORM_MAX_LENGTH -> 32; GLES20.GL_ACTIVE_UNIFORMS -> 2; else -> 1 }
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) =
            name("aFramePosition", name, no)
        @JvmStatic @Implementation fun glGetActiveUniform(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            type[to] = if (index == 0) GLES20.GL_SAMPLER_2D else GLES20.GL_FLOAT
            name(if (index == 0) "uTexSampler" else "uPart", name, no)
        }
        @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int = synchronized(K75MediaPlatform.uniformNames) {
            K75MediaPlatform.uniformNames.addIfAbsent(name)
            K75MediaPlatform.uniformNames.indexOf(name)
        }
        @JvmStatic @Implementation fun glUniform1i(l: Int, x: Int) = put(l, x)
        @JvmStatic @Implementation fun glUniform1f(l: Int, x: Float) = put(l, x)
        @JvmStatic @Implementation fun glUniform2i(l: Int, x: Int, y: Int) = put(l, x, y)
        @JvmStatic @Implementation fun glUniform2f(l: Int, x: Float, y: Float) = put(l, x, y)
        @JvmStatic @Implementation fun glUniform3f(l: Int, x: Float, y: Float, z: Float) = put(l, x, y, z)
        @JvmStatic @Implementation fun glUniform4f(l: Int, x: Float, y: Float, z: Float, w: Float) = put(l, x, y, z, w)
        @JvmStatic @Implementation fun glUniform4i(l: Int, x: Int, y: Int, z: Int, w: Int) = put(l, x, y, z, w)
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) { K75MediaPlatform.draws += HashMap(K75MediaPlatform.uniforms) }
        @JvmStatic @Implementation fun glReadPixels(x: Int, y: Int, w: Int, h: Int, format: Int, type: Int, out: Buffer?) {
            val v = K75MediaPlatform.readBytes.getOrElse(K75MediaPlatform.reads.getAndIncrement()) { 0 }
            val b = out as ByteBuffer
            for (i in 0 until w * h * 4) b.put(i, v)
        }
    }
}

/** Media3's Transformer without its pipeline: [K75MediaPlatform.onTransform] decides what each start leads to. */
@Implements(value = Transformer::class, isInAndroidSdk = false)
class K75MediaTransformerShadow {
    @field:RealObject lateinit var real: Transformer
    lateinit var composition: Composition
        private set
    lateinit var path: File
        private set
    @Volatile var running = false
        private set
    @Volatile var cancelled = false
        private set

    @Implementation fun start(composition: Composition, path: String) {
        this.composition = composition
        this.path = File(path)
        running = true
        K75MediaPlatform.transforms += this
        K75MediaPlatform.onTransform(this)
    }

    @Implementation fun cancel() { cancelled = true; running = false }

    @Implementation fun getProgress(holder: ProgressHolder): Int {
        if (!running) return Transformer.PROGRESS_STATE_NOT_STARTED
        holder.progress = 50
        return Transformer.PROGRESS_STATE_AVAILABLE
    }

    private fun tell(event: (Transformer.Listener) -> Unit) {
        val main = android.os.Handler(Looper.getMainLooper())
        // (after what the caller posts right after the start: its first look at the progress)
        main.post { main.post {
            if (!running) return@post
            running = false
            ReflectionHelpers.getField<ListenerSet<Transformer.Listener>>(real, "listeners").sendEvent(-1) { event(it) }
        } }
    }

    fun complete() = tell { it.onCompleted(composition, ExportResult.Builder().build()) }
    fun fail(message: String) = tell { it.onError(composition, ExportResult.Builder().build(), ExportException.createForUnexpected(IllegalStateException(message))) }
}
