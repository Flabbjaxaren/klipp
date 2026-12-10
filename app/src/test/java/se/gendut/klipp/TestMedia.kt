package se.gendut.klipp

import org.junit.Assume.assumeTrue
import java.io.File

/**
 * The generated ProRes test files (tools/ffmpeg/make_test_media.sh, listed in tools/ffmpeg/test-media.txt), in the
 * folder KLIPP_PRORES_MEDIA. Without the folder a test that needs one is skipped – except where
 * KLIPP_REQUIRE_TEST_MEDIA=1 (CI, tools/release/verify.sh): there a missing folder or file fails the test, so a run
 * without the media can't pass as a run with them. The unit-test task has the folder as an input (app/build.gradle.kts).
 */
object TestMedia {
    val required: Boolean get() = System.getenv("KLIPP_REQUIRE_TEST_MEDIA") == "1"

    /** The nine names, as the generator writes them. */
    val names: List<String> by lazy {
        val list = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "tools/ffmpeg/test-media.txt") }.first { it.isFile }
        list.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    }

    fun prores(name: String): File {
        val dir = System.getenv("KLIPP_PRORES_MEDIA")
        val f = dir?.let { File(it, name) }
        if (f == null || !f.isFile || f.length() == 0L) {
            val why = if (dir == null) "KLIPP_PRORES_MEDIA not set" else "$name missing in $dir"
            if (required) throw AssertionError("required test media: $why (tools/ffmpeg/make_test_media.sh)")
            assumeTrue(why, false)
        }
        return f!!
    }
}
