package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ExportGuard
import se.gendut.klipp.engine.ExportPublish
import java.io.File
import java.io.FileNotFoundException

/** One document already created by the picker. Only this test's own file may be opened or removed. */
class K90FolderProvider : ContentProvider() {
    lateinit var document: File
    val uri = DocumentsContract.buildDocumentUri("klipp.test.folder", "render")
    val calls = mutableListOf<String>()
    var discarded: ByteArray? = null
    var shorten = false
    var keep = false
    var onWrite: () -> Unit = {}

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        assertEquals(this.uri, uri)
        calls += mode
        if (mode == "wt") onWrite()
        if (mode == "r" && shorten) document.writeBytes(document.readBytes().copyOf(2))
        return ParcelFileDescriptor.open(document, ParcelFileDescriptor.parseMode(mode))
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != "android:deleteDocument") return null
        assertEquals(uri, extras?.getParcelable("uri", Uri::class.java))
        calls += "delete"
        if (keep) throw SecurityException("permission lost")
        discarded = document.readBytes()
        check(document.delete())
        return Bundle()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75ExportingExtractorShadow::class, K90ExportOsShadow::class])
class K90ExportFolderTest {
    @get:Rule val temp = TemporaryFolder()
    private val context = RuntimeEnvironment.getApplication()
    private val bytes = ByteArray(150_000) { (it % 239).toByte() }
    private lateinit var source: File
    private lateinit var provider: K90FolderProvider
    private val movies = Uri.parse("content://media/external/video/media/7")
    private val steps = mutableListOf<String>()
    private var retries = 0
    private var stop = false
    private val oldTracks = K75ExportingExtractorShadow.tracks
    private val oldMode = K90ExportOsShadow.mode
    private val oldSteps = ExportPublish.steps

    @Before fun start() {
        Str.init(context)
        provider = Robolectric.setupContentProvider(K90FolderProvider::class.java, "klipp.test.folder")
        provider.document = temp.newFile()
        source = temp.newFile().apply { writeBytes(bytes) }
        K75ExportingExtractorShadow.tracks = listOf(MediaFormat.createVideoFormat("video/avc", 640, 480))
        K90ExportOsShadow.mode = OsConstants.S_IFREG
        ExportPublish.steps = { steps += it }
        ExportGuard.begin(context, "render")
    }

    @After fun finish() {
        ExportGuard.end(context)
        ExportPublish.steps = oldSteps
        K90ExportOsShadow.mode = oldMode
        K90ExportOsShadow.calls.clear()
        K75ExportingExtractorShadow.tracks = oldTracks
    }

    private fun save(): Uri {
        val target = ExportPublish.Folder(context, provider.uri)
        assertTrue(target.provider)
        return ExportPublish.folderOrMovies(context, target, source, { stop }) {
            retries++
            assertFalse(ExportGuard.isPublished(context))
            assertArrayEquals(bytes, source.readBytes())
            ExportGuard.writing(context, movies, source.length())
            ExportGuard.published(context)
            movies
        }
    }

    // QtMeta can open a document again for metadata on a cache miss.
    private fun assertReadBack(deleted: Boolean) {
        val calls = provider.calls
        assertEquals("wt", calls.first())
        if (deleted) assertEquals("delete", calls.last())
        val reads = calls.drop(1).dropLast(if (deleted) 1 else 0)
        assertTrue(calls.toString(), reads.isNotEmpty() && reads.all { it == "r" })
    }

    private fun saved() {
        assertEquals(provider.uri, save())
        assertEquals(0, retries)
        assertReadBack(false)
        assertArrayEquals(bytes, provider.document.readBytes())
        assertFalse(source.exists())
        assertTrue(ExportGuard.isPublished(context))
        assertEquals(provider.uri, ExportGuard.file(context))
        assertEquals(listOf("closed", "verified", "published", "noted"), steps.takeLast(4))
    }

    @Test fun videoIsReadBackBeforeSuccess() = saved()

    @Test fun audioOnlyIsAValidDocumentToo() {
        K75ExportingExtractorShadow.tracks = listOf(MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2))
        saved()
    }

    private fun fallback() {
        assertEquals(movies, save())
        assertEquals(1, retries)
        assertReadBack(true)
        assertEquals("closed", steps.last())
        assertFalse(source.exists())
        assertEquals(movies, ExportGuard.file(context))
        assertTrue(ExportGuard.isPublished(context))
    }

    @Test fun shortenedCopyIsDiscardedBeforeFallback() {
        provider.shorten = true
        fallback()
        assertArrayEquals(bytes.copyOf(2), provider.discarded)
        assertFalse(provider.document.exists())
    }

    @Test fun fullLengthWithoutTracksIsNotASuccess() {
        K75ExportingExtractorShadow.tracks = emptyList()
        fallback()
        assertArrayEquals(bytes, provider.discarded)
        assertFalse(provider.document.exists())
    }

    @Test fun halfDocumentSurvivesInRecoveryAfterMoviesReplacedTheJobMark() {
        provider.shorten = true
        provider.keep = true
        fallback()
        assertEquals(2L, provider.document.length())
        ExportGuard.end(context)
        provider.keep = false
        provider.shorten = false
        ExportGuard.interrupted(context)
        assertEquals(2, provider.calls.count { it == "delete" })
        assertArrayEquals(bytes.copyOf(2), provider.discarded)
        assertFalse(provider.document.exists())
    }

    @Test fun cancelWhenVerifiedDoesNotPublishOrRetry() {
        ExportPublish.steps = { steps += it; if (it == "verified") stop = true }
        assertThrows(CancellationException::class.java) { save() }
        assertEquals("verified", steps.last())
        assertReadBack(true)
        cancelled()
    }

    @Test fun providerFailureWithConcurrentCancellationDoesNotRetry() {
        provider.onWrite = { stop = true; throw FileNotFoundException("card removed") }
        assertThrows(CancellationException::class.java) { save() }
        assertEquals(listOf("wt", "delete"), provider.calls)
        assertTrue(steps.isEmpty())
        cancelled()
    }

    private fun cancelled() {
        assertEquals(0, retries)
        assertFalse(source.exists())
        assertFalse(provider.document.exists())
        assertFalse(ExportGuard.isPublished(context))
    }
}
