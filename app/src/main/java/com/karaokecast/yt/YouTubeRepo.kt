package com.karaokecast.yt

import android.net.Uri
import okhttp3.Request
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.Stream
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.VideoStream
import org.schabi.newpipe.extractor.Image
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class VideoItem(
    val id: String,
    val url: String,
    val title: String,
    val uploader: String,
    val durationSec: Long,
    val thumbnail: String?,
)

/** One playable/downloadable media stream. [length] is in bytes, -1 if unknown. */
data class StreamRef(
    val url: String,
    val mime: String,
    val ext: String,
    val length: Long,
    val height: Int = 0,
)

/** What we play: a video track for the screen and an audio track for the phone's mixer. */
data class ResolvedMedia(
    val item: VideoItem,
    val video: StreamRef,
    /** Null only if YouTube gave no separate audio track (then [video] carries the sound). */
    val audio: StreamRef?,
    /** Video with sound in one file, for when the TV should play the song itself. Often only 360p. */
    val muxed: StreamRef? = null,
) {
    val totalBytes: Long get() = video.length.coerceAtLeast(0) + (audio?.length?.coerceAtLeast(0) ?: 0)
}

data class PlaylistResult(val title: String, val items: List<VideoItem>)

enum class LinkKind { VIDEO, PLAYLIST, VIDEO_IN_PLAYLIST, NONE }

object YouTubeRepo {
    private val yt get() = ServiceList.YouTube
    private const val INFO_TTL_MS = 4 * 60 * 60 * 1000L // stream URLs expire after ~6h
    private val infoCache = ConcurrentHashMap<String, Pair<Long, StreamInfo>>()

    private val urlRegex = Regex("""https?://\S+""")

    fun extractUrl(text: String): String? = urlRegex.find(text)?.value?.trimEnd('.', ',', ')', '"', '\'')

    fun classify(url: String): LinkKind {
        val isStream = runCatching { yt.streamLHFactory.acceptUrl(url) }.getOrDefault(false)
        val isList = runCatching { yt.playlistLHFactory.acceptUrl(url) }.getOrDefault(false) &&
            Uri.parse(url).getQueryParameter("list") != null
        return when {
            isStream && isList -> LinkKind.VIDEO_IN_PLAYLIST
            isList -> LinkKind.PLAYLIST
            isStream -> LinkKind.VIDEO
            else -> LinkKind.NONE
        }
    }

    fun videoIdOf(url: String): String = yt.streamLHFactory.getId(url)

    fun search(query: String): List<VideoItem> {
        val handler = yt.searchQHFactory.fromQuery(query, listOf("videos"), "")
        return SearchInfo.getInfo(yt, handler).relatedItems
            .filterIsInstance<StreamInfoItem>()
            .mapNotNull { it.toVideoItem() }
    }

    fun playlist(url: String, max: Int = 200): PlaylistResult {
        val info = PlaylistInfo.getInfo(yt, url)
        val items = info.relatedItems.mapNotNull { it.toVideoItem() }.toMutableList()
        var page = info.nextPage
        var pages = 0
        while (page != null && items.size < max && pages++ < 40) {
            val more = PlaylistInfo.getMoreItems(yt, url, page)
            items += more.items.mapNotNull { it.toVideoItem() }
            page = if (more.hasNextPage()) more.nextPage else null
        }
        return PlaylistResult(info.name, items.distinctBy { it.id }.take(max))
    }

    fun videoItem(url: String): VideoItem = info(url).let { i ->
        VideoItem(i.id, i.url, i.name, i.uploaderName ?: "", i.duration, pickThumb(i.thumbnails))
    }

    fun info(url: String, fresh: Boolean = false): StreamInfo {
        val id = runCatching { videoIdOf(url) }.getOrDefault(url)
        val now = System.currentTimeMillis()
        if (!fresh) infoCache[id]?.let { (t, info) -> if (now - t < INFO_TTL_MS) return info }
        val info = StreamInfo.getInfo(yt, url)
        infoCache[id] = now to info
        return info
    }

    fun invalidate(id: String) {
        infoCache.remove(id)
    }

    /** Picks the best video-only H.264/MP4 stream up to [maxHeight] plus the original-language audio. */
    fun resolve(item: VideoItem, maxHeight: Int, fresh: Boolean = false): ResolvedMedia {
        val info = info(item.url, fresh)
        val fullItem = item.copy(
            title = info.name.ifBlank { item.title },
            durationSec = if (info.duration > 0) info.duration else item.durationSec,
            thumbnail = item.thumbnail ?: pickThumb(info.thumbnails),
        )
        val video = pickVideo(info.videoOnlyStreams, maxHeight)
            ?: pickVideo(info.videoStreams, maxHeight)
            ?: throw IOException("No playable video stream found for this video")
        val audio = pickAudio(info.audioStreams)
        val muxed = pickVideo(info.videoStreams.filter { !it.isVideoOnly }, maxHeight)
        return ResolvedMedia(fullItem, video.toRef(video.height), audio?.toRef(), muxed?.toRef(muxed.height))
    }

    private fun pickVideo(list: List<VideoStream>, maxHeight: Int): VideoStream? {
        val progressive = list.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.isUrl }
        // Chromecasts and every Android device decode H.264 in MP4; prefer that.
        val mp4 = progressive.filter { it.format == MediaFormat.MPEG_4 }
        val avc = mp4.filter { it.codec?.startsWith("avc") == true }
        for (pool in listOf(avc, mp4, progressive)) {
            val fitting = pool.filter { it.height in 1..maxHeight }
            val best = fitting.maxWithOrNull(compareBy<VideoStream>({ it.height }, { it.fps }, { it.bitrate }))
                ?: pool.minByOrNull { it.height.takeIf { h -> h > 0 } ?: Int.MAX_VALUE }
            if (best != null) return best
        }
        return null
    }

    private fun pickAudio(list: List<AudioStream>): AudioStream? {
        val usable = list.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.isUrl }
            .filter { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }
            .ifEmpty { list.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.isUrl } }
        return usable.maxWithOrNull(
            compareBy<AudioStream>({ if (it.format == MediaFormat.M4A) 1 else 0 }, { it.averageBitrate })
        )
    }

    private fun Stream.toRef(height: Int = 0): StreamRef {
        val fmt = format
        val mime = fmt?.mimeType ?: if (this is AudioStream) "audio/mp4" else "video/mp4"
        val ext = fmt?.suffix ?: if (this is AudioStream) "m4a" else "mp4"
        return StreamRef(content, mime, ext, contentLength(this), height)
    }

    private fun contentLength(s: Stream): Long {
        s.itagItem?.contentLength?.takeIf { it > 0 }?.let { return it }
        // googlevideo URLs carry the size in the "clen" parameter.
        Uri.parse(s.content).getQueryParameter("clen")?.toLongOrNull()?.let { return it }
        return runCatching {
            Http.client.newCall(Request.Builder().url(s.content).head().header("User-Agent", Http.DESKTOP_UA).build())
                .execute().use { it.header("Content-Length")?.toLongOrNull() ?: -1L }
        }.getOrDefault(-1L)
    }

    private fun org.schabi.newpipe.extractor.InfoItem.toVideoItem(): VideoItem? {
        if (this !is StreamInfoItem) return null
        val id = runCatching { videoIdOf(url) }.getOrNull() ?: return null
        return VideoItem(id, url, name, uploaderName ?: "", duration, pickThumb(thumbnails))
    }

    private fun pickThumb(images: List<Image>?): String? =
        images?.minByOrNull { if (it.height > 0) abs(it.height - 360) else 10_000 }?.url
}
