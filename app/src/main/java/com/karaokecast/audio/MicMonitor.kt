package com.karaokecast.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.max

enum class OutputRoute { SPEAKER, WIRED, BLUETOOTH, USB, OTHER, NONE }

/**
 * Real-time microphone amplifier: mic -> gain -> echo -> balance -> phone audio output.
 * It runs its own low-latency AudioTrack, which Android mixes with the music coming from
 * ExoPlayer. That keeps the voice delay to a few tens of milliseconds (on wired/USB output),
 * something that is impossible if the voice had to travel to the Chromecast.
 */
class MicMonitor(private val context: Context) {
    @Volatile var gain = 1f
    @Volatile var balance = 0f
    @Volatile var echo = 0f

    private val _level = MutableStateFlow(0f)
    /** Post-gain peak level 0..1 (decaying), for the meter. */
    val level: StateFlow<Float> = _level.asStateFlow()
    private val _clipping = MutableStateFlow(false)
    val clipping: StateFlow<Boolean> = _clipping.asStateFlow()
    private val _route = MutableStateFlow(OutputRoute.NONE)
    val route: StateFlow<OutputRoute> = _route.asStateFlow()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Volatile private var thread: Thread? = null
    @Volatile private var stopRequested = false

    @Synchronized
    fun start() {
        if (thread != null) return
        stopRequested = false
        thread = Thread({ loop() }, "MicMonitor").also { it.start() }
    }

    @Synchronized
    fun stop() {
        stopRequested = true
        thread?.join(500)
        thread = null
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val am = context.getSystemService(AudioManager::class.java)
        val sampleRate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
        val burst = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 256
        val frames = burst.coerceIn(64, 1024)

        val source = if (Build.VERSION.SDK_INT >= 29) MediaRecorder.AudioSource.VOICE_PERFORMANCE
        else MediaRecorder.AudioSource.MIC
        val recMin = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        var record: AudioRecord? = null
        var track: AudioTrack? = null
        try {
            record = try {
                AudioRecord(source, sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(recMin, frames * 2 * 2))
                    .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (e: Exception) { null } ?: AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(recMin, frames * 2 * 2),
            )
            val trackMin = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(max(trackMin, frames * 2 * 4 * 2))
                .build()
            track.addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener { updateRoute(it.routedDevice) }, null)

            val inBuf = ShortArray(frames)
            val outBuf = FloatArray(frames * 2)
            val delayLen = (sampleRate * 0.18f).toInt() // 180 ms karaoke echo
            val delay = FloatArray(delayLen)
            var dIdx = 0
            var curL = gain * Dsp.leftGain(balance)
            var curR = gain * Dsp.rightGain(balance)
            var meter = 0f
            var lastMeterPost = 0L
            var clipHoldUntil = 0L

            record.startRecording()
            track.play()
            updateRoute(track.routedDevice)
            _running.value = true

            while (!stopRequested) {
                val n = record.read(inBuf, 0, frames)
                if (n <= 0) continue
                val tL = gain * Dsp.leftGain(balance)
                val tR = gain * Dsp.rightGain(balance)
                val sL = (tL - curL) / n
                val sR = (tR - curR) / n
                val e = echo
                val echoMix = e * 0.6f
                val feedback = e * 0.45f
                var peak = 0f
                for (i in 0 until n) {
                    curL += sL; curR += sR
                    val x = inBuf[i] / 32768f
                    val d = delay[dIdx]
                    delay[dIdx] = x + d * feedback
                    dIdx = if (dIdx + 1 == delayLen) 0 else dIdx + 1
                    val v = x + d * echoMix
                    val l = Dsp.softClip(v * curL)
                    val r = Dsp.softClip(v * curR)
                    outBuf[2 * i] = l
                    outBuf[2 * i + 1] = r
                    peak = max(peak, max(abs(l), abs(r)))
                }
                curL = tL; curR = tR
                track.write(outBuf, 0, n * 2, AudioTrack.WRITE_BLOCKING)

                val now = System.nanoTime() / 1_000_000
                meter = max(peak, meter * 0.85f)
                if (peak > 0.85f) clipHoldUntil = now + 600
                if (now - lastMeterPost > 50) {
                    lastMeterPost = now
                    _level.value = meter
                    _clipping.value = now < clipHoldUntil
                }
            }
        } catch (e: Exception) {
            Log.e("MicMonitor", "mic loop failed", e)
        } finally {
            runCatching { record?.stop() }
            runCatching { record?.release() }
            runCatching { track?.stop() }
            runCatching { track?.release() }
            _running.value = false
            _level.value = 0f
            _clipping.value = false
            _route.value = OutputRoute.NONE
            synchronized(this) { if (thread === Thread.currentThread()) thread = null }
        }
    }

    private fun updateRoute(dev: AudioDeviceInfo?) {
        _route.value = when (dev?.type) {
            null -> OutputRoute.OTHER
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> OutputRoute.SPEAKER
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_AUX_LINE -> OutputRoute.WIRED
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> OutputRoute.BLUETOOTH
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> OutputRoute.USB
            else -> OutputRoute.OTHER
        }
    }
}
