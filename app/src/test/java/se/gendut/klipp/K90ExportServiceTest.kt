package se.gendut.klipp

import android.app.*
import android.content.*
import android.database.sqlite.SQLiteDatabase
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import androidx.media3.common.*
import androidx.media3.transformer.*
import kotlinx.coroutines.awaitCancellation
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.*
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** MediaStore as a real table: pending rows are seen only by who asks for them. */
class K90ExportMovies : ContentProvider() {
    companion object { lateinit var db: SQLiteDatabase }
    private var all = false
    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, where: String?, args: Array<out String>?): Int {
        val id = android.content.ContentUris.parseId(uri)
        return db.delete("files", "_id=$id" + (where?.let { " AND ($it)" } ?: ""), args)
    }
    override fun query(uri: Uri, columns: Array<out String>?, how: Bundle?, signal: CancellationSignal?): android.database.Cursor? {
        all = how?.getInt(MediaStore.QUERY_ARG_MATCH_PENDING) == MediaStore.MATCH_INCLUDE
        return try { super.query(uri, columns, how, signal) } finally { all = false }
    }
    override fun query(uri: Uri, columns: Array<out String>?, where: String?, args: Array<out String>?, order: String?): android.database.Cursor? =
        db.query("files", columns, listOfNotNull(where?.let { "($it)" }, "kind='${uri.pathSegments[1]}'", uri.pathSegments.getOrNull(3)?.let { "_id=$it" },
            "is_pending=0".takeUnless { all || uri.getQueryParameter("includePending") == "1" }).joinToString(" AND "), args, null, null, null)
}

@Implements(Service::class)
class K90ExportRefusedShadow {
    @Implementation fun startForeground(id: Int, n: Notification?, type: Int) { throw SecurityException("not now") }
    @Implementation fun stopSelf(startId: Int) { stopped = startId }
    companion object { var stopped = 0 }
}

