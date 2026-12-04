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
import android.os.Process
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.max

data class InputStatus(val active: Boolean, val level: Float = 0f, val clipping: Boolean = false, val note: String? = null)
data class OutputStatus(val active: Boolean, val note: String? = null)

/** Which mics go to which speakers. Device order decides which input paces the mixer. */
data class MixPlan(val inputs: List<AudioDev>, val outputs: List<AudioDev>) {
    /** Two plans are the same if they use the same physical devices. */
    val signature: String = (inputs.map { "i:${it.key}:${it.info?.id}" } + outputs.map { "o:${it.key}:${it.info?.id}" })
        .joinToString(",")
}

/**
 * Real-time voice mixer. Every enabled mic is recorded at the same time, given its own gain and
 * left/right balance, summed, then given the master gain/balance/echo. The mix is played on every
 * enabled output at once, each on its own low-latency AudioTrack with its own level. Android mixes
 * these tracks with the music player on each device.
 *
 * Threads: the first working mic paces the mixer. Every other mic and every output runs its own
 * thread, joined by small rings that drop old audio rather than build up delay.
 */
class LiveMixer(private val context: Context) {
    @Volatile var gain = 1f
    @Volatile var balance = 0f
    @Volatile var echo = 0f
    /** key -> (linear gain, balance) */
    @Volatile var inputParams: Map<String, Pair<Float, Float>> = emptyMap()
    /** key -> linear gain */
    @Volatile var outputParams: Map<String, Float> = emptyMap()

    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()
    private val _clipping = MutableStateFlow(false)
    val clipping: StateFlow<Boolean> = _clipping.asStateFlow()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()
    private val _inputStatus = MutableStateFlow<Map<String, InputStatus>>(emptyMap())
    val inputStatus: StateFlow<Map<String, InputStatus>> = _inputStatus.asStateFlow()
    private val _outputStatus = MutableStateFlow<Map<String, OutputStatus>>(emptyMap())
    val outputStatus: StateFlow<Map<String, OutputStatus>> = _outputStatus.asStateFlow()

    private var engine: Engine? = null
    private var plan: MixPlan? = null

    /** Starts, restarts or stops the mixer so it matches [newPlan] (null = mic off). */
    @Synchronized
    fun apply(newPlan: MixPlan?) {
        val p = newPlan?.takeIf { it.inputs.isNotEmpty() && it.outputs.isNotEmpty() }
        if (p?.signature == plan?.signature) return
        engine?.stop()
        engine = null
        plan = p
        if (p != null) engine = Engine(p).also { it.start() }
        else {
            _inputStatus.value = emptyMap()
            _outputStatus.value = emptyMap()
        }
    }

    private class In(val dev: AudioDev, val record: AudioRecord, val usesCallLink: Boolean) {
        val ring = FloatRing(16384)
        var thread: Thread? = null
        var curL = 0f
        var curR = 0f
        var peak = 0f
        @Volatile var failed = false
    }

    private class Out(val dev: AudioDev, val track: AudioTrack, frames: Int) {
        val ring = FloatRing(frames * 2 * 16)
        var thread: Thread? = null
        var cur = 1f
    }

