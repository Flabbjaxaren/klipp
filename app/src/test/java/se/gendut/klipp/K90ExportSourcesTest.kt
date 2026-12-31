package se.gendut.klipp

import android.media.MediaCodec
import android.net.Uri
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.ProRes
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TextSnap

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, K75MediaExtractorShadow::class])
class K90ExportSourcesTest {
    @get:Rule val fx = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk

    @Before fun setUp() { K75MediaPlatform.reset(); desk = K75ControllerDesk(fx) }
    @After fun tearDown() { desk.close(); ProRes.clearForTest(); K75MediaPlatform.reset() }

    private val c get() = fx.controller

    private fun emptyMovie() = K75MediaMovie(0,
        K75MediaMovie.video(emptyList()).tracks,
        listOf(K75MediaMovie.Sample(0, 0L, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM))).bytes()

    private fun open(first: Uri) {
        fx.write("film", "Filmen", desk.links(1L to first, 2L to desk.own("andra.mp4")))
        fx.run { openProject("film") }
        assertEquals("film", c.currentId)
    }

    private fun ownZero(): Uri = desk.own("tom.mp4").also {
        val f = File(it.path!!)
        f.writeBytes(emptyMovie())
        assertTrue(McrawStore.saysNoLength(f))
    }

    /** Isolate the first video clip with an unknown duration in project metadata. */
    private fun film(): Snapshot {
        val s = c.snapshot
        val q = s.sequence!!
        val t = q.video.first { it.clips.isNotEmpty() }
        val clip = t.clips.first { it.item == 1L }
        return s.copy(
            sequence = q.copy(video = listOf(t.copy(enabled = true, clips = listOf(clip))), audio = emptyList()),
            media = s.media.map {
                if (it.id == 1L) it.copy(name = "vald.mp4", duration = 0.0, hasVideo = true, kind = "movie", offline = false)
                else it.copy(offline = false)
            })
    }

    private fun Snapshot.first(change: (ClipSnap) -> ClipSnap): Snapshot {
        val q = sequence!!
        val t = q.video.single()
        return copy(sequence = q.copy(video = listOf(t.copy(clips = listOf(change(t.clips.single()))))))
    }

    private fun Snapshot.media1(change: (MediaInfo) -> MediaInfo) =
        copy(media = media.map { if (it.id == 1L) change(it) else it })

    @Test fun lengthlessOwnFileStopsOnlyWhenItsPictureIsExported() {
        val own = ownZero()
        open(own)
        assertEquals(own, c.originalUriOf(1L))
        val s = film()
        assertEquals(listOf("vald.mp4"), c.lengthlessInUse(s))

        val q = s.sequence!!
        val track = q.video.single()
        val hidden = s.copy(sequence = q.copy(video = listOf(track.copy(enabled = false))))
        val soundOnly = s.copy(sequence = q.copy(video = emptyList(), audio = listOf(track)))
        for (other in listOf(
            hidden,
            s.copy(sequence = null),
            s.first { it.copy(item = -1L) },
            soundOnly,
            s.first { it.copy(enabled = false) },
            s.first { it.copy(text = TextSnap("Titel", 40.0, null, null)) },
            s.media1 { it.copy(kind = "still") },
            s.media1 { it.copy(hasVideo = false) },
            s.copy(media = s.media.filter { it.id != 1L }),
        )) assertEquals(emptyList<String>(), c.lengthlessInUse(other))
    }

    @Test fun contentAddressIsNotReadAsALengthlessFile() {
        // The same path denotes a different file under the provider.
        val path = requireNotNull(ownZero().path)
        val content = Uri.Builder().scheme("content").authority(K75ControllerFiles.AUTHORITY).path(path).build()
        val picked = File(K75ControllerFiles.dir, path.trimStart('/'))
        picked.parentFile!!.mkdirs()
        val valid = K75MediaMovie.video(listOf(0L, 40_000L)).bytes()
        picked.writeBytes(valid)
        fx.context.contentResolver.openInputStream(content)!!.use { assertTrue(valid.contentEquals(it.readBytes())) }
        assertTrue(McrawStore.saysNoLength(File(content.path!!)))
        open(content)
        assertEquals(content, c.originalUriOf(1L))
        assertEquals(emptyList<String>(), c.lengthlessInUse(film()))
    }

    @Test fun ownFileWithLengthPasses() {
        val own = desk.own("lang.mp4")
        val f = File(own.path!!)
        f.writeBytes(K75MediaMovie.video(listOf(0L, 40_000L)).bytes())
        assertFalse(McrawStore.saysNoLength(f))
        open(own)
        // A missing duration in the project alone must not block export.
        assertEquals(emptyList<String>(), c.lengthlessInUse(film()))
    }

    @Test fun offlineMediaAndLayoutItemAreNamed() {
        open(desk.own("finns.mp4"))
        val s = film()
        assertEquals(emptyList<String>(), c.missingInUse(s))
        assertEquals(listOf("vald.mp4"), c.missingInUse(s.media1 { it.copy(offline = true) }))

        val layout = s.first { it.copy(layoutItem = 2L) }.let { l ->
            l.copy(media = l.media.map {
                if (it.id == 2L) it.copy(name = "layout.mp4", offline = true) else it
            })
        }
        val q = layout.sequence!!
        val audio = layout.copy(sequence = q.copy(video = emptyList(), audio = listOf(
            fx.seq.audio.first().copy(clips = q.video.single().clips)
        )))
        assertEquals(listOf("layout.mp4"), c.missingInUse(audio))
        assertTrue(c.missingInUse(audio, audio = false).isEmpty())
        assertTrue(c.missingInUse(audio, master = 0f).isEmpty())
    }

    @Test fun apvWithoutLeaveIsNamedAndAcceptedPasses() {
        val own = desk.own("apv.mp4")
        open(own)
        val s = film()
        ProRes.putApvForTest(own, accepted = false)
        assertEquals(mapOf(own to "vald.mp4"), c.apvUndecided(s))
        assertEquals(mapOf(own to "apv.mp4"), c.apvUndecided(s.copy(media = emptyList())))
        assertTrue(c.apvUndecided(s.first { it.copy(enabled = false) }).isEmpty())
        ProRes.putApvForTest(own, accepted = true)
        assertTrue(c.apvUndecided(s).isEmpty())
    }
}
