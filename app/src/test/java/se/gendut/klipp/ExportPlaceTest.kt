package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Backups
import se.gendut.klipp.engine.ExportPlace

/** Where exports are saved, and how the place is named in the dialog and in "Saved to …". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportPlaceTest {
    private val c = RuntimeEnvironment.getApplication()
    private fun tree(id: String) = Uri.parse("content://com.android.externalstorage.documents/tree/" + Uri.encode(id))

    @Test fun aFolderIsNamedByItsPath() {
        Str.init(c)
        assertEquals("DCIM/Exporter", ExportPlace.label(c, tree("primary:DCIM/Exporter")))
        assertEquals("Telefonens lagring", ExportPlace.label(c, tree("primary:")))
        // an SD card: its volume, then the path
        assertEquals("1A2B-3C4D/Film", ExportPlace.label(c, tree("1A2B-3C4D:Film")))
        assertEquals("Filmer/Klipp", ExportPlace.label(c, null))
    }

    @Test fun aFileInMoviesIsSaidToBeInMovies() {
        Str.init(c)
        assertEquals("Filmer/Klipp", ExportPlace.labelOf(c, Uri.parse("content://media/external/video/media/12")))
    }

    /** A15-F38: "Saved to …" names the folder the file went to, not the one chosen since. */
    @Test fun aFileIsSaidToBeInItsOwnFolder() {
        Str.init(c)
        val a = "primary:Film/A"
        val doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree(a), "$a/Klipp.mp4")
        ExportPlace.choose(c, tree("primary:Film/B"))
        assertEquals("Film/A", ExportPlace.labelOf(c, doc))
        // a document of no tree, in a folder on an SD card
        assertEquals("1A2B-3C4D/Film", ExportPlace.labelOf(c, Uri.parse("content://com.android.externalstorage.documents/document/" + Uri.encode("1A2B-3C4D:Film/Klipp.mp4"))))
        ExportPlace.choose(c, null)
    }

    @Test fun aFolderWithoutItsGrantIsNotUsed() {
        Str.init(c)
        // chosen once, the grant since taken back (or never held): the export goes to Movies/Klipp
        c.getSharedPreferences("export_place", android.content.Context.MODE_PRIVATE).edit().putString("tree", tree("primary:Borta").toString()).commit()
        assertNull(ExportPlace.usable(c))
    }

    private fun granted(t: Uri) = c.contentResolver.persistedUriPermissions.any { it.uri == t && it.isReadPermission && it.isWritePermission }

    @Test fun aFolderSharedWithBackupsKeepsItsGrant() {
        // one folder for exports and backups (and maybe MotionCam or linked-again media): the grant is the app's
        val shared = tree("primary:Delad")
        val other = tree("primary:Annan")
        ExportPlace.choose(c, shared)
        Backups.setFolder(c, shared)
        ExportPlace.choose(c, other)
        assertTrue("backups still reach the folder", granted(shared))
        ExportPlace.choose(c, null)
        assertTrue(granted(shared))
        assertTrue(granted(other))
        // a backup that lost its folder forgets it, and leaves the grant to the others
        ExportPlace.choose(c, shared)
        Backups.clearFolder(c)
        assertNull(Backups.folder(c))
        assertTrue("exports still reach the folder", granted(shared))
        assertEquals(shared, ExportPlace.usable(c))
        ExportPlace.choose(c, null)
    }
}
