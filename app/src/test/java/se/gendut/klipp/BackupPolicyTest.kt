package se.gendut.klipp

import android.content.pm.ApplicationInfo
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import se.gendut.klipp.engine.ExportGuard

/**
 * The alpha.15 review's F10: Klipp's data is not handed to the system's backup or device transfer – projects,
 * transcripts, recordings and settings leave the phone only by the user's own backup or package. And an export's marks
 * from another installation (a backup restored by an older Klipp, a copy tool) are never taken for a job of this one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupPolicyTest {
    private val c = RuntimeEnvironment.getApplication()

    @Test fun noAutomaticBackup() {
        assertEquals("allowBackup off", 0, c.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }

    /** Android 12+: allowBackup=false still lets device transfer copy the app's data – the rules exclude every domain. */
    @Test fun theExtractionRulesExcludeEverythingFromCloudAndTransfer() {
        val domains = setOf("root", "file", "database", "sharedpref", "external", "device_root", "device_file", "device_database", "device_sharedpref")
        val id = c.resources.getIdentifier("data_extraction_rules", "xml", c.packageName)
        assertTrue("data_extraction_rules.xml", id != 0)
        val seen = HashMap<String, MutableSet<String>>()
        var section = ""
        c.resources.getXml(id).use { x ->
            while (x.next() != XmlPullParser.END_DOCUMENT) {
                if (x.eventType != XmlPullParser.START_TAG) continue
                when (x.name) {
                    "cloud-backup", "device-transfer" -> section = x.name
                    "include" -> error("nothing is included")
                    "exclude" -> if (x.getAttributeValue(null, "path") == ".") seen.getOrPut(section) { HashSet() } += x.getAttributeValue(null, "domain")
                }
            }
        }
        assertEquals(domains, seen["cloud-backup"]); assertEquals(domains, seen["device-transfer"])
        val old = c.resources.getIdentifier("backup_rules", "xml", c.packageName)
        assertTrue("backup_rules.xml (Android 11 and older)", old != 0)
        val excluded = HashSet<String>()
        c.resources.getXml(old).use { x ->
            while (x.next() != XmlPullParser.END_DOCUMENT) if (x.eventType == XmlPullParser.START_TAG && x.name == "exclude" && x.getAttributeValue(null, "path") == ".") excluded += x.getAttributeValue(null, "domain")
        }
        assertTrue(excluded.containsAll(setOf("root", "file", "database", "sharedpref", "external")))
    }

    /** An export's running mark from another installation: not reported, and its entry never deleted. */
    @Test fun anExportMarkFromAnotherInstallationIsLeftAlone() {
        Str.init(c)
        val p = c.getSharedPreferences("export_guard", android.content.Context.MODE_PRIVATE)
        val theirs = Uri.parse("content://media/external/video/media/77")
        val deleted = mutableListOf<Uri>()
        val real = ExportGuard.entries
        ExportGuard.entries = object : ExportGuard.Entries {
            override fun pending(c: android.content.Context, uri: Uri) = true
            override fun ownPending(c: android.content.Context, before: Long) = emptyList<Uri>()
            override fun delete(c: android.content.Context, uri: Uri) { deleted += uri }
        }
        try {
            // (as a restore would bring it: another install's id, from before this one was installed)
            p.edit().putString("running", "Theirs").putLong("since", 1000L).putString("file", theirs.toString())
                .putString("install", "another-installation").commit()
            assertNull(ExportGuard.interrupted(c))
            assertEquals("nothing of theirs deleted", emptyList<Uri>(), deleted)
            // this installation's own mark is reported as before
            ExportGuard.begin(c, "Mine"); ExportGuard.writing(c, theirs)
            assertEquals("Mine", ExportGuard.interrupted(c)?.name)
        } finally { ExportGuard.entries = real }
    }
}
