package com.karaokecast.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.karaokecast.audio.AudioDev
import com.karaokecast.audio.AudioDevices
import com.karaokecast.audio.LatencyResult
import com.karaokecast.audio.LatencyState
import com.karaokecast.audio.LatencyTest
import com.karaokecast.data.Prefs
import com.karaokecast.player.Karaoke
import kotlin.math.roundToInt

/** Pick a mic and a speaker, play chirps, and show the measured voice delay. */
@Composable
fun LatencyDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val inputs by AudioDevices.inputs.collectAsState()
    val outputs by AudioDevices.outputs.collectAsState()
    val routing = Prefs.routing.collectAsState().value
    val state by LatencyTest.state.collectAsState()

    // Start with the first mic / mic-speaker currently in use.
    var inKey by remember { mutableStateOf(inputs.firstOrNull { routing.input(it.key).enabled }?.key ?: inputs.first().key) }
    var outKey by remember {
        mutableStateOf(outputs.firstOrNull { routing.output(it.key).let { c -> c.enabled && c.mic } }?.key ?: outputs.first().key)
    }
    val input = inputs.firstOrNull { it.key == inKey } ?: inputs.first()
    val output = outputs.firstOrNull { it.key == outKey } ?: outputs.first()

    val start = { Karaoke.runLatencyTest(input, output) }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) start() }
    val running = state is LatencyState.Running

    AlertDialog(
        onDismissRequest = { if (!running) { LatencyTest.reset(); onDismiss() } },
        title = { Text("Measure voice delay") },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                when (val s = state) {
                    is LatencyState.Running -> {
                        Text("Keep quiet for a few seconds…")
                        LinearProgressIndicator(progress = { s.step / s.total.toFloat() }, modifier = Modifier.fillMaxWidth())
                        Text(s.phase, style = MaterialTheme.typography.bodySmall)
                    }
                    is LatencyState.Done -> ResultView(s.result)
                    else -> {
                        if (state is LatencyState.Failed) Text((state as LatencyState.Failed).message, color = MaterialTheme.colorScheme.error)
                        Text("The app plays 6 short chirps on the speaker and listens for them with the mic. This " +
                            "measures exactly the delay you hear when you sing.", style = MaterialTheme.typography.bodySmall)
                        Text("Put the mic next to the speaker (or hold headphones against the mic). Don't wear " +
                            "headphones during the test, because the chirps are loud.",
                            style = MaterialTheme.typography.bodySmall, color = MeterYellow)
                        Text("Mic", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
                        inputs.forEach { d -> Choice(d, d.key == inKey) { inKey = d.key } }
                        Text("Speaker", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
                        outputs.forEach { d -> Choice(d, d.key == outKey) { outKey = d.key } }
                    }
                }
            }
        },
        confirmButton = {
            if (!running) Button(onClick = {
                val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (state is LatencyState.Done) LatencyTest.reset()
                else if (granted) start() else perm.launch(Manifest.permission.RECORD_AUDIO)
            }) { Text(if (state is LatencyState.Done) "Test another" else "Start test") }
        },
        dismissButton = {
            if (!running) TextButton(onClick = { LatencyTest.reset(); onDismiss() }) { Text("Close") }
        },
    )
}

@Composable
private fun Choice(d: AudioDev, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onClick)
        Text(d.label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ResultView(r: LatencyResult) {
    val ms = r.medianMs.roundToInt()
    val (verdict, color) = when {
        ms < 20 -> "Feels instant" to MeterGreen
        ms < 40 -> "Very good: barely noticeable" to MeterGreen
        ms < 70 -> "Usable over speakers; noticeable in headphones" to MeterYellow
        else -> "Distracting echo for singers" to MeterRed
    }
    Text("${r.input} → ${r.output}", style = MaterialTheme.typography.bodySmall)
    Text("$ms ms", fontSize = 44.sp, fontWeight = FontWeight.Bold, color = color)
    Text(verdict, color = color, fontWeight = FontWeight.SemiBold)
    Text("Heard ${r.heard} of ${r.chirps} chirps · varied by ${r.spreadMs.roundToInt()} ms",
        style = MaterialTheme.typography.bodySmall)
    Text("Each: " + r.samplesMs.joinToString(", ") { "${it.roundToInt()}" } + " ms",
        style = MaterialTheme.typography.bodySmall, color = Color.Gray)
    Text("Includes about 3 ms per metre between speaker and mic, and the app's ${"%.1f".format(r.blockMs)} ms speaker " +
        "buffer. A spread over ~10 ms means the delay is jumping around; try closing other apps.",
        style = MaterialTheme.typography.bodySmall)
}
