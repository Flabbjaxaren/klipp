package se.gendut.klipp

/** Small synthetic QuickTime/MP4 files (boxes only, no pictures) for the MediaCoverage tests. */
internal object MediaCoverageFixtures {
    private fun int(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun box(type: String, vararg body: ByteArray): ByteArray {
        val content = body.fold(ByteArray(0)) { a, b -> a + b }
        return int(8 + content.size) + type.toByteArray(Charsets.ISO_8859_1) + content
    }

    /** A movie file with one video track whose sample entry is [fourcc] ("apcn", "avc1", "apv1" …). */
    fun movie(fourcc: String): ByteArray {
        val stsd = box("stsd", ByteArray(4), int(1), box(fourcc, ByteArray(70)))
        val hdlr = box("hdlr", ByteArray(4), "mhlr".toByteArray(), "vide".toByteArray(), ByteArray(12))
        val track = box("trak", box("tkhd", ByteArray(84)), box("mdia", box("mdhd", ByteArray(24)), hdlr, box("minf", box("stbl", stsd))))
        return box("ftyp", "qt  ".toByteArray(), int(0)) + box("mdat", ByteArray(256)) + box("moov", box("mvhd", ByteArray(100)), track)
    }
}
