package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import se.gendut.klipp.engine.CameraLog
import se.gendut.klipp.engine.DngSeq
import se.gendut.klipp.engine.OpenDrt
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The DNG reader's native part alone: what it says about a frame. The folder, its order and its sound are read for real. */
@Implements(value = DngSeq::class, isInAndroidSdk = false)
class K75PropsDngShadow {
    companion object {
        @Volatile var frame: String? = null
        @JvmStatic @Implementation fun nativeInfo(fd: Int): String? = frame
    }
}

/** The phone's file picker: documents by id, folders with their children. */
class K75PropsDocuments : ContentProvider() {
    class Doc(val name: String, val file: File?, val children: List<String>? = null)

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = docs[id(uri)]?.let { if (it.children != null) Document.MIME_TYPE_DIR else "application/octet-stream" }
    private fun id(uri: Uri): String = uri.pathSegments.last()

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val ids = if (id(uri) == "children") docs[uri.pathSegments[uri.pathSegments.size - 2]]?.children.orEmpty() else listOf(id(uri))
        val columns = projection!!.toList()
        return MatrixCursor(columns.toTypedArray()).apply {
            for (i in ids) docs[i]?.let { d ->
                addRow(columns.map { c -> when (c) {
                    Document.COLUMN_DOCUMENT_ID -> i
                    Document.COLUMN_DISPLAY_NAME -> d.name
                    Document.COLUMN_MIME_TYPE -> if (d.children != null) Document.MIME_TYPE_DIR else "application/octet-stream"
                    else -> d.file?.length() ?: 0L
                } })
            }
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(docs[id(uri)]?.file ?: throw FileNotFoundException("$uri"), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        const val AUTHORITY = "se.gendut.klipp.k75.documents"
        val docs = java.util.concurrent.ConcurrentHashMap<String, Doc>()
    }
}

/** The whole report on a file (Clip details), from its own boxes and Android's readers. File names differ: the readers keep what they read. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [K75PropsDngShadow::class])
class K75PropsClipSpecsTest {
    @get:Rule val rule = createComposeRule()

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Before fun picker() {
        Str.init(ctx)
        K75PropsDocuments.docs.clear()
        K75PropsDngShadow.frame = null
        Robolectric.buildContentProvider(K75PropsDocuments::class.java).create(K75PropsDocuments.AUTHORITY)
    }

    // ---------------------------------------------------------------- files

    private fun int(v: Int) = ByteBuffer.allocate(4).putInt(v).array()
    private fun shorts(vararg v: Int) = ByteBuffer.allocate(v.size * 2).also { b -> v.forEach { b.putShort(it.toShort()) } }.array()
    private fun join(vararg parts: ByteArray) = ByteArrayOutputStream().also { o -> parts.forEach(o::write) }.toByteArray()
    private fun box(type: ByteArray, vararg body: ByteArray): ByteArray = join(*body).let { join(int(it.size + 8), type, it) }
    private fun box(type: String, vararg body: ByteArray) = box(type.toByteArray(Charsets.ISO_8859_1), *body)

    private fun track(handler: String, fourcc: String) = box("trak", box("mdia",
        box("hdlr", int(0), int(0), handler.toByteArray()),
        box("minf", box("stbl", box("stsd", int(0), int(1), int(16), fourcc.toByteArray(), ByteArray(8))))))

    /** QuickTime metadata: names in `keys`, values in `ilst`. */
    private fun meta(vararg kv: Pair<String, ByteArray>) = box("meta",
        box("keys", int(0), int(kv.size), *kv.map { (k, _) -> join(int(k.length + 8), "mdta".toByteArray(), k.toByteArray()) }.toTypedArray()),
        box("ilst", *kv.mapIndexed { i, (_, v) -> box(int(i + 1), box("data", int(1), int(0), v)) }.toTypedArray()))

    private fun movie(vararg inMoov: ByteArray) = join(box("ftyp", "qt  ".toByteArray(), int(0)), box("moov", *inMoov), box("mdat", ByteArray(64)))

    private fun put(name: String, bytes: ByteArray?): Uri {
        val f = bytes?.let { File(ctx.cacheDir, "k75-$name").apply { writeBytes(it) } }
        K75PropsDocuments.docs[name] = K75PropsDocuments.Doc(name, f)
        return Uri.parse("content://${K75PropsDocuments.AUTHORITY}/document/$name")
    }

