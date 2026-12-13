package com.ridelink.core

import android.content.Context
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.SystemClock
import com.ridelink.audio.bluetooth.AudioFocusController
import com.ridelink.audio.bluetooth.AudioRouteMode
import com.ridelink.audio.bluetooth.BluetoothProfileMonitor
import com.ridelink.audio.bluetooth.FocusState
import com.ridelink.audio.bluetooth.HelmetAudioRouter
import com.ridelink.audio.bluetooth.RouteState
import com.ridelink.audio.engine.HelmetMicCapture
import com.ridelink.audio.engine.MicFrameListener
import com.ridelink.audio.engine.MixerEngine
import com.ridelink.audio.engine.VoiceFrame
import com.ridelink.audio.engine.WebRtcMicTap
import com.ridelink.music.ClockSync
import com.ridelink.music.FileMusicSource
import com.ridelink.music.MusicHost
import com.ridelink.music.MusicReceiver
import com.ridelink.music.PlaybackCaptureSource
import com.ridelink.transport.LinkKind
import com.ridelink.transport.LinkListener
import com.ridelink.transport.Packets
import com.ridelink.transport.PeerInfo
import com.ridelink.transport.lan.LanMeshLink
import com.ridelink.transport.lan.WifiDirectController
import com.ridelink.transport.sfu.SfuLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer

data class MusicUiState(val hosting: Boolean = false, val playing: Boolean = false, val paused: Boolean = false,
                        val title: String = "", val hostName: String? = null, val syncRttMs: Long = 0)

/**
 * One ride: Bluetooth helmet route + audio engine + phone-to-phone links + shared music.
 *
 *   helmet mic --BT SCO--> phone --(Wi-Fi Direct/LAN UDP | WebRTC SFU)--> other phones --BT--> their helmets
 */
class RideSession(private val app: Context) {
    val prefs = Prefs(app)
    val me = prefs.riderId
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val profiles = BluetoothProfileMonitor(app)
    val router = HelmetAudioRouter(app, profiles)
    val focus = AudioFocusController(app)
    val mixer = MixerEngine(router)
    val clock = ClockSync()
    val musicRx = MusicReceiver(clock)
    private val helmetMic = HelmetMicCapture(router)
    private val micTap = WebRtcMicTap()

    @Volatile var config: RideConfig = prefs.loadConfig(); private set
    @Volatile private var lan: LanMeshLink? = null
    @Volatile private var sfu: SfuLink? = null
    @Volatile private var wifiDirect: WifiDirectController? = null
    @Volatile private var musicHost: MusicHost? = null
    private var jobs = mutableListOf<Job>()
    private var groupHash = 0
    private var voiceSeq = 0
    private val preRoll = ArrayDeque<ShortArray>()
    private var wasSending = false
    private var pttReleaseJob: Job? = null

    private val _active = MutableStateFlow(false); val active: StateFlow<Boolean> = _active
    private val _peers = MutableStateFlow<List<PeerInfo>>(emptyList()); val peers: StateFlow<List<PeerInfo>> = _peers
    private val _transmitting = MutableStateFlow(false); val transmitting: StateFlow<Boolean> = _transmitting
    private val _micLevel = MutableStateFlow(-96.0); val micLevel: StateFlow<Double> = _micLevel
    private val _muted = MutableStateFlow(false); val micMuted: StateFlow<Boolean> = _muted
    private val _ptt = MutableStateFlow(false); val ptt: StateFlow<Boolean> = _ptt
    private val _music = MutableStateFlow(MusicUiState()); val music: StateFlow<MusicUiState> = _music
    val sfuState = MutableStateFlow(SfuLink.State(SfuLink.Phase.IDLE))
    val wifiDirectState = MutableStateFlow(WifiDirectController.State(WifiDirectController.Phase.IDLE))

    fun updateConfig(c: RideConfig) {
        prefs.saveConfig(c); config = c
        mixer.duckLevel = c.duckLevel; mixer.musicVolume = c.musicVolume
        helmetMic.vad.marginDb = c.voxMarginDb.toDouble(); micTap.vad.marginDb = c.voxMarginDb.toDouble()
    }

    // ------------------------------------------------------------------------------- start/stop

