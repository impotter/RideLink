package com.ridelink.codec

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Opus via the platform MediaCodec (encoder available from Android 10 / API 29). */
object OpusSupport {
    val available: Boolean by lazy {
        runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48000, 2)
            list.findEncoderForFormat(f) != null && list.findDecoderForFormat(f) != null
        }.getOrDefault(false)
    }
}

class EncodedPacket(val ptsUs: Long, val data: ByteArray)

class OpusEncoder(sampleRate: Int, private val channels: Int, bitrate: Int) : Closeable {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private val info = MediaCodec.BufferInfo()

    init {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, channels)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, sampleRate / 50 * channels * 2 * 2)
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
    }

    /** Feed interleaved PCM16 stamped with [ptsUs]; returns any packets that are ready. */
    fun encode(pcm: ShortArray, ptsUs: Long): List<EncodedPacket> {
        val idx = codec.dequeueInputBuffer(20_000)
        if (idx >= 0) {
            val buf = codec.getInputBuffer(idx)!!
            buf.clear(); buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm)
            codec.queueInputBuffer(idx, 0, pcm.size * 2, ptsUs, 0)
        }
        return drain()
    }

    private fun drain(): List<EncodedPacket> {
        val out = ArrayList<EncodedPacket>(2)
        while (true) {
            val o = codec.dequeueOutputBuffer(info, 0)
            if (o < 0) { if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break else continue }
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val b = codec.getOutputBuffer(o)!!
                val bytes = ByteArray(info.size); b.position(info.offset); b.get(bytes)
                out += EncodedPacket(info.presentationTimeUs, bytes)
            }
            codec.releaseOutputBuffer(o, false)
        }
        return out
    }

    override fun close() { runCatching { codec.stop() }; codec.release() }
}

class OpusDecoder(private val sampleRate: Int, private val channels: Int) : Closeable {
    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private val info = MediaCodec.BufferInfo()

    init {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, channels)
        f.setByteBuffer("csd-0", opusHead())
        f.setByteBuffer("csd-1", nsLong(PRE_SKIP * 1_000_000_000L / 48_000))
        f.setByteBuffer("csd-2", nsLong(80_000_000L))
        codec.configure(f, null, null, 0)
        codec.start()
    }

    /** Decode one Opus packet; returns PCM16 interleaved chunks with their pts. */
    fun decode(packet: ByteArray, ptsUs: Long): List<Pair<Long, ShortArray>> {
        val idx = codec.dequeueInputBuffer(20_000)
        if (idx >= 0) {
            val buf = codec.getInputBuffer(idx)!!
            buf.clear(); buf.put(packet)
            codec.queueInputBuffer(idx, 0, packet.size, ptsUs, 0)
        }
        val out = ArrayList<Pair<Long, ShortArray>>(2)
        while (true) {
            val o = codec.dequeueOutputBuffer(info, 2_000)
            if (o < 0) { if (o == MediaCodec.INFO_TRY_AGAIN_LATER) break else continue }
            if (info.size > 0) {
                val b = codec.getOutputBuffer(o)!!
                b.position(info.offset); b.limit(info.offset + info.size)
                val sb = b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val pcm = ShortArray(sb.remaining()); sb.get(pcm)
                out += info.presentationTimeUs to pcm
            }
            codec.releaseOutputBuffer(o, false)
        }
        return out
    }

    private fun opusHead(): ByteBuffer = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("OpusHead".toByteArray()); put(1); put(channels.toByte())
        putShort(PRE_SKIP.toShort()); putInt(sampleRate); putShort(0); put(0)
        flip()
    }

    private fun nsLong(v: Long) = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(v).apply { flip() }

    override fun close() { runCatching { codec.stop() }; codec.release() }

    companion object { private const val PRE_SKIP = 312 }
}
