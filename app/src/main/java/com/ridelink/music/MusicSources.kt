package com.ridelink.music

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.net.Uri
import android.provider.OpenableColumns
import com.ridelink.audio.dsp.AudioFormats
import com.ridelink.audio.dsp.LinearResampler
import java.io.Closeable
import java.nio.ByteOrder

/** Produces 20 ms frames of 48 kHz stereo PCM16 (960 x 2 shorts). */
interface MusicSource : Closeable {
    val title: String
    /** true for sources that deliver in real time on their own (capture); false = decode as fast as asked. */
    val realtime: Boolean
    /** Next frame, or null at end of stream. */
    fun nextFrame(): ShortArray?
}

/** Decodes a local audio file (MP3, AAC, FLAC, OGG, WAV... anything MediaExtractor reads). */
class FileMusicSource(context: Context, uri: Uri) : MusicSource {
    override val realtime = false
    override val title: String = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Shared music"

    private val extractor = MediaExtractor().apply { setDataSource(context, uri, null) }
    private val codec: MediaCodec
    private val info = MediaCodec.BufferInfo()
    private var inChannels = 2
    private var resampler: LinearResampler? = null
    private var pending = ShortArray(0)
    private var eosIn = false
    private var eosOut = false

    init {
        val track = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        }
        extractor.selectTrack(track)
        val fmt = extractor.getTrackFormat(track)
        codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0)
        codec.start()
        inChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        setRate(fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE))
    }

    private fun setRate(rate: Int) { resampler = LinearResampler(rate, AudioFormats.MUSIC_RATE, 2) }

    override fun nextFrame(): ShortArray? {
        val need = AudioFormats.MUSIC_FRAME_SAMPLES * 2
        while (pending.size < need && !eosOut) pump()
        if (pending.isEmpty()) return null
        val frame = ShortArray(need)
        val n = minOf(need, pending.size)
        System.arraycopy(pending, 0, frame, 0, n)
        pending = pending.copyOfRange(n, pending.size)
        return frame
    }

    private fun pump() {
        if (!eosIn) {
            val i = codec.dequeueInputBuffer(10_000)
            if (i >= 0) {
                val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eosIn = true }
                else { codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0); extractor.advance() }
            }
        }
        val o = codec.dequeueOutputBuffer(info, 10_000)
        when {
            o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                val f = codec.outputFormat
                inChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                setRate(f.getInteger(MediaFormat.KEY_SAMPLE_RATE))
            }
            o >= 0 -> {
                if (info.size > 0) {
                    val b = codec.getOutputBuffer(o)!!
                    b.position(info.offset); b.limit(info.offset + info.size)
                    val sb = b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val raw = ShortArray(sb.remaining()); sb.get(raw)
                    val frames = raw.size / inChannels
                    val stereo = ShortArray(frames * 2) { idx ->
                        val f = idx / 2; val c = idx % 2
                        if (inChannels == 1) raw[f] else raw[f * inChannels + c]
                    }
                    pending += resampler!!.process(stereo, frames)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) eosOut = true
                codec.releaseOutputBuffer(o, false)
            }
        }
    }

    override fun close() { runCatching { codec.stop() }; codec.release(); extractor.release() }
}

/**
 * Captures what other apps on the host phone are playing (Android 10+ AudioPlaybackCapture,
 * after the user grants the screen/audio capture prompt). Apps can opt out of capture
 * (many DRM streaming apps do), in which case this records silence: use a file instead.
 */
class PlaybackCaptureSource(projection: MediaProjection) : MusicSource {
    override val title = "Host phone audio"
    override val realtime = true
    private val record: AudioRecord

    init {
        val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        @SuppressLint("MissingPermission")
        val r = AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(cfg)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(AudioFormats.MUSIC_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(AudioFormats.MUSIC_FRAME_SAMPLES * 4 * 8)
            .build()
        record = r
        // RIDE LINK's own output is excluded by android:allowAudioPlaybackCapture="false".
        record.startRecording()
    }

    override fun nextFrame(): ShortArray? {
        val f = ShortArray(AudioFormats.MUSIC_FRAME_SAMPLES * 2)
        var off = 0
        while (off < f.size) {
            val n = record.read(f, off, f.size - off)
            if (n < 0) return null
            off += n
        }
        return f
    }

    override fun close() { runCatching { record.stop() }; record.release() }
}