    fun start() {
        if (_active.value) return
        val c = config
        groupHash = Packets.groupHash(c.groupCode)
        updateConfig(c)
        _active.value = true

        // 1. Bluetooth helmet: the rider's existing phone<->helmet pairing, selected as audio route.
        router.preferredAddress = c.preferredHelmet
        router.start()
        mixer.latencyTrimUs = (prefs.helmetProfile(c.preferredHelmet)?.latencyTrimMs ?: 0) * 1000L
        focus.request(c.mode, allowOtherAppsToPlay = false)
        if (c.mode == AudioRouteMode.INTERCOM) router.requestVoiceRoute() else router.requestMediaRoute()

        // 2. Audio engine.
        mixer.mode = c.mode
        mixer.music = musicRx
        mixer.start()
        val micListener = MicFrameListener { f, vad, lvl -> onMicFrame(f, vad, lvl) }
        helmetMic.listener = micListener; micTap.listener = micListener
        if (c.mode == AudioRouteMode.INTERCOM) helmetMic.start()

        // 3. Phone <-> phone links.
        if (c.useLan) {
            lan = LanMeshLink(app, me, groupHash, c.riderName) { musicHost?.running == true }.also {
                it.listener = linkListener; it.start()
            }
            when (c.wifiDirectRole) {
                WifiDirectRole.LEADER -> wifiDirect = WifiDirectController(app, groupHash).also { it.startAsLeader() }
                WifiDirectRole.MEMBER -> wifiDirect = WifiDirectController(app, groupHash).also { it.startAsMember() }
                WifiDirectRole.OFF -> Unit
            }
        }
        if (c.useInternet && c.sfuUrl.isNotBlank() && c.tokenUrl.isNotBlank()) {
            sfu = SfuLink(app, me, c.groupCode, groupHash, c.riderName, c.sfuUrl, c.tokenUrl, c.mode, micTap, scope).also {
                it.listener = linkListener
                it.onRemoteSpeaking = { s -> mixer.externalVoiceUntilMs = if (s) SystemClock.elapsedRealtime() + 400 else 0 }
                it.setMicEnabled(c.mode == AudioRouteMode.INTERCOM && !_muted.value)
                it.start()
            }
        }

        // 4. Reactions.
        jobs += scope.launch { router.state.collect { onRoute(it) } }
        jobs += scope.launch { focus.state.collect { mixer.muted = it == FocusState.LOST_TRANSIENT || it == FocusState.LOST } }
        jobs += scope.launch {
            combine(lan?.peers ?: flowOf(emptyMap()), sfu?.peers ?: flowOf(emptyMap())) { l, s ->
                sfu?.lanRiders = l.keys
                (l.values + s.values.filter { it.riderId !in l }).sortedBy { it.name }
            }.collect { _peers.value = it }
        }
        sfu?.let { s -> jobs += scope.launch { s.state.collect { st -> sfuState.value = st; selectMicPipeline() } } }
        wifiDirect?.let { w -> jobs += scope.launch { w.state.collect { wifiDirectState.value = it } } }
        jobs += scope.launch { clockLoop() }
        jobs += scope.launch { musicUiLoop() }
    }

    fun stop() {
        if (!_active.value) return
        stopSharing()
        jobs.forEach { it.cancel() }; jobs.clear()
        sfu?.stop(); sfu = null
        lan?.stop(); lan = null
        wifiDirect?.stop(); wifiDirect = null
        helmetMic.stop(); micTap.stop()
        mixer.stop()
        musicRx.stop()
        focus.abandon()
        router.releaseAll(); router.stop()
        _peers.value = emptyList(); _transmitting.value = false; _ptt.value = false
        sfuState.value = SfuLink.State(SfuLink.Phase.IDLE)
        _active.value = false
    }

    // ------------------------------------------------------------------------------- talk

    /** INTERCOM: mute/unmute my mic. */
    fun setMicMuted(m: Boolean) {
        _muted.value = m
        if (config.mode == AudioRouteMode.INTERCOM) sfu?.setMicEnabled(!m)
    }

    /** HIFI_PTT: press = open SCO + mic, release = back to A2DP after a short hangover. */
    fun setPushToTalk(down: Boolean) {
        if (config.mode != AudioRouteMode.HIFI_PTT || !_active.value) return
        _ptt.value = down
        pttReleaseJob?.cancel()
        if (down) {
            router.requestVoiceRoute()
            sfu?.setMicEnabled(true)
            selectMicPipeline()
        } else {
            pttReleaseJob = scope.launch {
                delay(400)
                sfu?.setMicEnabled(false)
                helmetMic.stop()
                router.releaseVoiceRoute(); router.requestMediaRoute()
            }
        }
    }

    /** A helmet media button (AVRCP play/pause) arrived: PTT toggle or mute toggle. */
    fun onHelmetButton() {
        if (config.mode == AudioRouteMode.HIFI_PTT) setPushToTalk(!_ptt.value) else setMicMuted(!_muted.value)
    }

    private fun selectMicPipeline() {
        val sfuUp = sfu?.state?.value?.phase == SfuLink.Phase.CONNECTED
        val wantMic = config.mode == AudioRouteMode.INTERCOM || _ptt.value
        if (sfuUp) { helmetMic.stop(); micTap.start() }
        else { micTap.stop(); if (wantMic) helmetMic.start() }
    }

    private fun onRoute(st: RouteState) {
        if (st is RouteState.VoiceActive || st is RouteState.MediaOnly) {
            helmetMic.rebind(); mixer.rebind()
            mixer.latencyTrimUs = (prefs.helmetProfile(router.selectedHelmet()?.address)?.latencyTrimMs ?: 0) * 1000L
        }
    }

