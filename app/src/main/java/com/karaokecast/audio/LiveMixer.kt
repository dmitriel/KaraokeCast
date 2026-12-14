package com.karaokecast.audio

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class InputStatus(
    val active: Boolean,
    val level: Float = 0f,
    val clipping: Boolean = false,
    val note: String? = null,
    /** Android's fastest (MMAP exclusive) path. */
    val fastPath: Boolean = false,
)

data class OutputStatus(
    val active: Boolean,
    val note: String? = null,
    val fastPath: Boolean = false,
    val bufferMs: Float = 0f,
    /** Output latency reported by Android for this device, -1 if unknown. */
    val latencyMs: Float = -1f,
    val underruns: Int = 0,
)

data class VoiceEq(val bassDb: Float = 0f, val presenceDb: Float = 0f, val airDb: Float = 0f, val lowCut: Boolean = false)

/** Which mics go to which speakers. The first output drives the timing. */
data class MixPlan(val inputs: List<AudioDev>, val outputs: List<AudioDev>) {
    /** Two plans are the same if they use the same physical devices. */
    val signature: String = (inputs.map { "i:${it.key}:${it.info?.id}" } + outputs.map { "o:${it.key}:${it.info?.id}" })
        .joinToString(",")
}

/**
 * Kotlin side of the live voice mixer. The audio runs in C++ on Oboe (see Engine.cpp): every
 * enabled mic and speaker at once, with per-device level/balance, master gain/balance and echo.
 * This class picks the devices, connects Bluetooth mics' call link, pushes settings down and
 * polls levels/status back up for the UI.
 */
class LiveMixer(private val context: Context) {
    @Volatile var gain = 1f
        set(v) { field = v; pushMaster() }
    @Volatile var balance = 0f
        set(v) { field = v; pushMaster() }
    @Volatile var echo = 0f
        set(v) { field = v; pushMaster() }
    /** Voice EQ (bass, presence, air in dB) and low cut. */
    @Volatile var eq: VoiceEq = VoiceEq()
        set(v) { field = v; pushMaster() }
    /** key -> (linear gain, balance) */
    @Volatile var inputParams: Map<String, Pair<Float, Float>> = emptyMap()
        set(v) { field = v; pushInputs() }
    /** key -> linear gain */
    @Volatile var outputParams: Map<String, Float> = emptyMap()
        set(v) { field = v; pushOutputs() }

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

    private var plan: MixPlan? = null
    /** Devices actually handed to the engine, in engine index order. */
    @Volatile private var engineInputs: List<AudioDev> = emptyList()
    @Volatile private var engineOutputs: List<AudioDev> = emptyList()
    private var bluetoothLinks = 0
    private var poller: Thread? = null
    @Volatile private var polling = false

    /** Starts, restarts or stops the mixer so it matches [newPlan] (null = mic off). May block briefly. */
    @Synchronized
    fun apply(newPlan: MixPlan?) {
        val p = newPlan?.takeIf { it.inputs.isNotEmpty() && it.outputs.isNotEmpty() }
        if (p?.signature == plan?.signature) return
        stopEngine()
        plan = p
        if (p == null) {
            _inputStatus.value = emptyMap()
            _outputStatus.value = emptyMap()
            return
        }
        val inNotes = HashMap<String, InputStatus>()
        val usable = ArrayList<AudioDev>()
        for (d in p.inputs) {
            if (d.needsCallMode) {
                if (BluetoothCallAudio.acquire(context, d.info!!)) bluetoothLinks++
                else { inNotes[d.key] = InputStatus(false, note = "Couldn't connect to the Bluetooth mic"); continue }
            }
            usable += d
        }
        _inputStatus.value = inNotes
        if (usable.isEmpty()) { releaseBluetooth(); return }

        val sr = NativeAudio.nativeOpen(
            usable.map { it.info?.id ?: 0 }.toIntArray(),
            usable.map { it.needsCallMode }.toBooleanArray(),
            p.outputs.map { it.info?.id ?: 0 }.toIntArray(),
        )
        if (sr == 0) {
            _inputStatus.value = inNotes + usable.associate { it.key to InputStatus(false, note = "Couldn't open the audio devices") }
            _outputStatus.value = p.outputs.associate { it.key to OutputStatus(false, note = "Couldn't open the audio devices") }
            releaseBluetooth()
            return
        }
        engineInputs = usable
        engineOutputs = p.outputs
        pushMaster(); pushInputs(); pushOutputs()
        if (!NativeAudio.nativeStart()) {
            stopEngine()
            _outputStatus.value = p.outputs.associate { it.key to OutputStatus(false, note = "Couldn't start audio") }
            return
        }
        _running.value = true
        polling = true
        poller = Thread({ pollLoop(inNotes) }, "LiveMixer-status").also { it.start() }
    }

