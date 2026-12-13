package com.ridelink.music

import android.os.Process
import android.util.Log
import com.ridelink.audio.dsp.AudioFormats
import com.ridelink.codec.OpusEncoder
import com.ridelink.codec.OpusSupport
import com.ridelink.transport.Packets
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * The music host streams one [MusicSource] to the group. Each 20 ms frame is stamped with the
 * host-clock time it must be *heard* = capture/decode time + [playoutDelayMs], leaving every
 * receiver the same budget for network + decode + Bluetooth latency.
 */
class MusicHost(
    private val clock: ClockSync,
    /** Sends a frame to the group. PCM (non-Opus) frames must stay on the LAN. */
    private val sendFrame: (Packets.MusicFrame) -> Unit,
    /** Sends play/pause/stop state (reliable). */
    private val sendCtrl: (Packets.MusicCtrl) -> Unit,
    /** The host hears its own stream through the same synchronized path. Null when capturing other apps. */
    private val localPlayout: MusicReceiver?,
    private val myId: String,
    @Volatile var playoutDelayMs: Int,
) {
    val session = Random.nextInt(1, Int.MAX_VALUE)
    @Volatile var paused = false
    @Volatile var title = ""; private set
    @Volatile var running = false; private set
    var onEnded: (() -> Unit)? = null
    private var thread: Thread? = null
    private val queue = ArrayDeque<() -> MusicSource>()

    fun play(sources: List<() -> MusicSource>) {
        stop()
        queue.clear(); queue.addAll(sources)
        running = true
        thread = Thread({ loop() }, "music-host").apply { start() }
    }

    fun stop() {
        running = false
        thread?.interrupt(); thread?.join(1000); thread = null
        sendCtrl(ctrl(0))
        localPlayout?.stop()
    }

    private fun ctrl(state: Int) = Packets.MusicCtrl(session, state, playoutDelayMs, title)

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val enc = if (OpusSupport.available) runCatching { OpusEncoder(AudioFormats.MUSIC_RATE, 2, 128_000) }.getOrNull() else null
        var seq = 0
        var localSeq = 0
        try {
            while (running && queue.isNotEmpty()) {
                val src = runCatching { queue.removeFirst()() }.onFailure { Log.w(TAG, "source", it) }.getOrNull() ?: continue
                src.use { s ->
                    title = s.title
                    var frameIdx = 0L
                    var anchor = clock.nowUs()
                    var lastCtrl = 0L
                    while (running) {
                        if (paused) {
                            sendCtrl(ctrl(2)); localPlayout?.onCtrl(myId, ctrl(2))
                            Thread.sleep(200); anchor = clock.nowUs() - frameIdx * FRAME_US; continue
                        }
                        val pcm = s.nextFrame() ?: break
                        var t = anchor + frameIdx * FRAME_US
                        val now = clock.nowUs()
                        if (s.realtime) {
                            // Capture runs on the audio clock: re-anchor if it drifts from ours.
                            if (kotlin.math.abs(now - t) > 40_000) { anchor = now - frameIdx * FRAME_US; t = now }
                        } else {
                            // Decoding is faster than real time: stay at most LEAD ahead.
                            val ahead = t - now - LEAD_US
                            if (ahead > 0) Thread.sleep(ahead / 1000)
                        }
                        frameIdx++
                        val presentAt = t + playoutDelayMs * 1000L
                        if (now - lastCtrl > 1_000_000) {
                            lastCtrl = now; sendCtrl(ctrl(1)); localPlayout?.onCtrl(myId, ctrl(1))
                        }
                        val pcmBytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                            .also { it.asShortBuffer().put(pcm) }.array()
                        localPlayout?.onFrame(myId, Packets.MusicFrame(session, localSeq++, presentAt, Packets.CODEC_PCM16, 2, AudioFormats.MUSIC_RATE, pcmBytes))
                        if (enc != null) {
                            for (p in enc.encode(pcm, presentAt)) {
                                sendFrame(Packets.MusicFrame(session, seq++, p.ptsUs, Packets.CODEC_OPUS, 2, AudioFormats.MUSIC_RATE, p.data))
                            }
                        } else {
                            sendFrame(Packets.MusicFrame(session, seq++, presentAt, Packets.CODEC_PCM16, 2, AudioFormats.MUSIC_RATE, pcmBytes))
                        }
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            Log.e(TAG, "music host failed", t)
        } finally {
            enc?.close()
            if (running) { running = false; sendCtrl(ctrl(0)); localPlayout?.stop(); onEnded?.invoke() }
        }
    }

    companion object {
        private const val TAG = "MusicHost"
        private const val FRAME_US = AudioFormats.MUSIC_FRAME_MS * 1000L
        private const val LEAD_US = 200_000L
    }
}
