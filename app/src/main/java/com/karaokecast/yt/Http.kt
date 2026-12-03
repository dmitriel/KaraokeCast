package com.karaokecast.yt

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

object Http {
    const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private var requestNumber = 0

    /**
     * Builds a request for bytes [start, end] (inclusive) of a media stream.
     * googlevideo.com is fed the "range" URL parameter (what YouTube's own players do) instead of
     * the Range header: large open-ended Range requests get throttled or refused.
     */
    fun rangeRequest(url: String, start: Long, end: Long): Request {
        val b = Request.Builder()
        if (url.contains("googlevideo.com")) {
            val sep = if (url.contains('?')) "&" else "?"
            var u = "$url${sep}range=$start-$end"
            when {
                YoutubeParsingHelper.isWebStreamingUrl(url) -> {
                    u += "&rn=${++requestNumber}"
                    b.post(byteArrayOf(0x78, 0).toRequestBody())
                        .header("User-Agent", DESKTOP_UA)
                        .header("Origin", "https://www.youtube.com")
                        .header("Referer", "https://www.youtube.com/")
                }
                YoutubeParsingHelper.isVisionOsStreamingUrl(url) ->
                    b.header("User-Agent", YoutubeParsingHelper.getVisionOsUserAgent(NewPipe.getPreferredLocalization()))
                else -> b.header("User-Agent", DESKTOP_UA)
            }
            b.url(u)
        } else {
            b.url(url).header("User-Agent", DESKTOP_UA).header("Range", "bytes=$start-$end")
        }
        return b.build()
    }

    /** Opens bytes [start, end] of [url] fetching it in sequential chunks of [chunk] bytes. */
    fun openChunked(url: String, start: Long, end: Long, chunk: Long = 1L shl 20): InputStream =
        ChunkedRemoteInputStream(url, start, end, chunk)
}

private class ChunkedRemoteInputStream(
    private val url: String,
    private var pos: Long,
    private val end: Long,
    private val chunk: Long,
) : InputStream() {
    private var current: InputStream? = null
    private var currentEnd = -1L
    private var closed = false

    private fun ensure(): InputStream? {
        if (closed || pos > end) return null
        current?.let { return it }
        val cEnd = minOf(end, pos + chunk - 1)
        val resp = Http.client.newCall(Http.rangeRequest(url, pos, cEnd)).execute()
        if (!resp.isSuccessful) {
            resp.close()
            throw IOException("HTTP ${resp.code} fetching media")
        }
        currentEnd = cEnd
        return resp.body!!.byteStream().also { current = it }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        var attempts = 0
        while (true) {
            val s = ensure() ?: return -1
            val want = minOf(len.toLong(), currentEnd - pos + 1).toInt()
            val n = s.read(b, off, want)
            if (n > 0) {
                pos += n
                if (pos > currentEnd) nextChunk()
                return n
            }
            // The server closed this chunk early: request the remainder.
            nextChunk()
            if (++attempts > 3) throw IOException("Media stream ended unexpectedly")
        }
    }

    private fun nextChunk() {
        runCatching { current?.close() }
        current = null
    }

    override fun close() {
        closed = true
        nextChunk()
    }
}
