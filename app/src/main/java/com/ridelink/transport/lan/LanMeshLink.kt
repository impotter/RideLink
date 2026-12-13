package com.ridelink.transport.lan

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.ridelink.transport.LinkKind
import com.ridelink.transport.LinkListener
import com.ridelink.transport.Packets
import com.ridelink.transport.PeerInfo
import com.ridelink.transport.RiderLink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Offline phone-to-phone link for nearby riders over Wi-Fi Direct or any shared local Wi-Fi
 * network (a rider's hotspot, a travel router). No internet needed.
 *
 * Discovery: HELLO beacons every second to the broadcast address of every up IPv4 interface
 * (wlan0, p2p-*, ap0 hotspot ...). Media: unicast UDP to each known peer, which is far more
 * reliable on Wi-Fi than multicast (multicast is sent at the lowest basic rate and unacked).
 */
class LanMeshLink(
    context: Context,
    private val me: UUID,
    private val groupHash: Int,
    @Volatile var myName: String,
    @Volatile var isMusicHost: () -> Boolean = { false },
) : RiderLink {
    override val kind = LinkKind.LAN
    private val _peers = MutableStateFlow<Map<String, PeerInfo>>(emptyMap())
    override val peers: StateFlow<Map<String, PeerInfo>> = _peers
    override var listener: LinkListener? = null

    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private var mcLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var socket: DatagramSocket? = null
    @Volatile private var running = false
    private val addrs = ConcurrentHashMap<String, InetSocketAddress>()
    private val lastSeen = ConcurrentHashMap<String, Long>()
    private val names = ConcurrentHashMap<String, Pair<String, Boolean>>()
    private val speakingUntil = ConcurrentHashMap<String, Long>()
    private val threads = mutableListOf<Thread>()

    override fun start() {
        if (running) return
        running = true
        // Receive broadcasts with the screen off, and keep Wi-Fi in low-latency mode while riding.
        mcLock = wifi.createMulticastLock("ridelink-lan").apply { setReferenceCounted(false); acquire() }
        @Suppress("DEPRECATION")
        val lockMode = if (android.os.Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wifi.createWifiLock(lockMode, "ridelink-lan").apply { setReferenceCounted(false); acquire() }
        socket = DatagramSocket(null).apply {
            reuseAddress = true; broadcast = true
            receiveBufferSize = 1 shl 20; sendBufferSize = 1 shl 20
            trafficClass = 0xB8 // DSCP EF: hint Wi-Fi WMM voice queue
            bind(InetSocketAddress(PORT))
        }
        threads += Thread({ receiveLoop() }, "lan-rx").apply { start() }
        threads += Thread({ beaconLoop() }, "lan-beacon").apply { start() }
    }

    override fun stop() {
        if (!running) return
        runCatching { broadcast(Packets.bye(groupHash, me)) }
        running = false
        socket?.close(); socket = null
        threads.forEach { it.join(500) }; threads.clear()
        mcLock?.release(); wifiLock?.release()
        addrs.clear(); lastSeen.clear(); _peers.value = emptyMap()
    }

    override fun broadcast(packet: ByteArray, lossy: Boolean) {
        val s = socket ?: return
        for (a in addrs.values) send(s, packet, a)
    }

    override fun sendTo(riderId: String, packet: ByteArray): Boolean {
        val s = socket ?: return false
        val a = addrs[riderId] ?: return false
        send(s, packet, a); return true
    }

    private fun send(s: DatagramSocket, p: ByteArray, a: InetSocketAddress) {
        try { s.send(DatagramPacket(p, p.size, a)) } catch (e: Exception) { Log.v(TAG, "send ${e.message}") }
    }

    private fun receiveLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buf = ByteArray(8192)
        val dp = DatagramPacket(buf, buf.size)
        while (running) {
            try {
                dp.length = buf.size
                socket?.receive(dp) ?: break
                val bb = ByteBuffer.wrap(buf, 0, dp.length)
                val h = Packets.readHeader(bb) ?: continue
                if (h.group != groupHash || h.sender == me) continue
                val id = h.sender.toString()
                val now = SystemClock.elapsedRealtime()
                addrs[id] = InetSocketAddress(dp.address, dp.port)
                val isNew = lastSeen.put(id, now) == null
                when (h.type) {
                    Packets.T_HELLO -> {
                        val n = ByteArray(bb.get().toInt() and 0xff); bb.get(n)
                        val host = bb.hasRemaining() && bb.get().toInt() and 1 == 1
                        names[id] = String(n) to host
                        if (isNew) publishPeers()
                    }
                    Packets.T_VOICE -> {
                        val (seq, speaking, pcm) = Packets.readVoicePcm(bb)
                        if (speaking) speakingUntil[id] = now + 300
                        listener?.onVoice(id, seq, speaking, pcm)
                    }
                    Packets.T_BYE -> { addrs.remove(id); lastSeen.remove(id); publishPeers() }
                    else -> listener?.onPacket(id, h.type, bb.slice(), LinkKind.LAN)
                }
            } catch (e: Exception) {
                if (running) Log.w(TAG, "rx: ${e.message}")
            }
        }
    }

    private fun beaconLoop() {
        while (running) {
            val s = socket ?: break
            val hello = Packets.hello(groupHash, me, myName, isMusicHost())
            for (b in broadcastAddresses()) send(s, hello, InetSocketAddress(b, PORT))
            for (a in addrs.values) send(s, hello, a) // unicast too: some p2p interfaces drop broadcast
            val now = SystemClock.elapsedRealtime()
            lastSeen.entries.removeIf { (id, t) -> (now - t > PEER_TIMEOUT_MS).also { if (it) addrs.remove(id) } }
            publishPeers()
            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
        }
    }

    private fun publishPeers() {
        val now = SystemClock.elapsedRealtime()
        _peers.value = lastSeen.mapValues { (id, t) ->
            val (n, host) = names[id] ?: ("Rider" to false)
            PeerInfo(id, n, LinkKind.LAN, t, host, (speakingUntil[id] ?: 0) > now)
        }
    }

    private fun broadcastAddresses(): List<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses }
            .filter { it.address is Inet4Address }
            .mapNotNull { it.broadcast }
            .distinct()
    }.getOrDefault(emptyList())

    companion object {
        const val PORT = 47800
        private const val PEER_TIMEOUT_MS = 4000L
        private const val TAG = "LanMesh"
    }
}
