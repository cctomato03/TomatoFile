package com.cctomato.tomatofile.data.player

import fi.iki.elonen.NanoHTTPD
import java.io.Closeable
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Loopback HTTP server that exposes one [RandomAccessReader] over `http://127.0.0.1`.
 *
 * mpv would otherwise re-authenticate on
 * every range request. Serving the already-open reader over HTTP instead gives every source the
 * same seekable `http://` URL, and FFmpeg's HTTP protocol handles ranges, retries and buffering.
 *
 * The server binds IPv4 loopback explicitly. `InetAddress.getLoopbackAddress()` returns `::1` on
 * Android, which makes the listen socket IPv6-only, while FFmpeg resolves `127.0.0.1` to IPv4 —
 * the connection is then refused and every file fails to open.
 */
class MediaStreamServer : NanoHTTPD(V4_LOOPBACK, 0), Closeable {

    private class Session(
        val reader: RandomAccessReader,
        val mimeType: String,
        val name: String
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    private val nextToken = AtomicLong()

    @Volatile
    private var started = false

    fun ensureStarted() {
        if (started) return
        synchronized(this) {
            if (started) return
            start(SOCKET_READ_TIMEOUT_MS, true)
            started = true
        }
    }

    /** Registers [reader] and returns the URL the player should open. */
    fun register(reader: RandomAccessReader, mimeType: String, name: String): String {
        ensureStarted()
        // The counter keeps tokens unique even when the same file is registered twice in one tick.
        val token = java.lang.Long.toHexString(System.nanoTime()) + "-" +
            java.lang.Long.toHexString(nextToken.incrementAndGet())
        sessions[token] = Session(reader, mimeType, name)
        return "http://$V4_LOOPBACK:$listeningPort/media/$token"
    }

    fun unregister(url: String) {
        sessions.remove(url.substringAfterLast('/'))?.let { runCatching { it.reader.close() } }
    }

    fun releaseAll() {
        sessions.values.forEach { runCatching { it.reader.close() } }
        sessions.clear()
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.uri == "/health") {
            return newFixedLengthResponse(Response.Status.OK, MIME_PLAINTEXT, "ok")
        }
        val entry = sessions[session.uri.substringAfterLast('/')]
            ?: return newFixedLengthResponse(
                Response.Status.NOT_FOUND, MIME_PLAINTEXT, "session expired"
            )

        val total = entry.reader.size
        val range = parseRange(session.headers["range"], total)

        if (range == null) {
            if (session.method == Method.HEAD) {
                return fixedResponse(Response.Status.OK, entry.mimeType, null, total)
            }
            val body = ReaderRangeInputStream(entry.reader, 0L, total)
            return fixedResponse(Response.Status.OK, entry.mimeType, body, total).apply {
                addHeader("Content-Disposition", "inline; filename=\"${entry.name}\"")
            }
        }

        if (range.start < 0L || range.end < range.start) {
            return newFixedLengthResponse(
                Response.Status.RANGE_NOT_SATISFIABLE, MIME_PLAINTEXT, "range not satisfiable"
            ).apply { addHeader("Content-Range", "bytes */$total") }
        }

        val length = if (total <= 0L) 0L else range.end - range.start + 1
        val response = if (session.method == Method.HEAD) {
            fixedResponse(Response.Status.PARTIAL_CONTENT, entry.mimeType, null, length)
        } else {
            fixedResponse(
                Response.Status.PARTIAL_CONTENT,
                entry.mimeType,
                ReaderRangeInputStream(entry.reader, range.start, length),
                length
            )
        }
        val totalText = if (total > 0L) total.toString() else "*"
        response.addHeader("Content-Range", "bytes ${range.start}-${range.end}/$totalText")
        response.setKeepAlive(true)
        return response
    }

