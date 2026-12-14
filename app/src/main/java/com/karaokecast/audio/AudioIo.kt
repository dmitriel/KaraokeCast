package com.karaokecast.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import kotlin.math.max

class OpenedInput(val record: AudioRecord, val usesCallLink: Boolean)

/**
 * Opens mics and speakers the same way everywhere (sample rate, block size, low-latency flags),
 * so the latency test measures exactly the path the live mixer uses.
 */
object AudioIo {
    /** Most blocks allowed to wait in an output queue before old audio is dropped. */
    const val OUT_QUEUE_BLOCKS = 6

    /** (sample rate, frames per block) native to this phone's audio output. */
    fun params(context: Context): Pair<Int, Int> {
        val am = context.getSystemService(AudioManager::class.java)
        val sampleRate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        val frames = (am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 256).coerceIn(64, 1024)
        return sampleRate to frames
    }

    @SuppressLint("MissingPermission")
    fun openInput(context: Context, dev: AudioDev, sampleRate: Int, frames: Int): Pair<OpenedInput?, String?> {
        var call = false
        if (dev.needsCallMode) {
            call = BluetoothCallAudio.acquire(context, dev.info!!)
            if (!call) return null to "Couldn't connect to the Bluetooth mic"
        }
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val source = when {
            dev.isBluetooth -> MediaRecorder.AudioSource.MIC
            Build.VERSION.SDK_INT >= 29 -> MediaRecorder.AudioSource.VOICE_PERFORMANCE
            else -> MediaRecorder.AudioSource.MIC
        }
        fun build(src: Int) = runCatching {
            AudioRecord.Builder()
                .setAudioSource(src)
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
                )
                .setBufferSizeInBytes(max(minBuf, frames * 2 * 4))
                .build()
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull()
        val rec = build(source) ?: build(MediaRecorder.AudioSource.MIC)
        if (rec == null) {
            if (call) BluetoothCallAudio.release(context)
            return null to "Couldn't open this mic (another app may be using it)"
        }
        dev.info?.let { rec.preferredDevice = it }
        return OpenedInput(rec, call) to null
    }

    fun openOutput(dev: AudioDev, sampleRate: Int, frames: Int): AudioTrack? = runCatching {
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(sampleRate).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
            )
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(max(minBuf, frames * 2 * 4 * 2))
            .build()
        dev.info?.let { t.preferredDevice = it }
        t
    }.getOrNull()
}
