package com.ridelink.transport

import java.nio.ByteBuffer
import java.util.UUID

/**
 * RIDE LINK wire format, shared by the Wi-Fi (UDP) and internet (WebRTC data channel) links.
 *
 *   u16 magic 'RL' | u8 version | u8 type | i32 groupHash | 16B sender riderId | body...
 */
object Packets {
    const val MAGIC: Short = 0x524C
    const val VERSION: Byte = 1
    const val HEADER = 2 + 1 + 1 + 4 + 16

    const val T_HELLO: Byte = 1
    const val T_VOICE: Byte = 2
    const val T_MUSIC: Byte = 3
    const val T_MUSIC_CTRL: Byte = 4
    const val T_CLOCK_REQ: Byte = 5
    const val T_CLOCK_RESP: Byte = 6
    const val T_BYE: Byte = 7

    const val CODEC_PCM16: Byte = 0
    const val CODEC_OPUS: Byte = 1

    fun groupHash(code: String): Int = code.trim().uppercase().hashCode()

    fun header(bb: ByteBuffer, type: Byte, group: Int, sender: UUID) {
        bb.putShort(MAGIC); bb.put(VERSION); bb.put(type); bb.putInt(group)
        bb.putLong(sender.mostSignificantBits); bb.putLong(sender.leastSignificantBits)
    }

    class Header(val type: Byte, val group: Int, val sender: UUID)

    fun readHeader(bb: ByteBuffer): Header? {
        if (bb.remaining() < HEADER) return null
        if (bb.short != MAGIC || bb.get() != VERSION) return null
        val type = bb.get(); val group = bb.int
        return Header(type, group, UUID(bb.long, bb.long))
    }

    // HELLO: u8 nameLen, name, u8 flags (bit0 = music host)
    fun hello(group: Int, me: UUID, name: String, isMusicHost: Boolean): ByteArray {
        val n = name.toByteArray().take(40).toByteArray()
        val bb = ByteBuffer.allocate(HEADER + 2 + n.size)
        header(bb, T_HELLO, group, me); bb.put(n.size.toByte()); bb.put(n); bb.put(if (isMusicHost) 1 else 0)
        return bb.array()
    }

    // VOICE: i32 seq, u8 flags (bit0 speaking), u8 codec, payload (PCM16 LE 16 kHz mono)
    fun voice(group: Int, me: UUID, seq: Int, speaking: Boolean, pcm: ShortArray): ByteArray {
        val bb = ByteBuffer.allocate(HEADER + 6 + pcm.size * 2)
        header(bb, T_VOICE, group, me); bb.putInt(seq); bb.put(if (speaking) 1 else 0); bb.put(CODEC_PCM16)
        for (s in pcm) { bb.put((s.toInt() and 0xff).toByte()); bb.put((s.toInt() shr 8).toByte()) }
        return bb.array()
    }

    // MUSIC: i32 session, i32 seq, i64 ptsHostUs, u8 codec, u8 channels, i32 rate, payload
    class MusicFrame(val session: Int, val seq: Int, val ptsHostUs: Long, val codec: Byte,
                     val channels: Int, val rate: Int, val payload: ByteArray)

    fun music(group: Int, me: UUID, f: MusicFrame): ByteArray {
        val bb = ByteBuffer.allocate(HEADER + 22 + f.payload.size)
        header(bb, T_MUSIC, group, me)
        bb.putInt(f.session); bb.putInt(f.seq); bb.putLong(f.ptsHostUs); bb.put(f.codec)
        bb.put(f.channels.toByte()); bb.putInt(f.rate); bb.put(f.payload)
        return bb.array()
    }

    fun readMusic(bb: ByteBuffer): MusicFrame {
        val s = bb.int; val q = bb.int; val pts = bb.long; val c = bb.get(); val ch = bb.get().toInt(); val r = bb.int
        val p = ByteArray(bb.remaining()); bb.get(p)
        return MusicFrame(s, q, pts, c, ch, r, p)
    }

    // MUSIC_CTRL: i32 session, u8 state (0 stopped,1 playing,2 paused), u16 playoutDelayMs, u8 titleLen, title
    class MusicCtrl(val session: Int, val state: Int, val playoutDelayMs: Int, val title: String)

    fun musicCtrl(group: Int, me: UUID, c: MusicCtrl): ByteArray {
        val t = c.title.toByteArray().take(80).toByteArray()
        val bb = ByteBuffer.allocate(HEADER + 8 + t.size)
        header(bb, T_MUSIC_CTRL, group, me)
        bb.putInt(c.session); bb.put(c.state.toByte()); bb.putShort(c.playoutDelayMs.toShort()); bb.put(t.size.toByte()); bb.put(t)
        return bb.array()
    }

    fun readMusicCtrl(bb: ByteBuffer): MusicCtrl {
        val s = bb.int; val st = bb.get().toInt(); val d = bb.short.toInt() and 0xffff
        val t = ByteArray(bb.get().toInt() and 0xff); bb.get(t)
        return MusicCtrl(s, st, d, String(t))
    }

    // CLOCK_REQ: i64 t0 (requester clock)   CLOCK_RESP: i64 t0, i64 t1 (host clock)
    fun clockReq(group: Int, me: UUID, t0: Long): ByteArray =
        ByteBuffer.allocate(HEADER + 8).also { header(it, T_CLOCK_REQ, group, me); it.putLong(t0) }.array()

    fun clockResp(group: Int, me: UUID, t0: Long, t1: Long): ByteArray =
        ByteBuffer.allocate(HEADER + 16).also { header(it, T_CLOCK_RESP, group, me); it.putLong(t0); it.putLong(t1) }.array()

    fun bye(group: Int, me: UUID): ByteArray =
        ByteBuffer.allocate(HEADER).also { header(it, T_BYE, group, me) }.array()

    fun readVoicePcm(bb: ByteBuffer): Triple<Int, Boolean, ShortArray> {
        val seq = bb.int; val speaking = bb.get().toInt() and 1 == 1; bb.get() // codec (PCM16)
        val pcm = ShortArray(bb.remaining() / 2) { ((bb.get().toInt() and 0xff) or (bb.get().toInt() shl 8)).toShort() }
        return Triple(seq, speaking, pcm)
    }
}
