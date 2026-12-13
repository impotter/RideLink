package com.ridelink.audio.bluetooth

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Owns the phone <-> helmet audio route through Android's AudioManager.
 *
 * - Never pairs, connects or talks to the intercom directly: the rider pairs the helmet in
 *   Android Bluetooth settings and RIDE LINK only selects it as the audio route.
 * - Android 12+ (API 31): uses setCommunicationDevice(), which drives HFP SCO or LE Audio.
 * - Android 10/11: falls back to startBluetoothSco() + ACTION_SCO_AUDIO_STATE_UPDATED.
 * - Detects capabilities per device from AudioDeviceInfo; never assumes every intercom
 *   offers the same profiles.
 * - Re-establishes the route with backoff when the helmet drops (power-off, out of range,
 *   intercom-to-intercom call stealing SCO, phone call) while a ride is active.
 *
 * All AudioManager calls run on the main thread.
 */
class HelmetAudioRouter(
    private val context: Context,
    val profiles: BluetoothProfileMonitor,
) {
    private val am = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow<RouteState>(RouteState.Released)
    val state: StateFlow<RouteState> = _state

    private val _helmets = MutableStateFlow<List<HelmetCapabilities>>(emptyList())
    val helmets: StateFlow<List<HelmetCapabilities>> = _helmets

    /** Bluetooth address of the helmet chosen in the compatibility test / settings. */
    @Volatile var preferredAddress: String? = null

    private var started = false
    private var voiceWanted = false
    private var mediaWanted = false
    private var attempt = 0
    private var requestStartMs = 0L
    private var lastHelmet: HelmetCapabilities? = null
    private var pending: Runnable? = null

    // ---- lifecycle -------------------------------------------------------------------------

    fun start() = onMain {
        if (started) return@onMain
        started = true
        profiles.start()
        profiles.onProfileChanged = { onMain { rescan(); if (voiceWanted && _state.value !is RouteState.VoiceActive) retrySoon(700) else reevaluate() } }
        am.registerAudioDeviceCallback(deviceCallback, main)
        if (Build.VERSION.SDK_INT >= 31) {
            am.addOnCommunicationDeviceChangedListener(ContextCompat.getMainExecutor(context), commListener)
        } else {
            ContextCompat.registerReceiver(context, scoReceiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED), ContextCompat.RECEIVER_EXPORTED)
        }
        rescan()
    }

    fun stop() = onMain {
        if (!started) return@onMain
        voiceWanted = false; mediaWanted = false
        cancelPending(); closeComm()
        am.unregisterAudioDeviceCallback(deviceCallback)
        if (Build.VERSION.SDK_INT >= 31) am.removeOnCommunicationDeviceChangedListener(commListener)
        else runCatching { context.unregisterReceiver(scoReceiver) }
        profiles.onProfileChanged = null
        profiles.stop()
        started = false
        _state.value = RouteState.Released
    }

    // ---- public route requests ------------------------------------------------------------

    /** Open helmet mic + helmet speaker (HFP/HSP SCO, or LE Audio when the helmet has it). */
    fun requestVoiceRoute() = onMain {
        voiceWanted = true; attempt = 0; requestStartMs = SystemClock.elapsedRealtime()
        applyVoice()
    }

    /** Close the SCO link (A2DP media resumes on the helmet). */
    fun releaseVoiceRoute() = onMain {
        voiceWanted = false; cancelPending(); closeComm(); reevaluate()
    }

    /** Media (A2DP/LE) output in use, e.g. HIFI_PTT idle. Only tracked, Android routes media itself. */
    fun requestMediaRoute() = onMain { mediaWanted = true; reevaluate() }

    fun releaseAll() = onMain { mediaWanted = false; voiceWanted = false; cancelPending(); closeComm(); reevaluate() }

    fun selectedHelmet(): HelmetCapabilities? {
        val list = _helmets.value
        return list.firstOrNull { it.address == preferredAddress }
            ?: list.firstOrNull { it.canTalk }
            ?: list.firstOrNull()
    }

    /** Bluetooth mic of the active helmet, for AudioRecord.setPreferredDevice(). */
    fun helmetInputDevice(): AudioDeviceInfo? {
        val h = (state.value as? RouteState.VoiceActive)?.helmet ?: selectedHelmet() ?: return null
        val ins = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return ins.firstOrNull { (it.isBtSco() || it.isLeAudio()) && it.address == h.address }
            ?: ins.firstOrNull { it.isBtSco() || it.isLeAudio() }
    }

    fun helmetVoiceOutputDevice(): AudioDeviceInfo? =
        (state.value as? RouteState.VoiceActive)?.output

    /** A2DP (or LE Audio) output of the helmet, for USAGE_MEDIA AudioTracks. */
    fun helmetMediaOutputDevice(): AudioDeviceInfo? {
        val h = selectedHelmet() ?: return null
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outs.firstOrNull { (it.isBtA2dp() || it.isLeAudio()) && it.address == h.address }
            ?: outs.firstOrNull { it.isBtA2dp() || it.isLeAudio() }
    }

    // ---- capability detection -------------------------------------------------------------

    /** Rebuilds the helmet list from what Android currently exposes. */
    fun rescan(): List<HelmetCapabilities> {
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val ins = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val comm = if (Build.VERSION.SDK_INT >= 31) am.availableCommunicationDevices else emptyList()
        val bt = (outs.asList() + ins.asList()).filter { it.isBluetooth() }
        val byAddr = bt.groupBy { it.address.ifEmpty { it.productName.toString() } }
        val result = ArrayList<HelmetCapabilities>()
        for ((addr, devs) in byAddr) {
            fun has(pred: (AudioDeviceInfo) -> Boolean) = devs.any(pred)
            result += HelmetCapabilities(
                name = devs.first().productName?.toString()?.ifBlank { null }
                    ?: profiles.devices.value[addr]?.name ?: addr,
                address = addr,
                scoOutput = has { it.isSink && it.isBtSco() },
                scoInput = has { it.isSource && it.isBtSco() },
                a2dpOutput = has { it.isSink && it.isBtA2dp() },
                leAudioOutput = has { it.isSink && it.isLeAudio() },
                leAudioInput = has { it.isSource && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET },
                hfpConnected = profiles.hfpConnected(addr),
                a2dpConnected = profiles.a2dpConnected(addr),
                scoSampleRates = devs.filter { it.isBtSco() }.flatMap { it.sampleRates.asList() }.distinct().sorted(),
                availableForCommunication = comm.any { it.address == addr },
            )
        }
        // Helmets whose HFP profile is connected but which have no audio device yet.
        for (p in profiles.devices.value.values) {
            if (result.none { it.address == p.address }) {
                result += HelmetCapabilities(p.name, p.address, false, false, false, false, false,
                    p.hfp, p.a2dp, emptyList(), false)
            }
        }
        result.sortByDescending { (if (it.address == preferredAddress) 4 else 0) + (if (it.canTalk) 2 else 0) + (if (it.canPlayHifi) 1 else 0) }
        _helmets.value = result
        return result
    }

    // ---- internals --------------------------------------------------------------------------

    private fun applyVoice() {
        cancelPending()
        if (!voiceWanted) return
        rescan()
        val helmet = selectedHelmet()?.takeIf { it.canTalk || it.hfpConnected == true }
        if (helmet == null) {
            _state.value = lastHelmet?.let { RouteState.Lost(it, attempt) } ?: RouteState.NoHelmet
            retryLater(); return
        }
        _state.value = RouteState.Connecting(helmet, attempt)
        if (am.mode != AudioManager.MODE_IN_COMMUNICATION) am.mode = AudioManager.MODE_IN_COMMUNICATION

        if (Build.VERSION.SDK_INT >= 31) {
            val dev = am.availableCommunicationDevices
                .filter { (it.isBtSco() || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET) }
                .sortedByDescending { (if (it.address == helmet.address) 2 else 0) + (if (it.isLeAudio()) 1 else 0) }
                .firstOrNull()
            if (dev == null || !am.setCommunicationDevice(dev)) {
                Log.w(TAG, "setCommunicationDevice failed (dev=$dev), attempt $attempt")
                retryLater(); return
            }
            if (!checkVoiceActive()) retryLater(SCO_CONNECT_TIMEOUT_MS) // confirmed via listener
        } else {
            @Suppress("DEPRECATION")
            if (!am.isBluetoothScoAvailableOffCall) { Log.w(TAG, "SCO not available off-call"); retryLater(); return }
            @Suppress("DEPRECATION") am.startBluetoothSco()
            @Suppress("DEPRECATION") am.isBluetoothScoOn = true
            retryLater(SCO_CONNECT_TIMEOUT_MS) // cancelled by SCO_AUDIO_STATE_CONNECTED
        }
    }

    private fun checkVoiceActive(): Boolean {
        if (!voiceWanted) return false
        val out: AudioDeviceInfo? = if (Build.VERSION.SDK_INT >= 31) am.communicationDevice
        else am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.isBtSco() }
            .takeIf { @Suppress("DEPRECATION") am.isBluetoothScoOn }
        if (out == null || !(out.isBtSco() || out.isLeAudio())) return false
        rescan()
        val helmet = _helmets.value.firstOrNull { it.address == out.address } ?: selectedHelmet() ?: return false
        cancelPending()
        lastHelmet = helmet
        val input = helmetInputDevice()
        _state.value = RouteState.VoiceActive(helmet, input, out, SystemClock.elapsedRealtime() - requestStartMs)
        attempt = 0
        return true
    }

    private fun reevaluate() {
        if (voiceWanted) return
        if (!mediaWanted) { _state.value = RouteState.Released; return }
        val h = selectedHelmet()
        val out = helmetMediaOutputDevice()
        _state.value = if (h != null && out != null) { lastHelmet = h; RouteState.MediaOnly(h, out) }
        else lastHelmet?.let { RouteState.Lost(it, 0) } ?: RouteState.NoHelmet
    }

    private fun closeComm() {
        if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
        else {
            @Suppress("DEPRECATION") am.isBluetoothScoOn = false
            @Suppress("DEPRECATION") am.stopBluetoothSco()
        }
        if (am.mode == AudioManager.MODE_IN_COMMUNICATION) am.mode = AudioManager.MODE_NORMAL
    }

    private fun retryLater(delayMs: Long = BACKOFF_MS.getOrElse(attempt) { BACKOFF_MS.last() }) {
        cancelPending()
        val r = Runnable { attempt++; if (voiceWanted) applyVoice() }
        pending = r
        main.postDelayed(r, delayMs)
    }

    private fun retrySoon(delayMs: Long) { attempt = 0; retryLater(delayMs) }

    private fun cancelPending() { pending?.let { main.removeCallbacks(it) }; pending = null }

    private fun markLost() {
        val st = _state.value
        val h = (st as? RouteState.VoiceActive)?.helmet ?: lastHelmet
        _state.value = RouteState.Lost(h, attempt)
        requestStartMs = SystemClock.elapsedRealtime()
        retryLater()
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            rescan()
            if (added.none { it.isBluetooth() }) return
            // A helmet (re)connected. HFP needs a moment after ACL before SCO can open.
            if (voiceWanted && _state.value !is RouteState.VoiceActive) retrySoon(RECONNECT_SETTLE_MS)
            else reevaluate()
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            rescan()
            val st = _state.value
            if (st is RouteState.VoiceActive && removed.any { it.id == st.output.id || it.address == st.helmet.address }) markLost()
            else if (!voiceWanted) reevaluate()
        }
    }

    private val commListener = AudioManager.OnCommunicationDeviceChangedListener { dev ->
        if (!voiceWanted) return@OnCommunicationDeviceChangedListener
        if (dev != null && (dev.isBtSco() || dev.isLeAudio())) checkVoiceActive()
        else if (_state.value is RouteState.VoiceActive) markLost()
    }

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> checkVoiceActive()
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED ->
                    if (voiceWanted && _state.value is RouteState.VoiceActive) markLost()
            }
        }
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    companion object {
        private const val TAG = "HelmetRouter"
        private val BACKOFF_MS = longArrayOf(300, 600, 1200, 2500, 5000)
        private const val SCO_CONNECT_TIMEOUT_MS = 4000L
        private const val RECONNECT_SETTLE_MS = 800L
    }
}
