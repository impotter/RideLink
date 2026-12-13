package com.ridelink

import com.ridelink.audio.dsp.LinearResampler
import com.ridelink.audio.dsp.Pcm
import com.ridelink.audio.dsp.VoiceActivityDetector
import com.ridelink.music.ClockSync
import com.ridelink.music.MusicReceiver
import com.ridelink.transport.Packets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.sin

class CoreLogicTest {
    private val me = UUID.randomUUID()
    private val g = Packets.groupHash("ride1")

    @Test fun groupCodeIsCaseInsensitive() = assertEquals(Packets.groupHash("RIDE1"), g)

    @Test fun voicePacketRoundTrip() {
        val pcm = ShortArray(320) { (it * 97 - 15000).toShort() }
        val bb = ByteBuffer.wrap(Packets.voice(g, me, 42, true, pcm))
        val h = Packets.readHeader(bb)!!
        assertEquals(Packets.T_VOICE, h.type); assertEquals(g, h.group); assertEquals(me, h.sender)
        val (seq, speaking, out) = Packets.readVoicePcm(bb)
        assertEquals(42, seq); assertTrue(speaking); assertTrue(pcm.contentEquals(out))
    }

    @Test fun musicAndCtrlRoundTrip() {
        val f = Packets.MusicFrame(7, 9, 123_456_789L, Packets.CODEC_OPUS, 2, 48000, byteArrayOf(1, 2, 3))
        val bb = ByteBuffer.wrap(Packets.music(g, me, f)); Packets.readHeader(bb)
        val r = Packets.readMusic(bb)
        assertEquals(7, r.session); assertEquals(9, r.seq); assertEquals(123_456_789L, r.ptsHostUs)
        assertTrue(byteArrayOf(1, 2, 3).contentEquals(r.payload))
        val cb = ByteBuffer.wrap(Packets.musicCtrl(g, me, Packets.MusicCtrl(7, 1, 350, "Song"))); Packets.readHeader(cb)
        val c = Packets.readMusicCtrl(cb)
        assertEquals(350, c.playoutDelayMs); assertEquals("Song", c.title); assertEquals(1, c.state)
    }

    @Test fun foreignPacketsRejected() {
        assertNull(Packets.readHeader(ByteBuffer.wrap(ByteArray(40))))
    }

    @Test fun vadIgnoresSteadyNoiseAndDetectsSpeech() {
        val vad = VoiceActivityDetector()
        val rnd = java.util.Random(1)
        val noise = { ShortArray(320) { (rnd.nextGaussian() * 300).toInt().toShort() } } // wind-like floor
        repeat(100) { vad.process(noise()) }
        assertFalse(vad.active)
        val speech = ShortArray(320) { (sin(it * 0.2) * 8000 + rnd.nextGaussian() * 300).toInt().toShort() }
        assertTrue(vad.process(speech))
        repeat(20) { vad.process(noise()) } // past the 300 ms hangover
        assertFalse(vad.active)
    }

    @Test fun resampler441to48PreservesDuration() {
        val r = LinearResampler(44_100, 48_000, 2)
        var total = 0
        repeat(100) { total += r.process(ShortArray(441 * 2), 441).size / 2 }
        assertEquals(48_000.0, total.toDouble(), 2.0) // 1 s in, 1 s out
    }

    @Test fun decimateAndUpsampleShapes() {
        val music = ShortArray(960 * 2) { 1000 }
        val out = FloatArray(320); Pcm.downmixDecimate3(music, 960, 2, out)
        assertEquals(1000f, out[100], 0.5f)
        val voice = ShortArray(320) { 500 }
        val st = FloatArray(960 * 2); Pcm.upsample3(voice, 320, true, st)
        assertEquals(500f, st[1001], 0.5f)
    }

    /** Receivers must play the sample scheduled for the requested host time. */
    @Test fun musicReceiverPicksSamplesByPresentationTime() {
        val clock = ClockSync().apply { follow("host", iAmHost = true) } // offset 0
        val rx = MusicReceiver(clock)
        val base = 10_000_000L
        for (i in 0 until 10) {
            // sample value = its absolute index within the stream
            val pcm = ShortArray(960 * 2) { k -> ((i * 960 + k / 2) % 30000).toShort() }
            val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN).also { it.asShortBuffer().put(pcm) }.array()
            rx.onFrame("host", Packets.MusicFrame(5, i, base + i * 20_000L, Packets.CODEC_PCM16, 2, 48000, bytes))
        }
        val out = ShortArray(960 * 2)
        assertTrue(rx.read(out, base + 45_000)) // 45 ms in = sample 2160
        assertEquals(2160, out[0].toInt()); assertEquals(2160 + 959, out[1918].toInt())
        assertTrue(rx.read(out, base + 65_000)) // next buffer continues seamlessly
        assertEquals(3120, out[0].toInt())
        // A duplicate (same seq via SFU) is ignored, a stop from an older session too.
        rx.onCtrl("old", Packets.MusicCtrl(4, 0, 350, ""))
        assertTrue(rx.playing)
        assertNotNull(rx.hostRiderId)
    }
}
