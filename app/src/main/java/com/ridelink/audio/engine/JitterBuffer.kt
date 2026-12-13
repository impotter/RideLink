package com.ridelink.audio.engine

import android.os.SystemClock
import java.util.TreeMap

class VoiceFrame(val seq: Int, val pcm: ShortArray, val speaking: Boolean)

/**
 * Per-rider voice jitter buffer (20 ms frames). Voice is sent only while a rider speaks (VOX /
 * PTT), so each talk-spurt is buffered to [targetFrames] before playout starts, then played in
 * sequence with simple loss concealment.
 */
class JitterBuffer(private val targetFrames: Int = 3, private val maxFrames: Int = 12) {
    private val frames = TreeMap<Int, VoiceFrame>()
    private var nextSeq = 0
    private var playing = false
    private var lastArrivalMs = 0L
    private var last: VoiceFrame? = null
    private var concealed = 0

    @Synchronized fun push(f: VoiceFrame) {
        lastArrivalMs = SystemClock.elapsedRealtime()
        if (playing && f.seq < nextSeq) return // late, already concealed
        frames[f.seq] = f
        while (frames.size > maxFrames) frames.pollFirstEntry() // catch up after a stall
        if (playing && frames.firstKey() > nextSeq + maxFrames) nextSeq = frames.firstKey()
    }

    @Synchronized fun poll(): VoiceFrame? {
        if (!playing) {
            if (frames.size < targetFrames) return null
            playing = true; nextSeq = frames.firstKey()
        }
        val f = frames.remove(nextSeq)
        if (f != null) { nextSeq++; last = f; concealed = 0; return f }
        if (frames.isEmpty() && SystemClock.elapsedRealtime() - lastArrivalMs > 200) {
            playing = false; last = null; return null // talk-spurt ended
        }
        if (frames.isNotEmpty() && frames.firstKey() > nextSeq + 2) { nextSeq = frames.firstKey(); return poll() }
        nextSeq++
        val l = last ?: return null
        if (concealed >= 2) return null
        concealed++
        val g = if (concealed == 1) 0.6f else 0.3f
        return VoiceFrame(-1, ShortArray(l.pcm.size) { (l.pcm[it] * g).toInt().toShort() }, l.speaking)
    }

    @Synchronized fun idleMs(): Long = SystemClock.elapsedRealtime() - lastArrivalMs
}
