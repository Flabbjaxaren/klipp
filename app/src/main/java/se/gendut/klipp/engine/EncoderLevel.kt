package se.gendut.klipp.engine

import android.media.MediaCodec
import android.media.MediaFormat

/**
 * The level that must go with a profile on the older codec layer (OMX: Android 11 and earlier, some later phones): given a
 * profile without a level it refuses the whole format ("Error 0x80001001") – no ProRes and no RAW could be made into video
 * on the OnePlus 7 Pro. The newer layer (Codec2) picks a level itself and is left to it.
 */
internal object EncoderLevel {
    fun needed(codecName: String, hasProfile: Boolean, hasLevel: Boolean) = hasProfile && !hasLevel && codecName.startsWith("OMX.", ignoreCase = true)

    /** The highest level listed for [profile] in [listed] (profile to level); null: none listed. */
    fun highest(listed: List<Pair<Int, Int>>, profile: Int): Int? = listed.filter { it.first == profile }.maxOfOrNull { it.second }

    /** Puts the level into [format] when [codec] needs it; the same format back. */
    fun add(format: MediaFormat, codec: MediaCodec): MediaFormat {
        if (!needed(codec.name, format.containsKey(MediaFormat.KEY_PROFILE), format.containsKey(MediaFormat.KEY_LEVEL))) return format
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return format
        val listed = runCatching { codec.codecInfo.getCapabilitiesForType(mime).profileLevels.map { it.profile to it.level } }.getOrDefault(emptyList())
        highest(listed, format.getInteger(MediaFormat.KEY_PROFILE))?.let { format.setInteger(MediaFormat.KEY_LEVEL, it) }
        return format
    }
}
