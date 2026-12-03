package com.karaokecast.audio

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.tanh

object Dsp {
    fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)

    /** Balance law: centre = full level on both sides; moving right fades the left side out. */
    fun leftGain(balance: Float) = if (balance <= 0f) 1f else 1f - balance
    fun rightGain(balance: Float) = if (balance >= 0f) 1f else 1f + balance

    /** Transparent below 0.8 FS, smoothly limits above so boosts never hard-clip harshly. */
    fun softClip(x: Float): Float {
        val a = abs(x)
        if (a <= 0.8f) return x
        val y = 0.8f + 0.2f * tanh((a - 0.8f) / 0.2f)
        return if (x < 0) -y else y
    }
}
