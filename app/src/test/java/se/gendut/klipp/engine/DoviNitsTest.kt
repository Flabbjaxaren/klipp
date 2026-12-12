package se.gendut.klipp.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** From Klipp Lab (utalpt): a Xiaomi 17 Ultra Dolby Vision 8.4 frame's RPU (the first of a walk from a dark room into the sun). */
class DoviNitsTest {
    private val nal = "7c01190809084061300010206506e60fc453990040025076007ff00313e9f9bc7c5dd319ca1317b69fe2ef053c90b0aee9b3ea506a5f45d681f18866aa0592b9f8458a2eb8caf9cebc2d28cc6460c2e28c5930287ee5518360e65253e239f3145c30acd6eb3cf4f33725db75522ea88434d9fb870e5d3c7f959d00abaf0b807180085caead65deeaf2688d2f8e4add5e9579cd28fad0829da185f14195d49fc22e0756a28b0c80044108124f5e0c8180dc910a5d1ed823faada1cc1420498ebe44f1849a2eef51b1f13cd60d69db30252b4e2354276859f4344f702bfc83d69310381e13f62fb059a91dc775749c6231754d12b300001af512b37cfe758e12b3226500000300800000040000030004000003000e1b112180c3052f1847028a00000300d31f2d7fff800000030000030000030030103ec070a88030080647a36f808050000003000003000003020236f841094120050b040008007fc00042c23fe66a0022820020020005840a4004003b6400400400182bff9c000008c14294e00000460398980080004869cee180".chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun l1() {
        val r = DoviNits.parse(nal)!!
        assertEquals(1, r.profile) // (the RPU's own profile field: 1 for a profile 8 stream)
        assertArrayEquals(intArrayOf(12, 2292, 1759), r.l1)
        assertEquals(62, r.srcMinPq); assertEquals(3079, r.srcMaxPq)
    }

    @Test fun nits() {
        assertEquals(166f, DoviNits.nits(2292), 1f)
        assertEquals(44.6f, DoviNits.nits(1759), 0.2f)
        assertEquals(1001f, DoviNits.nits(3079), 2f)
        assertEquals(10000f, DoviNits.nits(4095), 1f)
    }

    // MediaExtractor hands samples over with start codes (seen on the 17 Ultra)
    @Test fun startCodes() {
        val a = byteArrayOf(0, 0, 0, 1, 0x40, 1, 5, 0, 0, 1, 0x7c, 1, 9, 9)
        assertEquals(listOf(4 to 7, 10 to 14), DoviNits.units(a))
        val b = byteArrayOf(0, 0, 0, 3, 0x40, 1, 5, 0, 0, 0, 2, 0x7c, 1)
        assertEquals(listOf(4 to 7, 11 to 13), DoviNits.units(b))
    }
}