    private fun stopEngine() {
        polling = false
        poller?.join(500)
        poller = null
        if (engineOutputs.isNotEmpty()) NativeAudio.nativeStop()
        engineInputs = emptyList()
        engineOutputs = emptyList()
        releaseBluetooth()
        _running.value = false
        _level.value = 0f
        _clipping.value = false
    }

    private fun releaseBluetooth() {
        repeat(bluetoothLinks) { BluetoothCallAudio.release(context) }
        bluetoothLinks = 0
    }

    private fun pollLoop(inNotes: Map<String, InputStatus>) {
        while (polling) {
            val st = EngineStatus.parse(NativeAudio.nativeStatus())
            val ins = engineInputs
            val outs = engineOutputs
            if (!polling) break
            _running.value = st.running
            _level.value = st.masterLevel
            _clipping.value = st.clipping
            _inputStatus.value = inNotes + ins.zip(st.inputs).associate { (d, s) ->
                d.key to InputStatus(
                    active = s.active, level = s.level, clipping = s.level > 0.85f, fastPath = s.exclusive,
                    note = when {
                        !s.active -> "Not available (disconnected, busy, or not allowed together with the others)"
                        else -> routedNote(d, s.deviceId)
                    },
                )
            }
            _outputStatus.value = outs.zip(st.outputs).associate { (d, s) ->
                d.key to OutputStatus(
                    active = s.active, fastPath = s.exclusive, latencyMs = s.latencyMs, underruns = s.xruns,
                    bufferMs = if (st.sampleRate > 0) s.bufferFrames * 1000f / st.sampleRate else 0f,
                    note = when {
                        !st.running -> "Stopped: the main speaker was disconnected"
                        !s.active -> "Not available (disconnected or busy)"
                        else -> routedNote(d, s.deviceId)
                    },
                )
            }
            Thread.sleep(100)
        }
    }

    private fun routedNote(dev: AudioDev, routedId: Int): String? {
        val want = dev.info ?: return null
        if (routedId == 0 || routedId == want.id) return null
        val name = (AudioDevices.inputs.value + AudioDevices.outputs.value).firstOrNull { it.info?.id == routedId }?.label
        return "Android is using ${name ?: "another device"} instead; this phone may not allow it together with the others"
    }

    private fun pushMaster() {
        if (engineOutputs.isEmpty()) return
        NativeAudio.nativeSetMaster(gain, balance, echo)
        eq.let { NativeAudio.nativeSetEq(it.bassDb, it.presenceDb, it.airDb, it.lowCut) }
    }

    private fun pushInputs() {
        engineInputs.forEachIndexed { i, d ->
            val (g, b) = inputParams[d.key] ?: (1f to 0f)
            NativeAudio.nativeSetInput(i, g, b)
        }
    }

    private fun pushOutputs() {
        engineOutputs.forEachIndexed { o, d -> NativeAudio.nativeSetOutput(o, outputParams[d.key] ?: 1f) }
    }
}
