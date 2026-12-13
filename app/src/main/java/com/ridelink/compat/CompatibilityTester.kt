package com.ridelink.compat

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.ridelink.audio.bluetooth.AudioRouteMode
import com.ridelink.audio.bluetooth.HelmetAudioRouter
import com.ridelink.audio.bluetooth.HelmetCapabilities
import com.ridelink.audio.bluetooth.HelmetVoiceLink
import com.ridelink.audio.bluetooth.RouteState
import com.ridelink.audio.bluetooth.deviceTypeLabel
import com.ridelink.audio.dsp.Pcm
import com.ridelink.core.HelmetProfile
import com.ridelink.core.Prefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.PI
import kotlin.math.sin

enum class StepStatus { PENDING, RUNNING, PASS, WARN, FAIL, SKIPPED }
enum class StepId(val title: String) {
    PERMISSIONS("Permissions"),
    DETECT("Detect helmet intercom"),
    VOICE_ROUTE("Open helmet voice link (HFP/HSP SCO or LE Audio)"),
    MIC("Helmet microphone input"),
    SPEAKER("Helmet speaker output (voice)"),
    LOOPBACK("Mic -> speaker loopback"),
    MEDIA("Music output (A2DP)"),
    SWITCH("Music <-> voice switch time"),
    RECONNECT("Reconnect after intercom power cycle"),
}

data class Step(val id: StepId, val status: StepStatus = StepStatus.PENDING, val detail: String = "")
data class UserPrompt(val text: String, val yes: String = "Yes", val no: String = "No")

/**
 * Pre-tour Bluetooth compatibility test. Checks what *this* helmet really supports through
 * Android (no brand assumptions), verifies mic input, speaker output and routing, and stores a
 * [HelmetProfile] that the ride uses (preferred helmet, recommended mode, latency trim).
 */
class CompatibilityTester(private val context: Context, private val router: HelmetAudioRouter, private val prefs: Prefs) {
    private val _steps = MutableStateFlow(StepId.entries.map { Step(it) })
    val steps: StateFlow<List<Step>> = _steps
    private val _prompt = MutableStateFlow<UserPrompt?>(null)
    val prompt: StateFlow<UserPrompt?> = _prompt
    private val _level = MutableStateFlow(-96.0)
    val micLevelDb: StateFlow<Double> = _level
    private val _helmets = MutableStateFlow<List<HelmetCapabilities>>(emptyList())
    val helmets: StateFlow<List<HelmetCapabilities>> = _helmets
    private val _result = MutableStateFlow<HelmetProfile?>(null)
    val result: StateFlow<HelmetProfile?> = _result
    private var answer: CompletableDeferred<Boolean>? = null

    fun answer(yes: Boolean) { answer?.complete(yes); _prompt.value = null }

    private fun set(id: StepId, s: StepStatus, d: String = "") {
        _steps.value = _steps.value.map { if (it.id == id) it.copy(status = s, detail = d) else it }
    }

    private suspend fun ask(p: UserPrompt): Boolean {
        val d = CompletableDeferred<Boolean>(); answer = d; _prompt.value = p
        return d.await()
    }

    suspend fun run(helmetAddress: String?) {
        _steps.value = StepId.entries.map { Step(it) }; _result.value = null
        router.start()
        try { runSteps(helmetAddress) } finally { router.releaseAll(); router.stop() }
    }

