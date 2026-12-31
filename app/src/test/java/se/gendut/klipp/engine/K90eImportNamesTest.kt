package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class K90eImportNamesTest {

    @Test fun everyVideoAliasIsNamedInAnyCase() {
        val table = listOf(
            "DNxHD" to listOf("avdn"),
            "DNxHR" to listOf("avdh"),
            "Motion JPEG" to listOf("mjpa", "mjpb", "jpeg", "mjpg"),
            "DV" to listOf("dvc ", "dvcp", "dvpp", "dv5p", "dv5n", "dvhp", "dvh5", "dvh6", "dvh3", "dvhq"),
            "MPEG-2" to listOf("mx3p", "mx4p", "mx5p", "mx3n", "mx4n", "mx5n", "xdvc", "xd5c", "xd5b"),
            "uncompressed video" to listOf("r210", "v210", "2vuy", "raw "),
        )
        for ((name, aliases) in table) for (alias in aliases) {
            val mixed = alias.mapIndexed { i, c -> if (i % 2 == 0) c.uppercaseChar() else c }.joinToString("")
            val otherMixed = alias.mapIndexed { i, c -> if (i % 2 == 1) c.uppercaseChar() else c }.joinToString("")
            for (input in listOf(alias, alias.uppercase(), mixed, otherMixed)) {
                assertEquals("'$input'", name, ImportCheck.fourccName(input))
            }
        }
    }

    @Test fun mpegStreamsNeedEverySyncByteOrAnExactStartCode() {
        fun sync(vararg at: Int) = ByteArray(389).also { head -> at.forEach { head[it] = 0x47 } }
        val table = listOf(
            Triple("TS", sync(0, 188, 376), true),
            Triple("TS without 0", sync(188, 376), false),
            Triple("TS without 188", sync(0, 376), false),
            Triple("TS without 376", sync(0, 188), false),
            Triple("TS cut before 376", sync(0, 188, 376).copyOf(376), false),
            Triple("M2TS", sync(4, 196, 388), true),
            Triple("M2TS without 4", sync(196, 388), false),
            Triple("M2TS without 196", sync(4, 388), false),
            Triple("M2TS without 388", sync(4, 196), false),
            Triple("M2TS cut before 388", sync(4, 196, 388).copyOf(388), false),
            Triple("PS pack header", bytes(0, 0, 1, 0xBA), true),
            Triple("video sequence header", bytes(0, 0, 1, 0xB3), true),
            Triple("PS code B9", bytes(0, 0, 1, 0xB9), false),
            Triple("PS code BB", bytes(0, 0, 1, 0xBB), false),
            Triple("PS first byte wrong", bytes(1, 0, 1, 0xBA), false),
            Triple("PS second byte wrong", bytes(0, 1, 1, 0xBA), false),
            Triple("PS third byte wrong", bytes(0, 0, 2, 0xBA), false),
            Triple("PS too short", bytes(0, 0, 1), false),
            Triple("empty", ByteArray(0), false),
        )
        for ((label, head, want) in table) assertEquals(label, want, ImportCheck.mpegStream(head))
    }

    @Test fun dpxAndRadianceAreKnownByTheirFirstBytes() {
        // No extension in the name, so only the bytes can decide.
        val table = listOf(
            "SDPX" to true,
            "XPDS" to true,
            "#?RADIANCE\n" to true,
            "#?RGBE\n" to true,
            "SDPY" to false,
            "XPDT" to false,
            "SDP" to false,
            "#!RADIANCE" to false,
            "#" to false,
        )
        for ((head, want) in table) {
            assertEquals(head, want, ImportCheck.otherPicture(head.toByteArray(Charsets.US_ASCII), "clip"))
        }
    }

    @Test fun onlyWellFormedRangeExtensionStringsAreHevcRange() {
        val table = listOf(
            "hvc1.4.10.L120.B0" to true,
            "hev1.4.10.L120.B0" to true,
            "hvc1.A4.10.L120" to true,
            "hvc1.c5.10.L120" to true,
            "hvc1.11.10.L120" to true,
            "hvc1.1.6.L93.B0" to false,
            "hvc1.2.4.L120.B0" to false,
            "hvc1.3.6.L93" to false,
            null to false,
            "" to false,
            "hvc1" to false,
            "hvc1.4" to false,
            "hvc1..10.L120" to false,
            "hvc1.D4.10.L120" to false,
            "hvc1.4x.10.L120" to false,
            "hvc1.99999999999.10" to false,
            "HVC1.4.10.L120" to false,
            " hvc1.4.10.L120" to false,
            "avc1.4.10.L120" to false,
        )
        for ((codecs, want) in table) assertEquals("'$codecs'", want, ImportCheck.hevcRange(codecs))
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
