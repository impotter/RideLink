package com.ridelink.audio.engine

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import com.ridelink.audio.bluetooth.HelmetAudioRouter
import com.ridelink.audio.dsp.AudioFormats
import com.ridelink.audio.dsp.LinearResampler
import com.ridelink.audio.dsp.VoiceActivityDetector

/** Receives 20 ms, 16 kHz mono frames from whichever mic pipeline is active. */
fun interface MicFrameListener {
    fun onMicFrame(frame: ShortArray, vadActive: Boolean, levelDb: Double)
}

interface MicSource {
    var listener: MicFrameListener?
    val vad: VoiceActivityDetector
    fun start()
    fun stop()
    /** Type of the device actually capturing (AudioDeviceInfo.TYPE_*), or null if unknown. */
    val routedInputType: Int?
}

/**
 * Captures from the helmet intercom microphone with AudioRecord.
 *
 * VOICE_COMMUNICATION makes Android take the mic from the active communication device (the
 * helmet's SCO / LE Audio input once [HelmetAudioRouter] has opened it) and enables the
 * platform voice pre-processing. setPreferredDevice pins it to the helmet explicitly so a
 * brief SCO drop never silently falls back to the phone's own mic.
 */
class HelmetMicCapture(private val router: HelmetAudioRouter) : MicSource {
    override var listener: MicFrameListener? = null
    override val vad = VoiceActivityDetector()
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var record: AudioRecord? = null
    private val effects = mutableListOf<android.media.audiofx.AudioEffect>()

    override val routedInputType: Int? get() = record?.routedDevice?.type

    @SuppressLint("MissingPermission") // RECORD_AUDIO checked by RideSession before start()
    override fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "helmet-mic").apply { start() }
    }

    override fun stop() {
        running = false
        thread?.join(500)
        thread = null
    }

    /** Re-pin to the helmet mic after a reconnect. */
    fun rebind() {
        record?.preferredDevice = router.helmetInputDevice()
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val frame = ShortArray(AudioFormats.VOICE_FRAME_SAMPLES)
        while (running) {
            val rec = openRecord() ?: run { Thread.sleep(500); null } ?: continue
            record = rec
            try {
                rec.startRecording()
                vad.reset()
                while (running) {
                    var off = 0
                    while (off < frame.size && running) {
                        val n = rec.read(frame, off, frame.size - off)
                        if (n < 0) throw IllegalStateException("AudioRecord.read=$n")
                        off += n
                    }
                    if (!running) break
                    val active = vad.process(frame)
                    listener?.onMicFrame(frame, active, vad.lastLevelDb)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "mic loop restart: ${t.message}")
            } finally {
                runCatching { rec.stop() }
                effects.forEach { runCatching { it.release() } }; effects.clear()
                rec.release()
                record = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openRecord(): AudioRecord? = runCatching {
        val fmt = AudioFormat.Builder()
            .setSampleRate(AudioFormats.VOICE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
        val min = AudioRecord.getMinBufferSize(AudioFormats.VOICE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(min, AudioFormats.VOICE_FRAME_SAMPLES * 2 * 4))
            .build()
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
        router.helmetInputDevice()?.let { rec.preferredDevice = it }
        val sid = rec.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sid)?.let { it.enabled = true; effects += it }
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sid)?.let { it.enabled = true; effects += it } // wind/engine
        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sid)?.let { it.enabled = true; effects += it }
        rec
    }.onFailure { Log.w(TAG, "openRecord", it) }.getOrNull()

    companion object { private const val TAG = "HelmetMic" }
}

/**
 * When the WebRTC/SFU link is up, WebRTC owns the (single) helmet mic capture. Android lets only
 * one VOICE_COMMUNICATION capture receive audio at a time, so instead of a second AudioRecord the
 * LAN link is fed from WebRTC's raw captured samples (JavaAudioDeviceModule samples callback).
 */
class WebRtcMicTap : MicSource {
    override var listener: MicFrameListener? = null
    override val vad = VoiceActivityDetector()
    override val routedInputType: Int? = null
    @Volatile private var running = false
    private var resampler: LinearResampler? = null
    private var resamplerRate = 0
    private val acc = ShortArray(AudioFormats.VOICE_FRAME_SAMPLES * 8)
    private var accLen = 0
    private val frame = ShortArray(AudioFormats.VOICE_FRAME_SAMPLES)

    override fun start() { running = true; vad.reset() }
    override fun stop() { running = false; accLen = 0 }

    /** Called on WebRTC's capture thread with PCM16 little-endian samples. */
    fun onSamples(data: ByteArray, sampleRate: Int, channels: Int) {
        if (!running) return
        val frames = data.size / 2 / channels
        val mono = ShortArray(frames)
        for (i in 0 until frames) {
            var s = 0
            for (c in 0 until channels) {
                val idx = (i * channels + c) * 2
                s += ((data[idx + 1].toInt() shl 8) or (data[idx].toInt() and 0xff)).toShort().toInt()
            }
            mono[i] = (s / channels).toShort()
        }
        if (resampler == null || resamplerRate != sampleRate) {
            resampler = LinearResampler(sampleRate, AudioFormats.VOICE_RATE, 1); resamplerRate = sampleRate
        }
        val pcm16k = resampler!!.process(mono, frames)
        var i = 0
        while (i < pcm16k.size) {
            val n = minOf(pcm16k.size - i, acc.size - accLen)
            System.arraycopy(pcm16k, i, acc, accLen, n); accLen += n; i += n
            while (accLen >= frame.size) {
                System.arraycopy(acc, 0, frame, 0, frame.size)
                System.arraycopy(acc, frame.size, acc, 0, accLen - frame.size)
                accLen -= frame.size
                val active = vad.process(frame)
                listener?.onMicFrame(frame, active, vad.lastLevelDb)
            }
            if (n == 0) break
        }
    }
}

internal fun isHelmetInput(type: Int?) = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
