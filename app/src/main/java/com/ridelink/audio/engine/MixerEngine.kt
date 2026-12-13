package com.ridelink.audio.engine

import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.ridelink.audio.bluetooth.AudioRouteMode
import com.ridelink.audio.bluetooth.HelmetAudioRouter
import com.ridelink.audio.dsp.AudioFormats
import com.ridelink.audio.dsp.Pcm
import java.util.concurrent.ConcurrentHashMap

/** Source of synchronized shared music, 48 kHz stereo. */
interface MusicPlayout {
    /**
     * Fill [out] (960 stereo frames = 20 ms) with the music that must be heard at local time
     * [presentAtLocalUs] (SystemClock.elapsedRealtimeNanos()/1000 time base). Returns false for silence.
     */
    fun read(out: ShortArray, presentAtLocalUs: Long): Boolean
}

/**
 * Mixes every rider's voice and the shared music into the one helmet output, with
 * intercom voice taking priority: music is ducked while anyone is talking.
 */
class MixerEngine(private val router: HelmetAudioRouter) {
    private val voices = ConcurrentHashMap<String, JitterBuffer>()
    @Volatile var music: MusicPlayout? = null
    @Volatile var mode: AudioRouteMode = AudioRouteMode.INTERCOM
    /** Output muted (audio focus lost to a phone call etc.). */
    @Volatile var muted = false
    /** Music level while someone talks (0.0-1.0). Default about -16 dB. */
    @Volatile var duckLevel = 0.16f
    @Volatile var musicVolume = 0.8f
    @Volatile var voiceVolume = 1.0f
    /** Set from SFU active-speaker events: WebRTC plays remote voice on its own track. */
    @Volatile var externalVoiceUntilMs = 0L
    @Volatile var voiceActive = false; private set
    /** Measured output latency (for UI / diagnostics). */
    @Volatile var outputLatencyUs = 0L; private set
    /** Per-helmet manual trim from the compatibility test, added to the measured latency. */
    @Volatile var latencyTrimUs = 0L

    @Volatile private var running = false
    @Volatile private var rebindRequested = false
    private var thread: Thread? = null
    private var musicGain = 1f

    fun pushVoice(riderId: String, frame: VoiceFrame) {
        voices.getOrPut(riderId) { JitterBuffer() }.push(frame)
    }

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "helmet-mixer").apply { start() }
    }

    fun stop() { running = false; thread?.join(500); thread = null; voices.clear() }

    /** Re-pin the AudioTrack to the helmet after a route change. */
    fun rebind() { rebindRequested = true }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val voiceMix = FloatArray(AudioFormats.VOICE_FRAME_SAMPLES)
        val musicBuf = ShortArray(AudioFormats.MUSIC_FRAME_SAMPLES * AudioFormats.MUSIC_CHANNELS)
        while (running) {
            var sink: OutputSink? = null
            try {
                while (running) {
                    if (sink == null || sink.mode != mode) {
                        sink?.release(); sink = OutputSink(mode, router)
                    }
                    if (rebindRequested) { rebindRequested = false; sink.rebind() }

                    // 1. Voice: one 20 ms frame from every rider's jitter buffer.
                    voiceMix.fill(0f)
                    var anyVoice = false
                    val now = SystemClock.elapsedRealtime()
                    val it = voices.entries.iterator()
                    while (it.hasNext()) {
                        val (_, jb) = it.next()
                        val f = jb.poll()
                        if (f != null) {
                            for (i in voiceMix.indices) voiceMix[i] += f.pcm[i] * voiceVolume
                            if (f.speaking) anyVoice = true
                        } else if (jb.idleMs() > 10_000) it.remove()
                    }
                    voiceActive = anyVoice || now < externalVoiceUntilMs

                    // 2. Priority ducking: fast attack (~40 ms), slow release (~600 ms).
                    val target = if (voiceActive) duckLevel else 1f
                    musicGain += (target - musicGain) * (if (target < musicGain) 0.5f else 0.035f)

                    // 3. Music for the moment this buffer will actually be heard in the helmet.
                    outputLatencyUs = sink.presentationLatencyUs()
                    val presentAt = SystemClock.elapsedRealtimeNanos() / 1000 + outputLatencyUs + latencyTrimUs
                    val hasMusic = music?.read(musicBuf, presentAt) == true
                    val mg = musicGain * musicVolume

                    // 4. Mix to the sink format.
                    val out = FloatArray(sink.framesPer20ms * sink.channels)
                    if (sink.mode == AudioRouteMode.INTERCOM) {
                        for (i in out.indices) out[i] = voiceMix[i]
                        if (hasMusic) Pcm.downmixDecimate3(musicBuf, AudioFormats.MUSIC_FRAME_SAMPLES, 2, out, mg)
                    } else {
                        if (hasMusic) for (i in out.indices) out[i] = musicBuf[i] * mg
                        val vs = ShortArray(voiceMix.size) { i -> voiceMix[i].toInt().coerceIn(-32768, 32767).toShort() }
                        Pcm.upsample3(vs, vs.size, stereo = true, out = out)
                    }
                    val pcm = ShortArray(out.size) { i -> if (muted) 0 else Pcm.clip(out[i]) }
                    sink.write(pcm)
                }
            } catch (t: Throwable) {
                // e.g. AudioTrack invalidated when the Bluetooth device vanished: rebuild it.
                Log.w("Mixer", "output error, recreating sink", t)
                Thread.sleep(200)
            } finally {
                sink?.release()
            }
        }
    }
}
