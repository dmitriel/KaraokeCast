package com.karaokecast.server

import android.util.Log
import com.karaokecast.yt.Http
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/** A byte source the server can serve with HTTP Range support. */
sealed interface Source {
    val mime: String
    val length: Long
    fun open(start: Long, end: Long): InputStream

    class FileSource(val file: File, override val mime: String) : Source {
        override val length: Long get() = file.length()
        override fun open(start: Long, end: Long): InputStream = RangeFileInputStream(file, start, end)
    }

    /** Proxies a remote (YouTube) stream, fetching it in chunks so it is never throttled. */
    class RemoteSource(val url: String, override val mime: String, override val length: Long) : Source {
        override fun open(start: Long, end: Long): InputStream = Http.openChunked(url, start, end)
    }
}

/**
 * Small HTTP server inside the app. The Chromecast fetches the video from it (downloaded files,
 * or YouTube streams proxied through the phone), and the local player reads audio from it.
 * Every path starts with a random token so other devices on the network can't browse it.
 */
object MediaServer {
    private const val TAG = "MediaServer"
    private val token: String = ByteArray(12).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }
    private val sources = ConcurrentHashMap<String, Source>()
    private var server: Server? = null

    val port: Int get() = server?.listeningPort ?: -1

    fun start() {
        if (server != null) return
        server = Server().also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true) }
        Log.i(TAG, "listening on $port")
    }

    fun register(key: String, source: Source) {
        sources[key] = source
    }

    fun unregisterPrefix(prefix: String) {
        sources.keys.removeAll { it.startsWith(prefix) }
    }

    fun localUrl(key: String) = "http://127.0.0.1:$port/$token/$key"

    /** URL reachable from the Chromecast, or null when the phone has no LAN address. */
    fun lanUrl(key: String): String? = lanAddress()?.let { "http://$it:$port/$token/$key" }

    fun lanAddress(): String? {
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces()?.toList() }.getOrNull() ?: return null
        val candidates = ifaces.filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { nif -> nif.inetAddresses.toList().filterIsInstance<Inet4Address>().map { nif.name to it } }
            .filter { it.second.isSiteLocalAddress }
        // Prefer Wi-Fi, then hotspot interfaces, then anything else private.
        return (candidates.firstOrNull { it.first.startsWith("wlan") }
            ?: candidates.firstOrNull { it.first.startsWith("ap") || it.first.startsWith("swlan") }
            ?: candidates.firstOrNull())?.second?.hostAddress
    }

    private class Server : NanoHTTPD(0) {
        override fun serve(session: IHTTPSession): Response {
            val path = session.uri.trimStart('/')
            if (!path.startsWith("$token/")) return text(Response.Status.FORBIDDEN, "forbidden")
            val src = sources[path.removePrefix("$token/")] ?: return text(Response.Status.NOT_FOUND, "not found")
            val total = src.length
            if (total <= 0) return text(Response.Status.INTERNAL_ERROR, "unknown length")

            var start = 0L
            var end = total - 1
            val range = session.headers["range"]
            val ranged = range != null && range.startsWith("bytes=")
            if (ranged) {
                val spec = range!!.removePrefix("bytes=").substringBefore(',').trim()
                val a = spec.substringBefore('-')
                val b = spec.substringAfter('-', "")
                if (a.isEmpty()) { // suffix range: last N bytes
                    start = (total - (b.toLongOrNull() ?: 0)).coerceAtLeast(0)
                } else {
                    start = a.toLongOrNull() ?: 0
                    if (b.isNotEmpty()) end = minOf(b.toLongOrNull() ?: end, total - 1)
                }
                if (start >= total || start > end) {
                    return text(Response.Status.RANGE_NOT_SATISFIABLE, "").apply {
                        addHeader("Content-Range", "bytes */$total")
                    }
                }
            }
            val len = end - start + 1
            val body: InputStream = if (session.method == Method.HEAD) ByteArrayInputStream(ByteArray(0))
            else try {
                src.open(start, end)
            } catch (e: Exception) {
                Log.w(TAG, "open failed for $path", e)
                return text(Response.Status.BAD_REQUEST, e.message ?: "error")
            }
            return newFixedLengthResponse(
                if (ranged) Response.Status.PARTIAL_CONTENT else Response.Status.OK, src.mime, body, len
            ).apply {
                addHeader("Accept-Ranges", "bytes")
                if (ranged) addHeader("Content-Range", "bytes $start-$end/$total")
                addHeader("Access-Control-Allow-Origin", "*")
                addHeader("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")
            }
        }

        private fun text(status: Response.Status, msg: String) =
            newFixedLengthResponse(status, NanoHTTPD.MIME_PLAINTEXT, msg)
    }
}

private class RangeFileInputStream(file: File, start: Long, private val end: Long) : InputStream() {
    private val raf = RandomAccessFile(file, "r").apply { seek(start) }
    private var pos = start

    override fun read(): Int {
        if (pos > end) return -1
        val r = raf.read()
        if (r >= 0) pos++
        return r
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos > end) return -1
        val n = raf.read(b, off, minOf(len.toLong(), end - pos + 1).toInt())
        if (n > 0) pos += n
        return n
    }

    override fun available(): Int = minOf(Int.MAX_VALUE.toLong(), end - pos + 1).toInt()
    override fun close() = raf.close()
}