    private fun Uri.tracks(vararg formats: MediaFormat) = apply {
        for (f in formats) ShadowMediaExtractor.addTrack(DataSource.toDataSource(ctx, this), f, ByteArray(0))
    }
    private fun Uri.says(vararg md: Pair<Int, String>) = apply {
        for ((k, v) in md) ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(ctx, this), k, v)
    }

    private fun video(mime: String, vararg ints: Pair<String, Int>) = MediaFormat().apply {
        setString(MediaFormat.KEY_MIME, mime)
        for ((k, v) in ints) setInteger(k, v)
    }

    private fun s(id: Int, vararg a: Any) = Str.t(id, *a)
    private fun List<ClipSpecs.Section>.titled(id: Int) = filter { it.title == s(id) }
    private fun List<ClipSpecs.Section>.rows(id: Int): Map<String, String> = titled(id).single().rows.toMap()

    // ---------------------------------------------------------------- reports

    @Test fun anHdr10ClipFromAPhone() {
        val uri = put("hdr10.mov", movie(
            track("vide", "hvc1"), track("soun", "mp4a"),
            meta("com.android.make" to "Google".toByteArray(), "com.android.model" to "Pixel".toByteArray(), "com.android.software" to " Kamera 9 ".toByteArray()),
            box("mdcv", shorts(13250, 34500, 7500, 3000, 34000, 16000, 15635, 16450), int(10_000_000), int(50)),
            box("clli", shorts(1000, 400)),
        )).tracks(
            // the sound first in the file
            video("audio/mp4a-latm", MediaFormat.KEY_CHANNEL_COUNT to 2, MediaFormat.KEY_SAMPLE_RATE to 48000, MediaFormat.KEY_BIT_RATE to 256_000),
            video("video/hevc", MediaFormat.KEY_PROFILE to 4096, MediaFormat.KEY_WIDTH to 3840, MediaFormat.KEY_HEIGHT to 2160, MediaFormat.KEY_FRAME_RATE to 60,
                MediaFormat.KEY_BIT_RATE to 72_000_000, MediaFormat.KEY_COLOR_STANDARD to MediaFormat.COLOR_STANDARD_BT2020,
                MediaFormat.KEY_COLOR_TRANSFER to MediaFormat.COLOR_TRANSFER_ST2084, MediaFormat.KEY_COLOR_RANGE to MediaFormat.COLOR_RANGE_LIMITED),
        ).says(
            MediaMetadataRetriever.METADATA_KEY_DURATION to "2500", MediaMetadataRetriever.METADATA_KEY_BITRATE to "73500000",
            MediaMetadataRetriever.METADATA_KEY_DATE to "20261208T111552.000Z", MediaMetadataRetriever.METADATA_KEY_LOCATION to "+59.3+18.0/",
        )
        val r = ClipSpecs.of(ctx, uri)
        assertEquals("the picture before the sound", listOf(R.string.clipspecs_sec_file, R.string.clipspecs_sec_device, R.string.clipspecs_sec_video, R.string.clipspecs_sec_audio).map { s(it) }, r.map { it.title })
        val file = r.rows(R.string.clipspecs_sec_file)
        assertEquals("hdr10.mov", file[s(R.string.clipspecs_name)])
        assertEquals("%.2f s".format(2.5), file[s(R.string.clipspecs_duration)])
        assertEquals("%.1f Mbit/s".format(73.5), file[s(R.string.clipspecs_overall_rate)])
        assertEquals("2026-12-08 11:15:52 UTC", file[s(R.string.clipspecs_recorded)])
        assertEquals("+59.3+18.0/", file[s(R.string.clipspecs_location)])
        val device = r.rows(R.string.clipspecs_sec_device)
        assertEquals("Google · Pixel", device[s(R.string.clipspecs_made_by)])
        assertEquals("Kamera 9", device[s(R.string.clipspecs_software)])
        val v = r.rows(R.string.clipspecs_sec_video)
        assertEquals("HEVC (H.265)", v[s(R.string.clipspecs_codec)])
        assertEquals("Main 10 HDR10", v[s(R.string.clipspecs_profile)])
        assertEquals("3840 × 2160", v[s(R.string.clipspecs_size)])
        assertEquals("BT.2020", v[s(R.string.clipspecs_primaries)])
        assertEquals("PQ (ST 2084)", v[s(R.string.clipspecs_transfer)])
        assertEquals(s(R.string.clipspecs_range_limited), v[s(R.string.clipspecs_range)])
        assertEquals("PQ", v[s(R.string.clipspecs_hdr)])
        assertEquals("from the file's own boxes", s(R.string.clipspecs_nits, "%.4f – %.0f".format(0.005, 1000.0)), v[s(R.string.clipspecs_mastering)])
        assertEquals("Display P3 (DCI-P3 D65)", v[s(R.string.clipspecs_mastering_primaries)])
        assertEquals(listOf(s(R.string.clipspecs_nits, "1000"), s(R.string.clipspecs_nits, "400")), listOf(v["MaxCLL"], v["MaxFALL"]))
        val a = r.rows(R.string.clipspecs_sec_audio)
        assertEquals(listOf("AAC", s(R.string.clipspecs_stereo), "%.1f kHz".format(48.0), "256 kb/s"),
            listOf(R.string.clipspecs_codec, R.string.clipspecs_channels, R.string.clipspecs_sample_rate, R.string.clipspecs_bit_rate).map { a[s(it)] })
    }

    @Test fun dolbyVisionIsOnePictureAndNamesItsCompatibility() {
        fun report(name: String, profile: Int, transfer: Int?): Map<String, String> {
            val base = video("video/hevc", MediaFormat.KEY_PROFILE to 2, *listOfNotNull(transfer?.let { MediaFormat.KEY_COLOR_TRANSFER to it }).toTypedArray())
            val dv = video(MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION, MediaFormat.KEY_PROFILE to profile, *listOfNotNull(transfer?.let { MediaFormat.KEY_COLOR_TRANSFER to it }).toTypedArray())
            // (single(): the base layer isn't a second picture)
            return ClipSpecs.of(ctx, put(name, movie(track("vide", "dvh1"))).tracks(base, dv)).rows(R.string.clipspecs_sec_video)
        }
        val hlg = report("dv84.mov", 0x100, MediaFormat.COLOR_TRANSFER_HLG)
        assertEquals(s(R.string.clipspecs_hevc_dv), hlg[s(R.string.clipspecs_codec)])
        assertEquals(s(R.string.clipspecs_dv_hlg), hlg[s(R.string.clipspecs_dv_profile)])
        assertEquals("HEVC Main 10", hlg[s(R.string.clipspecs_base_layer)])
        assertEquals("Dolby Vision · HLG", hlg[s(R.string.clipspecs_hdr)])
        val p = s(R.string.clipspecs_dv_profile)
        assertEquals(s(R.string.clipspecs_dv_hdr10), report("dv81.mov", 0x100, MediaFormat.COLOR_TRANSFER_ST2084)[p])
        assertEquals(s(R.string.clipspecs_dv_sdr), report("dv82.mov", 0x100, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)[p])
        assertEquals("8", report("dv8.mov", 0x100, null)[p])
        assertEquals("5", report("dv5.mov", 0x20, null)[p])
        assertEquals("?", report("dvx.mov", 3, null)[p])
    }

    @Test fun aTurnedSlowMotionClipWithoutARateOfItsOwn() {
        val uri = put("slow.mp4", movie(track("vide", "avc1"))).tracks(
            video("video/avc", MediaFormat.KEY_WIDTH to 1920, MediaFormat.KEY_HEIGHT to 1080, MediaFormat.KEY_COLOR_STANDARD to MediaFormat.COLOR_STANDARD_BT601_PAL,
                MediaFormat.KEY_COLOR_TRANSFER to 0, MediaFormat.KEY_COLOR_RANGE to MediaFormat.COLOR_RANGE_FULL),
            video("audio/opus", MediaFormat.KEY_CHANNEL_COUNT to 1), video("audio/flac", MediaFormat.KEY_CHANNEL_COUNT to 6), video("text/vtt"),
        ).says(
            MediaMetadataRetriever.METADATA_KEY_DURATION to "4000", MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT to "100",
            MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE to "120.0", MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION to "90",
            MediaMetadataRetriever.METADATA_KEY_DATE to "19040101T000000.000Z",
        )
        val r = ClipSpecs.of(ctx, uri)
        assertNull("QuickTime's zero date is no date", r.rows(R.string.clipspecs_sec_file)[s(R.string.clipspecs_recorded)])
        assertTrue(r.titled(R.string.clipspecs_sec_device).isEmpty() && r.titled(R.string.clipspecs_sec_log).isEmpty())
        val v = r.rows(R.string.clipspecs_sec_video)
        assertEquals("AVC (H.264)", v[s(R.string.clipspecs_codec)])
        assertEquals("90°", v[s(R.string.clipspecs_rotation)])
        assertEquals("%.2f fps".format(25.0), v[s(R.string.clipspecs_frame_rate)])
        assertEquals("%.0f fps".format(120.0), v[s(R.string.clipspecs_captured_at)])
        assertEquals("100", v[s(R.string.clipspecs_frames)])
        assertEquals("BT.601", v[s(R.string.clipspecs_primaries)])
        assertEquals(s(R.string.clipspecs_not_marked), v[s(R.string.clipspecs_transfer)])
        assertEquals(s(R.string.clipspecs_range_full), v[s(R.string.clipspecs_range)])
        assertFalse(v.containsKey(s(R.string.clipspecs_hdr)))
        val sounds = r.titled(R.string.clipspecs_sec_audio).map { it.rows.toMap() }
        assertEquals(listOf("Opus" to s(R.string.clipspecs_mono), "flac" to "6"), sounds.map { it[s(R.string.clipspecs_codec)] to it[s(R.string.clipspecs_channels)] })
    }

    @Test fun masteringFromAndroidsReaderIsNotReadAgainFromTheFile() {
        fun info(vararg tail: Int) = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN).apply { position(17); tail.forEach { putShort(it.toShort()) }; position(0) }
        fun report(name: String, b: ByteBuffer) = ClipSpecs.of(ctx, put(name, movie(track("vide", "hvc1"), box("clli", shorts(9, 9)))).tracks(
            video("video/hevc", MediaFormat.KEY_COLOR_TRANSFER to MediaFormat.COLOR_TRANSFER_ST2084).apply { setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, b) },
        )).rows(R.string.clipspecs_sec_video)
        val v = report("static.mp4", info(4000, 50, 1200, 0))
        assertEquals(s(R.string.clipspecs_nits, "%.4f – %d".format(0.005, 4000)), v[s(R.string.clipspecs_mastering)])
        assertEquals(s(R.string.clipspecs_nits, "1200"), v["MaxCLL"])
        assertNull("not stated", v["MaxFALL"])
        assertEquals("a cut-off block says nothing, the file's box does", s(R.string.clipspecs_nits, "9"), report("short.mp4", ByteBuffer.allocate(10))["MaxCLL"])
    }

    @Test fun theLogCurveAFileNamesOrOnlyHintsAt() {
        fun log(name: String, vararg m: Pair<String, ByteArray>) =
            ClipSpecs.of(ctx, put(name, movie(track("vide", "apch"), meta(*m))).tracks(video("video/prores", MediaFormat.KEY_COLOR_TRANSFER to 0)))
        val apple = log("apple.mov", "com.apple.proapps.customgamma" to "com.apple.apple-wide-gamut.apple-log".toByteArray())
        assertEquals(mapOf(s(R.string.clipspecs_curve) to OpenDrt.Input.APPLE2.label), apple.rows(R.string.clipspecs_sec_log))
        val v = apple.rows(R.string.clipspecs_sec_video)
        assertEquals("ProRes", v[s(R.string.clipspecs_codec)])
        assertEquals(s(R.string.clipspecs_bits, 10), v[s(R.string.clipspecs_bit_depth)])

        val xiaomi = log("xiaomi.mov", "com.xiaomi.record_log" to int(1))
        assertEquals(s(R.string.clipspecs_xiaomi_reads, CameraLog.xiaomiInput.label), xiaomi.rows(R.string.clipspecs_sec_log)["Xiaomi Log"])
        assertEquals(s(R.string.clipspecs_xiaomi_not_marked), xiaomi.rows(R.string.clipspecs_sec_video)[s(R.string.clipspecs_transfer)])

        val motionCam = log("TAKE_VIDEO_24MM_FOO LOG_BAR-GAMUT.mov", "com.apple.quicktime.make" to "MotionCam".toByteArray())
        assertEquals(s(R.string.clipspecs_motioncam_pair, "FOO LOG / BAR-GAMUT"), motionCam.rows(R.string.clipspecs_sec_log)["MotionCam"])
    }

    @Test fun aFileThatCanNotBeReadSaysItsNameAndNoMore() {
        val r = ClipSpecs.of(ctx, put("gone.mp4", null))
        assertEquals(listOf(s(R.string.clipspecs_sec_file)), r.map { it.title })
        assertEquals(mapOf(s(R.string.clipspecs_name) to "gone.mp4"), r.single().rows.toMap())
        assertNull(ClipSpecs.raw(ctx, put("ordinary.mp4", ByteArray(8))))
    }

    // ---------------------------------------------------------------- a folder of DNGs

    private fun folder(id: String, vararg files: String): Uri {
        for (f in files) K75PropsDocuments.docs["$id-$f"] = K75PropsDocuments.Doc(f, File(ctx.cacheDir, "k75-$id-$f").apply { writeBytes(ByteArray(16)) })
        K75PropsDocuments.docs[id] = K75PropsDocuments.Doc("Tagning 1", null, files.map { "$id-$it" })
        return Uri.parse("content://${K75PropsDocuments.AUTHORITY}/tree/$id/document/$id")
    }

    private fun frame() = JSONObject().put("width", 4000).put("height", 3000).put("frameRate", 25.0).put("bits", 10).put("whiteLevel", 1023)
        .put("blackLevel", JSONArray(listOf(64, 64, 64, 65))).put("sensorArrangment", "rggb").put("asShotNeutral", JSONArray(listOf(0.5, 1.0, 0.625)))

    @Test fun aFolderOfRawFramesWithSoundAndDroppedFrames() {
        K75PropsDngShadow.frame = frame().toString()
        val uri = folder("take", "RAW_00005.dng", "RAW_00001.dng", "RAW_00002.dng", "RAW_MIC.wav", "notes.txt")
        android.provider.DocumentsContract.buildDocumentUriUsingTree(uri, "take-RAW_MIC.wav")
            .tracks(video("audio/raw", MediaFormat.KEY_CHANNEL_COUNT to 1, MediaFormat.KEY_SAMPLE_RATE to 44100))
        val r = ClipSpecs.raw(ctx, uri)!!
        val file = r.rows(R.string.clipspecs_sec_file)
        assertEquals("Tagning 1", file[s(R.string.clipspecs_name)])
        assertEquals(s(R.string.clipspecs_dng_seq), file[s(R.string.clipspecs_kind)])
        assertEquals("five frames' time", "%.2f s".format(0.2), file[s(R.string.clipspecs_duration)])
        val v = r.rows(R.string.clipspecs_sec_video)
        assertEquals(s(R.string.clipspecs_sensor_size, "4000 × 3000"), v[s(R.string.clipspecs_size)])
        assertEquals("%.2f fps".format(25.0), v[s(R.string.clipspecs_frame_rate)])
        assertEquals("5", v[s(R.string.clipspecs_frames)])
        assertEquals(s(R.string.clipspecs_white_level, 10, "1023"), v[s(R.string.clipspecs_bit_depth)])
        assertEquals("64 / 64 / 64 / 65", v[s(R.string.clipspecs_black_level)])
        assertEquals("RGGB", v[s(R.string.clipspecs_colour_filter)])
        assertEquals(listOf(0.5, 1.0, 0.625).joinToString(" / ") { "%.3f".format(it) }, v[s(R.string.clipspecs_as_shot)])
        assertFalse("not in the frame", v.containsKey(s(R.string.clipspecs_iso)))
        assertEquals(s(R.string.clipspecs_frames_missing_value, 2), r.rows(R.string.clipspecs_sec_dng)[s(R.string.clipspecs_frames_missing)])
        val a = r.rows(R.string.clipspecs_sec_audio)
        assertEquals(s(R.string.clipspecs_mono), a[s(R.string.clipspecs_channels)])
        assertEquals("%.1f kHz".format(44.1), a[s(R.string.clipspecs_sample_rate)])
    }

    @Test fun aSilentSingleFrameAndFoldersThatAreNoClip() {
        K75PropsDngShadow.frame = frame().apply { remove("whiteLevel"); remove("blackLevel") }.toString()
        val r = ClipSpecs.raw(ctx, folder("one", "RAW_00001.dng"))!!
        assertFalse("one frame has no length", r.rows(R.string.clipspecs_sec_file).containsKey(s(R.string.clipspecs_duration)))
        assertFalse(r.rows(R.string.clipspecs_sec_video).containsKey(s(R.string.clipspecs_bit_depth)))
        assertEquals(mapOf(s(R.string.clipspecs_sound) to s(R.string.clipspecs_no_sound)), r.rows(R.string.clipspecs_sec_audio))
        assertNull("no DNG in it", ClipSpecs.raw(ctx, folder("photos", "a.jpg")))
        K75PropsDngShadow.frame = "{}"
        assertNull("a frame without a size", ClipSpecs.raw(ctx, folder("odd", "RAW_00001.dng")))
        K75PropsDngShadow.frame = null
        assertNull("a frame the reader can't develop", ClipSpecs.raw(ctx, folder("broken", "RAW_00001.dng")))
    }

    // ---------------------------------------------------------------- the dialog

    @Test fun theDialogShowsTheReportAndCloses() {
        val uri = put("visas.mp4", movie(track("vide", "avc1"))).tracks(video("video/avc", MediaFormat.KEY_WIDTH to 640, MediaFormat.KEY_HEIGHT to 360))
        var closed = 0
        rule.setContent { KlippTheme { ClipSpecsDialog(uri) { closed++ } } }
        rule.waitUntil(10_000) { rule.onAllNodesWithText("640 × 360").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, rule.onAllNodesWithText("visas.mp4").fetchSemanticsNodes().size)
        rule.onNodeWithTag("clipSpecs:close").performClick()
        assertEquals(1, closed)
    }
}
