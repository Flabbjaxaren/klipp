package se.gendut.klipp

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.net.Uri
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CameraLog
import se.gendut.klipp.engine.ImportCheck
import se.gendut.klipp.engine.ProRes
import java.io.File

/** Which files the import refuses, which it leaves to a conversion, and the names a refusal gives the codec. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaCoverageImportCheckTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val dir = kotlin.io.path.createTempDirectory("import-check").toFile()

    @Before fun setUp() { ProRes.clearForTest(); CameraLog.clearForTest() }

    @After fun tearDown() {
        ProRes.clearForTest(); CameraLog.clearForTest()
        dir.deleteRecursively()
    }

    private fun check(name: String, bytes: ByteArray): ImportCheck.Verdict =
        ImportCheck.check(ctx, Uri.fromFile(File(dir, name).apply { writeBytes(bytes) }), name)

    @Test fun aTransportStreamIsRefusedWhateverItIsCalled() {
        val ts = ByteArray(1024).also { it[0] = 0x47; it[188] = 0x47; it[376] = 0x47 }
        assertEquals(ImportCheck.Refused(Str.t(R.string.import_mpeg_stream, "film.mp4")), check("film.mp4", ts))
    }

    @Test fun aFileThatCantBeOpenedIsLeftToTheImport() {
        assertEquals(ImportCheck.Fine, ImportCheck.check(ctx, Uri.fromFile(File(dir, "gone.mp4")), "gone.mp4"))
    }

    @Test fun aFileNothingReadsIsRefusedByName() {
        val text = "these are only notes\n".repeat(200).toByteArray()
        assertEquals(ImportCheck.Refused(Str.t(R.string.import_unreadable_file, "notes.mp4")), check("notes.mp4", text))
    }

    @Test fun anUnsupportedPictureIsCalledAPicture() {
        val psd = "8BPS".toByteArray() + ByteArray(2000)
        assertEquals(ImportCheck.Refused(Str.t(R.string.import_picture_unsupported, "layers.bin")), check("layers.bin", psd))
    }

    @Test fun whatKlippConvertsItselfIsLetIn() {
        assertEquals(ImportCheck.Fine, check("prores.mov", MediaCoverageFixtures.movie("apcn")))
        assertEquals(ImportCheck.Fine, check("cineform.mov", MediaCoverageFixtures.movie("CFHD")))
        // APV on a phone without its decoder: let in, but with nothing to play until a copy is allowed
        ProRes.apvDecoderForTest = false
        assertEquals(ImportCheck.Fine, check("apv.mp4", MediaCoverageFixtures.movie("apv1")))
        val apv = Uri.fromFile(File(dir, "apv.mp4"))
        assertTrue(ProRes.isApvSource(apv))
        assertEquals(null, ProRes.playable(apv))
    }

    // ------------------------------------------------------------------ names

    private fun video(mime: String, profile: Int? = null, codecs: String? = null) = ImportCheck.videoName(
        MediaFormat.createVideoFormat(mime, 1920, 1080).apply {
            profile?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
            codecs?.let { setString("codecs-string", it) }
        })

    @Test fun h264AndHevcSayTheProfileThatMakesThemUndecodable() {
        assertEquals("H.264", video("video/avc"))
        assertEquals("H.264", video("video/avc", CodecProfileLevel.AVCProfileHigh))
        assertEquals("H.264 4:2:2", video("video/avc", CodecProfileLevel.AVCProfileHigh422))
        assertEquals("H.264 4:4:4", video("video/avc", CodecProfileLevel.AVCProfileHigh444))
        assertEquals("HEVC", video("video/hevc"))
        assertEquals("HEVC", video("video/hevc", CodecProfileLevel.HEVCProfileMain))
        assertEquals("HEVC", video("video/hevc", CodecProfileLevel.HEVCProfileMain10))
        assertEquals("HEVC 4:2:2/4:4:4", video("video/hevc", 0x40))
        // no profile in the format: the codec string tells
        assertEquals("HEVC 4:2:2/4:4:4", video("video/hevc", codecs = "hvc1.4.10.L120.B0"))
        assertEquals("HEVC", video("video/hevc", codecs = "hvc1.2.4.L120.B0"))
    }

    @Test fun theOtherVideoTypesHaveTheirUsualNames() {
        val want = mapOf(
            "video/mp4v-es" to "MPEG-4", "video/3gpp" to "H.263", "video/x-motion-jpeg" to "Motion JPEG", "video/dolby-vision" to "Dolby Vision",
            "video/av01" to "AV1", "video/x-vnd.on2.vp9" to "VP9", "video/x-vnd.on2.vp8" to "VP8", "video/apv" to "APV", "video/x-foo" to "FOO",
        )
        for ((mime, name) in want) assertEquals(mime, name, video(mime))
    }

    @Test fun theSoundTypesHaveTheirUsualNames() {
        val want = mapOf(
            "audio/mpeg" to "MP3", "audio/mpeg-L1" to "MP1", "audio/ac3" to "AC-3", "audio/eac3" to "E-AC-3", "audio/eac3-joc" to "E-AC-3",
            "audio/ac4" to "AC-4", "audio/vnd.dts" to "DTS", "audio/vnd.dts.hd" to "DTS", "audio/vnd.dts.uhd" to "DTS", "audio/true-hd" to "Dolby TrueHD",
            "audio/flac" to "FLAC", "audio/opus" to "Opus", "audio/vorbis" to "Vorbis", "audio/mp4a-latm" to "AAC", "audio/raw" to "PCM",
            "audio/x-ms-wma" to "MS-WMA",
        )
        for ((mime, name) in want) assertEquals(mime, name, ImportCheck.audioName(MediaFormat.createAudioFormat(mime, 48_000, 2)))
    }

    @Test fun aTrackOnlyTheBoxesNameIsCalledByItsFormat() {
        val want = mapOf(
            "AVdh" to "DNxHR", "mjpa" to "Motion JPEG", "dvcp" to "DV", "dvh5" to "DV", "mx5p" to "MPEG-2", "xd5b" to "MPEG-2",
            "v210" to "uncompressed video", "2vuy" to "uncompressed video", "avc1" to "H.264", "zz1 " to "zz1",
        )
        for ((fourcc, name) in want) assertEquals(fourcc, name, ImportCheck.fourccName(fourcc))
    }

    @Test fun aSilentDecodeOfNoPacketsIsNoFailure() {
        assertTrue(ImportCheck.silentVerdict(0, 0))
    }
}
