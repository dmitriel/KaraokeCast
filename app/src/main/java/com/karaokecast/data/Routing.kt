package com.karaokecast.data

import com.karaokecast.audio.AudioDevices
import org.json.JSONObject

/** One mic's settings. [gainDb] is a trim on top of the master mic volume. */
data class InputConfig(val enabled: Boolean = false, val gainDb: Float = 0f, val balance: Float = 0f)

/** One speaker's settings: what it plays, its level trim, and an extra music delay for lining it up. */
data class OutputConfig(
    val enabled: Boolean = false,
    val mic: Boolean = true,
    val music: Boolean = true,
    val gainDb: Float = 0f,
    val delayMs: Int = 0,
)

data class RoutingSettings(
    val inputs: Map<String, InputConfig> = mapOf(AudioDevices.DEFAULT to InputConfig(enabled = true)),
    val outputs: Map<String, OutputConfig> = mapOf(AudioDevices.DEFAULT to OutputConfig(enabled = true)),
) {
    fun input(key: String) = inputs[key] ?: InputConfig()
    fun output(key: String) = outputs[key] ?: OutputConfig()

    fun toJson(): String = JSONObject()
        .put("inputs", JSONObject().apply {
            inputs.forEach { (k, c) ->
                put(k, JSONObject().put("enabled", c.enabled).put("gainDb", c.gainDb.toDouble()).put("balance", c.balance.toDouble()))
            }
        })
        .put("outputs", JSONObject().apply {
            outputs.forEach { (k, c) ->
                put(k, JSONObject().put("enabled", c.enabled).put("mic", c.mic).put("music", c.music)
                    .put("gainDb", c.gainDb.toDouble()).put("delayMs", c.delayMs))
            }
        })
        .toString()

    companion object {
        const val TRIM_MIN_DB = -24f
        const val TRIM_MAX_DB = 12f
        const val DELAY_MAX_MS = 800

        fun fromJson(s: String?): RoutingSettings = runCatching {
            val j = JSONObject(s!!)
            val ins = j.getJSONObject("inputs")
            val outs = j.getJSONObject("outputs")
            RoutingSettings(
                inputs = ins.keys().asSequence().associateWith { k ->
                    ins.getJSONObject(k).let {
                        InputConfig(it.optBoolean("enabled"), it.optDouble("gainDb", 0.0).toFloat(), it.optDouble("balance", 0.0).toFloat())
                    }
                },
                outputs = outs.keys().asSequence().associateWith { k ->
                    outs.getJSONObject(k).let {
                        OutputConfig(
                            it.optBoolean("enabled"), it.optBoolean("mic", true), it.optBoolean("music", true),
                            it.optDouble("gainDb", 0.0).toFloat(), it.optInt("delayMs"),
                        )
                    }
                },
            )
        }.getOrDefault(RoutingSettings())
    }
}
