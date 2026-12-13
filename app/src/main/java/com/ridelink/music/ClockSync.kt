package com.ridelink.music

import android.os.SystemClock

/**
 * NTP-style offset between this phone's monotonic clock and the music host's clock.
 * Keeps the last 16 ping samples and trusts the one with the lowest round-trip time,
 * which gives a few ms accuracy on Wi-Fi and ~10 ms over the internet.
 */
class ClockSync {
    @Volatile var hostId: String? = null; private set
    /** hostClock - localClock, in microseconds. */
    @Volatile var offsetUs = 0L; private set
    @Volatile var synced = false; private set
    @Volatile var bestRttUs = 0L; private set
    private val samples = ArrayDeque<LongArray>()

    fun nowUs(): Long = SystemClock.elapsedRealtimeNanos() / 1000

    @Synchronized fun follow(host: String?, iAmHost: Boolean) {
        if (host == hostId && !iAmHost) return
        hostId = host; samples.clear()
        synced = iAmHost; offsetUs = 0
    }

    @Synchronized fun onResponse(t0: Long, t1: Long) {
        val t2 = nowUs()
        val rtt = t2 - t0
        if (rtt < 0 || rtt > 2_000_000) return
        samples.addLast(longArrayOf(rtt, t1 - (t0 + t2) / 2))
        if (samples.size > 16) samples.removeFirst()
        val best = samples.minBy { it[0] }
        offsetUs = best[1]; bestRttUs = best[0]; synced = true
    }

    fun localToHost(localUs: Long) = localUs + offsetUs
}
