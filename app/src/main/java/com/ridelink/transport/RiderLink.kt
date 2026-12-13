package com.ridelink.transport

import kotlinx.coroutines.flow.StateFlow

enum class LinkKind { LAN, SFU }

data class PeerInfo(
    val riderId: String,
    val name: String,
    val via: LinkKind,
    val lastSeenMs: Long,
    val isMusicHost: Boolean = false,
    val speaking: Boolean = false,
)

interface LinkListener {
    /** A voice frame from [riderId] (LAN only; the SFU plays voice through WebRTC itself). */
    fun onVoice(riderId: String, seq: Int, speaking: Boolean, pcm: ShortArray)
    /** Any other RIDE LINK packet (music, clock, control), already group-filtered. */
    fun onPacket(riderId: String, type: Byte, body: java.nio.ByteBuffer, via: LinkKind)
}

/** A smartphone-to-smartphone link. Bluetooth is never used here: it is only phone <-> helmet. */
interface RiderLink {
    val kind: LinkKind
    val peers: StateFlow<Map<String, PeerInfo>>
    var listener: LinkListener?
    fun start()
    fun stop()
    /** Broadcast a packet to all peers on this link. [lossy] = real-time data, no retransmit. */
    fun broadcast(packet: ByteArray, lossy: Boolean = true)
    /** Send to one rider if reachable on this link. */
    fun sendTo(riderId: String, packet: ByteArray): Boolean
}
