package com.karaokecast.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.karaokecast.data.Prefs
import com.karaokecast.player.Karaoke
import com.karaokecast.player.PlayerState
import com.karaokecast.player.Status

@Composable
fun SingScreen(vm: MainViewModel) {
    val s by Karaoke.state.collectAsState()
    val ctx = LocalContext.current
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) Prefs.updateMix { it.copy(micEnabled = true) }
        else vm.message("Microphone permission is needed to sing along")
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PlayerArea(s)
        NowPlaying(s)
        MixerPanel(
            isCasting = s.isCasting,
            onMicToggle = { on ->
                val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (on && !granted) micPerm.launch(Manifest.permission.RECORD_AUDIO)
                else Prefs.updateMix { it.copy(micEnabled = on) }
            },
        )
        Spacer(Modifier.size(24.dp))
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayerArea(s: PlayerState) {
    Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val item = s.current
        when {
            item == null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Default.MusicNote, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                Text("Find a song in the Find tab", Modifier.padding(top = 8.dp))
            }
            s.isCasting -> {
                AsyncImage(
                    model = item.thumbnail, contentDescription = null,
                    contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().alpha(0.35f),
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.Tv, null, Modifier.size(40.dp))
                    Text("Playing on ${s.castDevice}", fontWeight = FontWeight.SemiBold)
                    Text("TV is muted · sound is mixed on this phone", style = MaterialTheme.typography.bodySmall)
                }
            }
            else -> AndroidView(
                factory = { c ->
                    PlayerView(c).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        player = Karaoke.exo
                    }
                },
                onRelease = { it.player = null },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (s.status == Status.LOADING || s.status == Status.BUFFERING) CircularProgressIndicator()
    }
}

@Composable
private fun NowPlaying(s: PlayerState) {
    val item = s.current ?: return
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(item.uploader, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f, false))
            if (s.fromDownload) AssistChip(onClick = {}, label = { Text("Offline") },
                leadingIcon = { Icon(Icons.Default.CloudDone, null, Modifier.size(16.dp)) })
            if (s.videoHeight > 0) Text("${s.videoHeight}p", style = MaterialTheme.typography.labelSmall)
        }
        s.error?.takeIf { s.status == Status.ERROR }?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        var dragging by remember { mutableStateOf<Float?>(null) }
        val dur = s.durationMs.coerceAtLeast(1)
        Slider(
            value = dragging ?: (s.positionMs.toFloat() / dur).coerceIn(0f, 1f),
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let { Karaoke.seekTo((it * dur).toLong()) }
                dragging = null
            },
        )
        Row(Modifier.fillMaxWidth()) {
            Text(formatTime(dragging?.let { (it * dur).toLong() } ?: s.positionMs), style = MaterialTheme.typography.labelSmall)
            Spacer(Modifier.weight(1f))
            Text(formatTime(s.durationMs), style = MaterialTheme.typography.labelSmall)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { Karaoke.previous() }, Modifier.size(56.dp)) {
                Icon(Icons.Default.SkipPrevious, "Previous", Modifier.size(32.dp))
            }
            Spacer(Modifier.width(16.dp))
            val playing = s.status == Status.PLAYING || s.status == Status.BUFFERING
            FilledIconButton(
                onClick = { Karaoke.togglePlay() }, modifier = Modifier.size(68.dp),
                colors = IconButtonDefaults.filledIconButtonColors(),
            ) {
                Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/Pause", Modifier.size(40.dp))
            }
            Spacer(Modifier.width(16.dp))
            IconButton(onClick = { Karaoke.next() }, Modifier.size(56.dp)) {
                Icon(Icons.Default.SkipNext, "Next", Modifier.size(32.dp))
            }
        }
        val upNext = s.queue.getOrNull(s.index + 1)
        if (upNext != null) Text(
            "Up next: ${upNext.title}", style = MaterialTheme.typography.bodySmall, maxLines = 1,
            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().alpha(0.7f),
        )
    }
}