/** The service's refusals, the marks' odd ends, Android's own media list – and the 480p encoder's choice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90ExportServiceTest {
    private val c = RuntimeEnvironment.getApplication()
    private val prefs get() = c.getSharedPreferences("export_guard", 0)
    private val real = ExportGuard.entries
    private val movie = Uri.parse("content://media/external/video/media/1")
    private val a = Uri.parse("content://cloud/tree/t/document/a")
    private val b = Uri.parse("content://cloud/tree/t/document/b")
    private class Fake : ExportGuard.Entries {
        val deleted = CopyOnWriteArrayList<Uri>(); var state: Boolean? = null; var onWhole: () -> Unit = {}; var whole: Boolean? = false
        override fun pending(c: Context, uri: Uri) = state
        override fun ownPending(c: Context, before: Long) = listOf(Uri.parse("content://media/external/video/media/7")).filter { before in 1..System.currentTimeMillis() / 1000 }
        override fun delete(c: Context, uri: Uri) { check(state != true) { "kept" }; deleted += uri }
        override fun whole(c: Context, uri: Uri, length: Long): Boolean? { onWhole(); return whole }
    }
    private val fake = Fake()

    @Before fun setUp() { Str.init(c); ExportJobs.watching = true; ExportGuard.notice = null; ExportGuard.entries = fake }
    @After fun tearDown() {
        ExportJobs.cancel(ExportJobs.Reason.USER); ExportJobs.status?.let { ExportJobs.ack(it.id) }
        ExportJobs.watching = false; ExportLatch.enabled = BuildConfig.TEST_HOOKS; ExportGuard.end(c); ExportGuard.notice = null; ExportGuard.entries = real
        K90ExportPhone.reset(); EncoderUtil.clearCachedEncoders()
    }

    @Test @Config(sdk = [34]) fun startsWithoutAJobStopAndASecondStartLeavesTheRunningOne() {
        val old = Robolectric.buildService(ExportService::class.java).create(); val new = Robolectric.buildService(ExportService::class.java).create()
        assertEquals(Service.START_NOT_STICKY, old.get().onStartCommand(null, 0, 3))
        assertEquals(3, shadowOf(old.get()).stopSelfId)
        assertTrue(ExportJobs.start(c, "Film") { _, _ -> awaitCancellation() })
        new.get().onStartCommand(shadowOf(c).nextStartedService, 0, 4); new.get().onStartCommand(Intent(), 0, 5)
        old.destroy()
        assertSame("the old one's end leaves the new", new.get(), ExportService.current)
        assertEquals(ExportJobs.Phase.RUNNING, ExportJobs.status?.phase)
        ExportJobs.cancel(ExportJobs.Reason.USER); shadowOf(Looper.getMainLooper()).idle()
        assertEquals("stopped for the latest start", 5, shadowOf(new.get()).stopSelfId)
        new.destroy(); assertNull(ExportService.current)
    }

    @Test @Config(shadows = [K90ExportRefusedShadow::class]) fun aServiceKeptOutOfTheForegroundRunsNothing() {
        var ran = false
        ExportJobs.start(c, "Nekad") { _, _ -> ran = true; Result.success(movie) }
        val s = Robolectric.buildService(ExportService::class.java).create()
        s.get().onStartCommand(shadowOf(c).nextStartedService, 0, 7)
        assertEquals(listOf(ExportJobs.Phase.DENIED, "not now", 7, false), listOf(ExportJobs.status?.phase, ExportJobs.status?.message, K90ExportRefusedShadow.stopped, ran))
        s.destroy()
    }

    @Test @Config(sdk = [30, 35]) fun theRefusedStartIsAndroidsOwnErrorOnce() {
        ExportLatch.enabled = true; ExportTestPoints.refuseNextStart()
        val e = assertThrows(IllegalStateException::class.java) { ExportService.start(c, 9, "Film") }
        assertEquals(Build.VERSION.SDK_INT >= 31, e.javaClass.simpleName == "ForegroundServiceStartNotAllowedException")
        assertNull(shadowOf(c).nextStartedService)
        ExportService.start(c, 9, "Film"); assertEquals(9L, shadowOf(c).nextStartedService.getLongExtra("id", 0))
    }

    @Test fun marksCountOnlyForThisInstall() {
        shadowOf(c.packageManager).getInternalMutablePackageInfo(c.packageName).firstInstallTime = 5000
        fun next(since: Long?, install: String? = null): String? {
            prefs.edit().putString("running", "Film").putString("install", install).apply { if (since != null) putLong("since", since) }.commit()
            return ExportGuard.interrupted(c)?.name
        }
        assertEquals(listOf(null, "Film", "Film", null), listOf(next(4999), next(5000), next(null), next(9000, "another phone")))
        File(c.noBackupFilesDir, "install_id").writeText(" \n")
        val id = ExportGuard.installId(c)
        assertTrue(id.isNotBlank()); assertEquals(id, ExportGuard.installId(c))
    }

    @Test fun halfDocumentsAreRememberedButNeverAnotherExportsFile() {
        ExportGuard.leave(c, movie, 5); assertNull("Android's own list has its sweep", prefs.getString("left", null))
        prefs.edit().putString("left", "{broken").commit()
        ExportGuard.begin(c, "Old"); ExportGuard.writing(c, a, 10)
        val cleanup = ExportGuard.captureInterrupted(c)
        fake.onWhole = { fake.onWhole = {}; ExportGuard.begin(c, "New"); ExportGuard.writing(c, a, 10); ExportGuard.leave(c, b, 10) }
        assertEquals(ExportGuard.Notice("Old", false), cleanup())
        assertTrue("the new export writes there now", fake.deleted.isEmpty()); assertEquals(a, ExportGuard.file(c))
        ExportGuard.end(c); ExportGuard.interrupted(c); assertEquals(listOf(b), fake.deleted.toList())
        fake.whole = true; ExportGuard.leave(c, a, 10)
        assertNull("whole after all: forgotten, not told", ExportGuard.interrupted(c)); assertNull(prefs.getString("left", null))
        prefs.edit().putString("left", """[{"uri":"$a","length":1,"install":"another phone"}]""").commit(); fake.whole = false
        ExportGuard.interrupted(c); assertEquals(listOf(b), fake.deleted.toList())
    }

    @Test fun aSoundsEndFollowsItsEntryAndOnlyExportFilesLeaveTheCache() {
        val names = listOf("export_1.wav", "package_1.klipp", "export_1.txt", "package_1.txt", "film.mp4").onEach { File(c.cacheDir, it).writeText("x") }
        fun next(state: Boolean?): ExportGuard.Notice? { fake.state = state; ExportGuard.begin(c, "Ljud", "audio/mpeg"); ExportGuard.writing(c, movie); return ExportGuard.interrupted(c) }
        assertEquals(listOf(false, false, true), listOf(null, true, false).map { next(it)?.saved })
        assertEquals("audio/mpeg" to movie, next(false).let { it?.fileMime to it?.fileUri })
        assertEquals(names.drop(2), names.filter { File(c.cacheDir, it).exists() })
    }

    @Test fun theFirstCheckTellsAndSweepsOnce() {
        val was = ReflectionHelpers.getStaticField<Boolean>(ExportGuard::class.java, "checked")
        ReflectionHelpers.setStaticField(ExportGuard::class.java, "checked", false)
        try {
            ExportGuard.begin(c, "Avbruten"); ExportGuard.checkOnce(c)
            K75MediaPlatform.until("told and swept") { ExportGuard.notice != null && fake.deleted.size == 1 }
            assertEquals("Avbruten", ExportGuard.notice?.name)
            ExportGuard.begin(c, "Ny"); ExportGuard.checkOnce(c); assertEquals("Ny", prefs.getString("running", null))
        } finally { ReflectionHelpers.setStaticField(ExportGuard::class.java, "checked", was) }
    }

    @Test fun marksThatCantBeWrittenStopTheExport() {
        val full = object : ContextWrapper(c) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = object : SharedPreferences by c.getSharedPreferences(name, mode) {
                override fun edit() = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { p, m, _ -> if (m.name == "commit") false else p } as SharedPreferences.Editor
            }
        }
        assertThrows(java.io.IOException::class.java) { ExportGuard.begin(full, "Film") }
        assertThrows(java.io.IOException::class.java) { ExportGuard.writing(full, movie) }
        ExportGuard.published(full); assertFalse(ExportGuard.isPublished(c)); assertNull(ExportGuard.file(c))
    }

    @Test @Config(sdk = [29, 35]) fun theSweepTakesOnlyThisAppsOldHalfFiles() {
        Robolectric.setupContentProvider(K90ExportMovies::class.java, "media")
        SQLiteDatabase.create(null).use { db ->
            K90ExportMovies.db = db
            db.execSQL("CREATE TABLE files(_id INTEGER, kind TEXT, is_pending INTEGER, owner_package_name TEXT, relative_path TEXT, date_added INTEGER)")
            fun row(id: Int, kind: String = "video", pending: Int = 1, owner: String = c.packageName, dir: String = "Movies/Klipp/", at: Int = 900) =
                db.execSQL("INSERT INTO files VALUES($id,'$kind',$pending,'$owner','$dir',$at)")
            row(1); row(2, "audio", dir = "Music/Klipp/"); row(3, pending = 0); row(4, owner = "other.app"); row(5, dir = "Movies/"); row(6, at = 1000)
            fun pending(id: Int) = real.pending(c, movie.buildUpon().path("external/video/media/$id").build())
            assertEquals(listOf(true, false, null), listOf(1, 3, 99).map(::pending)); assertEquals("a document has no such mark", true, real.pending(c, a))
            ExportGuard.entries = real
            assertEquals(2, ExportGuard.sweep(c, 1000))
            assertEquals(listOf(null, false, true, true, true), listOf(1, 3, 4, 5, 6).map(::pending)); assertTrue(real.ownPending(c, 1000).isEmpty())
        }
    }

    @Test @Config(sdk = [29, 35]) fun sweepDoesNotRemoveAnEntryPublishedAfterListing() {
        Robolectric.setupContentProvider(K90ExportMovies::class.java, "media")
        SQLiteDatabase.create(null).use { db ->
            K90ExportMovies.db = db
            db.execSQL("CREATE TABLE files(_id INTEGER, kind TEXT, is_pending INTEGER, owner_package_name TEXT, relative_path TEXT, date_added INTEGER)")
            for (id in 440..441) db.execSQL("INSERT INTO files VALUES($id,'video',1,'${c.packageName}','Movies/Klipp/',900)")
            ExportGuard.entries = object : ExportGuard.Entries by real {
                override fun ownPending(c: Context, before: Long): List<Uri> {
                    val listed = real.ownPending(c, before)
                    assertEquals(2, listed.size)
                    db.execSQL("UPDATE files SET is_pending=0 WHERE _id=440")
                    return listed.sortedBy { it.lastPathSegment }
                }
            }
            assertEquals(1, ExportGuard.sweep(c, 1000))
            assertEquals(false, real.pending(c, Uri.parse("content://media/external/video/media/440")))
            assertNull(real.pending(c, Uri.parse("content://media/external/video/media/441")))
        }
    }

    @Test @Config(shadows = [K75ExportingExtractorShadow::class]) fun aDocumentIsWholeByItsLengthAndByOpening() {
        K75ControllerFiles.reset(c.cacheDir); Robolectric.setupContentProvider(K75ControllerFiles::class.java, K75ControllerFiles.AUTHORITY)
        val doc = Uri.parse("content://${K75ControllerFiles.AUTHORITY}/film.mp4"); File(c.cacheDir, "film.mp4").writeBytes(ByteArray(100))
        K75ExportingExtractorShadow.tracks = emptyList(); assertNull("doesn't open", real.whole(c, doc, 100))
        K75ExportingExtractorShadow.tracks = listOf(MediaFormat.createVideoFormat("video/avc", 640, 480))
        try { assertEquals(listOf(true, false, null, null), listOf(100L, 200L, 50L, 0L).map { real.whole(c, doc, it) }) } finally { K75ExportingExtractorShadow.tracks = emptyList() }
        real.delete(c, doc); assertNull("gone", real.whole(c, doc, 100)); assertTrue("not removed is said", runCatching { real.delete(c, doc) }.isFailure)
    }

    @Test @Config(sdk = [30], shadows = [K90ExportCodecShadow::class]) fun theSoftwareEncoderIsTakenOnlyWhenItCanDoAllOfIt() {
        ShadowBuild.setManufacturer("OnePlus"); ShadowBuild.setModel("GM1913")
        val sd = SdEncoder.NAME; val st = ExportSettings(height = 480, bitrateMbps = 3f); val p = K90ExportPhone
        val bt709 = ColorInfo.SDR_BT709_LIMITED
        fun format(h: Int = 480, color: ColorInfo = bt709) = Format.Builder().setSampleMimeType("video/avc").setWidth(852).setHeight(h).setFrameRate(50f).setColorInfo(color).build()
        val base = DefaultEncoderFactory.Builder(c).setVideoEncoderSelector { mime ->
            com.google.common.collect.ImmutableList.copyOf(EncoderUtil.getSupportedEncoders(mime).filter { it.name == "ordinary" })
        }.setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(3_000_000).build()).build()
        fun made(s: ExportSettings = st, f: Format = format(), list: () -> Unit = { p.codec(sd, CodecProfileLevel.AVCLevel31) }): Pair<String, Boolean> {
            p.reset(); EncoderUtil.clearCachedEncoders(); p.codec("ordinary"); list()
            val used = AtomicBoolean(); val factory = SdEncoder.prefer(base, s, false, 25.0, used)
            assertTrue(factory.videoNeedsEncoding() && !factory.audioNeedsEncoding())
            return factory.createForVideoEncoding(f, null).name to used.get()
        }
        assertEquals(sd to true, made())
        assertEquals("the file's own rate and bitrate", listOf(25, 3_000_000), listOf(MediaFormat.KEY_FRAME_RATE, MediaFormat.KEY_BIT_RATE).map(p.configured.getValue(sd)::getInteger))
        val ordinary = "ordinary" to false
        assertEquals("not on the phone", ordinary, made { })
        assertEquals("size", ordinary, made { p.codec(sd, CodecProfileLevel.AVCLevel1) })
        for (mbps in listOf(20f, 0f)) assertEquals("$mbps Mbit/s", ordinary, made(st.copy(bitrateMbps = mbps)))
        assertEquals("constant bitrate", ordinary, made(st.copy(cbr = true)) { p.codec(sd, CodecProfileLevel.AVCLevel31, modes = "VBR") })
        assertEquals("High", ordinary, made { p.codec(sd, CodecProfileLevel.AVCLevel31, CodecProfileLevel.AVCProfileMain) })
        assertEquals("won't start", ordinary, made { p.codec(sd, CodecProfileLevel.AVCLevel31); p.configureErrors[sd] = IllegalStateException("busy") })
        assertEquals("720p", ordinary, made(f = format(720)))
        for (other in listOf(bt709.buildUpon().setColorTransfer(C.COLOR_TRANSFER_HLG).build(), bt709.buildUpon().setColorRange(C.COLOR_RANGE_FULL).build())) assertFalse(SdEncoder.wanted(format(color = other)))
        for ((s, fps) in listOf(st to null, st to 50.0, st.copy(dolby = true) to 25.0)) assertSame(base, SdEncoder.prefer(base, s, false, fps, AtomicBoolean()))
        ShadowBuild.setModel("GM1911"); assertSame(base, SdEncoder.prefer(base, st, false, 25.0, AtomicBoolean()))
        assertFalse("a full disk", SdEncoder.retryOrdinary(K75ExportingEncoder.codecError(ExportException.ERROR_CODE_ENCODING_FAILED, java.io.IOException("ENOSPC"))))
    }

    @Test fun providerWithNoCursorReportsNeitherAnEntryNorFilesToSweep() {
        Robolectric.setupContentProvider(K90FolderProvider::class.java, "media")
        assertNull(real.pending(c, movie))
        assertTrue(real.ownPending(c, 1000).isEmpty())
    }

    @Test fun providerFailuresDoNotDeleteOrPublishUnverifiedFiles() {
        val broken = object : ExportGuard.Entries by fake {
            override fun pending(c: Context, uri: Uri): Boolean? = throw SecurityException("no access")
            override fun whole(c: Context, uri: Uri, length: Long): Boolean? = throw SecurityException("no access")
        }
        ExportGuard.entries = broken
        for (uri in listOf(movie, a)) {
            ExportGuard.begin(c, "Incomplete")
            ExportGuard.writing(c, uri, 10)
            assertEquals(ExportGuard.Notice("Incomplete", false), ExportGuard.interrupted(c))
            assertTrue(fake.deleted.isEmpty())
        }
        ExportGuard.entries = fake
        fake.whole = false
        ExportGuard.interrupted(c)
        assertEquals(listOf(a), fake.deleted.toList())
    }

    @Test fun lostInstallIdentityRejectsOldRunningAndSavedMarks() {
        val marker = File(c.noBackupFilesDir, "install_id")
        ExportGuard.keep(c, ExportGuard.Notice("Old", true, fileUri = movie))
        ExportGuard.begin(c, "Old")
        ExportGuard.writing(c, movie)
        val old = ExportGuard.installId(c)
        marker.writeText("")
        assertNotEquals(old, ExportGuard.installId(c))
        assertNull(ExportGuard.interrupted(c))
        assertTrue(fake.deleted.isEmpty())
        assertNull(ExportGuard.file(c))
    }

    @Test fun lateStartupNoticeCannotReplaceANewResult() {
        val checked = ReflectionHelpers.getStaticField<Boolean>(ExportGuard::class.java, "checked")
        val workers = CopyOnWriteArrayList<Thread>()
        val entered = java.util.concurrent.CountDownLatch(2)
        val release = java.util.concurrent.CountDownLatch(1)
        ExportGuard.entries = object : ExportGuard.Entries by fake {
            override fun whole(c: Context, uri: Uri, length: Long): Boolean {
                workers += Thread.currentThread()
                entered.countDown()
                check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                return true
            }
            override fun ownPending(c: Context, before: Long): List<Uri> {
                workers += Thread.currentThread()
                entered.countDown()
                return emptyList()
            }
        }
        try {
            ReflectionHelpers.setStaticField(ExportGuard::class.java, "checked", false)
            ExportGuard.begin(c, "Old")
            ExportGuard.writing(c, a, 10)
            ExportGuard.checkOnce(c)
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val recent = ExportGuard.Notice("New", false, failure = "space")
            ExportGuard.keep(c, recent)
            release.countDown()
            for (worker in workers) { worker.join(5000); assertFalse(worker.isAlive) }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(recent, ExportGuard.notice)
            assertEquals(recent, ExportGuard.interrupted(c))
        } finally {
            release.countDown()
            workers.forEach { it.join(5000) }
            ReflectionHelpers.setStaticField(ExportGuard::class.java, "checked", checked)
        }
    }
}
