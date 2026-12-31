package se.gendut.klipp

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.ExportPublish
import se.gendut.klipp.engine.ExportPublish.Sync

@Implements(Os::class)
class K90ExportOsShadow {
    companion object {
        var mode = 0
        var statError: ErrnoException? = null
        var syncError: ErrnoException? = null
        val calls = mutableListOf<Pair<String, FileDescriptor>>()

        @JvmStatic @Implementation
        fun fstat(fd: FileDescriptor): StructStat {
            assertTrue(fd.valid())
            calls += "fstat" to fd
            statError?.let { throw it }
            return StructStat(0, 0, mode, 1, 0, 0, 0, 3, 0, 0, 0, 4096, 1)
        }

        @JvmStatic @Implementation
        fun fsync(fd: FileDescriptor) {
            assertTrue(fd.valid())
            calls += "fsync" to fd
            syncError?.let { throw it }
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90ExportOsShadow::class])
class K90ExportSyncTest {
    @get:Rule val temp = TemporaryFolder()
    private val bytes = byteArrayOf(1, 2, 3)
    private lateinit var source: File
    private lateinit var target: File
    private lateinit var stream: FileOutputStream

    @Before fun setUp() {
        assertTrue(OsConstants.S_ISREG(OsConstants.S_IFREG))
        assertFalse(OsConstants.S_ISREG(OsConstants.S_IFIFO))
        val errors = listOf(OsConstants.EIO, OsConstants.ENOSPC, OsConstants.EBADF,
            OsConstants.EINVAL, OsConstants.ENOTSUP, OsConstants.ENOSYS)
        assertFalse(0 in errors)
        assertNotEquals(0, OsConstants.EOPNOTSUPP)
        assertEquals(errors.size, errors.toSet().size)
        source = temp.newFile().apply { writeBytes(bytes) }
        target = temp.newFile()
    }

    @org.junit.After fun closeOnFailure() {
        if (::stream.isInitialized) stream.close()
        K90ExportOsShadow.calls.clear()
        K90ExportOsShadow.statError = null
        K90ExportOsShadow.syncError = null
    }

    private fun prepare(mode: Int = OsConstants.S_IFREG) {
        K90ExportOsShadow.mode = mode
        K90ExportOsShadow.statError = null
        K90ExportOsShadow.syncError = null
        K90ExportOsShadow.calls.clear()
        stream = FileOutputStream(target)
    }

    private fun write(): Sync = ExportPublish.write(
        ExportPublish.FdOut(stream), source, source.length(), { false })

    private fun verify(vararg names: String) {
        assertEquals(names.toList(), K90ExportOsShadow.calls.map { it.first })
        K90ExportOsShadow.calls.forEach { assertSame(stream.fd, it.second) }
        assertFalse(stream.fd.valid())
        assertThrows(IOException::class.java) { stream.write(4) }
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test fun regularFileIsSynced() {
        prepare()
        assertEquals(Sync.SYNCED, write())
        verify("fstat", "fsync")
    }

    // The target is a temporary file. Only the descriptor type reported by fstat is simulated here.
    @Test fun pipeAndSocketSkipFsync() {
        for (mode in listOf(OsConstants.S_IFIFO, OsConstants.S_IFSOCK)) {
            prepare(mode)
            assertEquals(Sync.NOT_A_FILE, write())
            verify("fstat")
        }
    }

    @Test fun unsupportedFsyncIsNotFailure() {
        for (errno in listOf(OsConstants.EINVAL, OsConstants.ENOTSUP,
            OsConstants.EOPNOTSUPP, OsConstants.ENOSYS)) {
            prepare()
            K90ExportOsShadow.syncError = ErrnoException("fsync", errno)
            assertEquals(Sync.UNSUPPORTED, write())
            verify("fstat", "fsync")
        }
    }

    @Test fun fsyncErrorsFailAndClose() {
        for (errno in listOf(OsConstants.EIO, OsConstants.ENOSPC)) {
            prepare()
            val error = ErrnoException("fsync", errno)
            K90ExportOsShadow.syncError = error
            val thrown = assertThrows(IOException::class.java) { write() }
            assertSame(error, thrown.cause)
            verify("fstat", "fsync")
        }
    }

    @Test fun fstatErrorFailsAndCloses() {
        prepare()
        val error = ErrnoException("fstat", OsConstants.EBADF)
        K90ExportOsShadow.statError = error
        val thrown = assertThrows(IOException::class.java) { write() }
        assertSame(error, thrown.cause)
        verify("fstat")
    }
}
