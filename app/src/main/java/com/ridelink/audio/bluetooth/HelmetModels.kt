package com.ridelink.audio.bluetooth

import android.media.AudioDeviceInfo

/**
 * How the phone <-> helmet Bluetooth link is used during a ride.
 *
 * Bluetooth Classic cannot run A2DP (stereo music) and HFP/HSP SCO (mic) at the same time on
 * almost any intercom, so RIDE LINK offers two strategies and picks a default per helmet from
 * the compatibility test.
 */
enum class AudioRouteMode {
    /**
     * SCO (HFP/HSP "call" audio) held open for the whole ride. Helmet mic is always live
     * (voice-activated), incoming voice is instant. Music is mixed into the same narrowband
     * voice channel (16 kHz mono with mSBC, 8 kHz with CVSD).
     */
    INTERCOM,

    /**
     * A2DP stays active, so incoming voice and music play in wideband stereo. The SCO link
     * (and so the helmet mic) is opened only while the rider transmits (push-to-talk via the
     * app or a helmet media button). Costs ~0.5-2 s switch time per transmission.
     */
    HIFI_PTT,
}

/** Which kind of voice link a helmet offers to Android. */
enum class HelmetVoiceLink { SCO, LE_AUDIO, NONE }

/**
 * Capabilities of one Bluetooth helmet, built from what Android actually exposes
 * (AudioDeviceInfo entries + Bluetooth profile state). Never assumed from the brand.
 */
data class HelmetCapabilities(
    val name: String,
    val address: String,
    val scoOutput: Boolean,
    val scoInput: Boolean,
    val a2dpOutput: Boolean,
    val leAudioOutput: Boolean,
    val leAudioInput: Boolean,
    /** null = profile state unknown (BLUETOOTH_CONNECT not granted or proxy not ready). */
    val hfpConnected: Boolean?,
    val a2dpConnected: Boolean?,
    val scoSampleRates: List<Int>,
    val availableForCommunication: Boolean,
) {
    val voiceLink: HelmetVoiceLink
        get() = when {
            leAudioInput && leAudioOutput -> HelmetVoiceLink.LE_AUDIO
            scoInput || scoOutput || hfpConnected == true -> HelmetVoiceLink.SCO
            else -> HelmetVoiceLink.NONE
        }
    val canTalk: Boolean get() = voiceLink != HelmetVoiceLink.NONE
    val canPlayHifi: Boolean get() = a2dpOutput || leAudioOutput

    /** LE Audio headsets can carry mic + stereo at once, so INTERCOM loses nothing. */
    val suggestedMode: AudioRouteMode
        get() = if (voiceLink == HelmetVoiceLink.LE_AUDIO || !canPlayHifi) AudioRouteMode.INTERCOM
        else AudioRouteMode.INTERCOM // HIFI_PTT is opt-in; the compat test can recommend it.
}

sealed interface RouteState {
    data object Released : RouteState
    data object NoHelmet : RouteState
    data class Connecting(val helmet: HelmetCapabilities?, val attempt: Int) : RouteState
    /** Voice (comm) route is up: helmet mic + helmet speaker via SCO / LE Audio. */
    data class VoiceActive(
        val helmet: HelmetCapabilities,
        val input: AudioDeviceInfo?,
        val output: AudioDeviceInfo,
        val connectMs: Long,
    ) : RouteState
    /** Only the media (A2DP) path is in use (HIFI_PTT idle, or helmet without HFP). */
    data class MediaOnly(val helmet: HelmetCapabilities, val output: AudioDeviceInfo) : RouteState
    /** Helmet dropped; we keep retrying while the ride is on. */
    data class Lost(val lastHelmet: HelmetCapabilities?, val attempt: Int) : RouteState
}

internal fun AudioDeviceInfo.isBtSco() = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
internal fun AudioDeviceInfo.isBtA2dp() = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
internal fun AudioDeviceInfo.isLeAudio() =
    type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER
internal fun AudioDeviceInfo.isBluetooth() = isBtSco() || isBtA2dp() || isLeAudio()
internal fun AudioDeviceInfo.isWiredHeadset() =
    type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_USB_HEADSET

fun deviceTypeLabel(type: Int): String = when (type) {
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO (HFP/HSP)"
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
    AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth LE Audio headset"
    AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE Audio speaker"
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone microphone"
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
    AudioDeviceInfo.TYPE_USB_HEADSET -> "USB headset"
    else -> "Other ($type)"
}
