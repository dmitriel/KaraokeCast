package com.karaokecast.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.karaokecast.data.Prefs
import com.karaokecast.download.Downloads
import com.karaokecast.download.SizeEstimate
import com.karaokecast.yt.LinkKind
import com.karaokecast.yt.VideoItem
import com.karaokecast.yt.YouTubeRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FindState(
    val query: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val results: List<VideoItem> = emptyList(),
    /** Non-null when [results] is a playlist. */
    val playlistTitle: String? = null,
    /** A shared link that is both a video and a playlist: ask which one. */
    val pendingChoiceUrl: String? = null,
)

sealed interface DownloadDialog {
    data class Estimating(val done: Int, val total: Int) : DownloadDialog
    data class Confirm(val estimate: SizeEstimate, val large: Boolean, val fits: Boolean) : DownloadDialog
}

enum class Tab { SING, FIND, QUEUE, LIBRARY }

class MainViewModel : ViewModel() {
    val tab = MutableStateFlow(Tab.SING)

    private val _find = MutableStateFlow(FindState())
    val find = _find.asStateFlow()

    private val _dialog = MutableStateFlow<DownloadDialog?>(null)
    val dialog = _dialog.asStateFlow()
    private var pendingDownload: List<VideoItem> = emptyList()
    private var estimateJob: Job? = null

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages = _messages.asSharedFlow()

    /** Called for the search box and for links shared from other apps. */
    fun submit(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        _find.update { it.copy(query = t) }
        val url = YouTubeRepo.extractUrl(t)
        if (url == null) {
            search(t)
            return
        }
        when (YouTubeRepo.classify(url)) {
            LinkKind.VIDEO -> openVideo(url)
            LinkKind.PLAYLIST -> openPlaylist(url)
            LinkKind.VIDEO_IN_PLAYLIST -> _find.update { it.copy(pendingChoiceUrl = url) }
            LinkKind.NONE -> _find.update { it.copy(error = "That link isn't a YouTube video or playlist") }
        }
    }

    fun onQueryChange(q: String) = _find.update { it.copy(query = q) }

    fun choose(playlist: Boolean) {
        val url = _find.value.pendingChoiceUrl ?: return
        _find.update { it.copy(pendingChoiceUrl = null) }
        if (playlist) openPlaylist(url) else openVideo(url)
    }

    fun dismissChoice() = _find.update { it.copy(pendingChoiceUrl = null) }

    private fun search(q: String) = runLoading {
        val r = YouTubeRepo.search(q)
        _find.update { it.copy(results = r, playlistTitle = null) }
    }

    private fun openVideo(url: String) = runLoading {
        val item = YouTubeRepo.videoItem(url)
        _find.update { it.copy(results = listOf(item), playlistTitle = null) }
    }

    private fun openPlaylist(url: String) = runLoading {
        val pl = YouTubeRepo.playlist(url)
        _find.update { it.copy(results = pl.items, playlistTitle = "${pl.title} · ${pl.items.size} videos") }
    }

    private fun runLoading(block: suspend () -> Unit) {
        _find.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                _find.update { it.copy(error = e.message ?: "Something went wrong") }
            } finally {
                _find.update { it.copy(loading = false) }
            }
        }
    }

    // ---------------------------------------------------------------- downloads

    /**
     * Estimates the size first. Small downloads start right away; large ones (over the
     * threshold in Settings) or ones that don't fit on the phone show a warning dialog.
     */
    fun requestDownload(items: List<VideoItem>, maxHeight: Int = Prefs.app.value.maxHeight, forceDialog: Boolean = false) {
        pendingDownload = items
        estimateJob?.cancel()
        _dialog.value = DownloadDialog.Estimating(0, items.size)
        estimateJob = viewModelScope.launch {
            try {
                val est = Downloads.estimate(items, maxHeight) { d, t ->
                    _dialog.value = DownloadDialog.Estimating(d, t)
                }
                val limit = Prefs.app.value.warnSizeMb * 1024L * 1024L
                val large = est.totalBytes > limit
                val fits = est.totalBytes < est.freeBytes - 200L * 1024 * 1024 // keep 200 MB spare
                if (est.items.isEmpty()) {
                    _dialog.value = null
                    _messages.tryEmit(
                        if (est.alreadyDownloaded > 0) "Already downloaded" else "Nothing could be downloaded"
                    )
                } else if (!large && fits && est.failed.isEmpty() && !forceDialog && maxHeight == Prefs.app.value.maxHeight) {
                    _dialog.value = null
                    Downloads.enqueue(est.items)
                    _messages.tryEmit("Downloading ${est.items.size} video(s), ${formatBytes(est.totalBytes)}")
                } else {
                    _dialog.value = DownloadDialog.Confirm(est, large, fits)
                }
            } catch (e: Exception) {
                _dialog.value = null
                _messages.tryEmit("Couldn't estimate size: ${e.message}")
            }
        }
    }

    /** Re-estimates with another quality from inside the warning dialog. */
    fun changeQuality(height: Int) = requestDownload(pendingDownload, height, forceDialog = true)

    fun confirmDownload() {
        val d = _dialog.value as? DownloadDialog.Confirm ?: return
        if (d.estimate.maxHeight != Prefs.app.value.maxHeight) Prefs.updateApp { it.copy(maxHeight = d.estimate.maxHeight) }
        Downloads.enqueue(d.estimate.items)
        _dialog.value = null
        _messages.tryEmit("Downloading ${d.estimate.items.size} video(s)")
    }

    fun dismissDialog() {
        estimateJob?.cancel()
        _dialog.value = null
    }

    fun message(text: String) {
        _messages.tryEmit(text)
    }
}

fun formatBytes(b: Long): String = when {
    b < 0 -> "?"
    b >= 1L shl 30 -> "%.2f GB".format(b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> "%.0f MB".format(b / (1L shl 20).toDouble())
    else -> "%.0f KB".format(b / 1024.0)
}

fun formatTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
