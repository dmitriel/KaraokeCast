package com.karaokecast.download

import android.content.Context
import android.content.Intent
import android.os.StatFs
import android.util.Log
import com.karaokecast.data.Prefs
import com.karaokecast.yt.Http
import com.karaokecast.yt.ResolvedMedia
import com.karaokecast.yt.StreamRef
import com.karaokecast.yt.VideoItem
import com.karaokecast.yt.YouTubeRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.coroutineContext

/** A finished download on disk. */
data class LocalMedia(
    val item: VideoItem,
    val videoFile: File,
    val videoMime: String,
    val audioFile: File?,
    val audioMime: String?,
    val height: Int,
) {
    val sizeBytes: Long get() = videoFile.length() + (audioFile?.length() ?: 0)
}

sealed interface DlState {
    val item: VideoItem
    data class Queued(override val item: VideoItem) : DlState
    data class Running(override val item: VideoItem, val done: Long, val total: Long) : DlState {
        val fraction: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
    }
    data class Failed(override val item: VideoItem, val error: String) : DlState
}

data class SizeEstimate(
    val items: List<VideoItem>,
    val totalBytes: Long,
    val unknownSizes: Int,
    val alreadyDownloaded: Int,
    val failed: List<String>,
    val freeBytes: Long,
    val maxHeight: Int,
)

object Downloads {
    private const val TAG = "Downloads"
    private lateinit var appCtx: Context
    private lateinit var root: File
    private val scope = CoroutineScope(Dispatchers.IO)

    private val _library = MutableStateFlow<List<LocalMedia>>(emptyList())
    val library: StateFlow<List<LocalMedia>> = _library.asStateFlow()

    private val _active = MutableStateFlow<List<DlState>>(emptyList())
    val active: StateFlow<List<DlState>> = _active.asStateFlow()

