package se.gendut.klipp.engine

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class StorageUseTest {
    private fun use(gb: Double) = StorageUse.Use((gb * 0.5e9).toLong(), (gb * 0.25e9).toLong(), (gb * 0.25e9).toLong(), 0, 0, 0)

    @Test fun theWarningComesOnlyOverTheLimitAndNeverWhenOff() {
        assertNull(StorageUse.warning(20, use(19.0)))
        val w = StorageUse.warning(20, use(21.0))!!
        assertTrue(w, w.contains("21,0") && w.contains("20 GB"))
        assertNull("off", StorageUse.warning(0, use(500.0)))
    }

    /**
     * The alpha.14 review's B13: the user's own files (a package's media, pictures, voice-overs, projects, speech, LUTs)
     * are counted – each folder once – beside what is made again.
     */
    @Test fun theUsersOwnFilesAreCounted() {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        fun put(path: String, bytes: Int) = java.io.File(c.filesDir, path).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(bytes)) }
        val before = StorageUse.use(c)
        put("media/p9/clip.mp4", 5000); put("voiceover/take.m4a", 3000); put("projekt/p9.fcproj", 700)
        put("holds/h.mp4", 2000); put("mcraw/d.mp4", 4000)
        val u = StorageUse.use(c)
        assertEquals("kept: media, voice-over, project", before.kept + 8700, u.kept)
        assertEquals("made again", before.other + 2000, u.other)
        assertEquals(before.mcraw + 4000, u.mcraw)
        assertEquals("each once", before.total + 14700, u.total)
        // the warning names the kept part too
        val w = StorageUse.warning(1, StorageUse.Use(0, 0, 0, 0, 0, 0, 3_000_000_000))!!
        assertTrue(w, w.contains("dina projekt och media 3,0"))
    }

    /** The alpha.15 review's F37: rendered audio effects (afx-v…) are made again – not "your projects and media". */
    @Test fun renderedAudioEffectsAreMadeAgainNotKept() {
        val c = ApplicationProvider.getApplicationContext<android.content.Context>()
        val before = StorageUse.use(c)
        java.io.File(c.filesDir, "afx-v7-d4/x.wav").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(1000)) }
        val u = StorageUse.use(c)
        assertEquals("not kept", before.kept, u.kept)
        assertEquals("made again", before.other + 1000, u.other)
    }
}
