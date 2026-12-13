package com.ridelink.transport.lan

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Forms the Wi-Fi Direct group that carries the local link when there is no shared Wi-Fi.
 *
 * Leader: creates an autonomous group and advertises a DNS-SD service "_ridelink._udp" whose
 *         TXT record carries the group-code hash.
 * Member: discovers that service, matches the group code and connects as client.
 *
 * Once the group is formed every phone has an IP on the p2p interface and [LanMeshLink] (bound
 * to all interfaces) discovers peers on it automatically. Riders can instead all join the same
 * Wi-Fi/hotspot, in which case this controller is not needed at all.
 */
class WifiDirectController(private val context: Context, private val groupHash: Int) {
    enum class Phase { IDLE, UNSUPPORTED, CREATING, ADVERTISING, SEARCHING, CONNECTING, CONNECTED, FAILED }
    data class State(val phase: Phase, val isGroupOwner: Boolean = false, val ownerAddress: String? = null, val detail: String = "")

    private val mgr = context.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(State(if (mgr == null) Phase.UNSUPPORTED else Phase.IDLE))
    val state: StateFlow<State> = _state
    private var registered = false
    private var leader = false

    private val receiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                mgr?.requestConnectionInfo(channel) { info: WifiP2pInfo? ->
                    if (info?.groupFormed == true) {
                        _state.value = State(Phase.CONNECTED, info.isGroupOwner, info.groupOwnerAddress?.hostAddress)
                    } else if (_state.value.phase == Phase.CONNECTED) {
                        _state.value = State(Phase.FAILED, detail = "Wi-Fi Direct group lost")
                        main.postDelayed({ if (leader) startAsLeader() else startAsMember() }, 2000)
                    }
                }
            }
        }
    }

    private fun ensureInit(): Boolean {
        val m = mgr ?: return false
        if (channel == null) channel = m.initialize(context, Looper.getMainLooper(), null)
        if (!registered) {
            ContextCompat.registerReceiver(context, receiver,
                IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = true
        }
        return true
    }

    @SuppressLint("MissingPermission") // NEARBY_WIFI_DEVICES / FINE_LOCATION requested by the UI
    fun startAsLeader() {
        if (!ensureInit()) return
        leader = true
        val m = mgr!!; val ch = channel!!
        _state.value = State(Phase.CREATING)
        m.removeGroup(ch, null)
        main.postDelayed({
            m.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    val svc = WifiP2pDnsSdServiceInfo.newInstance("RideLink", SERVICE_TYPE, mapOf("g" to groupHash.toString()))
                    m.clearLocalServices(ch, null)
                    m.addLocalService(ch, svc, null)
                    _state.value = State(Phase.ADVERTISING, isGroupOwner = true)
                }
                override fun onFailure(reason: Int) { _state.value = State(Phase.FAILED, detail = "createGroup failed ($reason)") }
            })
        }, 300)
    }

    @SuppressLint("MissingPermission")
    fun startAsMember() {
        if (!ensureInit()) return
        leader = false
        val m = mgr!!; val ch = channel!!
        _state.value = State(Phase.SEARCHING)
        m.setDnsSdResponseListeners(ch, { _, _, _ -> }, { _, txt, device ->
            if (txt["g"] == groupHash.toString() && _state.value.phase == Phase.SEARCHING) {
                _state.value = State(Phase.CONNECTING, detail = device.deviceName)
                val cfg = WifiP2pConfig().apply {
                    deviceAddress = device.deviceAddress
                    groupOwnerIntent = 0 // always join the leader's group
                    @Suppress("DEPRECATION") wps.setup = WpsInfo.PBC
                }
                m.connect(ch, cfg, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {}
                    override fun onFailure(reason: Int) {
                        _state.value = State(Phase.SEARCHING, detail = "connect failed ($reason), retrying")
                    }
                })
            }
        })
        m.clearServiceRequests(ch, null)
        m.addServiceRequest(ch, WifiP2pDnsSdServiceRequest.newInstance(SERVICE_TYPE), null)
        discoverLoop()
    }

    @SuppressLint("MissingPermission")
    private fun discoverLoop() {
        if (_state.value.phase != Phase.SEARCHING) return
        mgr?.discoverServices(channel, null)
        main.postDelayed({ discoverLoop() }, 10_000) // discovery times out after ~2 min; refresh
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        channel?.let { ch ->
            mgr?.clearLocalServices(ch, null)
            mgr?.clearServiceRequests(ch, null)
            mgr?.removeGroup(ch, null)
        }
        if (registered) { runCatching { context.unregisterReceiver(receiver) }; registered = false }
        _state.value = State(Phase.IDLE)
    }

    companion object {
        private const val SERVICE_TYPE = "_ridelink._udp"
    }
}
