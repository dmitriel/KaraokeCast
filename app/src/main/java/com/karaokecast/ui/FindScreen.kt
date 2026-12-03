package com.karaokecast.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.karaokecast.player.Karaoke

@Composable
fun FindScreen(vm: MainViewModel) {
    val f by vm.find.collectAsState()
    val ctx = LocalContext.current
    val focus = LocalFocusManager.current
    fun go() { focus.clearFocus(); vm.submit(f.query) }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = f.query,
            onValueChange = vm::onQueryChange,
            singleLine = true,
            placeholder = { Text("Search songs or paste a YouTube link") },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = {
                Row {
                    if (f.query.isNotEmpty()) IconButton(onClick = { vm.onQueryChange("") }) { Icon(Icons.Default.Clear, "Clear") }
                    else IconButton(onClick = {
                        val clip = (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                            .primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()
                        if (clip.isNullOrBlank()) vm.message("Clipboard is empty") else vm.submit(clip)
                    }) { Icon(Icons.Default.ContentPaste, "Paste link") }
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { go() }),
            modifier = Modifier.fillMaxWidth().padding(12.dp),
        )
        if (f.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        f.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp)) }

        if (f.results.isEmpty() && !f.loading) {
            Text(
                "Tip: add “karaoke” or “instrumental” to your search to get versions without the original singer. " +
                    "You can also share a video or playlist to KaraokeCast straight from the YouTube app.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(16.dp).alpha(0.7f),
            )
        }

        LazyColumn(Modifier.fillMaxSize()) {
            f.playlistTitle?.let { title ->
                item {
                    Card(Modifier.fillMaxWidth().padding(12.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(title, style = MaterialTheme.typography.titleMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
                                FilledTonalButton(onClick = { Karaoke.playAll(f.results); vm.tab.value = Tab.SING }) {
                                    Icon(Icons.Default.PlayArrow, null); Text("Play all")
                                }
                                OutlinedButton(onClick = { Karaoke.enqueue(f.results); vm.message("Added ${f.results.size} songs to the queue") }) {
                                    Icon(Icons.AutoMirrored.Filled.PlaylistAdd, null); Text("Queue")
                                }
                                OutlinedButton(onClick = { vm.requestDownload(f.results) }) {
                                    Icon(Icons.Default.Download, null); Text("All")
                                }
                            }
                        }
                    }
                }
            }
            items(f.results, key = { it.id }) { item ->
                VideoRow(item, onClick = { Karaoke.playNow(item); vm.tab.value = Tab.SING }) {
                    IconButton(onClick = { Karaoke.enqueue(listOf(item)); vm.message("Added to queue") }) {
                        Icon(Icons.AutoMirrored.Filled.PlaylistAdd, "Add to queue")
                    }
                    DownloadButton(item, vm)
                }
            }
        }
    }

    if (f.pendingChoiceUrl != null) {
        AlertDialog(
            onDismissRequest = vm::dismissChoice,
            title = { Text("Video or playlist?") },
            text = { Text("This link points to a video inside a playlist. What do you want to open?") },
            confirmButton = { TextButton(onClick = { vm.choose(playlist = true) }) { Text("Whole playlist") } },
            dismissButton = { TextButton(onClick = { vm.choose(playlist = false) }) { Text("Just this video") } },
        )
    }
}
