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
import com.karaokecast.audio.AudioDev
import com.karaokecast.audio.AudioDevices
import com.karaokecast.audio.LatencyTest
import com.karaokecast.audio.LiveMixer
import com.karaokecast.audio.MixPlan
import com.karaokecast.data.RoutingSettings
import android.media.AudioDeviceInfo
import kotlinx.coroutines.flow.combine
import java.util.concurrent.Executors
import com.karaokecast.data.CastAudio
import com.karaokecast.data.MixSettings
import com.karaokecast.download.TvMux
import com.karaokecast.audio.VoiceEq
import java.io.IOException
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
    private const val NO_LAN = "Phone has no Wi-Fi address the TV can reach"
    private lateinit var appCtx: Context
    lateinit var exo: ExoPlayer
        private set
    private val processor = GainBalanceAudioProcessor()
    lateinit var mic: LiveMixer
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
        /** Prepares (if needed) and returns a URL + mime of video WITH sound for the TV, or throws. */
        val castWithSound: () -> Pair<String, String>,
        val height: Int,
        val fromDownload: Boolean,
    )

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        mic = LiveMixer(appCtx)
        exo = newPlayer(processor)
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

        scope.launch {
            combine(Prefs.mix, Prefs.routing, AudioDevices.inputs, AudioDevices.outputs) { m, r, i, o ->
                Route(m, r, i, o)
            }.collect { lastRoute = it; applyRouting(it.mix, it.routing, it.inputs, it.outputs) }
        }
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

    private class Route(val mix: MixSettings, val routing: RoutingSettings, val inputs: List<AudioDev>, val outputs: List<AudioDev>)

    /** Mixer restarts can block for a moment (e.g. Bluetooth mic connecting), so they run off the UI thread. */
    private val mixerExec = Executors.newSingleThreadExecutor()
    private var micWanted = false
    private var lastRoute: Route? = null
    /** True while the latency test owns the mic and speaker. */
    @Volatile private var testing = false
    private var primaryKey: String? = "unset"
    /** Extra music delay of the output the main player feeds (its "zero" for the other outputs). */
    private var primaryDelayMs = 0
    private val auxPlayers = LinkedHashMap<String, AuxPlayer>()

    private fun newPlayer(proc: GainBalanceAudioProcessor): ExoPlayer {
        val renderers = object : DefaultRenderersFactory(appCtx) {
            override fun buildAudioSink(
                context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioProcessors(arrayOf(proc))
                .build()
        }
        return ExoPlayer.Builder(appCtx, renderers)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                false,
            )
            .build()
    }

    /** Plays the song's music on one extra output, kept in step with the main player. */
    private class AuxPlayer(val device: AudioDeviceInfo?, val player: ExoPlayer, val proc: GainBalanceAudioProcessor) {
        var delayMs = 0
        var lastSeek = 0L
        private var speed = 1f
        var source: Uri? = null

        fun setSpeed(s: Float) {
            if (kotlin.math.abs(s - speed) > 0.002f) {
                speed = s
                player.setPlaybackSpeed(s)
            }
        }
    }

    private fun currentMusicUri(): Uri? = prepared?.let { it.audioUri ?: it.videoUri }

    private var lastCastAudio: CastAudio? = null
    /** Casting in "TV plays the song" mode: the phone plays no music. */
    private val tvAudio: Boolean get() = rmc != null && Prefs.mix.value.castAudio == CastAudio.TV

    /** In TV mode the music level slider sets the TV's stream volume (0 dB = full). */
    private fun applyTvVolume() {
        if (!tvAudio) return
        val r = rmc ?: return
        if (r.mediaInfo == null) return
        r.setStreamVolume(Dsp.dbToLinear(Prefs.mix.value.videoGainDb).toDouble().coerceIn(0.0, 1.0))
    }

    /**
     * The receiver keeps its stream-mute setting across songs, so a mute from "Phone mixes" mode
     * can carry over and silence "TV plays the song" mode (or the reverse). Re-assert it every tick.
     */
    private fun enforceTvMute(r: RemoteMediaClient) {
        val st = r.mediaStatus ?: return
        if (r.mediaInfo == null) return
        val wantMuted = Prefs.mix.value.castAudio != CastAudio.TV
        if (st.isMute != wantMuted) {
            Log.i(TAG, "TV stream mute was ${st.isMute}, setting $wantMuted")
            r.setStreamMute(wantMuted)
            if (!wantMuted) applyTvVolume()
        } else if (!wantMuted && st.streamVolume < 0.01) {
            applyTvVolume()
        }
    }

    private fun AuxPlayer.load(uri: Uri?) {
        source = uri
        player.stop()
        if (uri == null) return
        player.setMediaSource(sourceFor(uri))
        player.prepare()
        player.playWhenReady = false // syncAux() starts it in step with the main player
    }

    /**
     * Applies the mixer settings and the device routing:
     *  - mic: every enabled mic goes to every enabled output that has "Mic" on (LiveMixer)
     *  - music: the main player feeds the first output with "Music" on; each other one gets an AuxPlayer
     */
    private fun applyRouting(m: MixSettings, r: RoutingSettings, ins: List<AudioDev>, outs: List<AudioDev>) {
        mic.gain = Dsp.dbToLinear(m.micGainDb)
        mic.balance = m.micBalance
        mic.echo = m.micEcho
        mic.eq = VoiceEq(m.eqBassDb, m.eqPresenceDb, m.eqAirDb, m.lowCut)
        mic.inputParams = ins.associate { it.key to (Dsp.dbToLinear(r.input(it.key).gainDb) to r.input(it.key).balance) }
        mic.outputParams = outs.associate { it.key to Dsp.dbToLinear(r.output(it.key).gainDb) }
        val canRecord = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val plan = if (m.micEnabled && canRecord && !testing) MixPlan(
            inputs = ins.filter { r.input(it.key).enabled },
            outputs = outs.filter { r.output(it.key).let { c -> c.enabled && c.mic } },
        ) else null
        mixerExec.execute { mic.apply(plan) }
        if (m.micEnabled != micWanted) {
            micWanted = m.micEnabled
            PlaybackService.refresh(appCtx)
        }

        val master = Dsp.dbToLinear(m.videoGainDb)
        if (m.castAudio != lastCastAudio) {
            val wasTv = lastCastAudio == CastAudio.TV
            lastCastAudio = m.castAudio
            // Switching modes mid-song: reload so the TV gets (or loses) the song's sound.
            if (rmc != null && _state.value.current != null && (wasTv || m.castAudio == CastAudio.TV)) {
                val playing = _state.value.status == Status.PLAYING || _state.value.status == Status.BUFFERING
                load(_state.value.index, _state.value.positionMs, autoplay = playing)
            }
        }
        applyTvVolume()
        // In "TV plays the song" mode the phone's speakers get the voice only.
        val musicOuts = if (tvAudio) emptyList() else outs.filter { r.output(it.key).let { c -> c.enabled && c.music } }
        val primary = musicOuts.firstOrNull()
        if (primary?.key != primaryKey) {
            primaryKey = primary?.key
            exo.setPreferredAudioDevice(primary?.info)
        }
        processor.gain = if (primary == null) 0f else master * Dsp.dbToLinear(r.output(primary.key).gainDb)
        processor.balance = m.videoBalance
        primaryDelayMs = primary?.let { r.output(it.key).delayMs } ?: 0

        val wanted = musicOuts.drop(1)
        auxPlayers.keys.toList()
            .filter { k -> wanted.none { it.key == k && it.info?.id == auxPlayers[k]?.device?.id } }
            .forEach { k -> auxPlayers.remove(k)?.player?.release() }
        for (d in wanted) {
            val cfg = r.output(d.key)
            val a = auxPlayers.getOrPut(d.key) {
                val proc = GainBalanceAudioProcessor()
                val p = newPlayer(proc).apply {
                    setPreferredAudioDevice(d.info)
                    trackSelectionParameters = trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
                }
                AuxPlayer(d.info, p, proc).also { it.load(currentMusicUri()) }
            }
            a.proc.gain = master * Dsp.dbToLinear(cfg.gainDb)
            a.proc.balance = m.videoBalance
            a.delayMs = cfg.delayMs
        }
    }

    /**
     * Measures the real mic → speaker delay of [input] → [output]. Music and the live mic pause
     * for the ~8 s test, then everything resumes as it was. Results arrive in LatencyTest.state.
     */
    fun runLatencyTest(input: AudioDev, output: AudioDev) {
        if (testing) return
        testing = true
        LatencyTest.markStarting()
        rmc?.pause() ?: exo.pause()
        lastRoute?.let { applyRouting(it.mix, it.routing, it.inputs, it.outputs) } // stops the live mixer
        mixerExec.execute {
            try {
                LatencyTest.run(appCtx, input, output)
            } finally {
                scope.launch {
                    testing = false
                    lastRoute?.let { applyRouting(it.mix, it.routing, it.inputs, it.outputs) }
                }
            }
        }
    }

    /** Keeps every extra output's music within ~20 ms of the main clock (TV or main player). */
    private fun syncAux() {
        if (auxPlayers.isEmpty() || prepared == null || _state.value.status == Status.LOADING) return
        val r = rmc
        val playing: Boolean
        val base: Long
        if (r != null) {
            playing = r.playerState == MediaStatus.PLAYER_STATE_PLAYING
            base = r.approximateStreamPosition - Prefs.mix.value.syncOffsetMs
        } else {
            if (exo.playbackState == Player.STATE_IDLE) return
            playing = exo.isPlaying
            base = exo.currentPosition + primaryDelayMs
        }
        val now = System.currentTimeMillis()
        for (a in auxPlayers.values) {
            val p = a.player
            if (a.source == null || p.playbackState == Player.STATE_IDLE) continue
            val target = (base - a.delayMs).coerceAtLeast(0)
            val drift = p.currentPosition - target
            if (!playing) {
                if (p.playWhenReady) p.pause()
                a.setSpeed(1f)
                if (abs(drift) > 100 && p.playbackState == Player.STATE_READY && now - a.lastSeek > 500) {
                    p.seekTo(target); a.lastSeek = now
                }
                continue
            }
            if (!p.playWhenReady) {
                p.seekTo(target); a.lastSeek = now
                p.play()
                continue
            }
            if (p.playbackState != Player.STATE_READY) continue
            when {
                abs(drift) > 400 -> if (now - a.lastSeek > 1500) {
                    p.seekTo(target); a.lastSeek = now; a.setSpeed(1f)
                }
                // Small drift: nudge the speed (pitch is kept) instead of jumping.
                abs(drift) > 20 -> a.setSpeed(1f - (drift / 2000f).coerceIn(-0.05f, 0.05f))
                else -> a.setSpeed(1f)
            }
        }
    }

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
            if (!tvAudio) exo.seekTo((ms - Prefs.mix.value.syncOffsetMs - primaryDelayMs).coerceAtLeast(0))
            lastCorrectionAt = System.currentTimeMillis()
        } else {
            exo.seekTo(ms)
        }
        _state.update { it.copy(positionMs = ms) }
    }

    fun stop() {
        loadJob?.cancel()
        exo.stop()
        auxPlayers.values.forEach { it.player.stop(); it.source = null }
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
            auxPlayers.values.forEach { it.player.stop(); it.source = null }
            val p = try {
                withContext(Dispatchers.IO) { prepare(item) }
            } catch (e: Exception) {
                Log.w(TAG, "resolve failed", e)
                _state.update { it.copy(status = Status.ERROR, error = e.message ?: "Could not load video") }
                return@launch
            }
            prepared = p
            if (!tvAudio) auxPlayers.values.forEach { it.load(p.audioUri ?: p.videoUri) }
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
                castWithSound = {
                    val file = local.audioFile?.let { TvMux.muxedFor(local.videoFile.parentFile!!, local.videoFile, it) }
                        ?: local.videoFile
                    val key = "${item.id}/tv"
                    MediaServer.register(key, Source.FileSource(file, "video/mp4"))
                    (MediaServer.lanUrl(key) ?: throw IOException(NO_LAN)) to (if (file == local.videoFile) local.videoMime else "video/mp4")
                },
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
        val withSound = m.muxed ?: m.video.takeIf { m.audio == null }
        val tv = withSound?.let { serve("tv", it.url, it.mime, it.length).second to it.mime }
        return Prepared(m.item, vLocal, aLocal, vCast, m.video.mime,
            castWithSound = {
                tv?.let { (url, mime) -> (url ?: throw IOException(NO_LAN)) to mime }
                    ?: throw IOException("YouTube offers no TV-ready version with sound for this video. " +
                        "Download it first, or switch the TV sound to \"Phone mixes\".")
            },
            height = m.video.height, fromDownload = false)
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

    private suspend fun loadOnCast(r: RemoteMediaClient, p: Prepared, startMs: Long, autoplay: Boolean) {
        if (Prefs.mix.value.castAudio == CastAudio.TV) {
            // The TV plays the song with its sound; the phone only does the live voice.
            exo.stop()
            exo.clearMediaItems()
            auxPlayers.values.forEach { it.player.stop(); it.source = null }
            val (url, mime) = try {
                withContext(Dispatchers.IO) { p.castWithSound() }
            } catch (e: Exception) {
                _state.update { it.copy(status = Status.ERROR, error = e.message ?: "Couldn't prepare the video for the TV") }
                return
            }
            sendToCast(r, p, url, mime, startMs, autoplay, muted = false)
            return
        }
        // Phone side: audio only (no need to download the video twice).
        val audioSrc = p.audioUri?.let { sourceFor(it) } ?: sourceFor(p.videoUri)
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
        exo.setMediaSource(audioSrc, (startMs - Prefs.mix.value.syncOffsetMs - primaryDelayMs).coerceAtLeast(0))
        exo.prepare()
        exo.playWhenReady = false // follows the TV, see syncToCast()

        val url = p.castVideoUrl
        if (url == null) {
            _state.update { it.copy(status = Status.ERROR, error = NO_LAN) }
            return
        }
        sendToCast(r, p, url, p.videoMime, startMs, autoplay, muted = true)
    }

    private fun sendToCast(r: RemoteMediaClient, p: Prepared, url: String, mime: String, startMs: Long, autoplay: Boolean, muted: Boolean) {
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, p.item.title)
            putString(MediaMetadata.KEY_SUBTITLE, p.item.uploader)
            p.item.thumbnail?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val info = MediaInfo.Builder(url)
            .setContentUrl(url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(mime)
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
                // Mix mode: the TV must stay silent (its stream has no sound anyway); audio comes from the phone.
                r.setStreamMute(muted)
                if (!muted) applyTvVolume()
            } else {
                _state.update { it.copy(status = Status.ERROR, error = "TV could not load the video (${res.status.statusCode})") }
            }
        }
    }

    // ---------------------------------------------------------------- sync / status

    private fun tick() {
        syncAux()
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
        enforceTvMute(r)
        val now = System.currentTimeMillis()
        val castPos = r.approximateStreamPosition
        val target = (castPos - Prefs.mix.value.syncOffsetMs - primaryDelayMs).coerceAtLeast(0)
        fun correct() {
            if (tvAudio) return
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
                if (!exo.playWhenReady && !tvAudio) exo.play()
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
        lastRoute?.let { applyRouting(it.mix, it.routing, it.inputs, it.outputs) }
        if (_state.value.current != null) load(_state.value.index, pos, autoplay = wasPlaying || _state.value.status == Status.PLAYING)
    }

    private fun onCastDisconnected() {
        if (castSession == null) return
        val pos = _state.value.positionMs
        castSession = null
        _state.update { it.copy(castDevice = null) }
        lastRoute?.let { applyRouting(it.mix, it.routing, it.inputs, it.outputs) }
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
