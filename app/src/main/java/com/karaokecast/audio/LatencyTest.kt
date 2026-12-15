package com.karaokecast.audio

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class LatencyResult(
    val input: String,
    val output: String,
    /** Round trip mic → speaker for each chirp the mic heard, in ms. */
    val samplesMs: List<Double>,
    val chirps: Int,
    val blockMs: Double,
) {
    val heard get() = samplesMs.size
    val medianMs: Double get() = samplesMs.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
    val spreadMs: Double get() = if (samplesMs.isEmpty()) 0.0 else samplesMs.max() - samplesMs.min()
}

sealed interface LatencyState {
    data object Idle : LatencyState
    data class Running(val step: Int, val total: Int, val phase: String) : LatencyState
    data class Done(val result: LatencyResult) : LatencyState
    data class Failed(val message: String) : LatencyState
}

/**
 * Measures the real voice delay: a short chirp is played on the chosen speaker, recorded by the
 * chosen mic and found by cross-correlation. The test runs inside the native live mixer (same
 * streams, buffers and callback); each chirp is inserted where the mixer would put the voice
 * sample that started that mic block. The result therefore
 * matches what a singer hears, including the ~3 ms per metre between speaker and mic.
 */
object LatencyTest {
    private const val TAG = "LatencyTest"
    private const val CHIRPS = 6
    private const val CHIRP_SEC = 0.006
    /** Max latency we can detect; chirps are spaced further apart than this. */
    private const val WINDOW_SEC = 0.9
    private const val MIN_CORRELATION = 0.4
    /** The matched stretch must be this much louder than the window's average (rejects noise). */
    private const val MIN_ENERGY_RATIO = 4.0

    private val _state = MutableStateFlow<LatencyState>(LatencyState.Idle)
    val state: StateFlow<LatencyState> = _state.asStateFlow()

    fun reset() { _state.value = LatencyState.Idle }

    fun markStarting() { _state.value = LatencyState.Running(0, CHIRPS, "Preparing…") }

    /** Blocks for ~8 s. Run it on a background thread while the live mixer is stopped. */
    fun run(context: Context, input: AudioDev, output: AudioDev) {
        _state.value = LatencyState.Running(0, CHIRPS, "Opening devices…")
        val bt = input.needsCallMode
        if (bt && !BluetoothCallAudio.acquire(context, input.info!!)) {
            _state.value = LatencyState.Failed("Couldn't connect to the Bluetooth mic")
            return
        }
        try {
            // Same native engine, buffers and devices as live singing, so the result is what a singer hears.
            val sr = NativeAudio.nativeOpen(
                intArrayOf(input.info?.id ?: 0), booleanArrayOf(bt),
                booleanArrayOf(LiveMixer.needsSharedPath(input)), intArrayOf(output.info?.id ?: 0),
            )
            if (sr == 0) {
                _state.value = LatencyState.Failed("Couldn't open the mic and speaker")
                return
            }
            val chirp = chirp(sr)
            val total = sr / 2 + CHIRPS * sr + sr / 2
            NativeAudio.nativeArmTest(chirp, sr / 2, sr, CHIRPS, total)
            if (!NativeAudio.nativeStart()) {
                _state.value = LatencyState.Failed("Couldn't start audio")
                return
            }
            var bufferMs = 0.0
            val deadline = System.nanoTime() + (total.toLong() * 1_000_000_000L / sr) + 5_000_000_000L
            while (true) {
                val p = NativeAudio.nativeTestProgress()
                if (p == -1) break
                if (p == -2) { _state.value = LatencyState.Failed("Audio stopped: was a device disconnected?"); return }
                if (System.nanoTime() > deadline) { _state.value = LatencyState.Failed("The mic isn't delivering sound"); return }
                EngineStatus.parse(NativeAudio.nativeStatus()).outputs.firstOrNull()?.let {
                    bufferMs = it.bufferFrames * 1000.0 / sr
                }
                _state.value = LatencyState.Running(p, CHIRPS, if (p == 0) "Listening…" else "Chirp $p of $CHIRPS")
                Thread.sleep(50)
            }
            _state.value = LatencyState.Running(CHIRPS, CHIRPS, "Analysing…")
            val rec = NativeAudio.nativeTestCapture()
            val starts = NativeAudio.nativeTestStarts().filter { it >= 0 }
            NativeAudio.nativeStop()
            val window = (sr * WINDOW_SEC).toInt()
            val found = starts.mapNotNull { s -> locate(rec, rec.size, s, window, chirp) }.map { it * 1000.0 / sr }
            _state.value = if (found.size < 3) LatencyState.Failed(
                "The mic only heard ${found.size} of $CHIRPS chirps. Turn the speaker up, move the mic closer " +
                    "to it, and keep the room quiet."
            ) else LatencyState.Done(LatencyResult(input.label, output.label, found, CHIRPS, bufferMs))
        } catch (e: Exception) {
            Log.w(TAG, "latency test failed", e)
            _state.value = LatencyState.Failed(e.message ?: "Test failed")
        } finally {
            NativeAudio.nativeStop()
            if (bt) BluetoothCallAudio.release(context)
        }
    }

    /** A 6 ms 1.5→6 kHz sweep with a Hann window: easy to find precisely, even in a noisy room. */
    internal fun chirp(sr: Int): FloatArray {
        val n = (sr * CHIRP_SEC).toInt()
        val f0 = 1500.0
        val f1 = 6000.0
        return FloatArray(n) { i ->
            val t = i.toDouble() / sr
            val phase = 2 * PI * (f0 * t + (f1 - f0) * t * t / (2 * CHIRP_SEC))
            val win = 0.5 - 0.5 * cos(2 * PI * i / (n - 1))
            (0.7 * win * sin(phase)).toFloat()
        }
    }

    /**
     * Normalized cross-correlation of [tmpl] against rec[start, start+window).
     * Returns the lag (samples) of the best match, or null when nothing clearly matches.
     */
    internal fun locate(rec: FloatArray, recLen: Int, start: Int, window: Int, tmpl: FloatArray): Int? {
        val m = tmpl.size
        val end = minOf(start + window, recLen - m)
        if (end <= start) return null
        var tNorm = 0.0
        for (v in tmpl) tNorm += v * v
        tNorm = sqrt(tNorm)
        var energy = 0.0
        for (k in 0 until m) energy += rec[start + k] * rec[start + k]
        var windowEnergy = 0.0
        for (i in start until end + m) windowEnergy += rec[i] * rec[i]
        val meanSegEnergy = windowEnergy * m / (end + m - start)
        var best = 0.0
        var bestLag = -1
        var bestEnergy = 0.0
        for (lag in 0 until end - start) {
            val i = start + lag
            if (lag > 0) {
                val out = rec[i - 1]
                val inn = rec[i + m - 1]
                energy += inn * inn - out * out
            }
            if (energy <= 1e-9) continue
            var dot = 0.0
            for (k in 0 until m) dot += rec[i + k] * tmpl[k]
            val c = abs(dot) / (tNorm * sqrt(energy))
            if (c > best) { best = c; bestLag = lag; bestEnergy = energy }
        }
        return bestLag.takeIf { best >= MIN_CORRELATION && bestEnergy >= MIN_ENERGY_RATIO * meanSegEnergy }
    }
}
