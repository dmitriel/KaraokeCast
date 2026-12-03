package com.karaokecast.player

import androidx.annotation.OptIn
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import com.karaokecast.audio.Dsp
import com.karaokecast.audio.GainBalanceAudioProcessor
import com.karaokecast.audio.MicMonitor
import com.karaokecast.data.MixSettings
import com.karaokecast.data.Prefs
import com.karaokecast.download.Downloads
import com.karaokecast.server.MediaServer
import com.karaokecast.server.Source
import com.karaokecast.yt.Http
import com.karaokecast.yt.VideoItem
import com.karaokecast.yt.YouTubeRepo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

enum class Status { IDLE, LOADING, BUFFERING, PLAYING, PAUSED, ENDED, ERROR }

data class PlayerState(
    val queue: List<VideoItem> = emptyList(),
    val index: Int = -1,
    val status: Status = Status.IDLE,
    val error: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val castDevice: String? = null,
    val fromDownload: Boolean = false,
    val videoHeight: Int = 0,
) {
    val current: VideoItem? get() = queue.getOrNull(index)
    val isCasting: Boolean get() = castDevice != null
}

/**
 * The karaoke engine:
 *  - Phone only: ExoPlayer plays video+audio, the mic is mixed into the phone's output.
 *  - Casting: the TV (Default Media Receiver) shows the video, muted. The phone plays the
 *    song's audio track (kept in sync with the TV) mixed with the live mic, because live
 *    voice has to come out with ~zero delay, which Cast's multi-second buffering can't do.
 */
@OptIn(UnstableApi::class)
object Karaoke {
    private const val TAG = "Karaoke"
    private lateinit var appCtx: Context
    lateinit var exo: ExoPlayer
        private set
    private val processor = GainBalanceAudioProcessor()
    lateinit var mic: MicMonitor
        private set

    private val scope = MainScope()
    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    private var castContext: CastContext? = null
    private var castSession: CastSession? = null
    private val rmc: RemoteMediaClient? get() = castSession?.takeIf { it.isConnected }?.remoteMediaClient

    private var loadJob: Job? = null
    private var prepared: Prepared? = null
    private var lastCorrectionAt = 0L
    private var finishHandled = false
    private var retriedFresh = false

