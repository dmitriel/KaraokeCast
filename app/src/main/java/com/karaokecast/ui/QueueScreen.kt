package com.karaokecast.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.karaokecast.player.Karaoke

@Composable
fun QueueScreen(vm: MainViewModel) {
    val s by Karaoke.state.collectAsState()
    if (s.queue.isEmpty()) {
        Text("The queue is empty. Add songs from the Find or Library tab.", Modifier.padding(24.dp))
        return
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("${s.queue.size} songs", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { vm.requestDownload(s.queue) }) { Icon(Icons.Default.Download, null); Text("Download all") }
            TextButton(onClick = { Karaoke.clearQueue() }) { Text("Clear") }
        }
        LazyColumn {
            itemsIndexed(s.queue) { i, item ->
                VideoRow(
                    item,
                    highlight = i == s.index,
                    extra = if (i == s.index) "now playing" else null,
                    onClick = { Karaoke.jumpTo(i); vm.tab.value = Tab.SING },
                ) {
                    if (i > 0) IconButton(onClick = { Karaoke.move(i, i - 1) }) { Icon(Icons.Default.KeyboardArrowUp, "Move up") }
                    DownloadButton(item, vm)
                    IconButton(onClick = { Karaoke.remove(i) }) { Icon(Icons.Default.Close, "Remove") }
                }
            }
        }
    }
}
