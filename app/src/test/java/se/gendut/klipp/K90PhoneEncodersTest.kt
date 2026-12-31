package se.gendut.klipp

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EncoderUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.*

@Implements(MediaCodecList::class)
class K90BrokenList {
    companion object {
        var calls = 0
        var empty = false
        fun reset() { calls = 0; empty = false }
    }
    @Implementation fun __constructor__(kind: Int) = Unit
    @Implementation fun getCodecInfos(): Array<MediaCodecInfo> {
        calls++
        if (empty) return emptyArray()
        error("codec service unavailable")
    }
}

@Implements(MediaCodecList::class)
class K90ListWithBrokenEncoder {
    @Implementation fun __constructor__(kind: Int) = Unit
    @Implementation fun getCodecInfos(): Array<MediaCodecInfo> =
        arrayOf(org.robolectric.shadow.api.Shadow.newInstanceOf(MediaCodecInfo::class.java))
}

@Implements(MediaCodecInfo::class)
class K90BrokenCapabilities {
    companion object { val queried = mutableListOf<String>() }
    @Implementation fun getName() = "c2.broken.hevc"
    @Implementation fun isEncoder() = true
    @Implementation fun getSupportedTypes() = arrayOf("video/hevc")
    @Implementation fun getCapabilitiesForType(type: String): MediaCodecInfo.CodecCapabilities {
        queried += type
        throw IllegalArgumentException(type)
    }
}

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90PhoneEncodersTest {
    private val avc = MimeTypes.VIDEO_H264
    private val hevc = MimeTypes.VIDEO_H265
    private val main10 = CodecProfileLevel.HEVCProfileMain10
    private val low = CodecProfileLevel.HEVCMainTierLevel31
    private val high = CodecProfileLevel.HEVCMainTierLevel51
    private val profiles get() = ReflectionHelpers.getStaticField<HashMap<String, Pair<Int, Int>?>>(VideoPipeline::class.java, "profileCache")
    private lateinit var saved: HashMap<String, Pair<Int, Int>?>

    @Before fun setUp() {
        saved = HashMap(profiles)
        profiles.clear()
        EncoderUtil.clearCachedEncoders()
        ShadowMediaCodecList.reset()
    }

    @After fun tearDown() {
        profiles.clear()
        profiles.putAll(saved)
        EncoderUtil.clearCachedEncoders()
        ShadowMediaCodecList.reset()
    }

    private fun hevcCodec(name: String, level: Int, profile: Int = main10) {
        // Robolectric treats these dimensions as upper bounds for the codec.
        val format = if (level == low) MediaFormat.createVideoFormat(hevc, 1280, 720)
            else MediaFormat.createVideoFormat(hevc, 3840, 2160)
        format.setString("feature-bitrate-modes", "VBR,CBR")
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(format).setIsEncoder(true)
            .setProfileLevels(arrayOf(CodecProfileLevel().also { it.profile = profile; it.level = level }))
            .setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)).build()
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(true).setCapabilities(caps).build())
    }

    @Test fun noEncoderIsUnknown() {
        profiles[hevc] = main10 to high
        for (mime in listOf(avc, hevc)) {
            assertEquals(Support.UNKNOWN, PhoneEncoders.size(mime, 1280, 720))
            assertEquals(Support.UNKNOWN, PhoneEncoders.rate(mime, 1280, 720, 30.0))
        }
        assertEquals(Support.UNKNOWN, PhoneEncoders.tenBit(hevc))
        assertEquals(Support.NO, PhoneEncoders.tenBit(avc))
        assertFalse(PhoneEncoders.supportsMain10Size(hevc, 1280, 720))
    }

    @Test fun avcSizeAndRateCanBeRejected() {
        K90ExportPhone.codec("avc", level = CodecProfileLevel.AVCLevel51)
        assertEquals(Support.YES, PhoneEncoders.size(avc, 1280, 720))
        assertEquals(Support.NO, PhoneEncoders.size(avc, 8192, 4320))
        assertEquals(Support.YES, PhoneEncoders.rate(avc, 1920, 1080, 30.0))
        assertEquals(Support.NO, PhoneEncoders.rate(avc, 3840, 2160, 60.0))
        assertEquals(Support.UNKNOWN, PhoneEncoders.size(hevc, 1280, 720))
    }

    @Test fun main10LevelAndSizeMustComeFromSameEncoder() {
        profiles[hevc] = main10 to low
        hevcCodec("right-level", low)
        hevcCodec("large", high)

        assertEquals(Support.YES, PhoneEncoders.size(hevc, 2560, 1440))
        assertTrue(PhoneEncoders.supportsMain10Size(hevc, 640, 360))
        assertFalse(PhoneEncoders.supportsMain10Size(hevc, 2560, 1440))
    }

    @Test fun main10AcceptsOneEncoderWithBoth() {
        assertTrue(VideoPipeline.tenBitInput)
        assertTrue(TenBitProbe.works != false)
        hevcCodec("both", high)

        assertEquals(Support.YES, PhoneEncoders.tenBit(hevc))
        assertEquals(main10 to high, VideoPipeline.tenBitProfile(hevc))
        assertTrue(PhoneEncoders.supportsMain10Size(hevc, 2560, 1440))
    }

    @Test fun missingTenBitProfileIsRejected() {
        // No Main10 profile is advertised.
        hevcCodec("hevc", high, CodecProfileLevel.HEVCProfileMain)

        assertEquals(Support.NO, PhoneEncoders.tenBit(hevc))
        assertFalse(PhoneEncoders.supportsMain10Size(hevc, 1280, 720))
    }

    @Test fun anyEncoderMaySupportTheSizeButTheFirstLimitsBitrate() {
        hevcCodec("small", low)
        hevcCodec("large", high)
        val encoders = EncoderUtil.getSupportedEncoders(hevc).toList()
        assertEquals(listOf("small", "large"), encoders.map { it.name })
        val limits = encoders.map { it.getCapabilitiesForType(hevc).videoCapabilities!!.bitrateRange.upper }
        assertTrue(limits.first() < limits.last())
        assertFalse(EncoderUtil.isSizeSupported(encoders.first(), hevc, 2560, 1440))
        assertTrue(EncoderCaps.sizeSupported(hevc, 2560, 1440))
        assertFalse(EncoderCaps.sizeSupported(hevc, 8192, 4320))
        assertEquals(limits.first() / 1e6, EncoderCaps.maxMbps(hevc)!!, 0.000001)
        assertFalse(EncoderCaps.sizeSupported(avc, 1280, 720))
        assertNull(EncoderCaps.maxMbps(avc))
    }

    // Separate sandbox for the lazy transfer capability probes.
    @Config(sdk = [30], shadows = [ProjectCoverageEngineShadow::class])
    @Test fun olderPhoneWithoutEncodersOffersNeitherHdrTransferNorDolbyVision() {
        assertEquals(Support.NO, PhoneEncoders.dolbyVision)
        assertEquals(Support.NO, PhoneEncoders.hdr)
        assertEquals(Support.NO, PhoneEncoders.keeps(pq = true))
        assertEquals(Support.NO, PhoneEncoders.keeps(pq = false))
    }

    @Test fun onlyTheCurrentViewerCanAcknowledgeASeekAcrossSurfaceReplacement() {
        val viewer = FrameRateEffect(25.0)
        val export = FrameRateEffect(25.0)
        val previous = FrameHook.monitor
        val textures = List(2) { android.graphics.SurfaceTexture(it) }
        val surfaces = textures.map { android.view.Surface(it) }
        try {
            val receipt = androidx.media3.effect.KlippPrecision.FrameReceipt { _, _, _ -> }
            viewer.receipt = receipt
            FrameHook.monitor = surfaces[0]
            assertSame(receipt, viewer.receiptFor(surfaces[0]))
            assertNull(export.receiptFor(surfaces[0]))
            FrameHook.monitor = surfaces[1]
            assertNull(viewer.receiptFor(surfaces[0]))
            assertSame(receipt, viewer.receiptFor(surfaces[1]))
            viewer.receipt = null
            assertNull(viewer.receiptFor(surfaces[1]))
        } finally {
            FrameHook.monitor = previous
            surfaces.forEach { it.release() }
            textures.forEach { it.release() }
        }
    }

    // Lazy probes need separate SDK sandboxes. A different shadow alone still shares the cached results.
    private fun assertCold(vararg names: String) {
        for (name in names) {
            val delegate = ReflectionHelpers.getStaticField<Lazy<*>>(EncoderCaps::class.java, "$name\$delegate")
            assertFalse("cached $name", delegate.isInitialized())
        }
    }

    @Test @Config(sdk = [34], shadows = [K90BrokenList::class])
    fun unavailableCodecListDoesNotPromiseFormatsOrRuleOutOrdinaryVideo() {
        assertCold("codecs", "hlgSupported", "pqSupported", "dolbyVisionSupported")
        fun <T> probe(expected: T, read: () -> T) {
            val before = K90BrokenList.calls
            assertEquals(expected, read())
            assertTrue("codec list requested", K90BrokenList.calls > before)
        }
        try {
            probe(listOf(avc)) { PhoneEncoders.codecs }
            probe(Support.UNKNOWN) { PhoneEncoders.size(avc, 1280, 720) }
            probe(Support.UNKNOWN) { PhoneEncoders.rate(avc, 1280, 720, 25.0) }
            probe(Support.UNKNOWN) { PhoneEncoders.tenBit(hevc) }
            profiles[hevc] = main10 to high
            probe(false) { PhoneEncoders.supportsMain10Size(hevc, 1280, 720) }
            probe(false) { EncoderCaps.sizeSupported(avc, 1280, 720) }
            probe(null) { EncoderCaps.maxMbps(avc) }
            probe(Support.NO) { PhoneEncoders.dolbyVision }
            probe(Support.NO) { PhoneEncoders.keeps(pq = false) }
            probe(Support.NO) { PhoneEncoders.keeps(pq = true) }
        } finally { K90BrokenList.reset() }
    }

    @Test @Config(shadows = [K90BrokenCapabilities::class, K90ListWithBrokenEncoder::class])
    fun brokenCapabilitiesAreUnknownEvenWhenTheEncoderAdvertisesHevc() {
        assertEquals(1, EncoderUtil.getSupportedEncoders(hevc).size)
        fun <T> query(expected: T, read: () -> T) {
            K90BrokenCapabilities.queried.clear()
            assertEquals(expected, read())
            assertEquals(listOf(hevc), K90BrokenCapabilities.queried)
        }
        try {
            query(Support.UNKNOWN) { PhoneEncoders.size(hevc, 1280, 720) }
            query(Support.UNKNOWN) { PhoneEncoders.rate(hevc, 1280, 720, 30.0) }
            profiles[hevc] = main10 to high
            query(false) { PhoneEncoders.supportsMain10Size(hevc, 1280, 720) }
            query(null) { EncoderCaps.maxMbps(hevc) }
        } finally { K90BrokenCapabilities.queried.clear() }
    }

    @Test @Config(sdk = [33], shadows = [K90BrokenList::class])
    fun emptyDolbyVisionRegistryBeforeTheCodecServiceGoesAway() {
        assertCold("codecs", "dolbyVisionSupported")
        try {
            K90BrokenList.empty = true
            assertEquals(Support.NO, PhoneEncoders.dolbyVision)
            val afterDv = K90BrokenList.calls
            assertTrue(afterDv > 0)
            K90BrokenList.empty = false
            EncoderUtil.clearCachedEncoders()
            assertEquals(listOf(avc), PhoneEncoders.codecs)
            assertTrue(K90BrokenList.calls > afterDv)
            val afterMenu = K90BrokenList.calls
            assertEquals(Support.NO, PhoneEncoders.dolbyVision)
            assertEquals(afterMenu, K90BrokenList.calls)
        } finally { K90BrokenList.reset() }
    }

    @Test @Config(shadows = [K90ExportCodecShadow::class])
    fun omxFillsOnlyMissingLevelsForAListedProfile() {
        val highProfile = CodecProfileLevel.AVCProfileHigh
        val level = CodecProfileLevel.AVCLevel51
        val oldLatch = K90ExportPhone.gone
        K90ExportPhone.gone = java.util.concurrent.CountDownLatch(1)
        fun apply(name: String, format: MediaFormat) {
            val codec = MediaCodec.createByCodecName(name)
            try { assertSame(format, EncoderLevel.add(format, codec)) } finally { codec.release() }
        }
        fun format(profile: Int = highProfile) = MediaFormat.createVideoFormat(avc, 1280, 720).apply {
            setInteger(MediaFormat.KEY_PROFILE, profile)
        }
        try {
            K90ExportPhone.codec("OMX.klipp.avc", level)
            K90ExportPhone.codec("c2.klipp.avc", level)
            val chosen = format()
            apply("OMX.klipp.avc", chosen)
            assertEquals(level, chosen.getInteger(MediaFormat.KEY_LEVEL))
            val preset = format().apply { setInteger(MediaFormat.KEY_LEVEL, CodecProfileLevel.AVCLevel31) }
            apply("OMX.klipp.avc", preset)
            assertEquals(CodecProfileLevel.AVCLevel31, preset.getInteger(MediaFormat.KEY_LEVEL))
            for ((name, f) in listOf(
                "c2.klipp.avc" to format(),
                "OMX.gone" to format(),
                "OMX.klipp.avc" to format(CodecProfileLevel.AVCProfileBaseline),
                "OMX.klipp.avc" to MediaFormat().apply { setInteger(MediaFormat.KEY_PROFILE, highProfile) },
                "OMX.klipp.avc" to MediaFormat.createVideoFormat(avc, 1280, 720),
            )) {
                apply(name, f)
                assertFalse("$name $f", f.containsKey(MediaFormat.KEY_LEVEL))
            }
        } finally { K90ExportPhone.gone = oldLatch }
    }
}
