package com.karaokecast.audio

/** JNI bridge to the C++/Oboe audio engine (app/src/main/cpp/Engine.cpp). */
object NativeAudio {
    init {
        System.loadLibrary("karaoke")
    }

    /** Opens (not starts) the streams. Device id 0 = let Android choose. Returns the sample rate, 0 on failure. */
    /** [inputShared] = skip the exclusive MMAP path for that mic (fallback when it delivers only silence). */
    @JvmStatic external fun nativeOpen(
        inputIds: IntArray, inputIsBluetooth: BooleanArray, inputShared: BooleanArray, outputIds: IntArray,
    ): Int
    @JvmStatic external fun nativeStart(): Boolean
    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativeSetMaster(gain: Float, balance: Float, echo: Float)
    /** Voice EQ: bass shelf 150 Hz, presence peak 2.5 kHz, air shelf 8 kHz (dB), and an 80 Hz low cut. */
    @JvmStatic external fun nativeSetEq(bassDb: Float, presenceDb: Float, airDb: Float, lowCut: Boolean)
    @JvmStatic external fun nativeSetInput(index: Int, gain: Float, balance: Float)
    @JvmStatic external fun nativeSetOutput(index: Int, gain: Float)

    /** See [EngineStatus.parse] for the layout. */
    @JvmStatic external fun nativeStatus(): FloatArray

    @JvmStatic external fun nativeArmTest(chirp: FloatArray, warmupFrames: Int, spacingFrames: Int, count: Int, totalFrames: Int)
    /** Chirps played so far; -1 = recording complete; -2 = audio stopped. */
    @JvmStatic external fun nativeTestProgress(): Int
    @JvmStatic external fun nativeTestCapture(): FloatArray
    @JvmStatic external fun nativeTestStarts(): IntArray
}

class EngineStatus(
    val running: Boolean,
    val sampleRate: Int,
    val masterLevel: Float,
    val clipping: Boolean,
    val inputs: List<In>,
    val outputs: List<Out>,
) {
    class In(
        val active: Boolean, val level: Float, val deviceId: Int, val exclusive: Boolean,
        /** Seconds of audio the mic has delivered. */
        val secondsIn: Float,
        /** False while everything received was exact digital zeros. */
        val heardSound: Boolean,
    )
    class Out(val active: Boolean, val deviceId: Int, val bufferFrames: Int, val xruns: Int, val latencyMs: Float, val exclusive: Boolean)

    companion object {
        fun parse(s: FloatArray): EngineStatus {
            if (s.size < 6) return EngineStatus(false, 0, 0f, false, emptyList(), emptyList())
            val nIn = s[4].toInt()
            val nOut = s[5].toInt()
            var p = 6
            val ins = List(nIn) {
                EngineStatus.In(s[p] > 0, s[p + 1], s[p + 2].toInt(), s[p + 3] > 0, s[p + 4], s[p + 5] > 0).also { p += 6 }
            }
            val outs = List(nOut) {
                EngineStatus.Out(s[p] > 0, s[p + 1].toInt(), s[p + 2].toInt(), s[p + 3].toInt(), s[p + 4], s[p + 5] > 0)
                    .also { p += 6 }
            }
            return EngineStatus(s[0] > 0, s[1].toInt(), s[2], s[3] > 0, ins, outs)
        }
    }
}
