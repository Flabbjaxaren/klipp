package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Writes the few protobuf shapes a tombstone is made of. */
internal class K90DiagProto {
    private val out = ByteArrayOutputStream()
    val bytes: ByteArray get() = out.toByteArray()

    private fun varint(v: Long) {
        var x = v
        while (x and 0x7FL.inv() != 0L) { out.write((x and 0x7F).toInt() or 0x80); x = x ushr 7 }
        out.write(x.toInt())
    }
    fun tag(field: Int, wire: Int) = varint((field.toLong() shl 3) or wire.toLong())
    fun int(field: Int, v: Long) { tag(field, 0); varint(v) }
    fun raw(field: Int, b: ByteArray) { tag(field, 2); varint(b.size.toLong()); out.write(b, 0, b.size) }
    fun str(field: Int, s: String) = raw(field, s.toByteArray())
    fun msg(field: Int, make: K90DiagProto.() -> Unit) = raw(field, k90DiagTombstone(make))
    fun fixed(field: Int, size: Int) { tag(field, if (size == 8) 1 else 5); repeat(size) { out.write(0x7F) } }
    fun signal(name: String, code: String, fault: Long? = null) = msg(10) { str(2, name); str(4, code); fault?.let { int(9, it) } }
    fun thread(id: Long, name: String, frames: K90DiagProto.() -> Unit) = msg(16) { int(1, id); msg(2) { int(1, id); str(2, name); frames() } }
    fun frame(pc: Long, file: String, function: String = "", offset: Long = 0) = msg(4) { int(1, pc); str(4, function); int(5, offset); str(6, file) }
}

internal fun k90DiagTombstone(make: K90DiagProto.() -> Unit): ByteArray = K90DiagProto().apply(make).bytes

/** A native crash report as text: what is in it, in which order, and what a damaged or newer file gives. */
class K90DiagTombstoneTest {
    private val engine = "/data/app/~~a==/se.gendut.klipp/lib/arm64/libklipp_bridge.so"
    private fun format(make: K90DiagProto.() -> Unit) = Tombstone.format(k90DiagTombstone(make))

    @Test fun theCrashingThreadComesFirstAndSystemThreadsAreLeftOut() {
        val text = format {
            int(6, 300); signal("SIGSEGV", "SEGV_MAPERR", 0x10); str(14, "assertion failed")
            msg(15) { str(1, "null pointer dereference") }
            msg(15) { str(1, "use after free") }
            thread(9, "whisper") { frame(0xff, engine, "decode") }
            thread(10, "binder") { frame(0x1, "/system/lib64/libc.so", "ioctl") }
            thread(300, "export") { frame(0x1a2b, engine, "render", 12); frame(0x40, "/apex/libc.so") }
        }
        assertEquals("Signal: SIGSEGV (SEGV_MAPERR), fault address 0x10\nCause: null pointer dereference\nCause: use after free\nAbort: assertion failed\n" +
            "\nCrashing thread:\nThread \"export\" (300)\n  #00 pc 1a2b  libklipp_bridge.so  render+12\n  #01 pc 40  libc.so  ?\n" +
            "\nThreads in the app's own libraries:\nThread \"whisper\" (9)\n  #00 pc ff  libklipp_bridge.so  decode\n", text)
    }

    @Test fun anAddressWithTheTopBitSetIsReadAsUnsigned() =
        assertEquals("Signal: SIGBUS (BUS_ADRALN), fault address 0xfffffffffffffff8\n", format { signal("SIGBUS", "BUS_ADRALN", -8) })

    @Test fun aCrashWithoutItsThreadStillTellsTheSignalAndTheOwnThreads() {
        val text = format { int(6, 77); signal("SIGABRT", "SI_QUEUE"); str(14, "  "); thread(9, "engine") { frame(1, engine, "mix") } }!!
        // (a blank abort message is no line)
        assertTrue(text, text.startsWith("Signal: SIGABRT (SI_QUEUE)\n\nThreads in the app's own libraries:"))
        assertFalse(text.contains("Crashing thread"))
    }

