package se.gendut.klipp.engine

import java.security.MessageDigest

/**
 * Names for files and folders a cache keeps per source (waveforms, scrub frames, MotionCam develops). They were the
 * source address's String.hashCode (with its length), and two addresses can share those – "content://media/Aa/clip.mp4"
 * and "content://media/BB/clip.mp4" do: the second source was handed the first one's waveform, scrub frames or develop.
 * A SHA-256 of the address can't be shared in practice. Pure logic (testable).
 */
internal object CacheNames {
    /** 32 hex digits (128 bits) of the SHA-256 of [key]. */
    fun id(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
}
