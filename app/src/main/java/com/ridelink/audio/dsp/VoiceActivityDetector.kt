package com.ridelink.audio.dsp

/**
 * Energy VAD with a minimum-statistics noise floor. Helmet mics see heavy wind/engine noise,
 * so the threshold is relative to the quietest level of the last ~3 s (speech always has
 * pauses, wind does not), plus a hangover so word endings are not chopped.
 */
class VoiceActivityDetector(
    /** dB above the tracked noise floor that counts as speech. Exposed as "VOX sensitivity". */
    @Volatile var marginDb: Double = 9.0,
    private val hangoverFrames: Int = 15, // 300 ms at 20 ms frames
    private val minSpeechDbfs: Double = -50.0,
    windowFrames: Int = 150,              // 3 s noise-floor window
) {
    private val history = DoubleArray(windowFrames)
    private var count = 0
    private var idx = 0
    private var hang = 0
    @Volatile var lastLevelDb = -96.0; private set
    @Volatile var noiseFloorDb = -96.0; private set
    @Volatile var active = false; private set

    fun process(frame: ShortArray, len: Int = frame.size): Boolean {
        val db = Pcm.dbfs(Pcm.rms(frame, len))
        lastLevelDb = db
        history[idx] = db; idx = (idx + 1) % history.size; if (count < history.size) count++
        var floor = Double.MAX_VALUE
        for (i in 0 until count) if (history[i] < floor) floor = history[i]
        noiseFloorDb = floor
        val speech = count > 5 && db > floor + marginDb && db > minSpeechDbfs
        if (speech) hang = hangoverFrames else if (hang > 0) hang--
        active = speech || hang > 0
        return active
    }

    fun reset() { hang = 0; active = false; count = 0; idx = 0 }
}