    @Test fun threadsAloneAreEnoughForAReport() =
        assertEquals("Signal:  ()\n\nCrashing thread:\nThread \"main\" (5)\n", format { int(6, 5); thread(5, "main") {} })

    @Test fun longBacktracesAndManyThreadsAreCut() {
        val text = format {
            int(6, 1)
            thread(1, "main") { repeat(45) { frame(it.toLong(), engine, "recurse") } }
            for (t in 2L..9L) thread(t, "worker$t") { repeat(20) { frame(it.toLong(), engine, "wait") } }
        }!!
        assertEquals(40, Regex("recurse").findAll(text).count())
        assertTrue(text.contains("  #39 pc 27  "))
        assertEquals((2..7).map { "worker$it" }, Regex("worker\\d").findAll(text).map { it.value }.toList())
        assertEquals(6 * 14, Regex("  wait\n").findAll(text).count())
    }

    @Test fun fieldsFromANewerAndroidAreSteppedOver() {
        val text = format {
            int(1, 2); fixed(40, 8); fixed(41, 4); str(42, "new"); int(6, 5)
            msg(10) { int(1, 11); fixed(20, 8); str(2, "SIGILL"); str(4, "ILL_ILLOPC") }
            msg(15) { int(3, 4); str(1, "bad instruction") }
            msg(16) {
                int(1, 5); str(3, "new")
                msg(2) { int(1, 5); fixed(30, 4); str(2, "main"); msg(4) { int(1, 0xa); int(2, 0xb); str(4, "f"); str(7, "build id"); str(6, "libx.so") } }
            }
        }
        assertEquals("Signal: SIGILL (ILL_ILLOPC)\nCause: bad instruction\n\nCrashing thread:\nThread \"main\" (5)\n  #00 pc a  libx.so  f\n", text)
    }

    @Test fun aKnownFieldOfAnotherTypeIsNotTakenForItsValue() {
        val text = format {
            str(6, "tid"); int(10, 1); int(14, 1); int(15, 1); int(16, 1)
            msg(10) { int(2, 1); int(4, 1); str(9, "fault"); str(2, "SIGSEGV") }
            msg(15) { int(1, 1) }
            msg(16) {
                int(2, 1)
                msg(2) { str(1, "id"); int(2, 1); int(4, 1); str(2, "io"); msg(4) { str(1, "pc"); int(4, 1); str(5, "offset"); int(6, 1); str(6, engine) } }
            }
        }
        // no thread id was read: 0 is both the crashed thread's and this one's
        assertEquals("Signal: SIGSEGV ()\n\nCrashing thread:\nThread \"io\" (0)\n  #00 pc 0  libklipp_bridge.so  ?\n", text)
    }

    @Test fun aDamagedFileKeepsWhatCameBeforeTheDamage() {
        val whole = k90DiagTombstone { signal("SIGSEGV", "SEGV_ACCERR"); str(14, "the whole message") }
        assertEquals("Signal: SIGSEGV (SEGV_ACCERR)\nAbort: the whole\n", Tombstone.format(whole.copyOf(whole.size - " message".length)))
        // cut inside a number: the last byte says that more follow
        assertEquals("Signal: SIGSEGV ()\n", Tombstone.format(k90DiagTombstone { signal("SIGSEGV", ""); tag(6, 0) } + 0x80.toByte()))
        // a wire type that doesn't exist ends the reading
        assertEquals("Signal: SIGSEGV ()\n", format { signal("SIGSEGV", ""); tag(3, 7); str(14, "unreachable") })
    }

    @Test fun somethingElseIsNoTombstone() {
        assertNull(Tombstone.format(ByteArray(0)))
        assertNull(format { int(1, 2); str(2, "a build fingerprint") })
        // a length that, added to its place, is past what an Int holds
        assertNull(Tombstone.format(k90DiagTombstone { signal("SIGSEGV", "") } + byteArrayOf(0x0A, -1, -1, -1, -1, 0x07)))
    }
}
