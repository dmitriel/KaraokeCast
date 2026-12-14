package com.karaokecast.download

import android.annotation.SuppressLint
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Joins a video-only file and an audio-only file into one MP4 (no re-encoding, takes seconds),
 * so a Chromecast can play the song with its sound. Used for downloaded songs in "TV plays the
 * song" mode; the result is cached next to the download.
 */
object TvMux {
    fun muxedFor(dir: File, video: File, audio: File): File {
        val out = File(dir, "tv.mp4")
        if (out.exists() && out.lastModified() >= maxOf(video.lastModified(), audio.lastModified())) return out
        val tmp = File(dir, "tv.mp4.part")
        tmp.delete()
        try {
            mux(video, audio, tmp)
        } catch (e: Exception) {
            tmp.delete()
            throw IOException("Couldn't prepare this download for the TV (${e.message})", e)
        }
        if (!tmp.renameTo(out)) throw IOException("Couldn't save the TV copy")
        return out
    }

    @SuppressLint("WrongConstant") // sample flags from MediaExtractor map 1:1 onto MediaCodec buffer flags
    private fun mux(video: File, audio: File, out: File) {
        val sources = listOf(video to "video/", audio to "audio/").map { (f, prefix) ->
            val ex = MediaExtractor().apply { setDataSource(f.path) }
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true
            } ?: run { ex.release(); throw IOException("no ${prefix.trimEnd('/')} track in ${f.name}") }
            ex.selectTrack(track)
            ex to ex.getTrackFormat(track)
        }
        val audioMime = sources[1].second.getString(MediaFormat.KEY_MIME)
        if (audioMime != MediaFormat.MIMETYPE_AUDIO_AAC) {
            sources.forEach { it.first.release() }
            throw IOException("the audio is $audioMime, not AAC")
        }
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val tracks = sources.map { muxer.addTrack(it.second) }
            muxer.start()
            val buf = ByteBuffer.allocate(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            // Interleave by time so the TV can stream the file without jumping back and forth.
            val done = BooleanArray(2)
            while (!done[0] || !done[1]) {
                val i = (0..1).filter { !done[it] }.minBy { sources[it].first.sampleTime }
                val ex = sources[i].first
                val n = ex.readSampleData(buf, 0)
                if (n < 0) { done[i] = true; continue }
                info.set(0, n, ex.sampleTime, ex.sampleFlags)
                muxer.writeSampleData(tracks[i], buf, info)
                ex.advance()
            }
            muxer.stop()
        } finally {
            runCatching { muxer.release() }
            sources.forEach { runCatching { it.first.release() } }
        }
    }
}
