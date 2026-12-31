package se.gendut.klipp.engine.mix

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class K90GainBoundaryTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Src : PcmSource {
        val reads = AtomicInteger()
        val closed = CountDownLatch(1)
        val closes = AtomicInteger()
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            reads.incrementAndGet()
            dest.fill(0.5f, 0, frames)
        }
        override fun close() { closes.incrementAndGet(); closed.countDown() }
        fun assertClosed() {
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            assertEquals(1, closes.get())
        }
    }

    private fun planOf(voice: PlannedVoice): MixPlan = MixPlan(
        TrackFormat(48_000, 1), 16, listOf(TrackPlan(1, listOf(voice), null, { 1f }))
    )

    private fun plan(sources: MutableList<Src>, broken: Boolean) = planOf(
        PlannedVoice(1, 0, 16,
            source = { Src().also { sources.add(it) } },
            gain = { if (broken && it >= 8) Float.NaN else 1f })
    )

    @Test(timeout = 10_000)
    fun feederReportsOnceAndReleases() {
        val sources = mutableListOf<Src>()
        val calls = AtomicInteger()
        MixFeeder(plan(sources, true), settleMs = 0, block = 8,
            onFailed = { _, _ -> calls.incrementAndGet() }).use { f ->
            f.seek(0)
            assertTrue(f.awaitEnded(3000))
            val src = sources.single()
            src.assertClosed()
            assertEquals(1, calls.get())
            assertTrue(f.failed is IllegalStateException)
            assertEquals("clip gain", f.failed?.message)
            val reads = src.reads.get()
            assertEquals(2, reads)
            val dest = FloatArray(8) { 7f }
            assertEquals(-1, f.read(0, 8, dest))
            assertArrayEquals(FloatArray(8) { 7f }, dest, 0f)
            assertEquals(reads, src.reads.get())
        }
        assertEquals(1, calls.get())
    }

    @Test(timeout = 10_000)
    fun exportRemovesPartialFileAndCanRetry() {
        for (bps in listOf(2, 4)) {
            val out = File(tmp.root, "mix$bps.wav")
            val sources = mutableListOf<Src>()
            val progress = mutableListOf<Float>()

            val error = assertThrows(IllegalStateException::class.java) {
                ContinuousExport.writeWav(plan(sources, true), out, {},
                    block = 8, progress = { progress.add(it) },
                    bytesPerSample = bps)
            }
            assertEquals("clip gain", error.message)
            assertEquals(listOf(0.5f), progress) // the first block was written
            sources.single().assertClosed()
            assertFalse(out.exists())
            assertFalse(File(out.path + ".part").exists())

            sources.clear()
            ContinuousExport.writeWav(plan(sources, false), out, {},
                block = 8, bytesPerSample = bps)
            sources.single().assertClosed()
            assertFalse(File(out.path + ".part").exists())

            val bytes = out.readBytes()
            assertEquals(44 + 16 * bps, bytes.size)
            val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(if (bps == 2) 1 else 3, wav.getShort(20).toInt())
            assertEquals(bps * 8, wav.getShort(34).toInt())
            repeat(16) { i ->
                if (bps == 2) assertEquals(16384, wav.getShort(44 + i * 2).toInt())
                else assertEquals(0.5f, wav.getFloat(44 + i * 4), 0f)
            }
        }
    }

    private fun sized(n: Long, read: () -> Unit = { throw AssertionError("tripwire") }) = MixPlan(
        TrackFormat(48_000, 1), n, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, n,
            source = { object : PcmSource {
                override fun read(at: Long, frames: Int, dest: FloatArray) {
                    read()
                    for (i in 0 until frames) dest[i] = (at + i) / 256f
                }
                override fun close() {}
            } }, gain = { 1f })), null, { 1f })))

    @Test(timeout = 10_000) fun wavLimitsAndHeaders() {
        for ((n, bps) in listOf(1_073_741_814L to 4, 1_073_741_815L to 2, 2_147_483_629L to 2)) {
            val out = File(tmp.root, "h.wav")
            val part = File(out.path + ".part")
            var header = byteArrayOf()
            val signal = java.io.IOException("header captured")
            val stop: () -> Unit = {
                check(part.length() == 44L)
                header = part.readBytes()
                throw signal
            }
            val p = sized(n, stop)
            assertEquals(bps, ContinuousExport.sampleBytes(p))
            val actual = assertThrows(java.io.IOException::class.java) {
                ContinuousExport.writeWav(p, out, {}, block = 8, progress = { throw AssertionError("wrote") })
            }
            assertSame(signal, actual)
            assertEquals(44, header.size)
            val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(36 + n * bps, h.getInt(4).toLong() and 0xffffffffL)
            assertEquals(n * bps, h.getInt(40).toLong() and 0xffffffffL)
            assertFalse(part.exists())
            assertFalse(out.exists())
        }
        assertNull(ContinuousExport.sampleBytes(sized(2_147_483_630L)))
        assertNull(ContinuousExport.sampleBytes(sized(Long.MAX_VALUE)))
        assertThrows(IllegalArgumentException::class.java) {
            ContinuousExport.writeWav(sized(2_147_483_630L), File(tmp.root, "large.wav"), { error("started") })
        }
    }

    @Test(timeout = 10_000) fun invalidSizeOrWidthTouchesNothing() {
        val out = tmp.newFile("keep.wav").apply { writeText("keep") }
        val cases = listOf(-1, 0, 1, 3, 8).map { 16L to it } +
            listOf(1_073_741_815L to 4, 2_147_483_630L to 2)
        for ((n, bps) in cases) {
            assertThrows(IllegalArgumentException::class.java) {
                ContinuousExport.writeWav(sized(n), out, { throw AssertionError("started") },
                    block = 8, progress = { throw AssertionError("wrote") }, bytesPerSample = bps)
            }
            assertEquals("keep", out.readText())
            assertFalse(File(out.path + ".part").exists())
        }
    }

    @Test(timeout = 10_000) fun tinyBlocksKeepOrderAndProgress() {
        for (block in listOf(1, 3)) for (bps in listOf(2, 4)) {
            val out = File(tmp.root, "s$block-$bps.wav")
            val seen = mutableListOf<Float>()
            ContinuousExport.writeWav(sized(201, {}), out, {}, block, { seen.add(it) }, bps)
            val ends = (block..201 step block).distinctBy { it * 100 / 201 }
            assertEquals(ends.map { it / 201f }, seen)
            val bytes = out.readBytes()
            assertEquals(44 + 201 * bps, bytes.size)
            val w = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 201) {
                if (bps == 4) assertEquals(i / 256f, w.getFloat(44 + i * 4), 0f)
                else assertEquals(Math.round(i / 256f * 32767f).toShort(), w.getShort(44 + i * 2))
            }
        }
    }
}
