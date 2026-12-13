package com.ridelink.music

import com.ridelink.audio.dsp.AudioFormats
import com.ridelink.audio.engine.MusicPlayout
import com.ridelink.codec.OpusDecoder
import com.ridelink.codec.OpusSupport
import com.ridelink.transport.Packets
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import kotlin.math.abs

/**
 * Plays the shared music stream so every rider hears the same sample at the same moment.
 *
 * Each frame carries the host-clock time at which it must be heard. The mixer asks for the audio
 * that will leave *this* helmet's speaker at a given local time (it already adds the measured
 * AudioTrack + Bluetooth latency); we convert that to host time via [ClockSync] and copy the
 * matching samples. Small drift is corrected one sample at a time, large errors by a jump.
 */
class MusicReceiver(private val clock: ClockSync) : MusicPlayout {
    @Volatile var session = 0; private set
    @Volatile var playing = false; private set
    @Volatile var title = ""; private set
    @Volatile var hostRiderId: String? = null; private set

    private val frames = TreeMap<Long, ShortArray>() // key = host sample index (48 kHz)
    private val seen = LinkedHashSet<Int>()
    private var decoder: OpusDecoder? = null
    private var cursor = Long.MIN_VALUE // next host sample index to play

    @Synchronized fun onCtrl(from: String, c: Packets.MusicCtrl) {
        if (c.session != session) {
            if (c.state == 0) return // a previous host stopping; not our current stream
            resetSession(c.session)
        }
        hostRiderId = from
        playing = c.state == 1
        title = c.title
        if (!playing) { frames.clear(); cursor = Long.MIN_VALUE }
    }

    @Synchronized fun onFrame(from: String, f: Packets.MusicFrame) {
        if (f.session != session) resetSession(f.session)
        hostRiderId = from
        if (!seen.add(f.seq)) return // same frame via LAN and SFU
        if (seen.size > 512) seen.remove(seen.first())
        playing = true
        val chunks: List<Pair<Long, ShortArray>> = when (f.codec) {
            Packets.CODEC_OPUS -> {
                if (!OpusSupport.available) return
                val d = decoder ?: OpusDecoder(AudioFormats.MUSIC_RATE, AudioFormats.MUSIC_CHANNELS).also { decoder = it }
                d.decode(f.payload, f.ptsHostUs)
            }
            else -> {
                val sb = ByteBuffer.wrap(f.payload).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                listOf(f.ptsHostUs to ShortArray(sb.remaining()).also { sb.get(it) })
            }
        }
        for ((pts, pcm) in chunks) frames[pts * 48 / 1000] = pcm
        // Drop anything more than 1 s behind the cursor.
        if (cursor != Long.MIN_VALUE) while (frames.isNotEmpty() && frames.firstKey() < cursor - 48_000) frames.pollFirstEntry()
        while (frames.size > 500) frames.pollFirstEntry()
    }

    @Synchronized override fun read(out: ShortArray, presentAtLocalUs: Long): Boolean {
        if (!playing || !clock.synced || frames.isEmpty()) return false
        val target = clock.localToHost(presentAtLocalUs) * 48 / 1000
        if (cursor == Long.MIN_VALUE || abs(cursor - target) > JUMP_FRAMES) cursor = target
        else if (cursor < target - NUDGE_FRAMES) cursor += 1
        else if (cursor > target + NUDGE_FRAMES) cursor -= 1

        val ch = AudioFormats.MUSIC_CHANNELS
        val need = out.size / ch
        var done = 0
        var any = false
        while (done < need) {
            val e = frames.floorEntry(cursor)
            val len = e?.value?.size?.div(ch) ?: 0
            if (e == null || cursor >= e.key + len) {
                // Gap: silence until the next frame starts (or the end of this buffer).
                val next = frames.ceilingKey(cursor)
                val gap = if (next == null) need - done else minOf((next - cursor).toInt(), need - done).coerceAtLeast(1)
                java.util.Arrays.fill(out, done * ch, (done + gap) * ch, 0)
                done += gap; cursor += gap
                continue
            }
            val off = (cursor - e.key).toInt()
            val n = minOf(len - off, need - done)
            System.arraycopy(e.value, off * ch, out, done * ch, n * ch)
            done += n; cursor += n; any = true
        }
        while (frames.isNotEmpty()) {
            val f = frames.firstEntry()
            if (f.key + f.value.size / ch <= cursor - 4_800) frames.pollFirstEntry() else break
        }
        return any
    }

    private fun resetSession(s: Int) {
        session = s; frames.clear(); seen.clear(); cursor = Long.MIN_VALUE
        decoder?.close(); decoder = null
    }

    @Synchronized fun stop() { playing = false; resetSession(0) }

    companion object {
        private const val JUMP_FRAMES = 48 * 40   // >40 ms off: jump
        private const val NUDGE_FRAMES = 48 * 2   // >2 ms off: slew 1 sample per 20 ms
    }
}
