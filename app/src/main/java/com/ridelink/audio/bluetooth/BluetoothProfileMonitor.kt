package com.ridelink.audio.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class BtProfileInfo(val address: String, val name: String, val hfp: Boolean, val a2dp: Boolean)

/**
 * Watches the HFP (BluetoothHeadset) and A2DP profile connections that the rider made in
 * Android Bluetooth settings. RIDE LINK never pairs or connects the helmet itself; it only
 * observes so it can tell "helmet off/out of range" apart from "helmet on but no SCO yet".
 */
class BluetoothProfileMonitor(private val context: Context) {
    private val adapter: BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter
    private var headset: BluetoothHeadset? = null
    private var a2dp: BluetoothA2dp? = null

    private val _devices = MutableStateFlow<Map<String, BtProfileInfo>>(emptyMap())
    val devices: StateFlow<Map<String, BtProfileInfo>> = _devices
    private val _bluetoothOn = MutableStateFlow(adapter?.isEnabled == true)
    val bluetoothOn: StateFlow<Boolean> = _bluetoothOn

    var onProfileChanged: (() -> Unit)? = null

    private val listener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            when (profile) {
                BluetoothProfile.HEADSET -> headset = proxy as BluetoothHeadset
                BluetoothProfile.A2DP -> a2dp = proxy as BluetoothA2dp
            }
            refresh()
        }
        override fun onServiceDisconnected(profile: Int) {
            when (profile) {
                BluetoothProfile.HEADSET -> headset = null
                BluetoothProfile.A2DP -> a2dp = null
            }
            refresh()
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                _bluetoothOn.value = adapter?.isEnabled == true
            }
            refresh()
            onProfileChanged?.invoke()
        }
    }

    fun hasPermission() = ContextCompat.checkSelfPermission(
        context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun start() {
        if (adapter == null || !hasPermission()) return
        adapter.getProfileProxy(context, listener, BluetoothProfile.HEADSET)
        adapter.getProfileProxy(context, listener, BluetoothProfile.A2DP)
        val f = IntentFilter().apply {
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        ContextCompat.registerReceiver(context, receiver, f, ContextCompat.RECEIVER_EXPORTED)
    }

    fun stop() {
        runCatching { context.unregisterReceiver(receiver) }
        headset?.let { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        a2dp?.let { adapter?.closeProfileProxy(BluetoothProfile.A2DP, it) }
        headset = null; a2dp = null
    }

    @SuppressLint("MissingPermission")
    fun refresh() {
        if (!hasPermission()) return
        val map = HashMap<String, BtProfileInfo>()
        headset?.connectedDevices?.forEach { d ->
            map[d.address] = BtProfileInfo(d.address, d.name ?: d.address, hfp = true, a2dp = false)
        }
        a2dp?.connectedDevices?.forEach { d ->
            val prev = map[d.address]
            map[d.address] = (prev ?: BtProfileInfo(d.address, d.name ?: d.address, false, false)).copy(a2dp = true)
        }
        _devices.value = map
    }

    /** true/false when known, null when the profile proxy is not available. */
    fun hfpConnected(address: String): Boolean? = if (headset == null) null else _devices.value[address]?.hfp == true
    fun a2dpConnected(address: String): Boolean? = if (a2dp == null) null else _devices.value[address]?.a2dp == true
}