    private var worker: Job? = null
    @Volatile private var cancelledId: String? = null

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        root = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "karaoke").apply { mkdirs() }
        scope.launch { reloadLibrary() }
    }

    fun freeBytes(): Long = runCatching { StatFs(root.path).availableBytes }.getOrDefault(0L)

    fun local(id: String): LocalMedia? = _library.value.firstOrNull { it.item.id == id }

    fun isDownloaded(id: String) = local(id) != null

    fun stateOf(id: String): DlState? = _active.value.firstOrNull { it.item.id == id }

    /** Resolves every item to find out how big the download will be. */
    suspend fun estimate(
        items: List<VideoItem>,
        maxHeight: Int = Prefs.app.value.maxHeight,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): SizeEstimate = withContext(Dispatchers.IO) {
        var total = 0L
        var unknown = 0
        var already = 0
        val failed = mutableListOf<String>()
        val todo = mutableListOf<VideoItem>()
        items.forEachIndexed { i, item ->
            ensureActive()
            onProgress(i, items.size)
            if (isDownloaded(item.id)) {
                already++
                return@forEachIndexed
            }
            try {
                val r = YouTubeRepo.resolve(item, maxHeight)
                if (r.video.length < 0 || (r.audio != null && r.audio.length < 0)) unknown++
                total += r.totalBytes
                todo += item
            } catch (e: Exception) {
                Log.w(TAG, "estimate failed for ${item.id}", e)
                failed += item.title
            }
        }
        onProgress(items.size, items.size)
        SizeEstimate(todo, total, unknown, already, failed, freeBytes(), maxHeight)
    }

    fun enqueue(items: List<VideoItem>) {
        _active.update { cur ->
            cur.filterNot { it is DlState.Failed && items.any { i -> i.id == it.item.id } } +
                items.filter { i -> !isDownloaded(i.id) && cur.none { it.item.id == i.id && it !is DlState.Failed } }
                    .map { DlState.Queued(it) }
        }
        appCtx.startForegroundService(Intent(appCtx, DownloadService::class.java))
    }

    fun cancel(id: String) {
        cancelledId = id
        _active.update { list -> list.filterNot { it.item.id == id } }
        File(root, id).takeIf { local(id) == null }?.deleteRecursively()
    }

    fun clearFailed() = _active.update { list -> list.filterNot { it is DlState.Failed } }

    fun delete(id: String) {
        File(root, id).deleteRecursively()
        _library.update { l -> l.filterNot { it.item.id == id } }
    }

    fun deleteAll() {
        _library.value.forEach { File(root, it.item.id).deleteRecursively() }
        _library.value = emptyList()
    }

    /** Called by [DownloadService]; processes the queue until it is empty. */
    internal suspend fun runQueue(onProgress: (DlState.Running?, Int) -> Unit) {
        while (true) {
            val next = _active.value.firstOrNull { it is DlState.Queued } ?: break
            val remaining = _active.value.count { it !is DlState.Failed }
            cancelledId = null
            try {
                download(next.item) { done, total ->
                    val st = DlState.Running(next.item, done, total)
                    replace(st)
                    onProgress(st, remaining)
                }
                _active.update { l -> l.filterNot { it.item.id == next.item.id } }
            } catch (e: CancelledException) {
                Log.i(TAG, "cancelled ${next.item.id}")
            } catch (e: Exception) {
                Log.w(TAG, "download failed ${next.item.id}", e)
                if (_active.value.any { it.item.id == next.item.id }) {
                    replace(DlState.Failed(next.item, e.message ?: e.javaClass.simpleName))
                }
            }
        }
        onProgress(null, 0)
    }

    private fun replace(st: DlState) = _active.update { l -> l.map { if (it.item.id == st.item.id) st else it } }

    private class CancelledException : IOException("cancelled")

    private suspend fun download(item: VideoItem, progress: (Long, Long) -> Unit) {
        val maxHeight = Prefs.app.value.maxHeight
        var media: ResolvedMedia = YouTubeRepo.resolve(item, maxHeight)
        val dir = File(root, item.id).apply { mkdirs() }
        val total = media.totalBytes
        if (total > 0 && total > freeBytes()) throw IOException("Not enough free space")

        val videoFile = File(dir, "video.${media.video.ext}")
        val audioFile = media.audio?.let { File(dir, "audio.${it.ext}") }
        var base = 0L
        for ((ref, file) in listOfNotNull(media.video to videoFile, media.audio?.let { it to audioFile!! })) {
            var attempt = 0
            var r = ref
            while (true) {
                try {
                    fetch(item.id, r, file) { d -> progress(base + d, total) }
                    break
                } catch (e: CancelledException) {
                    throw e
                } catch (e: IOException) {
                    // Most likely the stream URL expired: re-resolve and resume.
                    if (++attempt > 3) throw e
                    YouTubeRepo.invalidate(item.id)
                    media = YouTubeRepo.resolve(item, maxHeight, fresh = true)
                    val fresh = if (file == videoFile) media.video else media.audio ?: throw e
                    // A different stream (size) can't be resumed byte-for-byte: start that file over.
                    if (fresh.length != r.length) File(file.path + ".part").delete()
                    r = fresh
                }
            }
            base += file.length()
        }
        val meta = JSONObject()
            .put("id", item.id).put("url", item.url).put("title", media.item.title)
            .put("uploader", item.uploader).put("duration", media.item.durationSec)
            .put("thumbnail", media.item.thumbnail ?: "")
            .put("videoFile", videoFile.name).put("videoMime", media.video.mime)
            .put("height", media.video.height)
            .put("audioFile", audioFile?.name ?: "").put("audioMime", media.audio?.mime ?: "")
        File(dir, "meta.json").writeText(meta.toString())
        readMeta(dir)?.let { lm -> _library.update { l -> (l.filterNot { it.item.id == item.id } + lm) } }
    }

    private suspend fun fetch(id: String, ref: StreamRef, dest: File, progress: (Long) -> Unit) {
        val part = File(dest.path + ".part")
        if (dest.exists() && (ref.length < 0 || dest.length() == ref.length)) return
        val length = ref.length
        if (length <= 0) throw IOException("Unknown stream size")
        if (part.length() > length) part.delete()
        var pos = part.length()
        val chunk = 4L shl 20
        val buf = ByteArray(64 * 1024)
        FileOutputStream(part, true).use { out ->
            while (pos < length) {
                coroutineContext.ensureActive()
                if (cancelledId == id) throw CancelledException()
                val end = minOf(length - 1, pos + chunk - 1)
                Http.client.newCall(Http.rangeRequest(ref.url, pos, end)).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val input = resp.body!!.byteStream()
                    while (true) {
                        if (cancelledId == id) throw CancelledException()
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        pos += n
                        progress(pos)
                    }
                }
            }
        }
        if (!part.renameTo(dest)) throw IOException("Could not save file")
    }

    private fun reloadLibrary() {
        _library.value = (root.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .mapNotNull { readMeta(it) }
            .sortedBy { it.item.title.lowercase() }
    }

    private fun readMeta(dir: File): LocalMedia? = runCatching {
        val j = JSONObject(File(dir, "meta.json").readText())
        val video = File(dir, j.getString("videoFile"))
        val audioName = j.optString("audioFile")
        val audio = audioName.takeIf { it.isNotEmpty() }?.let { File(dir, it) }
        if (!video.exists() || (audio != null && !audio.exists())) return null
        LocalMedia(
            item = VideoItem(
                id = j.getString("id"), url = j.getString("url"), title = j.getString("title"),
                uploader = j.optString("uploader"), durationSec = j.optLong("duration"),
                thumbnail = j.optString("thumbnail").ifEmpty { null },
            ),
            videoFile = video, videoMime = j.getString("videoMime"),
            audioFile = audio, audioMime = j.optString("audioMime").ifEmpty { null },
            height = j.optInt("height"),
        )
    }.getOrNull()
}