    private fun onMicFrame(frame: ShortArray, vad: Boolean, levelDb: Double) {
        _micLevel.value = levelDb
        val routeOk = router.state.value is RouteState.VoiceActive // never transmit the phone's own mic
        val focusOk = focus.state.value.let { it == FocusState.GAINED || it == FocusState.NONE }
        val wants = when (config.mode) {
            AudioRouteMode.INTERCOM -> vad && !_muted.value
            AudioRouteMode.HIFI_PTT -> _ptt.value
        }
        val sending = wants && routeOk && focusOk
        val l = lan
        if (sending && l != null) {
            if (!wasSending) while (preRoll.isNotEmpty()) l.broadcast(Packets.voice(groupHash, me, voiceSeq++, true, preRoll.removeFirst()))
            l.broadcast(Packets.voice(groupHash, me, voiceSeq++, true, frame))
        } else {
            preRoll.addLast(frame.copyOf()); if (preRoll.size > 3) preRoll.removeFirst() // 60 ms VOX pre-roll
        }
        wasSending = sending
        _transmitting.value = sending
    }

    // ------------------------------------------------------------------------------- links

    private val linkListener = object : LinkListener {
        override fun onVoice(riderId: String, seq: Int, speaking: Boolean, pcm: ShortArray) {
            mixer.pushVoice(riderId, VoiceFrame(seq, pcm, speaking))
        }

        override fun onPacket(riderId: String, type: Byte, body: ByteBuffer, via: LinkKind) {
            when (type) {
                Packets.T_MUSIC -> {
                    if (musicHost?.running == true) scope.launch { stopSharing() } // newest host wins
                    clock.follow(riderId, iAmHost = false)
                    musicRx.onFrame(riderId, Packets.readMusic(body))
                }
                Packets.T_MUSIC_CTRL -> {
                    clock.follow(riderId, iAmHost = false)
                    musicRx.onCtrl(riderId, Packets.readMusicCtrl(body))
                }
                Packets.T_CLOCK_REQ -> {
                    val t0 = body.long
                    val resp = Packets.clockResp(groupHash, me, t0, clock.nowUs())
                    if (via == LinkKind.LAN) lan?.sendTo(riderId, resp) else sfu?.sendTo(riderId, resp)
                }
                Packets.T_CLOCK_RESP -> clock.onResponse(body.long, body.long)
            }
        }
    }

    private suspend fun clockLoop() {
        var n = 0
        while (scope.isActive) {
            val host = clock.hostId
            if (host != null && host != me.toString()) {
                val req = Packets.clockReq(groupHash, me, clock.nowUs())
                if (lan?.sendTo(host, req) != true) sfu?.sendTo(host, req)
                n++
            } else n = 0
            delay(if (n < 10) 300 else 2000)
        }
    }

    private suspend fun musicUiLoop() {
        while (scope.isActive) {
            val h = musicHost
            val hostName = musicRx.hostRiderId?.let { id -> _peers.value.firstOrNull { it.riderId == id }?.name }
            _music.value = if (h?.running == true) MusicUiState(true, !h.paused, h.paused, h.title, config.riderName)
            else MusicUiState(false, musicRx.playing, false, musicRx.title, hostName, clock.bestRttUs / 1000)
            delay(500)
        }
    }

    // ------------------------------------------------------------------------------- music

    fun shareFiles(uris: List<Uri>) = startHost(localPlayout = true) { host ->
        host.play(uris.map { u -> { FileMusicSource(app, u) } })
    }

    /** Share whatever the host phone plays (needs a MediaProjection grant). */
    fun shareCapture(projection: MediaProjection) {
        // Let the source app keep playing: do not take exclusive focus on the host.
        focus.request(config.mode, allowOtherAppsToPlay = true)
        startHost(localPlayout = false) { host -> host.play(listOf { PlaybackCaptureSource(projection) }) }
    }

    private fun startHost(localPlayout: Boolean, begin: (MusicHost) -> Unit) {
        if (!_active.value) return
        stopSharing()
        clock.follow(me.toString(), iAmHost = true)
        val remoteOnly = _peers.value.any { it.via == LinkKind.SFU }
        val h = MusicHost(
            clock = clock,
            sendFrame = { f ->
                val p = Packets.music(groupHash, me, f)
                lan?.broadcast(p)
                if (f.codec == Packets.CODEC_OPUS) sfu?.broadcast(p, lossy = true)
            },
            sendCtrl = { c ->
                val p = Packets.musicCtrl(groupHash, me, c)
                lan?.broadcast(p, lossy = false); sfu?.broadcast(p, lossy = false)
            },
            localPlayout = if (localPlayout) musicRx else null,
            myId = me.toString(),
            // Every rider gets the same budget; internet riders need more.
            playoutDelayMs = if (remoteOnly) 900 else 350,
        )
        h.onEnded = { musicHost = null }
        musicHost = h
        begin(h)
    }

    fun pauseSharing(p: Boolean) { musicHost?.paused = p }

    fun stopSharing() {
        musicHost?.let { it.onEnded = null; it.stop() }
        musicHost = null
        if (_active.value) focus.request(config.mode, allowOtherAppsToPlay = false)
    }


}
