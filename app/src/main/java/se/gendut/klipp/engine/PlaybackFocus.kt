package se.gendut.klipp.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager

/**
 * The phone's audio focus while the timeline plays: other apps' sound gives way, and [onLost] – a call, an alarm, another
 * app starting to play – stops the film. The app asks itself, not the player ([androidx.media3.transformer.CompositionPlayer]
 * can): a player held back until the call is over is neither playing nor paused, which the start and stall watches take for
 * a player that has stuck. A phone that says no (a call is on) still plays: the user asked for it.
 */
class PlaybackFocus(context: Context, private val onLost: () -> Unit) {
    private val manager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        // (a notification's short sound: the system turns the film down for it by itself)
        .setOnAudioFocusChangeListener { if (it == AudioManager.AUDIOFOCUS_LOSS || it == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) { leave(); onLost() } }
        .build()
    private var held = false

    fun take() { if (!held) held = runCatching { manager?.requestAudioFocus(request) }.getOrNull() == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }
    fun leave() { if (held) { held = false; runCatching { manager?.abandonAudioFocusRequest(request) } } }
}
