package com.karaokecast.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

class LatencyTestTest {
    private val sr = 48000
    private val window = (sr * 0.9).toInt()

    /** Noise + a quieter, smeared (room-like) copy of the chirp at [delay], plus a later echo. */
    private fun recording(delay: Int, gain: Float, noise: Float, seed: Int): FloatArray {
        val rnd = Random(seed)
        val rec = FloatArray(sr * 2) { (rnd.nextFloat() * 2 - 1) * noise }
        val c = LatencyTest.chirp(sr)
        for (k in c.indices) {
            // crude speaker/mic response: 3-tap low-pass, then a 25 ms echo at 40 %
            val v = (c[k] + 0.6f * (c.getOrElse(k - 1) { 0f }) + 0.3f * (c.getOrElse(k - 2) { 0f })) / 1.9f
            rec[delay + k] += v * gain
            rec[delay + k + sr / 40] += v * gain * 0.4f
        }
        return rec
    }

    @Test
    fun findsChirpAtKnownDelays() {
        val c = LatencyTest.chirp(sr)
        for ((i, delayMs) in listOf(9, 23, 41, 87, 180, 320, 610).withIndex()) {
            val delay = sr * delayMs / 1000
            val rec = recording(delay, gain = 0.05f, noise = 0.01f, seed = i)
            val lag = LatencyTest.locate(rec, rec.size, 0, window, c)
            // within 0.5 ms
            assertEquals("delay $delayMs ms", delay.toDouble(), lag!!.toDouble(), sr * 0.0005)
        }
    }

    @Test
    fun findsChirpWithOffsetStart() {
        val c = LatencyTest.chirp(sr)
        val rec = recording(30000, gain = 0.2f, noise = 0.005f, seed = 7)
        assertEquals((30000 - 24000).toDouble(), LatencyTest.locate(rec, rec.size, 24000, window, c)!!.toDouble(), 24.0)
    }

    @Test
    fun rejectsPureNoise() {
        val c = LatencyTest.chirp(sr)
        repeat(5) { seed ->
            val rnd = Random(100 + seed)
            val rec = FloatArray(sr * 2) { (rnd.nextFloat() * 2 - 1) * 0.02f }
            assertNull(LatencyTest.locate(rec, rec.size, 0, window, c))
        }
    }

    @Test
    fun rejectsSilence() {
        val c = LatencyTest.chirp(sr)
        assertNull(LatencyTest.locate(FloatArray(sr * 2), sr * 2, 0, window, c))
    }
}
