package com.ridelink.audio.bluetooth

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class FocusState { NONE, GAINED, LOST_TRANSIENT, LOST }

/**
 * Audio focus for the ride session. A phone call or navigation prompt takes focus
 * transiently: we mute output and pause transmit, then resume on regain.
 *
 * When the host shares music captured from another app (Spotify etc.), the host must not take
 * exclusive focus or that app would pause, so [request] can run in "share" mode, which asks
 * for nothing and only tracks calls through [FocusState.NONE].
 */
class AudioFocusController(context: Context) {
    private val am = context.getSystemService(AudioManager::class.java)
    private val _state = MutableStateFlow(FocusState.NONE)
    val state: StateFlow<FocusState> = _state
    private var request: AudioFocusRequest? = null

    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        _state.value = when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> FocusState.GAINED
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> FocusState.LOST_TRANSIENT
            AudioManager.AUDIOFOCUS_LOSS -> FocusState.LOST
            else -> _state.value
        }
    }

    fun request(mode: AudioRouteMode, allowOtherAppsToPlay: Boolean) {
        abandon()
        if (allowOtherAppsToPlay) { _state.value = FocusState.GAINED; return }
        val attrs = AudioAttributes.Builder().apply {
            if (mode == AudioRouteMode.INTERCOM) {
                setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            } else {
                setUsage(AudioAttributes.USAGE_MEDIA)
                setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            }
        }.build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(listener, Handler(Looper.getMainLooper()))
            .build()
        request = req
        _state.value = when (am.requestAudioFocus(req)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> FocusState.GAINED
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> FocusState.LOST_TRANSIENT
            else -> FocusState.LOST
        }
    }

    fun abandon() {
        request?.let { am.abandonAudioFocusRequest(it) }
        request = null
        _state.value = FocusState.NONE
    }
}
