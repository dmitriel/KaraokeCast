package com.karaokecast.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Applies the "video/music" gain (can boost above 100%) and left/right balance inside
 * ExoPlayer's audio pipeline. Parameter changes are ramped per buffer to avoid clicks.
 */
@OptIn(UnstableApi::class)
class GainBalanceAudioProcessor : BaseAudioProcessor() {
    @Volatile var gain: Float = 1f
    @Volatile var balance: Float = 0f

    private var curL = 1f
    private var curR = 1f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val out = replaceOutputBuffer(remaining)
        val channels = inputAudioFormat.channelCount
        val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val frames = remaining / (bytesPerSample * channels)

        val g = gain
        val b = balance
        val targetL = g * (if (channels >= 2) Dsp.leftGain(b) else 1f)
        val targetR = g * (if (channels >= 2) Dsp.rightGain(b) else 1f)
        val stepL = if (frames > 0) (targetL - curL) / frames else 0f
        val stepR = if (frames > 0) (targetR - curR) / frames else 0f

        inputBuffer.order(ByteOrder.nativeOrder())
        for (f in 0 until frames) {
            curL += stepL
            curR += stepR
            for (c in 0 until channels) {
                val m = when (c) { 0 -> curL; 1 -> curR; else -> g }
                if (isFloat) {
                    out.putFloat(Dsp.softClip(inputBuffer.float * m))
                } else {
                    val s = inputBuffer.short / 32768f
                    out.putShort((Dsp.softClip(s * m) * 32767f).toInt().toShort())
                }
            }
        }
        curL = targetL
        curR = targetR
        // Pass through any trailing partial frame bytes untouched.
        while (inputBuffer.hasRemaining()) out.put(inputBuffer.get())
        out.flip()
    }

    override fun onReset() {
        curL = gain; curR = gain
    }
}
