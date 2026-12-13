package com.ridelink.transport.sfu

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.ridelink.audio.bluetooth.AudioRouteMode
import com.ridelink.audio.engine.WebRtcMicTap
import com.ridelink.transport.LinkKind
import com.ridelink.transport.LinkListener
import com.ridelink.transport.Packets
import com.ridelink.transport.PeerInfo
import com.ridelink.transport.RiderLink
import io.livekit.android.AudioOptions
import io.livekit.android.AudioType
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.RoomOptions
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.Room
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.track.DataPublishReliability
import io.livekit.android.room.track.RemoteAudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.UUID

/**
 * Internet link for distant riders: WebRTC to a LiveKit SFU (one upstream per rider, the SFU
 * fans out to the group).
 *
 * Bluetooth stays under RIDE LINK's control: LiveKit gets a [NoAudioHandler] so it never touches
 * AudioManager mode or the communication device; WebRTC simply records VOICE_COMMUNICATION and
 * plays on the same usage as our mixer, both following [com.ridelink.audio.bluetooth.HelmetAudioRouter].
 *
 * Voice: WebRTC audio track (Opus, AEC, jitter buffer, FEC).
 * Music / clock / control: RIDE LINK packets on the data channel (lossy for media).
 */
class SfuLink(
    private val context: Context,
    private val me: UUID,
    private val groupCode: String,
    private val groupHash: Int,
    private val myName: String,
    private val serverUrl: String,
    private val tokenUrl: String,
    private val mode: AudioRouteMode,
    private val micTap: WebRtcMicTap,
    private val scope: CoroutineScope,
) : RiderLink {
    enum class Phase { IDLE, CONNECTING, CONNECTED, OFFLINE, FAILED }
    data class State(val phase: Phase, val detail: String = "")

    override val kind = LinkKind.SFU
    private val _peers = MutableStateFlow<Map<String, PeerInfo>>(emptyMap())
    override val peers: StateFlow<Map<String, PeerInfo>> = _peers
    override var listener: LinkListener? = null
    private val _state = MutableStateFlow(State(Phase.IDLE))
    val state: StateFlow<State> = _state

    /** Remote voice activity (WebRTC plays it itself), used to duck music. */
    var onRemoteSpeaking: ((Boolean) -> Unit)? = null

    /** Riders also reachable on the LAN: their SFU audio is muted to avoid hearing them twice. */
    @Volatile var lanRiders: Set<String> = emptySet()
        set(v) { field = v; applyDuplicateMutes() }

    @Volatile private var room: Room? = null
    @Volatile private var micWanted = false
    private var job: Job? = null
    private val outbox = Channel<Pair<ByteArray, DataPublishReliability>>(capacity = 64)

    override fun start() {
        if (job != null) return
        job = scope.launch(Dispatchers.IO) {
            launch { sendLoop() }
            var backoff = 2_000L
            while (isActive) {
                _state.value = State(Phase.CONNECTING)
                try {
                    val token = fetchToken()
                    val r = createRoom()
                    room = r
                    val events = launch { r.events.events.collect { onEvent(r, it) } }
                    r.connect(serverUrl, token)
                    _state.value = State(Phase.CONNECTED)
                    backoff = 2_000L
                    r.localParticipant.setMicrophoneEnabled(micWanted)
                    publishPeers(r)
                    // Stay here until the room ends (LiveKit handles transient reconnects itself).
                    while (isActive && r.state != Room.State.DISCONNECTED) delay(1000)
                    events.cancel()
                    _state.value = State(Phase.OFFLINE, "disconnected")
                } catch (t: Throwable) {
                    if (!isActive) break
                    Log.w(TAG, "SFU connect failed: ${t.message}")
                    _state.value = State(Phase.OFFLINE, t.message ?: "no internet")
                } finally {
                    room?.let { runCatching { it.disconnect(); it.release() } }
                    room = null
                    _peers.value = emptyMap()
                }
                delay(backoff); backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    override fun stop() {
        job?.cancel(); job = null
        room?.let { runCatching { it.disconnect(); it.release() } }
        room = null
        _peers.value = emptyMap()
        _state.value = State(Phase.IDLE)
    }

    /** INTERCOM: open mic for the ride (Opus DTX keeps silence cheap). HIFI_PTT: only while talking. */
    fun setMicEnabled(on: Boolean) {
        micWanted = on
        val r = room ?: return
        scope.launch { runCatching { r.localParticipant.setMicrophoneEnabled(on) } }
    }

    override fun broadcast(packet: ByteArray, lossy: Boolean) {
        if (room == null) return
        outbox.trySend(packet to if (lossy) DataPublishReliability.LOSSY else DataPublishReliability.RELIABLE)
    }

    override fun sendTo(riderId: String, packet: ByteArray): Boolean {
        val r = room ?: return false
        if (r.remoteParticipants.keys.none { it.value == riderId }) return false
        scope.launch {
            r.localParticipant.publishData(packet, DataPublishReliability.RELIABLE, TOPIC, listOf(Participant.Identity(riderId)))
        }
        return true
    }

    private suspend fun sendLoop() {
        for ((p, rel) in outbox) {
            room?.localParticipant?.publishData(p, rel, TOPIC)
        }
    }

    private fun createRoom(): Room {
        val attrs = AudioAttributes.Builder().apply {
            if (mode == AudioRouteMode.INTERCOM) {
                setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION); setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            } else {
                setUsage(AudioAttributes.USAGE_MEDIA); setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            }
        }.build()
        val audio = AudioOptions(
            audioOutputType = if (mode == AudioRouteMode.INTERCOM) AudioType.CallAudioType() else AudioType.MediaAudioType(),
            audioHandler = NoAudioHandler(), // RIDE LINK owns Bluetooth routing
            javaAudioDeviceModuleCustomizer = { b ->
                b.setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                b.setAudioAttributes(attrs)
                // Single mic capture: WebRTC records the helmet mic, we tap it for the LAN link.
                b.setSamplesReadyCallback { s -> micTap.onSamples(s.data, s.sampleRate, s.channelCount) }
            },
        )
        return LiveKit.create(context.applicationContext, RoomOptions(), LiveKitOverrides(audioOptions = audio))
    }

    private fun onEvent(r: Room, e: RoomEvent) {
        when (e) {
            is RoomEvent.ParticipantConnected, is RoomEvent.ParticipantDisconnected -> publishPeers(r)
            is RoomEvent.TrackSubscribed -> applyDuplicateMutes()
            is RoomEvent.ActiveSpeakersChanged -> {
                val lan = lanRiders
                val remote = e.speakers.any { it != r.localParticipant && it.identity?.value !in lan }
                onRemoteSpeaking?.invoke(remote)
                publishPeers(r)
            }
            is RoomEvent.DataReceived -> {
                val bb = ByteBuffer.wrap(e.data)
                val h = Packets.readHeader(bb) ?: return
                if (h.group != groupHash || h.sender == me) return
                listener?.onPacket(h.sender.toString(), h.type, bb.slice(), LinkKind.SFU)
            }
            else -> Unit
        }
    }

    private fun publishPeers(r: Room) {
        val now = SystemClock.elapsedRealtime()
        _peers.value = r.remoteParticipants.values.associate { p ->
            val id = p.identity?.value ?: "?"
            id to PeerInfo(id, p.name ?: id, LinkKind.SFU, now, speaking = p.isSpeaking)
        }
    }

    private fun applyDuplicateMutes() {
        val r = room ?: return
        val lan = lanRiders
        for (p in r.remoteParticipants.values) {
            val mute = p.identity?.value in lan
            for ((_, track) in p.audioTrackPublications) (track as? RemoteAudioTrack)?.setVolume(if (mute) 0.0 else 1.0)
        }
    }

    private suspend fun fetchToken(): String = withContext(Dispatchers.IO) {
        val enc = { s: String -> URLEncoder.encode(s, "UTF-8") }
        val sep = if ('?' in tokenUrl) '&' else '?'
        val url = URL("$tokenUrl${sep}room=${enc(groupCode.uppercase())}&identity=${enc(me.toString())}&name=${enc(myName)}")
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 5000; c.readTimeout = 5000
        try {
            if (c.responseCode != 200) error("token server HTTP ${c.responseCode}")
            JSONObject(c.inputStream.bufferedReader().readText()).getString("token")
        } finally { c.disconnect() }
    }

    companion object {
        private const val TAG = "SfuLink"
        private const val TOPIC = "ridelink"
    }
}
