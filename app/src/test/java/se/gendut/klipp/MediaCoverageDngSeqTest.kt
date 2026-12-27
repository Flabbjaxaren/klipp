package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.DngSeq
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A picked folder of DNGs: which files are its frames, their order, its sound, and frames read in place from a ZIP. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaCoverageDngSeqTest {
    /** A document tree as the folder picker gives it, over files in a temporary folder. */
    class Docs : ContentProvider() {
        companion object {
            internal val rows = HashMap<String, MutableList<Array<Any?>>>()
            internal val files = HashMap<String, File>()
            internal var failing = false
        }
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
            if (failing) throw IllegalStateException("the storage is gone")
            val out = MatrixCursor(arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE))
            rows[DocumentsContract.getDocumentId(uri)].orEmpty().forEach { out.addRow(it) }
            return out
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(files[DocumentsContract.getDocumentId(uri)] ?: throw FileNotFoundException("$uri"), ParcelFileDescriptor.MODE_READ_ONLY)
        override fun getType(uri: Uri): String = if (DocumentsContract.getDocumentId(uri) in rows) Document.MIME_TYPE_DIR else "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    }

    private val ctx = RuntimeEnvironment.getApplication()
    private val root = kotlin.io.path.createTempDirectory("dng-seq").toFile()

    @Before fun setUp() {
        forget()
        Robolectric.setupContentProvider(Docs::class.java, AUTHORITY)
        Docs.rows["take"] = ArrayList()
    }

    @After fun tearDown() { forget(); root.deleteRecursively() }

    private fun forget() { Docs.rows.clear(); Docs.files.clear(); Docs.failing = false }

    private fun uri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(DocumentsContract.buildTreeDocumentUri(AUTHORITY, "take"), id)
    private val take get() = uri("take")

    private fun folder(name: String, parent: String = "take"): String {
        val id = "$parent/$name"
        Docs.rows.getValue(parent).add(arrayOf<Any?>(id, name, Document.MIME_TYPE_DIR, 0L))
        Docs.rows[id] = ArrayList()
        return id
    }

    private fun file(name: String, parent: String = "take", bytes: ByteArray = ByteArray(10)): File {
        val id = "$parent/$name"
        Docs.rows.getValue(parent).add(arrayOf<Any?>(id, name, "application/octet-stream", bytes.size.toLong()))
        return File(root, "f${Docs.files.size}").apply { writeBytes(bytes); Docs.files[id] = this }
    }

    private fun nameOf(f: DngSeq.Frame) = DocumentsContract.getDocumentId(f.uri).substringAfterLast('/')

    // ------------------------------------------------------------------ folders

    @Test fun looseFramesComeInNumberOrderWithDroppedOnesFilled() {
        for (n in listOf("RAW_00004.dng", "RAW_00001.DNG", "RAW_00002.dng")) file(n)
        file("notes.txt")
        folder("old.dng") // (a folder is no frame, whatever it is called)
        file("RAW_MIC.FLAC")
        val c = DngSeq.contents(ctx, take)!!
        assertEquals(3, c.count)
        assertEquals(30L, c.bytes)
        assertEquals("RAW_00001.DNG", nameOf(c.first))
        assertEquals(listOf("RAW_00001.DNG", "RAW_00002.dng", "RAW_00002.dng", "RAW_00004.dng"), c.frames(30.0).map { nameOf(it) })
        assertEquals("a whole file, not a part of one", -1L, c.first.len)
        assertEquals(uri("take/RAW_MIC.FLAC"), c.sound)
    }

    @Test fun theHiddenFrameFolderGoesBeforeLooseFrames() {
        file("preview.dng")
        val hidden = folder(".DNG")
        file("RAW_00001.dng", hidden); file("RAW_00002.dng", hidden)
        file("inside.wav", hidden) // (the sound lies beside the frames' folder, not in it)
        val c = DngSeq.contents(ctx, take)!!
        assertEquals(listOf("RAW_00001.dng", "RAW_00002.dng"), c.frames(24.0).map { nameOf(it) })
        assertNull(c.sound)
    }

    @Test fun aFolderWithoutFramesOrOneThatCantBeListedIsNoTake() {
        assertNull(DngSeq.contents(ctx, take))
        file("holiday.jpg"); file("RAW_MIC.flac")
        Docs.rows.getValue("take").add(arrayOf<Any?>("take/x", null, "application/octet-stream", 1L))
        assertNull(DngSeq.contents(ctx, take))
        assertEquals(0L, DngSeq.openSeq(ctx, take))
        assertNull(DngSeq.thumb(ctx, take))
        file("RAW_00001.dng")
        assertNotNull(DngSeq.contents(ctx, take))
        Docs.failing = true
        assertNull(DngSeq.contents(ctx, take))
    }

    @Test fun onlyAFolderIsASequence() {
        file("RAW_00001.dng")
        assertTrue(DngSeq.isSeq(ctx, take))
        assertFalse(DngSeq.isSeq(ctx, uri("take/RAW_00001.dng")))
    }

    @Test fun aHandleThatIsNotOpenGivesNothing() {
        assertNull(DngSeq.decodeTo(-1, 0, ByteBuffer.allocateDirect(8)))
        assertNull(DngSeq.audio(-1))
        assertThrows(IllegalStateException::class.java) { DngSeq.info(-1) }
    }

    // ------------------------------------------------------------------ ZIP

    private class Entry(val name: String, val bytes: ByteArray, val stored: Boolean = true)

    private fun zip(vararg entries: Entry): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            for (e in entries) {
                z.putNextEntry(ZipEntry(e.name).apply {
                    if (e.stored) {
                        method = ZipEntry.STORED
                        size = e.bytes.size.toLong(); compressedSize = size
                        crc = CRC32().apply { update(e.bytes) }.value
                        extra = byteArrayOf(0x34, 0x12, 2, 0, 7, 7) // (an unknown extra field: skipped, and moves the data)
                    } else method = ZipEntry.DEFLATED
                })
                z.write(e.bytes); z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private val one = ByteArray(300) { (it * 3).toByte() }
    private val two = ByteArray(451) { (it * 7 + 1).toByte() }

    @Test fun storedFramesAreFoundWhereTheyLieInTheZip() {
        val f = file("dng.zip", bytes = zip(Entry("dng/RAW_00002.dng", two), Entry("dng/readme.txt", ByteArray(900), stored = false), Entry("dng/RAW_00001.dng", one)))
        file("RAW_MIC.wav")
        val c = DngSeq.contents(ctx, take)!!
        assertEquals(2, c.count)
        assertEquals((one.size + two.size).toLong(), c.bytes)
        assertEquals(uri("take/RAW_MIC.wav"), c.sound)
        val whole = f.readBytes()
        val read = c.frames(30.0).map { fr ->
            assertEquals(uri("take/dng.zip"), fr.uri)
            whole.copyOfRange(fr.at.toInt(), (fr.at + fr.len).toInt())
        }
        assertArrayEquals(one, read[0])
        assertArrayEquals(two, read[1])
    }

    @Test fun looseFramesGoBeforeAZip() {
        file("dng.zip", bytes = zip(Entry("RAW_00009.dng", one)))
        file("RAW_00001.dng")
        assertEquals(listOf("RAW_00001.dng"), DngSeq.contents(ctx, take)!!.frames(30.0).map { nameOf(it) })
    }

    private fun zipTake(bytes: ByteArray): DngSeq.Contents? {
        Docs.rows["take"] = ArrayList()
        file("dng.zip", bytes = bytes)
        return DngSeq.contents(ctx, take)
    }

    @Test fun aZipThatCantBeReadInPlaceIsNoTake() {
        val good = zip(Entry("RAW_00001.dng", one), Entry("RAW_00002.dng", two))
        assertEquals(2, zipTake(good)!!.count)
        assertNull("one frame compressed", zipTake(zip(Entry("RAW_00001.dng", one), Entry("RAW_00002.dng", two, stored = false))))
        assertNull("cut short", zipTake(good.copyOf(good.size / 2)))
        assertNull("a damaged local header", zipTake(good.copyOf().also { it[0] = 0 }))
        assertNull("no frames in it", zipTake(zip(Entry("a.txt", one))))
        assertNull("empty", zipTake(ByteArray(0)))
    }

    private companion object { const val AUTHORITY = "klipp.test.dngseq" }
}