    /**
     * Builds a fixed-length response that always advertises its length.
     *
     * NanoHTTPD omits `Content-Length` when the data stream is null, which breaks the HEAD probe
     * FFmpeg uses to learn a file's size. Setting the header explicitly keeps HEAD and ranged GETs
     * consistent.
     */
    private fun fixedResponse(
        status: Response.IStatus,
        mimeType: String,
        data: InputStream?,
        length: Long
    ): Response {
        val response = newFixedLengthResponse(status, mimeType, data, length)
        response.addHeader("Accept-Ranges", "bytes")
        if (length >= 0L) response.addHeader("Content-Length", length.toString())
        return response
    }

    private class ByteRange(val start: Long, val end: Long)

    /**
     * Only single ranges are supported; FFmpeg issues exactly one. A multi-range request degrades
     * to its first range rather than failing.
     */
    private fun parseRange(header: String?, total: Long): ByteRange? {
        if (header.isNullOrBlank()) return null
        if (!header.startsWith("bytes=", ignoreCase = true)) return null
        val spec = header.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val rawStart = spec.substring(0, dash).trim()
        val rawEnd = spec.substring(dash + 1).trim()

        if (rawStart.isEmpty()) {
            val suffix = rawEnd.toLongOrNull() ?: return null
            if (suffix <= 0L) return ByteRange(-1L, -1L)
            if (total <= 0L) return ByteRange(0L, Long.MAX_VALUE)
            val start = (total - suffix).coerceAtLeast(0L)
            return ByteRange(start, total - 1L)
        }

        val start = rawStart.toLongOrNull() ?: return null
        val requestedEnd = rawEnd.toLongOrNull()
        if (total > 0L) {
            if (start >= total) return ByteRange(total, total - 1L)
            val end = (requestedEnd ?: (total - 1L)).coerceAtMost(total - 1L)
            return ByteRange(start, end)
        }
        return ByteRange(start, requestedEnd ?: Long.MAX_VALUE)
    }

    override fun close() {
        releaseAll()
        stop()
    }

    private companion object {
        const val SOCKET_READ_TIMEOUT_MS = 30_000

        /** IPv4 loopback literal, so the listener and the URL always use the same family. */
        const val V4_LOOPBACK = "127.0.0.1"
    }
}

/**
 * Streams [length] bytes out of a [RandomAccessReader] starting at [start]. Reads are chunked so a
 * multi-gigabyte 4K file never lands in memory.
 */
private class ReaderRangeInputStream(
    private val reader: RandomAccessReader,
    start: Long,
    private val length: Long
) : InputStream() {
    private var position = start
    private var remaining = length
    private var buffer = ByteArray(0)
    private var bufferOffset = 0

    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) <= 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(destination: ByteArray, offset: Int, count: Int): Int {
        if (remaining <= 0L) return -1
        if (bufferOffset >= buffer.size) {
            val wanted = minOf(CHUNK_BYTES.toLong(), remaining).toInt()
            // A network hiccup must surface as end-of-stream rather than an exception thrown
            // inside NanoHTTPD's worker thread, which would abort the whole response.
            buffer = runCatching { reader.read(position, wanted) }.getOrDefault(ByteArray(0))
            bufferOffset = 0
            if (buffer.isEmpty()) {
                remaining = 0L
                return -1
            }
        }
        val available = buffer.size - bufferOffset
        val take = minOf(count, available)
        System.arraycopy(buffer, bufferOffset, destination, offset, take)
        bufferOffset += take
        position += take
        remaining -= take
        return take
    }

    override fun available(): Int =
        if (remaining <= 0L) 0 else minOf(remaining, Int.MAX_VALUE.toLong()).toInt()

    override fun close() {
        remaining = 0L
        buffer = ByteArray(0)
    }

    private companion object {
        /**
         * Bytes fetched per underlying read. A ranged read costs a full HTTP request (auth,
         * headers, TLS) on remote backends, so 4K playback would stall at the older 256 KB:
         * measured throughput was 0.39 MB/s versus 3.57 MB/s for one long-lived stream.
         * 8 MB amortises the per-request cost while staying well under a low-end device's heap.
         */
        const val CHUNK_BYTES = 8 * 1024 * 1024
    }
}