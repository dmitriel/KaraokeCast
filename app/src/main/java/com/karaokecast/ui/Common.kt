package com.karaokecast.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.karaokecast.download.DlState
import com.karaokecast.download.Downloads
import com.karaokecast.yt.VideoItem

@Composable
fun VideoRow(
    item: VideoItem,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    extra: String? = null,
    onClick: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth()
            .let { if (onClick != null) it.clickable(onClick = onClick) else it }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = item.thumbnail, contentDescription = null, contentScale = ContentScale.Crop,
            modifier = Modifier.size(width = 96.dp, height = 54.dp).clip(RoundedCornerShape(6.dp)),
        )
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(
                item.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (highlight) FontWeight.Bold else FontWeight.Normal,
                color = if (highlight) MaterialTheme.colorScheme.primary else Color.Unspecified,
            )
            val sub = listOfNotNull(
                item.uploader.ifBlank { null },
                if (item.durationSec > 0) formatTime(item.durationSec * 1000) else null,
                extra,
            ).joinToString(" · ")
            Text(sub, style = MaterialTheme.typography.bodySmall, maxLines = 1, modifier = Modifier.alpha(0.7f))
        }
        actions()
    }
}

/** Download icon that reflects queued / running / done / failed state. */
@Composable
fun DownloadButton(item: VideoItem, vm: MainViewModel) {
    val library by Downloads.library.collectAsState()
    val active by Downloads.active.collectAsState()
    val st = active.firstOrNull { it.item.id == item.id }
    when {
        library.any { it.item.id == item.id } -> IconButton(onClick = { vm.message("Already downloaded") }) {
            Icon(Icons.Default.DownloadDone, "Downloaded", tint = MaterialTheme.colorScheme.primary)
        }
        st is DlState.Running -> IconButton(onClick = { Downloads.cancel(item.id) }) {
            CircularProgressIndicator(progress = { st.fraction }, modifier = Modifier.size(22.dp), strokeWidth = 3.dp)
        }
        st is DlState.Queued -> IconButton(onClick = { Downloads.cancel(item.id) }) {
            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
        }
        st is DlState.Failed -> IconButton(onClick = { vm.requestDownload(listOf(item)) }) {
            Icon(Icons.Default.ErrorOutline, "Retry download", tint = MaterialTheme.colorScheme.error)
        }
        else -> IconButton(onClick = { vm.requestDownload(listOf(item)) }) { Icon(Icons.Default.Download, "Download") }
    }
}
