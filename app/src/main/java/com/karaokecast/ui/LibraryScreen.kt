package com.karaokecast.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import com.karaokecast.data.Prefs
import com.karaokecast.download.DlState
import com.karaokecast.download.Downloads
import com.karaokecast.download.LocalMedia
import com.karaokecast.player.Karaoke
import kotlin.math.roundToInt

val QUALITIES = listOf(360, 480, 720, 1080)
private val WARN_STEPS = listOf(100, 250, 500, 1000, 2000, 5000)

@Composable
fun LibraryScreen(vm: MainViewModel) {
    val library by Downloads.library.collectAsState()
    val active by Downloads.active.collectAsState()
    val app by Prefs.app.collectAsState()
    var confirmDelete by remember { mutableStateOf<LocalMedia?>(null) }
    var confirmDeleteAll by remember { mutableStateOf(false) }
    val used = library.sumOf { it.sizeBytes }

    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Text(
                "Downloads: ${library.size} songs · ${formatBytes(used)} used · ${formatBytes(Downloads.freeBytes())} free",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp).alpha(0.8f),
            )
        }
        if (active.isNotEmpty()) {
            item { SectionTitle("In progress") }
            items(active, key = { "dl-" + it.item.id }) { st ->
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(st.item.title, Modifier.weight(1f), maxLines = 1, style = MaterialTheme.typography.bodyMedium)
                        if (st is DlState.Failed) {
                            IconButton(onClick = { vm.requestDownload(listOf(st.item)) }) { Icon(Icons.Default.Refresh, "Retry") }
                        }
                        IconButton(onClick = { Downloads.cancel(st.item.id) }) { Icon(Icons.Default.Close, "Cancel") }
                    }
                    when (st) {
                        is DlState.Running -> {
                            LinearProgressIndicator(progress = { st.fraction }, modifier = Modifier.fillMaxWidth())
                            Text("${(st.fraction * 100).roundToInt()}% · ${formatBytes(st.done)} of ${formatBytes(st.total)}",
                                style = MaterialTheme.typography.labelSmall)
                        }
                        is DlState.Queued -> Text("Waiting…", style = MaterialTheme.typography.labelSmall)
                        is DlState.Failed -> Text("Failed: ${st.error}", color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        item {
            Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Downloaded", Modifier.weight(1f))
                if (library.isNotEmpty()) FilledTonalButton(onClick = {
                    Karaoke.playAll(library.map { it.item }); vm.tab.value = Tab.SING
                }) { Icon(Icons.Default.PlayArrow, null); Text("Play all") }
            }
        }
        if (library.isEmpty()) item {
            Text("Nothing downloaded yet. Use the download button next to any song or playlist to sing without buffering (or without internet).",
                Modifier.padding(horizontal = 16.dp).alpha(0.7f), style = MaterialTheme.typography.bodySmall)
        }
        items(library, key = { "lib-" + it.item.id }) { lm ->
            VideoRow(lm.item, extra = "${lm.height}p · ${formatBytes(lm.sizeBytes)}",
                onClick = { Karaoke.playNow(lm.item); vm.tab.value = Tab.SING }) {
                IconButton(onClick = { Karaoke.enqueue(listOf(lm.item)); vm.message("Added to queue") }) {
                    Icon(Icons.AutoMirrored.Filled.PlaylistAdd, "Add to queue")
                }
                IconButton(onClick = { confirmDelete = lm }) { Icon(Icons.Default.Delete, "Delete") }
            }
        }

        item {
            HorizontalDivider(Modifier.padding(top = 16.dp))
            SectionTitle("Settings")
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text("Video quality (download & streaming)")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QUALITIES.forEach { h ->
                        FilterChip(selected = app.maxHeight == h, onClick = { Prefs.updateApp { it.copy(maxHeight = h) } },
                            label = { Text("${h}p") })
                    }
                }
                Text("Roughly per 4-minute song: 360p ≈ 15 MB, 480p ≈ 25 MB, 720p ≈ 45 MB, 1080p ≈ 90 MB",
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.7f))

                val idx = WARN_STEPS.indexOfFirst { it >= app.warnSizeMb }.let { if (it < 0) WARN_STEPS.lastIndex else it }
                Text("Warn before downloads larger than ${formatBytes(app.warnSizeMb * 1024L * 1024L)}",
                    modifier = Modifier.padding(top = 16.dp))
                Slider(
                    value = idx.toFloat(),
                    onValueChange = { v -> Prefs.updateApp { it.copy(warnSizeMb = WARN_STEPS[v.roundToInt()]) } },
                    valueRange = 0f..WARN_STEPS.lastIndex.toFloat(),
                    steps = WARN_STEPS.size - 2,
                )
                if (library.isNotEmpty()) TextButton(onClick = { confirmDeleteAll = true }) {
                    Text("Delete all downloads", color = MaterialTheme.colorScheme.error)
                }
                Text(
                    "How it works: the TV shows the video (muted) through Chromecast while your phone plays the " +
                        "song's sound mixed with your microphone, so your voice has no Cast delay. Connect the phone " +
                        "to a speaker (wired or USB is best) or to the TV's audio input.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(vertical = 16.dp).alpha(0.7f),
                )
            }
        }
    }

    confirmDelete?.let { lm ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete download?") },
            text = { Text("${lm.item.title} (${formatBytes(lm.sizeBytes)})") },
            confirmButton = { TextButton(onClick = { Downloads.delete(lm.item.id); confirmDelete = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
    if (confirmDeleteAll) AlertDialog(
        onDismissRequest = { confirmDeleteAll = false },
        title = { Text("Delete all downloads?") },
        text = { Text("${library.size} songs, ${formatBytes(used)}") },
        confirmButton = { TextButton(onClick = { Downloads.deleteAll(); confirmDeleteAll = false }) { Text("Delete all") } },
        dismissButton = { TextButton(onClick = { confirmDeleteAll = false }) { Text("Cancel") } },
    )
}

@Composable
private fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 10.dp))
}
