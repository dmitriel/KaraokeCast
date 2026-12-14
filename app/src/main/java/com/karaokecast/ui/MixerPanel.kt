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
import com.karaokecast.data.CastAudio
import com.karaokecast.data.MixSettings
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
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
    val micRunning by Karaoke.mic.running.collectAsState()
    val d = MixSettings()
    val tvSound = isCasting && mix.castAudio == CastAudio.TV

    if (isCasting) MixCard("TV sound", Icons.Default.Tv) {
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !tvSound, onClick = { Prefs.updateMix { it.copy(castAudio = CastAudio.MIX) } },
                label = { Text("Phone mixes") })
            FilterChip(selected = tvSound, onClick = { Prefs.updateMix { it.copy(castAudio = CastAudio.TV) } },
                label = { Text("TV plays the song") })
        }
        Text(
            if (tvSound) "The TV plays the song with its own sound. The phone only sends your voice (with EQ) to " +
                "its speakers, so it's a straight mic amplifier. The music level sets the TV volume. Streams often " +
                "come in 360p only when they include sound; downloaded songs keep their quality."
            else "The TV shows the picture silently. The phone mixes the song and your voice, with full control " +
                "over levels, balance and speakers.",
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.75f).padding(top = 4.dp),
        )
    }

    MixCard("Microphone", Icons.Default.Mic, trailing = {
        Switch(checked = mix.micEnabled, onCheckedChange = onMicToggle)
    }) {
        LevelMeter(if (micRunning) level else 0f, clipping)
        GainControl("Mic volume", mix.micGainDb, MixSettings.MIC_MIN_DB, MixSettings.MIC_MAX_DB, d.micGainDb) { v ->
            Prefs.updateMix { it.copy(micGainDb = v) }
        }
        BalanceControl("Mic balance", mix.micBalance) { v -> Prefs.updateMix { it.copy(micBalance = v) } }
        PercentControl("Echo", mix.micEcho, d.micEcho) { v -> Prefs.updateMix { it.copy(micEcho = v) } }
        VoiceEqControls(mix)
    }

    MixCard(if (tvSound) "Music (on the TV)" else "Music (video sound)", Icons.Default.MusicNote) {
        GainControl(if (tvSound) "TV volume" else "Music volume", mix.videoGainDb,
            MixSettings.VIDEO_MIN_DB, if (tvSound) 0f else MixSettings.VIDEO_MAX_DB, d.videoGainDb) { v ->
            Prefs.updateMix { it.copy(videoGainDb = v) }
        }
        if (!tvSound) BalanceControl("Music balance", mix.videoBalance) { v -> Prefs.updateMix { it.copy(videoBalance = v) } }
    }

    RoutingCard()

    if (isCasting) MixCard("TV picture sync", Icons.Default.Sync) {
        SyncControl(mix.syncOffsetMs) { v -> Prefs.updateMix { it.copy(syncOffsetMs = v) } }
    }

    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = {
            Prefs.updateMix { MixSettings(micEnabled = it.micEnabled, syncOffsetMs = it.syncOffsetMs, castAudio = it.castAudio) }
        }) { Text("Reset mixer") }
    }
}

/** Voice EQ: low cut plus three gentle bands that matter for singing. */
@Composable
private fun VoiceEqControls(mix: MixSettings) {
    var open by remember { mutableStateOf(false) }
    val flat = mix.eqBassDb == 0f && mix.eqPresenceDb == 0f && mix.eqAirDb == 0f
    Row(
        Modifier.fillMaxWidth().clickable { open = !open }.padding(top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Voice EQ", Modifier.weight(1f), fontWeight = FontWeight.Medium)
        Text(
            if (flat) "Flat" else "%+.0f / %+.0f / %+.0f dB".format(mix.eqBassDb, mix.eqPresenceDb, mix.eqAirDb),
            color = MaterialTheme.colorScheme.secondary,
        )
        Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, if (open) "Hide EQ" else "Show EQ")
    }
    if (!open) return
    val max = MixSettings.EQ_MAX_DB
    EqSlider("Bass (150 Hz)", "warmth; cut if boomy", mix.eqBassDb, max) { v -> Prefs.updateMix { it.copy(eqBassDb = v) } }
    EqSlider("Presence (2.5 kHz)", "clarity; cut if harsh", mix.eqPresenceDb, max) { v -> Prefs.updateMix { it.copy(eqPresenceDb = v) } }
    EqSlider("Air (8 kHz)", "sparkle; cut if hissy", mix.eqAirDb, max) { v -> Prefs.updateMix { it.copy(eqAirDb = v) } }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Low cut (80 Hz)")
            Text("Removes handling noise, pops and rumble", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.alpha(0.7f))
        }
        Switch(checked = mix.lowCut, onCheckedChange = { on -> Prefs.updateMix { it.copy(lowCut = on) } })
    }
    TextButton(onClick = {
        Prefs.updateMix { it.copy(eqBassDb = 0f, eqPresenceDb = 0f, eqAirDb = 0f) }
    }) { Text("Flat EQ") }
}

@Composable
private fun EqSlider(label: String, hint: String, valueDb: Float, max: Float, onChange: (Float) -> Unit) {
    Column(Modifier.padding(top = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f))
            Text("%+.1f dB".format(valueDb), fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.secondary,
                modifier = Modifier.clickable { onChange(0f) }.padding(4.dp))
        }
        Text(hint, style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.6f))
        Slider(value = valueDb, onValueChange = { onChange((it * 2).roundToInt() / 2f) }, valueRange = -max..max)
    }
}

@Composable
fun MixCard(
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
fun LevelMeter(level: Float, clipping: Boolean) {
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