    private suspend fun runSteps(helmetAddress: String?) {
        // 1. Permissions
        set(StepId.PERMISSIONS, StepStatus.RUNNING)
        val missing = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT)
            .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) { set(StepId.PERMISSIONS, StepStatus.FAIL, "Missing: ${missing.joinToString { it.substringAfterLast('.') }}"); skipRest(StepId.DETECT); return }
        set(StepId.PERMISSIONS, StepStatus.PASS)

        // 2. Detect
        set(StepId.DETECT, StepStatus.RUNNING, "Scanning Bluetooth audio devices...")
        delay(600) // profile proxies bind asynchronously
        val list = router.rescan(); _helmets.value = list
        if (list.isEmpty()) {
            set(StepId.DETECT, StepStatus.FAIL, "No Bluetooth audio device. Pair and connect the helmet intercom in Android Bluetooth settings, then rerun.")
            skipRest(StepId.VOICE_ROUTE); return
        }
        router.preferredAddress = helmetAddress ?: list.first().address
        val h = router.selectedHelmet()!!
        val caps = buildString {
            append("${h.name}\n")
            append("Voice link: ${when (h.voiceLink) { HelmetVoiceLink.SCO -> "HFP/HSP SCO"; HelmetVoiceLink.LE_AUDIO -> "LE Audio"; HelmetVoiceLink.NONE -> "none" }}\n")
            append("SCO mic: ${yn(h.scoInput)}  SCO speaker: ${yn(h.scoOutput)}")
            if (h.scoSampleRates.isNotEmpty()) append("  rates: ${h.scoSampleRates.joinToString("/")} Hz")
            append("\nA2DP music: ${yn(h.a2dpOutput)}  LE Audio: ${yn(h.leAudioOutput)}\n")
            append("HFP profile: ${h.hfpConnected?.let(::yn) ?: "unknown"}  A2DP profile: ${h.a2dpConnected?.let(::yn) ?: "unknown"}")
        }
        set(StepId.DETECT, if (h.canTalk) StepStatus.PASS else StepStatus.WARN,
            caps + if (!h.canTalk) "\nNo HFP/HSP exposed: this helmet can listen but not talk through RIDE LINK." else "")

        // 3. Voice route
        set(StepId.VOICE_ROUTE, StepStatus.RUNNING, "Opening SCO...")
        val voice = openVoice()
        if (voice == null) {
            set(StepId.VOICE_ROUTE, StepStatus.FAIL, "Android could not open the helmet voice link. Check the intercom is not in an intercom-to-intercom call and that 'Phone calls' is enabled for it in Bluetooth settings.")
            set(StepId.MIC, StepStatus.SKIPPED); set(StepId.SPEAKER, StepStatus.SKIPPED); set(StepId.LOOPBACK, StepStatus.SKIPPED)
        } else {
            set(StepId.VOICE_ROUTE, StepStatus.PASS, "${deviceTypeLabel(voice.output.type)} up in ${voice.connectMs} ms")
        }

        var micOk = false; var speakerOk = false
        if (voice != null) {
            // 4. Mic
            set(StepId.MIC, StepStatus.RUNNING, "Speak normally into the helmet mic for 4 seconds...")
            val (stats, routed) = recordAndMeasure(4000)
            val routedBt = routed == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || routed == AudioDeviceInfo.TYPE_BLE_HEADSET
            micOk = routedBt && stats.peakDb > -45 && stats.peakDb - stats.floorDb > 10
            set(StepId.MIC, when { micOk -> StepStatus.PASS; routedBt -> StepStatus.WARN; else -> StepStatus.FAIL },
                "Captured from: ${routed?.let(::deviceTypeLabel) ?: "unknown"}\n" +
                "Noise floor ${"%.0f".format(stats.floorDb)} dBFS, speech peak ${"%.0f".format(stats.peakDb)} dBFS" +
                if (!routedBt) "\nAndroid did not use the helmet mic." else if (!micOk) "\nVery low level: check the boom/mic placement." else "")

            // 5. Speaker
            set(StepId.SPEAKER, StepStatus.RUNNING, "Playing 3 beeps in the helmet...")
            val outType = playTone(voiceTrack = true, ms = 1500, beeps = 3)
            speakerOk = ask(UserPrompt("Did you hear 3 beeps in the helmet speakers?"))
            set(StepId.SPEAKER, if (speakerOk) StepStatus.PASS else StepStatus.FAIL, "Routed to: ${outType?.let(::deviceTypeLabel) ?: "unknown"}")

            // 6. Loopback
            set(StepId.LOOPBACK, StepStatus.RUNNING, "Say \"testing one two three\" now...")
            val rec = recordRaw(3000)
            set(StepId.LOOPBACK, StepStatus.RUNNING, "Playing back...")
            playPcm(rec)
            val loopOk = ask(UserPrompt("Did you hear your own voice clearly?"))
            set(StepId.LOOPBACK, if (loopOk) StepStatus.PASS else StepStatus.WARN, if (loopOk) "" else "Voice path works only one way or is distorted.")
        }

        // 7. Media / A2DP
        var mediaOk: Boolean? = null
        if (!h.canPlayHifi) set(StepId.MEDIA, StepStatus.SKIPPED, "Helmet exposes no A2DP/LE Audio media output: music will use the voice channel.")
        else {
            router.releaseVoiceRoute(); delay(1500)
            set(StepId.MEDIA, StepStatus.RUNNING, "Playing a left, then right, stereo tone...")
            val t = playTone(voiceTrack = false, ms = 2000, beeps = 2, stereoSweep = true)
            mediaOk = ask(UserPrompt("Did you hear music tones (left then right, or both sides)?"))
            set(StepId.MEDIA, if (mediaOk) StepStatus.PASS else StepStatus.FAIL, "Routed to: ${t?.let(::deviceTypeLabel) ?: "unknown"}")
        }

        // 8. Switch timing (what HIFI_PTT costs per transmission)
        var switchMs: Long? = null
        if (voice != null && mediaOk == true) {
            set(StepId.SWITCH, StepStatus.RUNNING, "Measuring A2DP -> SCO switch...")
            val v = openVoice(); switchMs = v?.connectMs
            router.releaseVoiceRoute()
            set(StepId.SWITCH, if (switchMs != null) StepStatus.PASS else StepStatus.WARN,
                switchMs?.let { "Switch takes $it ms. ${if (it <= 1500) "Push-to-talk HiFi mode is usable." else "Too slow for push-to-talk: Intercom mode recommended."}" } ?: "Could not reopen SCO.")
        } else set(StepId.SWITCH, StepStatus.SKIPPED)

        // Intercom (always-on SCO, VOX) is the riding default. HiFi push-to-talk is only recommended
        // when the SCO speaker path fails but A2DP works, so riders can at least hear wideband.
        val mode = if (!speakerOk && mediaOk == true) AudioRouteMode.HIFI_PTT else AudioRouteMode.INTERCOM
        val profile = HelmetProfile(h.address, h.name, micOk, speakerOk, mediaOk, voice?.connectMs, switchMs, mode,
            prefs.helmetProfile(h.address)?.latencyTrimMs ?: 0)
        prefs.saveHelmetProfile(profile)
        prefs.saveConfig(prefs.loadConfig().copy(preferredHelmet = h.address))
        _result.value = profile
        set(StepId.RECONNECT, StepStatus.PENDING, "Optional - tap \"Test reconnect\".")
    }

    /** Optional: rider powers the intercom off and on; we measure automatic recovery. */
    suspend fun runReconnectTest() {
        router.start()
        try {
            set(StepId.RECONNECT, StepStatus.RUNNING, "Opening voice link...")
            if (openVoice() == null) { set(StepId.RECONNECT, StepStatus.FAIL, "Voice link not available."); return }
            set(StepId.RECONNECT, StepStatus.RUNNING, "Now switch the intercom OFF, wait 5 s, then switch it ON again.")
            val lost = withTimeoutOrNull(60_000) { router.state.first { it is RouteState.Lost || it is RouteState.NoHelmet } }
            if (lost == null) { set(StepId.RECONNECT, StepStatus.WARN, "No disconnect seen within 60 s."); return }
            set(StepId.RECONNECT, StepStatus.RUNNING, "Disconnect detected. Switch the intercom back ON.")
            val t0 = SystemClock.elapsedRealtime()
            val back = withTimeoutOrNull(90_000) { router.state.first { it is RouteState.VoiceActive } }
            set(StepId.RECONNECT, if (back != null) StepStatus.PASS else StepStatus.FAIL,
                if (back != null) "Voice route restored automatically ${(SystemClock.elapsedRealtime() - t0) / 1000} s after power-on started."
                else "Not restored within 90 s. Check that the phone auto-reconnects the intercom.")
        } finally { router.releaseAll(); router.stop() }
    }

    private suspend fun openVoice(): RouteState.VoiceActive? {
        router.requestVoiceRoute()
        return withTimeoutOrNull(8000) { router.state.first { it is RouteState.VoiceActive } as RouteState.VoiceActive }
    }

    private fun skipRest(from: StepId) { StepId.entries.filter { it.ordinal >= from.ordinal }.forEach { set(it, StepStatus.SKIPPED) } }
    private fun yn(b: Boolean) = if (b) "yes" else "no"

    // ---- audio helpers --------------------------------------------------------------------

    private class LevelStats(val floorDb: Double, val peakDb: Double)

    @SuppressLint("MissingPermission")
    private fun newRecord(): AudioRecord {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE / 5))
        router.helmetInputDevice()?.let { r.preferredDevice = it }
        return r
    }

    private suspend fun recordAndMeasure(ms: Int): Pair<LevelStats, Int?> = withContext(Dispatchers.IO) {
        val r = newRecord(); r.startRecording()
        val buf = ShortArray(RATE / 10); val levels = ArrayList<Double>()
        repeat(ms / 100) {
            var off = 0; while (off < buf.size) { val n = r.read(buf, off, buf.size - off); if (n <= 0) break; off += n }
            val db = Pcm.dbfs(Pcm.rms(buf)); levels += db; _level.value = db
        }
        val routed = r.routedDevice?.type
        r.stop(); r.release(); _level.value = -96.0
        val sorted = levels.sorted()
        LevelStats(sorted.getOrElse(sorted.size / 10) { -96.0 }, sorted.lastOrNull() ?: -96.0) to routed
    }

    private suspend fun recordRaw(ms: Int): ShortArray = withContext(Dispatchers.IO) {
        val r = newRecord(); r.startRecording()
        val out = ShortArray(RATE * ms / 1000); var off = 0
        while (off < out.size) {
            val n = r.read(out, off, minOf(1600, out.size - off)); if (n <= 0) break
            _level.value = Pcm.dbfs(Pcm.rms(out.copyOfRange(off, off + n))); off += n
        }
        r.stop(); r.release(); _level.value = -96.0
        out
    }

    private fun track(voice: Boolean, rate: Int, stereo: Boolean): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(if (voice) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
            .setContentType(if (voice) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val mask = if (stereo) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val t = AudioTrack.Builder().setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT) * 2)
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        (if (voice) router.helmetVoiceOutputDevice() else router.helmetMediaOutputDevice())?.let { t.preferredDevice = it }
        return t
    }

    private suspend fun playTone(voiceTrack: Boolean, ms: Int, beeps: Int, stereoSweep: Boolean = false): Int? = withContext(Dispatchers.IO) {
        val rate = if (voiceTrack) RATE else 48_000
        val stereo = !voiceTrack
        val frames = rate * ms / 1000
        val pcm = ShortArray(frames * (if (stereo) 2 else 1))
        val beepLen = frames / beeps
        for (i in 0 until frames) {
            val b = i / beepLen; val inBeep = (i % beepLen) < beepLen * 0.6
            val freq = if (stereo) 440.0 * (1 + b * 0.5) else 1000.0
            val v = if (inBeep) (sin(2 * PI * freq * i / rate) * 12000).toInt().toShort() else 0
            if (stereo) {
                val left = !stereoSweep || b == 0; val right = !stereoSweep || b == 1
                pcm[i * 2] = if (left) v else 0; pcm[i * 2 + 1] = if (right) v else 0
            } else pcm[i] = v
        }
        val t = track(voiceTrack, rate, stereo)
        t.play(); t.write(pcm, 0, pcm.size)
        delay(200); val routed = t.routedDevice?.type
        delay(ms.toLong()); t.stop(); t.release()
        routed
    }

    private suspend fun playPcm(pcm: ShortArray) = withContext(Dispatchers.IO) {
        val t = track(true, RATE, false); t.play(); t.write(pcm, 0, pcm.size)
        delay(pcm.size * 1000L / RATE + 300); t.stop(); t.release()
    }

    companion object { private const val RATE = 16_000 }
}
