package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CameraLog
import se.gendut.klipp.engine.McrawConvert
import se.gendut.klipp.engine.McrawConvert.SoundLoss
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.OpenDrt
import java.io.File

/** RAW develops: the notes kept of each, a develop that fails, the storage, and the colour matrix from incomplete metadata. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaCoverageMcrawTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val outside = kotlin.io.path.createTempDirectory("mcraw").toFile()
    private val workingWas = McrawStore.working
    private val src = Uri.parse("content://media-coverage/take.mcraw")

    @Before fun setUp() { McrawStore.clearAll(ctx); CameraLog.clearForTest() }

    @After fun tearDown() {
        McrawStore.working = workingWas
        McrawStore.clearAll(ctx); CameraLog.clearForTest()
        outside.deleteRecursively()
    }

    private fun develop(name: String, size: Int = 10) = File(McrawStore.dir(ctx), name).apply { writeBytes(ByteArray(size)) }

    // ------------------------------------------------------------------ the notes

    @Test fun aDevelopsNoteGivesBackEverythingItWasMadeWith() {
        val f = develop("a.mp4")
        val lost = SoundLoss(SoundLoss.FAILED, "decoder gone")
        assertTrue(McrawStore.record(ctx, f, src, "take.mcraw", 1600, OpenDrt.Input.VLOG.key, auto = true, high = true, soundLost = lost))
        assertEquals(McrawStore.Info(src, "take.mcraw", 1600, OpenDrt.Input.VLOG.key, auto = true, high = true, soundLost = lost), McrawStore.infoOf(ctx, Uri.fromFile(f)))
        // noted again without the loss: it is gone from the note
        McrawStore.record(ctx, f, src, "take.mcraw", 800, OpenDrt.Input.VLOG.key, auto = false)
        assertNull(McrawStore.infoOf(ctx, Uri.fromFile(f))!!.soundLost)
    }

    @Test fun onlyFilesInTheDevelopsFolderHaveNotes() {
        val f = develop("a.mp4")
        McrawStore.record(ctx, f, src, "take.mcraw", 800, "slog3", auto = false)
        val namesake = File(outside, "a.mp4").apply { writeBytes(ByteArray(1)) }
        for (u in listOf(null, src, Uri.fromFile(namesake), Uri.fromFile(develop("unknown.mp4")))) assertNull("$u", McrawStore.infoOf(ctx, u))
        assertFalse(McrawStore.isMine(ctx, Uri.fromFile(namesake)))
        assertFalse(McrawStore.notePlaceholder(ctx, Uri.fromFile(namesake), src, "take", 800, "slog3"))
        assertNull(CameraLog.of(Uri.fromFile(namesake)))
    }

    @Test fun aPlaceholderWithoutAnExposureIsNotedAsAuto() {
        val u = Uri.fromFile(develop("take_placeholder_f1.mp4"))
        assertTrue(McrawStore.notePlaceholder(ctx, u, src, "take", 0, "slog3", high = true))
        val i = McrawStore.infoOf(ctx, u)!!
        assertTrue(i.auto); assertTrue(i.high); assertEquals(0, i.ei)
    }

    @Test fun aReopenedProjectKnowsItsDevelopsLogs() {
        val f = Uri.fromFile(develop("a.mp4")); val unknown = Uri.fromFile(develop("b.mp4")); val other = Uri.fromFile(File(outside, "a.mp4"))
        McrawStore.record(ctx, File(f.path!!), src, "take.mcraw", 800, OpenDrt.Input.VLOG.key, auto = false)
        McrawStore.rememberLogs(ctx, listOf(other))
        assertNull(CameraLog.of(other))
        McrawStore.rememberLogs(ctx, listOf(f, unknown, other, src))
        assertEquals(OpenDrt.Input.VLOG, CameraLog.of(f))
        for (u in listOf(unknown, other, src)) assertNull("$u", CameraLog.of(u))
    }

    // ------------------------------------------------------------------ developing

    @Test fun aFileThatIsNoRawVideoLeavesNoDevelopAndNoNote() {
        val notes = Uri.fromFile(File(outside, "notes.txt").apply { writeText("no video") })
        var said = 0
        val r = McrawStore.develop(ctx, notes, "notes.txt", 800) { said++ }
        assertNull(r.uri); assertTrue("developing it again gives the same", r.unreadable); assertFalse(r.codecStuck)
        assertEquals(0, said)
        val f = McrawStore.fileFor(ctx, notes, "notes.txt", 800)
        assertFalse(f.exists()); assertNull(McrawStore.infoOf(ctx, Uri.fromFile(f)))
        assertEquals("the source is untouched", "no video", File(outside, "notes.txt").readText())
        assertNull(McrawConvert.autoEi(ctx, notes))
    }

    @Test fun aSecondDevelopIsNotStartedBesideOneUnderWay() {
        val f = Uri.fromFile(develop("a.mp4"))
        McrawStore.working = "other: 10 %"
        assertTrue(McrawStore.busy)
        var done = false
        McrawStore.redevelop(ctx, f, McrawStore.Info(src, "take", 800, "slog3"), 1600, "slog3") { _, _ -> done = true }
        assertEquals("the one under way still shows", "other: 10 %", McrawStore.working)
        assertFalse(done)
    }

    @Test fun clearingTakesTheDevelopsAndTheirNotes() {
        val f = develop("a.mp4", 70); develop("b.mp4", 30); develop("c.mp4.1.part", 500)
        McrawStore.record(ctx, f, src, "take.mcraw", 800, "slog3", auto = false)
        assertEquals("finished develops only", 100L, McrawStore.bytes(ctx))
        val before = McrawStore.revision
        McrawStore.clearAll(ctx)
        assertEquals(0, McrawStore.dir(ctx).listFiles()!!.size)
        assertNull(McrawStore.infoOf(ctx, Uri.fromFile(f)))
        assertTrue(McrawStore.revision > before)
    }

    @Test fun aFileThatCantBeReadIsNotJudgedLengthless() {
        assertFalse(McrawStore.saysNoLength(develop("garbage.mp4", 200)))
        assertFalse(McrawStore.saysNoLength(File(outside, "missing.mp4")))
    }

    // ------------------------------------------------------------------ what is said

    @Test fun theUserIsToldWhyTheSoundIsMissing() {
        assertEquals(Str.t(R.string.mcraw_sound_slow, McrawConvert.SOUND_WAIT_S.toInt()), McrawStore.soundLostText(SoundLoss(SoundLoss.SLOW)))
        assertEquals(Str.t(R.string.mcraw_sound_failed, "no codec"), McrawStore.soundLostText(SoundLoss(SoundLoss.FAILED, "no codec")))
        assertEquals(Str.t(R.string.mcraw_sound_failed, "?"), McrawStore.soundLostText(SoundLoss(SoundLoss.FAILED)))
        assertTrue("(it failed)" in McrawConvert.soundText(false, SoundLoss(SoundLoss.FAILED)))
        assertTrue("too late" in McrawConvert.soundText(false, SoundLoss(SoundLoss.LATE)))
    }

    @Test fun noRoomSaysBothFigures() {
        val e = McrawConvert.NoRoom(need = 5_000_000_000, free = 1_000_000_000)
        assertEquals(5_000_000_000, e.need); assertEquals(1_000_000_000, e.free)
        assertEquals(Str.t(R.string.mcraw_no_room, 5.0, 1.0), e.message)
    }

    @Test fun theHeadroomIsAStopForEachDoubledExposure() {
        assertEquals(0f, McrawConvert.headroom(25), 1e-6f)
        assertEquals(5f, McrawConvert.headroom(800), 1e-6f)
        assertEquals(6f, McrawConvert.headroom(1600), 1e-6f)
    }

    // ------------------------------------------------------------------ the colour matrix

    private val cm = listOf(1.2, -0.4, -0.1, -0.4, 1.3, 0.1, 0.0, 0.1, 0.7)
    private fun matrix(cm: List<Double>? = null, fm: List<Double>? = null, neutral: List<Double>? = null) = McrawConvert.colorMatrix(
        JSONObject().apply { cm?.let { put("colorMatrix1", JSONArray(it)) }; fm?.let { put("forwardMatrix1", JSONArray(it)) } },
        JSONObject().apply { neutral?.let { put("asShotNeutral", JSONArray(it)) } })

    @Test fun theColourMatrixKeepsTheCamerasNeutralNeutral() {
        val m = matrix(cm, neutral = listOf(0.5, 1.0, 0.6))
        assertTrue(m.all { it.isFinite() })
        val rows = (0 until 3).map { r -> m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2] }
        assertEquals(rows[1], rows[0], 1e-4f); assertEquals(rows[1], rows[2], 1e-4f)
        assertFalse("the as-shot white counts", m.contentEquals(matrix(cm)))
    }

    @Test fun aMatrixThatCantBeUsedIsAsIfItWasntThere() {
        val none = matrix()
        assertTrue(none.all { it.isFinite() })
        assertArrayEquals("singular", none, matrix(List(9) { 1.0 }), 0f)
        assertArrayEquals("cut short", none, matrix(cm.take(6)), 0f)
        assertArrayEquals("an empty forward matrix", matrix(cm), matrix(cm, fm = List(9) { 0.0 }), 0f)
        // a white point with a channel missing or at zero would divide by nothing
        assertArrayEquals(matrix(cm), matrix(cm, neutral = listOf(1.0, 0.0, 1.0)), 0f)
        assertArrayEquals(matrix(cm), matrix(cm, neutral = listOf(0.5, 1.0)), 0f)
    }
}
