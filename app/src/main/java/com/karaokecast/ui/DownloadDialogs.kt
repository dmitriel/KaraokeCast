package com.karaokecast.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.karaokecast.data.Prefs

@Composable
fun DownloadDialogs(vm: MainViewModel) {
    val d by vm.dialog.collectAsState()
    when (val dialog = d) {
        null -> Unit
        is DownloadDialog.Estimating -> AlertDialog(
            onDismissRequest = vm::dismissDialog,
            title = { Text("Checking download size…") },
            text = {
                Column {
                    LinearProgressIndicator(
                        progress = { if (dialog.total > 0) dialog.done.toFloat() / dialog.total else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("${dialog.done} of ${dialog.total} videos", Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = vm::dismissDialog) { Text("Cancel") } },
        )
        is DownloadDialog.Confirm -> {
            val e = dialog.estimate
            val warnMb = Prefs.app.collectAsState().value.warnSizeMb
            val warn = dialog.large || !dialog.fits
            AlertDialog(
                onDismissRequest = vm::dismissDialog,
                icon = {
                    Icon(
                        if (warn) Icons.Default.Warning else Icons.Default.Download, null,
                        tint = if (!dialog.fits) MaterialTheme.colorScheme.error else if (warn) MeterYellow else MaterialTheme.colorScheme.primary,
                    )
                },
                title = {
                    Text(
                        when {
                            !dialog.fits -> "Not enough space"
                            dialog.large -> "Large download"
                            else -> "Download?"
                        }
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "${e.items.size} video${if (e.items.size == 1) "" else "s"} · ${formatBytes(e.totalBytes)}",
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        )
                        if (dialog.large) Text(
                            "That's over your ${formatBytes(warnMb * 1024L * 1024L)} warning limit. " +
                                "On mobile data this could be expensive.",
                            color = MeterYellow,
                        )
                        Text("Free space on phone: ${formatBytes(e.freeBytes)}",
                            color = if (!dialog.fits) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                        if (e.unknownSizes > 0) Text("Size unknown for ${e.unknownSizes} video(s); the real total may be larger.",
                            style = MaterialTheme.typography.bodySmall)
                        if (e.alreadyDownloaded > 0) Text("${e.alreadyDownloaded} already downloaded (skipped).",
                            style = MaterialTheme.typography.bodySmall)
                        if (e.failed.isNotEmpty()) Text("${e.failed.size} video(s) are unavailable and will be skipped.",
                            style = MaterialTheme.typography.bodySmall)
                        Text("Video quality (lower = smaller):", Modifier.padding(top = 6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            QUALITIES.forEach { h ->
                                FilterChip(selected = e.maxHeight == h, onClick = { vm.changeQuality(h) }, label = { Text("${h}p") })
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = vm::confirmDownload, enabled = dialog.fits) {
                        Text(if (dialog.large) "Download anyway" else "Download")
                    }
                },
                dismissButton = { TextButton(onClick = vm::dismissDialog) { Text("Cancel") } },
            )
        }
    }
}
