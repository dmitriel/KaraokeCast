package com.karaokecast.audio

import android.content.Context
import android.media.AudioTrack
import android.os.Process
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
 * chosen mic and found by cross-correlation. The test runs the live mixer's exact path: the same
 * mic and speaker settings, the same block size, and the same output queue. Each chirp is inserted
 * where the mixer would put the voice sample that started that mic block. The result therefore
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
        val (sr, frames) = AudioIo.params(context)
        val (opened, err) = AudioIo.openInput(context, input, sr, frames)
        if (opened == null) {
            _state.value = LatencyState.Failed(err ?: "Couldn't open the mic")
            return
        }
        val track = AudioIo.openOutput(output, sr, frames)
        if (track == null) {
            release(context, opened, null)
            _state.value = LatencyState.Failed("Couldn't open the speaker")
            return
        }
        val record = opened.record
        val chirp = chirp(sr)
        val spacing = sr // one chirp per second
        val warmUp = sr / 2
        val total = warmUp + CHIRPS * spacing + sr / 2
        val rec = FloatArray(total + frames)
        val starts = ArrayList<Int>()
        val ring = FloatRing(frames * 2 * 16)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val writer = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val b = FloatArray(frames * 2)
            while (!stop.get()) {
                ring.trimTo(frames * 2 * AudioIo.OUT_QUEUE_BLOCKS)
                val n = ring.read(b, frames * 2, 50)
                if (n > 0) track.write(b, 0, n, AudioTrack.WRITE_BLOCKING)
            }
        }, "LatencyTest-out")
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            record.startRecording()
            track.play()
            writer.start()
            val pcm = ShortArray(frames)
            val out = FloatArray(frames * 2)
            var pos = 0
            var nextChirp = warmUp
            var chirpIdx = -1
            while (pos < total) {
                val n = record.read(pcm, 0, frames)
                if (n < 0) throw IllegalStateException("The mic stopped (error $n)")
                if (n == 0) continue
                for (k in 0 until n) rec[pos + k] = pcm[k] / 32768f
                java.util.Arrays.fill(out, 0f)
                // Like the mixer: the block made now carries the voice that started at mic sample [pos].
                if (chirpIdx < 0 && starts.size < CHIRPS && pos + n > nextChirp) {
                    chirpIdx = 0
                    starts += pos
                    nextChirp += spacing
                    _state.value = LatencyState.Running(starts.size, CHIRPS, "Chirp ${starts.size} of $CHIRPS")
                }
                if (chirpIdx >= 0) {
                    var k = 0
                    while (k < n && chirpIdx < chirp.size) {
                        out[2 * k] = chirp[chirpIdx]
                        out[2 * k + 1] = chirp[chirpIdx]
                        k++; chirpIdx++
                    }
                    if (chirpIdx >= chirp.size) chirpIdx = -1
                }
                ring.write(out, n * 2)
                pos += n
            }
            _state.value = LatencyState.Running(CHIRPS, CHIRPS, "Analysing…")
            val window = (sr * WINDOW_SEC).toInt()
            val found = starts.mapNotNull { s -> locate(rec, minOf(pos, rec.size), s, window, chirp) }
                .map { it * 1000.0 / sr }
            _state.value = if (found.size < 3) LatencyState.Failed(
                "The mic only heard ${found.size} of $CHIRPS chirps. Turn the speaker up, move the mic closer " +
                    "to it, and keep the room quiet."
            ) else LatencyState.Done(
                LatencyResult(input.label, output.label, found, CHIRPS, frames * 1000.0 / sr)
            )
        } catch (e: Exception) {
            Log.w(TAG, "latency test failed", e)
            _state.value = LatencyState.Failed(e.message ?: "Test failed")
        } finally {
            stop.set(true)
            ring.close()
            runCatching { writer.join(500) }
            release(context, opened, track)
        }
    }

    private fun release(context: Context, input: OpenedInput, track: AudioTrack?) {
        runCatching { input.record.stop() }
        runCatching { input.record.release() }
        if (input.usesCallLink) BluetoothCallAudio.release(context)
        runCatching { track?.pause(); track?.flush() }
        runCatching { track?.release() }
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
