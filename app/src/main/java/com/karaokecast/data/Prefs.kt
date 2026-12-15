package com.karaokecast.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Everything the mixer needs. Gains are in dB, balance is -1 (left) .. +1 (right). */
data class MixSettings(
    val micEnabled: Boolean = false,
    val micGainDb: Float = 6f,
    val micBalance: Float = 0f,
    val micEcho: Float = 0.2f,
    val videoGainDb: Float = 0f,
    val videoBalance: Float = 0f,
    /** Shift of the phone's music audio relative to the TV picture (Cast only). + = music later. */
    val syncOffsetMs: Int = 0,
    /** Voice EQ in dB (bass shelf 150 Hz, presence 2.5 kHz, air shelf 8 kHz) and an 80 Hz low cut. */
    val eqBassDb: Float = 0f,
    val eqPresenceDb: Float = 0f,
    val eqAirDb: Float = 0f,
    val lowCut: Boolean = true,
    /** While casting: [CastAudio.MIX] = TV silent, phone mixes music + voice; [CastAudio.TV] = TV plays the song. */
    val castAudio: CastAudio = CastAudio.MIX,
) {
    companion object {
        const val MIC_MIN_DB = -20f
        const val MIC_MAX_DB = 30f
        const val VIDEO_MIN_DB = -30f
        const val VIDEO_MAX_DB = 12f
        const val SYNC_MAX_MS = 1500
        const val EQ_MAX_DB = 12f
    }
}

enum class CastAudio {
    /** The TV shows the picture only; the phone mixes the song with the voice (lowest voice delay, full control). */
    MIX,
    /** The TV plays the song with its own sound; the phone only amplifies the mic (with EQ) to its speakers. */
    TV,
}

data class AppSettings(
    val maxHeight: Int = 720,
    val warnSizeMb: Int = 500,
)

object Prefs {
    private lateinit var sp: SharedPreferences
    private val _mix = MutableStateFlow(MixSettings())
    val mix: StateFlow<MixSettings> = _mix.asStateFlow()
    private val _routing = MutableStateFlow(RoutingSettings())
    /** Which mics and speakers are used, and their per-device settings. */
    val routing: StateFlow<RoutingSettings> = _routing.asStateFlow()
    private val _app = MutableStateFlow(AppSettings())
    val app: StateFlow<AppSettings> = _app.asStateFlow()

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val d = MixSettings()
        _mix.value = MixSettings(
            micEnabled = false, // never auto-open the mic on launch
            micGainDb = sp.getFloat("micGainDb", d.micGainDb),
            micBalance = sp.getFloat("micBalance", d.micBalance),
            micEcho = sp.getFloat("micEcho", d.micEcho),
            videoGainDb = sp.getFloat("videoGainDb", d.videoGainDb),
            videoBalance = sp.getFloat("videoBalance", d.videoBalance),
            syncOffsetMs = sp.getInt("syncOffsetMs", d.syncOffsetMs),
            eqBassDb = sp.getFloat("eqBassDb", d.eqBassDb),
            eqPresenceDb = sp.getFloat("eqPresenceDb", d.eqPresenceDb),
            eqAirDb = sp.getFloat("eqAirDb", d.eqAirDb),
            lowCut = sp.getBoolean("lowCut", d.lowCut),
            castAudio = runCatching { CastAudio.valueOf(sp.getString("castAudio", null)!!) }.getOrDefault(d.castAudio),
        )
        _routing.value = RoutingSettings.fromJson(sp.getString("routing", null))
        val a = AppSettings()
        _app.value = AppSettings(
            maxHeight = sp.getInt("maxHeight", a.maxHeight),
            warnSizeMb = sp.getInt("warnSizeMb", a.warnSizeMb),
        )
    }

    fun updateMix(f: (MixSettings) -> MixSettings) {
        val m = f(_mix.value)
        _mix.value = m
        sp.edit()
            .putFloat("micGainDb", m.micGainDb)
            .putFloat("micBalance", m.micBalance)
            .putFloat("micEcho", m.micEcho)
            .putFloat("videoGainDb", m.videoGainDb)
            .putFloat("videoBalance", m.videoBalance)
            .putInt("syncOffsetMs", m.syncOffsetMs)
            .putFloat("eqBassDb", m.eqBassDb)
            .putFloat("eqPresenceDb", m.eqPresenceDb)
            .putFloat("eqAirDb", m.eqAirDb)
            .putBoolean("lowCut", m.lowCut)
            .putString("castAudio", m.castAudio.name)
            .apply()
    }

    fun updateRouting(f: (RoutingSettings) -> RoutingSettings) {
        val r = f(_routing.value)
        _routing.value = r
        sp.edit().putString("routing", r.toJson()).apply()
    }

    fun updateInput(key: String, f: (InputConfig) -> InputConfig) =
        updateRouting { r -> r.copy(inputs = r.inputs + (key to f(r.input(key)))) }

    fun updateOutput(key: String, f: (OutputConfig) -> OutputConfig) =
        updateRouting { r -> r.copy(outputs = r.outputs + (key to f(r.output(key)))) }

    /** Carries settings saved under an old device key ([new] to [old] pairs) over to the new key, once. */
    fun adoptLegacyKeys(inputs: List<Pair<String, String>>, outputs: List<Pair<String, String>>) {
        if (!::sp.isInitialized) return
        val r = _routing.value
        val ins = r.inputs.toMutableMap()
        val outs = r.outputs.toMutableMap()
        var changed = false
        for ((new, old) in inputs) if (new != old && new !in ins) ins.remove(old)?.let { ins[new] = it; changed = true }
        for ((new, old) in outputs) if (new != old && new !in outs) outs.remove(old)?.let { outs[new] = it; changed = true }
        if (changed) updateRouting { RoutingSettings(ins, outs) }
    }

    fun updateApp(f: (AppSettings) -> AppSettings) {
        val a = f(_app.value)
        _app.value = a
        sp.edit().putInt("maxHeight", a.maxHeight).putInt("warnSizeMb", a.warnSizeMb).apply()
    }
}
