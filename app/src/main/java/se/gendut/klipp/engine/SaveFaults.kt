package se.gendut.klipp.engine

import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * The test build only: storage failures and process deaths at exact points of a save or a package write, which a
 * phone can't be made to give at will: a write failing as on a full disk or a removed card (an injected error, through
 * the app's real code), the process ending between the project file and its side file. Each point is armed for one hit through the agent bridge
 * (tool save_fault, listed only in the test build); in any other build [enabled] is false and nothing ever happens.
 */
object SaveFaults {
    /** The test build (its build configuration); unit tests turn it on for themselves. */
    @Volatile var enabled = se.gendut.klipp.BuildConfig.TEST_HOOKS

    enum class At(val what: String) {
        /** The project file's write (the engine's file.save) fails. */
        PROJECT_FILE("the next save's project file fails"),
        /** The side file's write fails, after the project file was written. */
        SIDE_FILE("the next save's side file fails"),
        /** A new project's (a copy's, a restored version's) project file fails, after its side file was written. */
        NEW_PROJECT_FILE("the next copy's project file fails"),
        /** The app dies after the project file was written, before its side file. */
        KILL_BETWEEN("the app dies between the next save's project file and side file"),
        /** A package written over an earlier file fails after its first 64 KB (the earlier file already cut). */
        PACKAGE_WRITE("the next package written over a file fails after 64 KB"),
        /** … and putting the earlier file back fails too (it is then kept in the app). */
        PACKAGE_RESTORE("putting the earlier file back fails"),
        /** The app dies after a package written over a file has cut it and written its first 64 KB. */
        KILL_IN_PACKAGE("the app dies 64 KB into the next package written over a file"),
        /** The app dies once the next import has unpacked 1 MB of its media: a media folder no project has. */
        KILL_IN_UNPACK("the app dies 1 MB into the next import's media"),
        /** The app dies after the next import's side file was written, before its project file: a side file alone. */
        KILL_IN_IMPORT("the app dies between the next import's side file and project file"),
        /** The app dies in the middle of the next project delete: its project files gone, its versions and media not yet (M9). */
        KILL_IN_DELETE("the app dies in the middle of the next project delete"),
        /** The next backup is cancelled as its work comes back from the IO thread, after it was recorded (F128). */
        CANCEL_AFTER_BACKUP("the next backup is cancelled just after it was recorded"),
    }

    private val armed = ConcurrentHashMap.newKeySet<At>()

    fun arm(at: At) { check(enabled) { "only in the test build" }; armed += at }
    fun clear() = armed.clear()
    fun armed(): Set<At> = armed.toSet()

    /** True once when [at] was armed (it is then used up). */
    fun hit(at: At): Boolean = enabled && armed.remove(at).also { if (it) se.gendut.klipp.CrashReport.note("save fault: ${at.name}") }

    /** Throws as a full disk does when [at] was armed. */
    fun failIf(at: At) { if (hit(at)) throw IOException("No space left on device (test fault ${at.name})") }

    /**
     * Ends the process here when [at] was armed – an abrupt process death, as the memory killer or a crash gives. Not a
     * power loss: what the system has already taken is still written from its cache.
     */
    fun killIf(at: At) { if (hit(at)) die() }

    /** (tests replace the death) */
    @Volatile internal var die: () -> Unit = { android.os.Process.killProcess(android.os.Process.myPid()) }

    /**
     * [out], failing (or the app dying) once 64 KB went through, when [PACKAGE_WRITE] (or [KILL_IN_PACKAGE]) was armed
     * – told when the stream is opened, so only the package's write over the earlier file gets it.
     */
    fun packageOut(out: OutputStream): OutputStream {
        val fail = hit(At.PACKAGE_WRITE)
        val kill = !fail && hit(At.KILL_IN_PACKAGE)
        if (!fail && !kill) return out
        return object : FilterOutputStream(out) {
            private var n = 0L
            override fun write(b: ByteArray, off: Int, len: Int) {
                val room = (LIMIT - n).coerceAtLeast(0).toInt()
                if (room > 0) { out.write(b, off, minOf(room, len)); n += minOf(room, len) }
                if (n >= LIMIT) {
                    out.flush()
                    if (kill) die()
                    throw IOException("Card removed (test fault)")
                }
            }
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        }
    }

    private const val LIMIT = 64L * 1024

    private val heard = java.util.concurrent.ConcurrentLinkedQueue<String>()

    /** The app's messages, kept in the test build for the bridge to read ([messages]); nothing is kept otherwise. */
    fun heard(m: String) { if (enabled) { heard += m; while (heard.size > 50) heard.poll() } }

    /** The messages since the last call. */
    fun messages(): List<String> = generateSequence { heard.poll() }.toList()
}
