package se.gendut.klipp

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.McrawConvert
import se.gendut.klipp.engine.McrawStore
import java.io.File

/** A RAW placeholder whose video can't be imported is taken out of the project, said, and not developed again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class McrawGiveUpTest {
    private val c get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @After fun reset() { McrawStore.remove = null }

    @Test fun givingUpRemovesThePlaceholderWithTheReason() {
        val got = ArrayList<Pair<Uri, String>>()
        McrawStore.remove = { u, why -> got += u to why }
        val ph = Uri.fromFile(File(McrawStore.dir(c), "take_placeholder_f1.mp4").apply { writeText("") })
        McrawStore.giveUp(ph, "take.mcraw", "Conversion failed: 30 of 178 frames couldn't be read")
        assertEquals(1, got.size)
        assertEquals(ph, got[0].first)
        assertEquals("take.mcraw kunde inte importeras (30 of 178 frames couldn't be read) – platshållaren togs bort ur projektet", got[0].second)
    }

    @Test fun withoutAReasonItSaysTheVideoCouldntBeRead() {
        var why: String? = null
        McrawStore.remove = { _, w -> why = w }
        McrawStore.giveUp(Uri.fromFile(File(McrawStore.dir(c), "b_placeholder_f2.mp4")), "b.mcraw", "")
        assertEquals("b.mcraw kunde inte importeras (RAW-videon gick inte att läsa) – platshållaren togs bort ur projektet", why)
    }

    @Test fun aGivenUpPlaceholderIsNotDevelopedAgain() {
        McrawStore.remove = { _, _ -> }
        val ph = Uri.fromFile(File(McrawStore.dir(c), "c_placeholder_f3.mp4").apply { writeText("") })
        McrawStore.giveUp(ph, "c.mcraw", "x")
        val before = McrawStore.drafts
        McrawStore.finishDrafts(c, listOf(ph))
        assertEquals("nothing queued for it", before, McrawStore.drafts)
    }

    @Test fun aFileThatIsNoRawVideoIsTheFilesFailure() {
        val f = File(c.cacheDir, "not_raw.mp4").apply { writeText("not a raw video") }
        val r = McrawConvert.convert(c, Uri.fromFile(f), File(c.cacheDir, "out.mp4"), 800) { }
        assertNull(r.uri)
        assertTrue(r.unreadable)
    }

    @Test fun aSuccessIsNotUnreadable() {
        assertFalse(McrawConvert.Result(Uri.parse("file:///x.mp4"), "ok", "").unreadable)
    }

    @Test fun brokenIndexIsPreservedBeforeRecordingANewEntry() {
        val index = File(McrawStore.dir(c), "index.json")
        val broken = "{\"old.mp4\":"
        index.writeText(broken)
        val f = File(index.parentFile, "new_placeholder_f4.mp4")
        McrawStore.notePlaceholder(c, Uri.fromFile(f), Uri.parse("content://x/new.mcraw"), "new", 800, "slog3")
        assertEquals(broken, index.parentFile!!.listFiles()!!.single { it.name.startsWith("index.json.broken-") }.readText())
        assertEquals("new", McrawStore.infoOf(c, Uri.fromFile(f))?.name)
    }

    @Test fun failedAtomicWriteDoesNotPublishAPlaceholderOrDamagePreviousNotes() {
        val dir = McrawStore.dir(c)
        val old = Uri.fromFile(File(dir, "a_placeholder_f4.mp4"))
        val src = Uri.parse("content://x/a.mcraw")
        assertTrue(McrawStore.notePlaceholder(c, old, src, "a", 800, "slog3"))
        val blocked = File(dir, "index.json.tmp").apply { mkdir() }
        try {
            assertFalse(McrawStore.notePlaceholder(c, Uri.fromFile(File(dir, "b_placeholder_f5.mp4")), src, "b", 800, "slog3"))
            assertEquals(src, McrawStore.infoOf(c, old)?.source)
        } finally { blocked.delete() }
    }
}
