package com.karaokecast.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.karaokecast.audio.Dsp
import com.karaokecast.audio.OutputRoute
import com.karaokecast.data.MixSettings
import com.karaokecast.data.Prefs
import com.karaokecast.player.Karaoke
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

@Composable
fun MixerPanel(isCasting: Boolean, onMicToggle: (Boolean) -> Unit) {
    val mix by Prefs.mix.collectAsState()
    val level by Karaoke.mic.level.collectAsState()
    val clipping by Karaoke.mic.clipping.collectAsState()
    val route by Karaoke.mic.route.collectAsState()
    val micRunning by Karaoke.mic.running.collectAsState()
    val d = MixSettings()

    MixCard("Microphone", Icons.Default.Mic, trailing = {
        Switch(checked = mix.micEnabled, onCheckedChange = onMicToggle)
    }) {
        LevelMeter(if (micRunning) level else 0f, clipping)
        GainControl("Mic volume", mix.micGainDb, MixSettings.MIC_MIN_DB, MixSettings.MIC_MAX_DB, d.micGainDb) { v ->
            Prefs.updateMix { it.copy(micGainDb = v) }
        }
        BalanceControl("Mic balance", mix.micBalance) { v -> Prefs.updateMix { it.copy(micBalance = v) } }
        PercentControl("Echo", mix.micEcho, d.micEcho) { v -> Prefs.updateMix { it.copy(micEcho = v) } }
        if (micRunning) RouteHint(route)
    }

    MixCard("Music (video sound)", Icons.Default.MusicNote) {
        GainControl("Music volume", mix.videoGainDb, MixSettings.VIDEO_MIN_DB, MixSettings.VIDEO_MAX_DB, d.videoGainDb) { v ->
            Prefs.updateMix { it.copy(videoGainDb = v) }
        }
        BalanceControl("Music balance", mix.videoBalance) { v -> Prefs.updateMix { it.copy(videoBalance = v) } }
    }

    if (isCasting) MixCard("TV picture sync", Icons.Default.Sync) {
        SyncControl(mix.syncOffsetMs) { v -> Prefs.updateMix { it.copy(syncOffsetMs = v) } }
    }

    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = {
            Prefs.updateMix { MixSettings(micEnabled = it.micEnabled, syncOffsetMs = it.syncOffsetMs) }
        }) { Text("Reset mixer") }
    }
}

@Composable
private fun MixCard(
    title: String,
    icon: ImageVector,
    trailing: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                trailing()
            }
            content()
        }
    }
}

private fun dbLabel(db: Float): String {
    val pct = (Dsp.dbToLinear(db) * 100).roundToInt()
    val sign = if (db > 0.05f) "+" else ""
    return "$sign${"%.1f".format(db)} dB · $pct%"
}

/** Big slider in dB, with -/+ 1 dB buttons; tap the value to reset. */
@Composable
fun GainControl(label: String, valueDb: Float, min: Float, max: Float, default: Float, onChange: (Float) -> Unit) {
    Column(Modifier.padding(top = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f))
            Text(
                dbLabel(valueDb), fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.clickable { onChange(default) }.padding(4.dp),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { onChange((valueDb - 1f).coerceAtLeast(min)) }) { Icon(Icons.Default.Remove, "Quieter") }
            Slider(
                value = valueDb, onValueChange = { onChange((it * 2).roundToInt() / 2f) },
                valueRange = min..max, modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { onChange((valueDb + 1f).coerceAtMost(max)) }) { Icon(Icons.Default.Add, "Louder") }
        }
    }
}

/** Left/right balance; snaps to centre, tap the value to centre. */
@Composable
fun BalanceControl(label: String, value: Float, onChange: (Float) -> Unit) {
    val text = when {
        abs(value) < 0.01f -> "Center"
        value < 0 -> "L ${(abs(value) * 100).roundToInt()}%"
        else -> "R ${(value * 100).roundToInt()}%"
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f))
            Text(text, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.clickable { onChange(0f) }.padding(4.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("L", Modifier.width(48.dp).padding(start = 18.dp), fontWeight = FontWeight.Bold)
            Slider(
                value = value,
                onValueChange = { v -> onChange(if (abs(v) < 0.06f) 0f else (v * 100).roundToInt() / 100f) },
                valueRange = -1f..1f, modifier = Modifier.weight(1f),
            )
            Text("R", Modifier.width(48.dp).padding(start = 18.dp), fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PercentControl(label: String, value: Float, default: Float, onChange: (Float) -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f))
            Text(if (value < 0.01f) "Off" else "${(value * 100).roundToInt()}%",
                fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.clickable { onChange(default) }.padding(4.dp))
        }
        Slider(value = value, onValueChange = { onChange((it * 100).roundToInt() / 100f) },
            modifier = Modifier.padding(horizontal = 48.dp))
    }
}

@Composable
private fun SyncControl(offsetMs: Int, onChange: (Int) -> Unit) {
    val max = MixSettings.SYNC_MAX_MS
    Text(
        "Hear the music before the singer's lips move on TV? Press +. Music late? Press −.",
        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Music delay", Modifier.weight(1f))
        Text("${if (offsetMs > 0) "+" else ""}$offsetMs ms", fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.secondary, modifier = Modifier.clickable { onChange(0) }.padding(4.dp))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onChange((offsetMs - 20).coerceAtLeast(-max)) }) { Icon(Icons.Default.Remove, "Earlier") }
        Slider(
            value = offsetMs.toFloat(), onValueChange = { onChange(((it / 10).roundToInt() * 10)) },
            valueRange = -max.toFloat()..max.toFloat(), modifier = Modifier.weight(1f),
        )
        IconButton(onClick = { onChange((offsetMs + 20).coerceAtMost(max)) }) { Icon(Icons.Default.Add, "Later") }
    }
}

@Composable
private fun LevelMeter(level: Float, clipping: Boolean) {
    // dB scale: -48 dBFS .. 0 dBFS
    val frac = if (level <= 0f) 0f else ((20 * log10(level) + 48f) / 48f).coerceIn(0f, 1f)
    val color = when {
        clipping || frac > 0.95f -> MeterRed
        frac > 0.8f -> MeterYellow
        else -> MeterGreen
    }
    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(5.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(frac).background(color))
        }
        Text(
            if (clipping) "  TOO LOUD" else "  level",
            style = MaterialTheme.typography.labelSmall,
            color = if (clipping) MeterRed else Color.Unspecified,
        )
    }
}

@Composable
private fun RouteHint(route: OutputRoute) {
    val (warn, text) = when (route) {
        OutputRoute.BLUETOOTH -> true to "Bluetooth adds 150–300 ms delay to your voice. For real karaoke use a wired speaker/headphones or a USB audio adapter."
        OutputRoute.SPEAKER -> true to "Phone speaker: keep the mic away from it to avoid howling. A wired or USB speaker works best."
        OutputRoute.WIRED, OutputRoute.USB -> false to "Low-latency output: voice delay is minimal."
        else -> return
    }
    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.Top) {
        Icon(
            if (warn) Icons.Default.Warning else Icons.Default.Info, null,
            Modifier.size(18.dp), tint = if (warn) MeterYellow else MeterGreen,
        )
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}
