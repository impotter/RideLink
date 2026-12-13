package com.ridelink.audio.engine

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import com.ridelink.audio.bluetooth.AudioRouteMode
import com.ridelink.audio.bluetooth.HelmetAudioRouter
import com.ridelink.audio.dsp.AudioFormats

/**
 * The single AudioTrack that feeds the helmet speaker.
 *
 * INTERCOM: USAGE_VOICE_COMMUNICATION, 16 kHz mono, so it follows the SCO / LE Audio
 *           communication device chosen by [HelmetAudioRouter].
 * HIFI_PTT: USAGE_MEDIA, 48 kHz stereo, pinned to the helmet's A2DP output.
 */
class OutputSink(val mode: AudioRouteMode, private val router: HelmetAudioRouter) {
    val sampleRate = if (mode == AudioRouteMode.INTERCOM) AudioFormats.VOICE_RATE else AudioFormats.MUSIC_RATE
    val channels = if (mode == AudioRouteMode.INTERCOM) 1 else 2
    val framesPer20ms = sampleRate / 50
    private var written = 0L
    private val ts = AudioTimestamp()

    val track: AudioTrack = run {
        val attrs = AudioAttributes.Builder().apply {
            if (mode == AudioRouteMode.INTERCOM) {
                setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION); setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            } else {
                setUsage(AudioAttributes.USAGE_MEDIA); setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            }
        }.build()
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val min = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(mask)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min, framesPer20ms * channels * 2 * 3))
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    init { rebind(); track.play() }

    fun rebind() {
        track.preferredDevice = if (mode == AudioRouteMode.INTERCOM) router.helmetVoiceOutputDevice()
        else router.helmetMediaOutputDevice()
    }

    /** Blocking write; its back-pressure paces the mixer loop in real time. */
    fun write(pcm: ShortArray, len: Int = pcm.size) {
        var off = 0
        while (off < len) {
            val n = track.write(pcm, off, len - off)
            if (n <= 0) break
            off += n
        }
        written += off / channels
    }

    /**
     * Time from "write now" until those samples leave the helmet speaker, including Bluetooth
     * codec latency when the platform reports it (A2DP delay reporting). Used for music sync.
     */
    fun presentationLatencyUs(): Long {
        if (!track.getTimestamp(ts)) return (track.bufferSizeInFrames * 1_000_000L / sampleRate) + 150_000L
        // AudioTimestamp.nanoTime is CLOCK_MONOTONIC, the same clock as System.nanoTime().
        val sinceTsUs = (System.nanoTime() - ts.nanoTime) / 1000
        val pendingFrames = written - ts.framePosition
        return (pendingFrames * 1_000_000L / sampleRate - sinceTsUs).coerceAtLeast(0)
    }

    val routedDeviceType: Int? get() = track.routedDevice?.type

    fun release() { runCatching { track.pause(); track.flush() }; track.release() }
}
