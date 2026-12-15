package com.karaokecast.ui

import android.media.AudioDeviceInfo
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SettingsInputComponent
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.karaokecast.audio.AudioDev
import com.karaokecast.audio.AudioDevices
import com.karaokecast.audio.InputStatus
import com.karaokecast.audio.OutputStatus
import com.karaokecast.data.InputConfig
import com.karaokecast.data.OutputConfig
import com.karaokecast.data.Prefs
import com.karaokecast.data.RoutingSettings
import com.karaokecast.player.Karaoke
import kotlin.math.roundToInt

/**
 * Pick any number of mics and speakers at once. Each mic has its own level and balance;
 * each speaker chooses whether it plays the mic, the music or both, with its own level and
 * a music delay for lining up speakers that lag (e.g. Bluetooth).
 */
@Composable
fun RoutingCard() {
    val inputs by AudioDevices.inputs.collectAsState()
    val outputs by AudioDevices.outputs.collectAsState()
    val routing by Prefs.routing.collectAsState()
    val mix by Prefs.mix.collectAsState()
    val inStatus by Karaoke.mic.inputStatus.collectAsState()
    val outStatus by Karaoke.mic.outputStatus.collectAsState()

    MixCard("Mics & speakers", Icons.Default.SettingsInputComponent) {
        Text("Tick as many as you like; they all work at the same time.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.7f).padding(top = 2.dp))

        SubHeader("Mics")
        if (!mix.micEnabled) Hint(false, "Turn on Microphone above to use the mics.")
        inputs.forEach { dev -> InputRow(dev, routing.input(dev.key), inStatus[dev.key], mix.micEnabled) }
        val btMics = inputs.filter { it.needsCallMode && routing.input(it.key).enabled }
        if (btMics.isNotEmpty()) Hint(
            true,
            "A Bluetooth headset's mic only works in \"call mode\": while it's on, that headset plays " +
                "low-quality mono sound and its voice delay is high. For singing, prefer wired or USB mics.",
        )
        adapterMicHint(inputs, outputs)?.let { Hint(true, it) }
        val n = inputs.count { routing.input(it.key).enabled }
        if (n > 1) Hint(false, "Recording several mics at once depends on the phone. USB mics usually work together " +
            "with the phone's own mic. If a mic can't join, its status says so.")
        if (n == 0) Hint(true, "No mic selected.")

        HorizontalDivider(Modifier.padding(top = 10.dp))
        SubHeader("Speakers")
        outputs.forEach { dev -> OutputRow(dev, routing.output(dev.key), outStatus[dev.key], mix.micEnabled) }
        val casting by Karaoke.state.collectAsState()
        if (casting.isCasting && mix.castAudio == com.karaokecast.data.CastAudio.TV) Hint(false,
            "The TV is playing the song, so these speakers get your voice only (their Music setting is paused).")
        val enabled = outputs.filter { routing.output(it.key).enabled }
        if (enabled.isEmpty()) Hint(true, "No speaker selected: you won't hear anything.")
        if (enabled.any { it.isDefault } && enabled.size > 1) Hint(false,
            "\"Default output\" follows Android's own choice and may be one of the other speakers you ticked, " +
                "which would then play everything twice.")
        if (enabled.count { routing.output(it.key).music } > 1) Hint(false,
            "Speakers lag by different amounts. If the music on two speakers sounds like an echo, open that " +
                "speaker and adjust its music delay.")

        var showTest by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { showTest = true }, modifier = Modifier.padding(top = 8.dp)) {
            Icon(Icons.Default.Timer, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Measure voice delay")
        }
        if (showTest) LatencyDialog(onDismiss = { showTest = false })
        BatteryRow()
    }
}

@Composable
private fun SubHeader(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.secondary,
        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
}

@Composable
private fun Hint(warn: Boolean, text: String) {
    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
        Icon(if (warn) Icons.Default.Warning else Icons.Default.Info, null, Modifier.size(16.dp),
            tint = if (warn) MeterYellow else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun DeviceHeader(dev: AudioDev, checked: Boolean, onChecked: (Boolean) -> Unit, status: String?, statusWarn: Boolean) {
    Row(Modifier.fillMaxWidth().clickable { onChecked(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChecked)
        if (dev.isBluetooth) Icon(Icons.Default.Bluetooth, null, Modifier.size(16.dp).padding(end = 2.dp))
        Column(Modifier.weight(1f)) {
            Text(dev.label, fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal)
            status?.let {
                Text(it, style = MaterialTheme.typography.labelSmall,
                    color = if (statusWarn) MeterYellow else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun InputRow(dev: AudioDev, cfg: InputConfig, st: InputStatus?, micOn: Boolean) {
    val status = when {
        !cfg.enabled || !micOn -> null
        st == null -> "Starting…"
        st.note != null -> st.note
        st.active -> if (st.fastPath) "Live · fast path" else "Live"
        else -> "Not available"
    }
    DeviceHeader(dev, cfg.enabled, { on -> Prefs.updateInput(dev.key) { it.copy(enabled = on) } },
        status, statusWarn = st?.note != null || st?.active == false)
    if (!cfg.enabled) return
    Column(Modifier.padding(start = 12.dp)) {
        if (micOn && st?.active == true) LevelMeter(st.level, st.clipping)
        GainControl("Level", cfg.gainDb, RoutingSettings.TRIM_MIN_DB, RoutingSettings.TRIM_MAX_DB, 0f) { v ->
            Prefs.updateInput(dev.key) { it.copy(gainDb = v) }
        }
        BalanceControl("Balance", cfg.balance) { v -> Prefs.updateInput(dev.key) { it.copy(balance = v) } }
    }
}

@Composable
private fun OutputRow(dev: AudioDev, cfg: OutputConfig, st: OutputStatus?, micOn: Boolean) {
    val status = when {
        !cfg.enabled -> null
        !cfg.mic && !cfg.music -> "Plays nothing: choose Mic and/or Music"
        cfg.mic && micOn && st?.note != null -> st.note
        cfg.mic && dev.isBluetooth -> "Bluetooth: voice will be ~150–300 ms late"
        cfg.mic && dev.isPhoneSpeaker -> "Keep the mic away from the phone to avoid howling"
        else -> null
    }
    DeviceHeader(dev, cfg.enabled, { on -> Prefs.updateOutput(dev.key) { it.copy(enabled = on) } },
        status, statusWarn = status != null)
    if (!cfg.enabled) return
    Column(Modifier.padding(start = 12.dp)) {
        if (cfg.mic && micOn && st?.active == true) Text(
            buildList {
                add(if (st.fastPath) "Fast path" else "Shared path")
                add("buffer %.1f ms".format(st.bufferMs))
                if (st.latencyMs >= 0) add("output ~%.0f ms".format(st.latencyMs))
                if (st.underruns > 0) add("${st.underruns} glitches")
            }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.7f),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = cfg.mic, onClick = { Prefs.updateOutput(dev.key) { it.copy(mic = !it.mic) } },
                label = { Text("Mic") })
            FilterChip(selected = cfg.music, onClick = { Prefs.updateOutput(dev.key) { it.copy(music = !it.music) } },
                label = { Text("Music") })
        }
        GainControl("Level", cfg.gainDb, RoutingSettings.TRIM_MIN_DB, RoutingSettings.TRIM_MAX_DB, 0f) { v ->
            Prefs.updateOutput(dev.key) { it.copy(gainDb = v) }
        }
        if (cfg.music) DelayControl(cfg.delayMs) { v -> Prefs.updateOutput(dev.key) { it.copy(delayMs = v) } }
    }
}

@Composable
private fun DelayControl(ms: Int, onChange: (Int) -> Unit) {
    val max = RoutingSettings.DELAY_MAX_MS
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Music delay", Modifier.weight(1f))
        Text("${if (ms > 0) "+" else ""}$ms ms", fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.secondary, modifier = Modifier.clickable { onChange(0) }.padding(4.dp))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onChange((ms - 10).coerceAtLeast(-max)) }) { Icon(Icons.Default.Remove, "Earlier") }
        Slider(value = ms.toFloat(), onValueChange = { onChange((it / 10).roundToInt() * 10) },
            valueRange = -max.toFloat()..max.toFloat(), modifier = Modifier.weight(1f))
        IconButton(onClick = { onChange((ms + 10).coerceAtMost(max)) }) { Icon(Icons.Default.Add, "Later") }
    }
}

/** Shows whether Android may throttle the app in the background, with a button to lift it. */
@Composable
private fun BatteryRow() {
    val ctx = LocalContext.current
    var unrestricted by remember { mutableStateOf(isUnrestricted(ctx)) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) unrestricted = isUnrestricted(ctx) }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    if (unrestricted) return
    Hint(true, "Battery optimization is on: Android may slow the app down with the screen off, causing dropouts.")
    OutlinedButton(onClick = { requestUnrestricted(ctx) }) { Text("Allow unrestricted battery use") }
}

/** Explains the usual reasons a 3.5 mm / USB-C adapter shows up as a speaker but not as a mic. */
private fun adapterMicHint(inputs: List<AudioDev>, outputs: List<AudioDev>): String? {
    val usbTypes = setOf(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY)
    val usbOut = outputs.any { it.type in usbTypes }
    val usbIn = inputs.any { it.type in usbTypes }
    val wiredOut = outputs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
    val wiredIn = inputs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
    return when {
        usbOut && !usbIn -> "The USB-C adapter is connected, but Android reports no mic on it. Many adapters only " +
            "offer a mic when one is plugged in at connection time. Plug the mic into the adapter first, then plug " +
            "the adapter into the phone. The mic needs a 4-pole TRRS plug (CTIA wiring). 3-pole TRS mics need a " +
            "TRRS adapter or splitter."
        wiredOut && !wiredIn -> "Android sees headphones but no mic on the headphone jack or analog adapter. The mic " +
            "needs a 4-pole TRRS plug (CTIA). Low-impedance (dynamic) mics often aren't detected; use a TRRS " +
            "adapter or splitter with a mic input, then replug."
        else -> null
    }
}