    private class Prepared(
        val item: VideoItem,
        val videoUri: Uri,
        val audioUri: Uri?,
        val castVideoUrl: String?,
        val videoMime: String,
        val height: Int,
        val fromDownload: Boolean,
    )

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        mic = MicMonitor(appCtx)
        val renderers = object : DefaultRenderersFactory(appCtx) {
            override fun buildAudioSink(
                context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(processor))
                .build()
        }
        exo = ExoPlayer.Builder(appCtx, renderers)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                false,
            )
            .build()
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && !isCasting()) {
                    _state.update { it.copy(status = Status.ENDED) }
                    next()
                }
                if (!isCasting()) refreshLocalStatus()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isCasting()) refreshLocalStatus()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "player error", error)
                val idx = _state.value.index
                val item = _state.value.current
                // Expired stream URL is the usual cause: re-resolve once and resume.
                if (item != null && !retriedFresh && prepared?.fromDownload == false) {
                    retriedFresh = true
                    YouTubeRepo.invalidate(item.id)
                    load(idx, exo.currentPosition.coerceAtLeast(0), keepRetryFlag = true)
                } else {
                    _state.update { it.copy(status = Status.ERROR, error = error.message ?: "Playback error") }
                }
            }
        })

        scope.launch { Prefs.mix.collect { applyMix(it) } }
        scope.launch {
            while (isActive) {
                tick()
                delay(250)
            }
        }
        castContext = runCatching { CastContext.getSharedInstance(appCtx) }
            .onFailure { Log.w(TAG, "Cast unavailable", it) }.getOrNull()
        castContext?.sessionManager?.let { sm ->
            sm.addSessionManagerListener(sessionListener, CastSession::class.java)
            sm.currentCastSession?.takeIf { it.isConnected }?.let { onCastConnected(it) }
        }
    }

    // ---------------------------------------------------------------- mixer

    private fun applyMix(m: MixSettings) {
        processor.gain = Dsp.dbToLinear(m.videoGainDb)
        processor.balance = m.videoBalance
        mic.gain = Dsp.dbToLinear(m.micGainDb)
        mic.balance = m.micBalance
        mic.echo = m.micEcho
        val canRecord = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val wantMic = m.micEnabled && canRecord
        if (wantMic != micWanted) {
            micWanted = wantMic
            if (wantMic) mic.start() else mic.stop()
            PlaybackService.refresh(appCtx)
        }
    }

    private var micWanted = false

    // ---------------------------------------------------------------- queue

    fun playNow(item: VideoItem) {
        val s = _state.value
        val insertAt = if (s.index < 0) 0 else s.index + 1
        val q = s.queue.toMutableList().apply { add(insertAt, item) }
        _state.update { it.copy(queue = q) }
        load(insertAt)
    }

    fun playAll(items: List<VideoItem>, start: Int = 0) {
        if (items.isEmpty()) return
        _state.update { it.copy(queue = items) }
        load(start)
    }

    fun enqueue(items: List<VideoItem>) {
        val wasEmpty = _state.value.current == null
        _state.update { it.copy(queue = it.queue + items) }
        if (wasEmpty && items.isNotEmpty()) load(_state.value.queue.size - items.size, autoplay = false)
    }

    fun remove(i: Int) {
        val s = _state.value
        if (i !in s.queue.indices) return
        val q = s.queue.toMutableList().apply { removeAt(i) }
        when {
            i < s.index -> _state.update { it.copy(queue = q, index = it.index - 1) }
            i == s.index -> {
                _state.update { it.copy(queue = q) }
                if (i < q.size) load(i) else stop()
            }
            else -> _state.update { it.copy(queue = q) }
        }
    }

    fun move(from: Int, to: Int) {
        val s = _state.value
        if (from !in s.queue.indices || to !in s.queue.indices) return
        val q = s.queue.toMutableList()
        q.add(to, q.removeAt(from))
        val cur = s.current
        _state.update { it.copy(queue = q, index = q.indexOfFirst { v -> v === cur }) }
    }

    fun clearQueue() {
        stop()
        _state.update { PlayerState(castDevice = it.castDevice) }
    }

    fun jumpTo(i: Int) = load(i)

    fun next() {
        val s = _state.value
        if (s.index + 1 < s.queue.size) load(s.index + 1)
        else {
            exo.pause()
            _state.update { it.copy(status = Status.ENDED) }
        }
    }

    fun previous() {
        val s = _state.value
        if (s.positionMs > 3000 || s.index <= 0) seekTo(0) else load(s.index - 1)
    }

    // ---------------------------------------------------------------- transport

    fun togglePlay() {
        val r = rmc
        if (r != null) {
            when {
                r.playerState == MediaStatus.PLAYER_STATE_IDLE -> load(_state.value.index)
                r.isPlaying -> r.pause()
                else -> r.play()
            }
        } else {
            if (_state.value.status == Status.ERROR) { load(_state.value.index); return }
            if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
            exo.playWhenReady = !exo.playWhenReady
        }
    }

    fun seekTo(ms: Long) {
        val r = rmc
        if (r != null) {
            r.seek(MediaSeekOptions.Builder().setPosition(ms).build())
            exo.seekTo((ms - Prefs.mix.value.syncOffsetMs).coerceAtLeast(0))
            lastCorrectionAt = System.currentTimeMillis()
        } else {
            exo.seekTo(ms)
        }
        _state.update { it.copy(positionMs = ms) }
    }

    fun stop() {
        loadJob?.cancel()
        exo.stop()
        rmc?.stop()
        _state.update { it.copy(status = Status.IDLE, positionMs = 0) }
        PlaybackService.refresh(appCtx)
    }

    /** Stops everything, including the mic. Used by the notification's Stop button. */
    fun shutdown() {
        stop()
        Prefs.updateMix { it.copy(micEnabled = false) }
    }

    fun isCasting() = rmc != null

    // ---------------------------------------------------------------- loading

    private fun load(index: Int, startMs: Long = 0, autoplay: Boolean = true, keepRetryFlag: Boolean = false) {
        val item = _state.value.queue.getOrNull(index) ?: return
        if (!keepRetryFlag) retriedFresh = false
        finishHandled = false
        loadJob?.cancel()
        _state.update { it.copy(index = index, status = Status.LOADING, error = null, positionMs = startMs, durationMs = item.durationSec * 1000) }
        loadJob = scope.launch {
            exo.stop()
            val p = try {
                withContext(Dispatchers.IO) { prepare(item) }
            } catch (e: Exception) {
                Log.w(TAG, "resolve failed", e)
                _state.update { it.copy(status = Status.ERROR, error = e.message ?: "Could not load video") }
                return@launch
            }
            prepared = p
            _state.update { it.copy(fromDownload = p.fromDownload, videoHeight = p.height) }
            val r = rmc
            if (r != null) loadOnCast(r, p, startMs, autoplay) else loadLocal(p, startMs, autoplay)
            PlaybackService.refresh(appCtx)
        }
    }

    private fun prepare(item: VideoItem): Prepared {
        MediaServer.unregisterPrefix("") // only the current song is ever served
        val local = Downloads.local(item.id)
        if (local != null) {
            val vKey = "${item.id}/video"
            MediaServer.register(vKey, Source.FileSource(local.videoFile, local.videoMime))
            return Prepared(
                item = local.item,
                videoUri = Uri.fromFile(local.videoFile),
                audioUri = local.audioFile?.let { Uri.fromFile(it) },
                castVideoUrl = MediaServer.lanUrl(vKey),
                videoMime = local.videoMime,
                height = local.height,
                fromDownload = true,
            )
        }
        val m = YouTubeRepo.resolve(item, Prefs.app.value.maxHeight)
        fun serve(kind: String, url: String, mime: String, length: Long): Pair<Uri, String?> {
            if (length <= 0) return Uri.parse(url) to url
            val key = "${item.id}/$kind"
            MediaServer.register(key, Source.RemoteSource(url, mime, length))
            return Uri.parse(MediaServer.localUrl(key)) to MediaServer.lanUrl(key)
        }
        val (vLocal, vCast) = serve("video", m.video.url, m.video.mime, m.video.length)
        val aLocal = m.audio?.let { serve("audio", it.url, it.mime, it.length).first }
        return Prepared(m.item, vLocal, aLocal, vCast, m.video.mime, m.video.height, fromDownload = false)
    }

    private fun sourceFor(uri: Uri): MediaSource {
        val http = DefaultHttpDataSource.Factory().setUserAgent(Http.DESKTOP_UA).setAllowCrossProtocolRedirects(true)
        return ProgressiveMediaSource.Factory(DefaultDataSource.Factory(appCtx, http))
            .createMediaSource(MediaItem.fromUri(uri))
    }

    private fun loadLocal(p: Prepared, startMs: Long, autoplay: Boolean) {
        val video = sourceFor(p.videoUri)
        val src = p.audioUri?.let { MergingMediaSource(video, sourceFor(it)) } ?: video
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, false).build()
        exo.setMediaSource(src, startMs)
        exo.prepare()
        exo.playWhenReady = autoplay
    }

    private fun loadOnCast(r: RemoteMediaClient, p: Prepared, startMs: Long, autoplay: Boolean) {
        // Phone side: audio only (no need to download the video twice).
        val audioSrc = p.audioUri?.let { sourceFor(it) } ?: sourceFor(p.videoUri)
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        exo.setMediaSource(audioSrc, (startMs - Prefs.mix.value.syncOffsetMs).coerceAtLeast(0))
        exo.prepare()
        exo.playWhenReady = false // follows the TV, see syncToCast()

        val url = p.castVideoUrl
        if (url == null) {
            _state.update { it.copy(status = Status.ERROR, error = "Phone has no Wi-Fi address the TV can reach") }
            return
        }
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, p.item.title)
            putString(MediaMetadata.KEY_SUBTITLE, p.item.uploader)
            p.item.thumbnail?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val info = MediaInfo.Builder(url)
            .setContentUrl(url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(p.videoMime)
            .setMetadata(meta)
            .apply { if (p.item.durationSec > 0) setStreamDuration(p.item.durationSec * 1000) }
            .build()
        val req = MediaLoadRequestData.Builder()
            .setMediaInfo(info)
            .setAutoplay(autoplay)
            .setCurrentTime(startMs)
            .build()
        r.load(req).setResultCallback { res ->
            if (res.status.isSuccess) {
                r.setStreamMute(true) // the TV must stay silent: audio comes from the phone mixer
            } else {
                _state.update { it.copy(status = Status.ERROR, error = "TV could not load the video (${res.status.statusCode})") }
            }
        }
    }

    // ---------------------------------------------------------------- sync / status

    private fun tick() {
        val r = rmc
        if (r != null) syncToCast(r)
        else if (_state.value.status != Status.LOADING && _state.value.current != null) {
            _state.update {
                it.copy(
                    positionMs = exo.currentPosition.coerceAtLeast(0),
                    durationMs = exo.duration.takeIf { d -> d > 0 } ?: it.durationMs,
                )
            }
        }
    }

    private fun refreshLocalStatus() {
        if (_state.value.status == Status.LOADING || _state.value.status == Status.ERROR) {
            if (exo.playbackState != Player.STATE_READY && !exo.isPlaying) return
        }
        val st = when {
            exo.playbackState == Player.STATE_IDLE -> return
            exo.playbackState == Player.STATE_ENDED -> Status.ENDED
            exo.playbackState == Player.STATE_BUFFERING && exo.playWhenReady -> Status.BUFFERING
            exo.isPlaying -> Status.PLAYING
            else -> Status.PAUSED
        }
        _state.update { it.copy(status = st) }
        PlaybackService.refresh(appCtx)
    }

    /** The TV is the master clock; the phone's audio follows it within ~0.2 s. */
    private fun syncToCast(r: RemoteMediaClient) {
        if (_state.value.status == Status.LOADING || _state.value.current == null) return
        if (r.mediaInfo == null && r.playerState == MediaStatus.PLAYER_STATE_UNKNOWN) return
        val now = System.currentTimeMillis()
        val castPos = r.approximateStreamPosition
        val target = (castPos - Prefs.mix.value.syncOffsetMs).coerceAtLeast(0)
        fun correct() {
            if (exo.playbackState != Player.STATE_READY) return
            val drift = exo.currentPosition - target
            if (abs(drift) > 180 && now - lastCorrectionAt > 1500) {
                exo.seekTo(target)
                lastCorrectionAt = now
            }
        }
        val status = when (r.playerState) {
            MediaStatus.PLAYER_STATE_PLAYING -> {
                correct()
                if (!exo.playWhenReady) exo.play()
                Status.PLAYING
            }
            MediaStatus.PLAYER_STATE_PAUSED -> {
                if (exo.playWhenReady) exo.pause()
                correct()
                Status.PAUSED
            }
            MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> {
                if (exo.playWhenReady) exo.pause()
                Status.BUFFERING
            }
            MediaStatus.PLAYER_STATE_IDLE -> {
                if (exo.playWhenReady) exo.pause()
                when (r.idleReason) {
                    MediaStatus.IDLE_REASON_FINISHED -> {
                        if (!finishHandled) {
                            finishHandled = true
                            scope.launch { next() }
                        }
                        Status.ENDED
                    }
                    MediaStatus.IDLE_REASON_ERROR -> Status.ERROR
                    else -> _state.value.status
                }
            }
            else -> _state.value.status
        }
        _state.update {
            it.copy(
                status = status,
                error = if (status == Status.ERROR && it.error == null) "The TV could not play this video" else it.error,
                positionMs = castPos,
                durationMs = r.streamDuration.takeIf { d -> d > 0 } ?: it.durationMs,
            )
        }
    }

    // ---------------------------------------------------------------- cast session

    private fun onCastConnected(session: CastSession) {
        if (castSession === session) return
        val pos = _state.value.positionMs
        val wasPlaying = exo.playWhenReady
        castSession = session
        _state.update { it.copy(castDevice = session.castDevice?.friendlyName ?: "TV") }
        if (_state.value.current != null) load(_state.value.index, pos, autoplay = wasPlaying || _state.value.status == Status.PLAYING)
    }

    private fun onCastDisconnected() {
        if (castSession == null) return
        val pos = _state.value.positionMs
        castSession = null
        _state.update { it.copy(castDevice = null) }
        if (_state.value.current != null) load(_state.value.index, pos, autoplay = false)
    }

    private val sessionListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) = onCastConnected(session)
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = onCastConnected(session)
        override fun onSessionEnded(session: CastSession, error: Int) = onCastDisconnected()
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionStartFailed(session: CastSession, error: Int) {}
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
    }

    /** True when something is going on that should keep the app alive in the background. */
    val isActive: Boolean
        get() = mic.running.value || Prefs.mix.value.micEnabled ||
            _state.value.status in setOf(Status.PLAYING, Status.BUFFERING, Status.LOADING)

    fun serviceIntent(): Intent = Intent(appCtx, PlaybackService::class.java)
}