    private inner class Engine(val plan: MixPlan) {
        @Volatile private var stopRequested = false
        private val main = Thread({ run() }, "LiveMixer")

        fun start() = main.start()

        fun stop() {
            stopRequested = true
            main.join(3000)
        }

        @SuppressLint("MissingPermission")
        private fun openInput(dev: AudioDev, sampleRate: Int, frames: Int): Pair<In?, String?> {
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
            return In(dev, rec, call) to null
        }

        private fun openOutput(dev: AudioDev, sampleRate: Int, frames: Int): Out? = runCatching {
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
            Out(dev, t, frames)
        }.getOrNull()

        private fun routedNote(dev: AudioDev, routedId: Int?, routedName: () -> String?): String? {
            val want = dev.info ?: return routedName()?.let { "Using $it" }
            if (routedId == null || routedId == want.id) return null
            return "Android is using ${routedName() ?: "another device"} instead; this phone may not allow it together with the others"
        }

        private fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val am = context.getSystemService(AudioManager::class.java)
            val sampleRate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
            val frames = (am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 256).coerceIn(64, 1024)

            val inStatus = HashMap<String, InputStatus>()
            val outStatus = HashMap<String, OutputStatus>()
            val inputs = ArrayList<In>()
            val outputs = ArrayList<Out>()
            try {
                for (d in plan.inputs) {
                    if (stopRequested) return
                    val (i, err) = openInput(d, sampleRate, frames)
                    if (i != null) inputs += i
                    inStatus[d.key] = InputStatus(active = i != null, note = err)
                }
                for (d in plan.outputs) {
                    val o = openOutput(d, sampleRate, frames)
                    if (o != null) outputs += o
                    outStatus[d.key] = OutputStatus(active = o != null, note = if (o == null) "Couldn't open this output" else null)
                }
                _inputStatus.value = HashMap(inStatus)
                _outputStatus.value = HashMap(outStatus)
                if (inputs.isEmpty() || outputs.isEmpty()) return

                inputs.forEach { it.record.startRecording() }
                outputs.forEach { it.track.play() }
                _running.value = true

                // Secondary mics: their own reader threads feeding rings.
                for (i in inputs.drop(1)) {
                    i.thread = Thread({
                        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                        val s = ShortArray(frames)
                        val f = FloatArray(frames)
                        while (!stopRequested) {
                            val n = i.record.read(s, 0, frames)
                            if (n < 0) { i.failed = true; break }
                            for (k in 0 until n) f[k] = s[k] / 32768f
                            i.ring.write(f, n)
                        }
                    }, "LiveMixer-in").also { it.start() }
                }
                // Outputs: writer threads, so a slow (e.g. Bluetooth) device can't stall the others.
                for (o in outputs) {
                    o.thread = Thread({
                        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                        val b = FloatArray(frames * 2)
                        while (!stopRequested) {
                            o.ring.trimTo(frames * 2 * 6) // never let more than ~6 blocks queue up
                            val n = o.ring.read(b, frames * 2, 50)
                            if (n <= 0) continue
                            val target = outputParams[o.dev.key] ?: 1f
                            val step = (target - o.cur) / (n / 2)
                            for (k in 0 until n / 2) {
                                o.cur += step
                                b[2 * k] *= o.cur
                                b[2 * k + 1] *= o.cur
                            }
                            o.cur = target
                            o.track.write(b, 0, n, AudioTrack.WRITE_BLOCKING)
                        }
                    }, "LiveMixer-out").also { it.start() }
                }

                val primary = inputs.first()
                val pcm = ShortArray(frames)
                val tmp = FloatArray(frames)
                val mix = FloatArray(frames * 2)
                val delayLen = (sampleRate * 0.18f).toInt() // 180 ms karaoke echo
                val delayL = FloatArray(delayLen)
                val delayR = FloatArray(delayLen)
                var dIdx = 0
                var mL = gain * Dsp.leftGain(balance)
                var mR = gain * Dsp.rightGain(balance)
                var meter = 0f
                var lastPost = 0L
                var clipUntil = 0L

                while (!stopRequested) {
                    val n = primary.record.read(pcm, 0, frames)
                    if (n <= 0) { if (n < 0) break else continue }
                    java.util.Arrays.fill(mix, 0, n * 2, 0f)
                    val params = inputParams
                    for ((idx, inp) in inputs.withIndex()) {
                        val got: Int
                        if (idx == 0) {
                            for (k in 0 until n) tmp[k] = pcm[k] / 32768f
                            got = n
                        } else {
                            inp.ring.trimTo(n * 3) // keep this mic's extra delay under ~3 blocks
                            got = inp.ring.read(tmp, n, 0)
                        }
                        val (g, b) = params[inp.dev.key] ?: (1f to 0f)
                        val tL = g * Dsp.leftGain(b)
                        val tR = g * Dsp.rightGain(b)
                        val sL = (tL - inp.curL) / n
                        val sR = (tR - inp.curR) / n
                        var peak = 0f
                        for (k in 0 until got) {
                            inp.curL += sL; inp.curR += sR
                            val x = tmp[k]
                            mix[2 * k] += x * inp.curL
                            mix[2 * k + 1] += x * inp.curR
                            peak = max(peak, abs(x * g))
                        }
                        inp.curL = tL; inp.curR = tR
                        inp.peak = max(peak, inp.peak * 0.85f)
                    }
                    // Master gain/balance, echo, limiter.
                    val tL = gain * Dsp.leftGain(balance)
                    val tR = gain * Dsp.rightGain(balance)
                    val sL = (tL - mL) / n
                    val sR = (tR - mR) / n
                    val e = echo
                    val echoMix = e * 0.6f
                    val feedback = e * 0.45f
                    var peak = 0f
                    for (k in 0 until n) {
                        mL += sL; mR += sR
                        val xl = mix[2 * k]
                        val xr = mix[2 * k + 1]
                        val dl = delayL[dIdx]
                        val dr = delayR[dIdx]
                        delayL[dIdx] = xl + dl * feedback
                        delayR[dIdx] = xr + dr * feedback
                        dIdx = if (dIdx + 1 == delayLen) 0 else dIdx + 1
                        val l = Dsp.softClip((xl + dl * echoMix) * mL)
                        val r = Dsp.softClip((xr + dr * echoMix) * mR)
                        mix[2 * k] = l
                        mix[2 * k + 1] = r
                        peak = max(peak, max(abs(l), abs(r)))
                    }
                    mL = tL; mR = tR
                    for (o in outputs) o.ring.write(mix, n * 2)

                    val now = System.nanoTime() / 1_000_000
                    meter = max(peak, meter * 0.85f)
                    if (peak > 0.85f) clipUntil = now + 600
                    if (now - lastPost > 100) {
                        lastPost = now
                        _level.value = meter
                        _clipping.value = now < clipUntil
                        for (i in inputs) {
                            val r = i.record.routedDevice
                            inStatus[i.dev.key] = InputStatus(
                                active = !i.failed, level = i.peak, clipping = i.peak > 0.85f,
                                note = if (i.failed) "Stopped: this phone can't record from it together with the others"
                                else routedNote(i.dev, r?.id) { r?.let { AudioDevices.labelOf(it, true) } },
                            )
                        }
                        for (o in outputs) {
                            val r = o.track.routedDevice
                            outStatus[o.dev.key] = OutputStatus(
                                active = true, note = routedNote(o.dev, r?.id) { r?.let { AudioDevices.labelOf(it, false) } },
                            )
                        }
                        _inputStatus.value = HashMap(inStatus)
                        _outputStatus.value = HashMap(outStatus)
                    }
                }
            } catch (e: Exception) {
                Log.e("LiveMixer", "mixer failed", e)
            } finally {
                stopRequested = true
                inputs.forEach { it.ring.close() }
                outputs.forEach { it.ring.close() }
                (inputs.mapNotNull { it.thread } + outputs.mapNotNull { it.thread }).forEach { runCatching { it.join(500) } }
                for (i in inputs) {
                    runCatching { i.record.stop() }
                    runCatching { i.record.release() }
                    if (i.usesCallLink) BluetoothCallAudio.release(context)
                }
                for (o in outputs) {
                    runCatching { o.track.pause(); o.track.flush() }
                    runCatching { o.track.release() }
                }
                _running.value = false
                _level.value = 0f
                _clipping.value = false
            }
        }
    }
}
