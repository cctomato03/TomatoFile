package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.player.MediaStreamServer
import com.cctomato.tomatofile.data.player.RandomAccessReader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

/**
 * Exercises the loopback server that feeds ijkplayer: full reads, byte ranges, suffix ranges and
 * unsatisfiable requests all have to behave the way FFmpeg's HTTP protocol expects.
 */
class MediaStreamServerTest {

    /** Serves a deterministic 1 KB payload so byte offsets are easy to assert. */
    private class PatternReader(size: Int) : RandomAccessReader {
        private val data = ByteArray(size) { (it % 251).toByte() }
        override val size: Long get() = data.size.toLong()

        override fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || offset >= data.size) return ByteArray(0)
            val end = minOf(offset.toInt() + length, data.size)
            return data.copyOfRange(offset.toInt(), end)
        }

        override fun close() = Unit
    }

    private val server = MediaStreamServer()
    private var url: String? = null

    @After
    fun tearDown() {
        url?.let { server.unregister(it) }
        server.close()
    }

    private fun open(name: String = "clip.mkv", size: Int = 1024): String =
        server.register(PatternReader(size), "video/x-matroska", name).also { url = it }

    private fun connection(target: String, range: String? = null): HttpURLConnection {
        val conn = URI(target).toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        if (range != null) conn.setRequestProperty("Range", range)
        return conn
    }

    private fun readAll(stream: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(256)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    @Test
    fun servesWholeFileWithLength() {
        val target = open()
        val conn = connection(target)
        assertEquals(200, conn.responseCode)
        assertEquals(1024L, conn.getHeaderField("Content-Length").toLong())
        assertEquals("bytes", conn.getHeaderField("Accept-Ranges"))
        val body = readAll(conn.inputStream)
        assertEquals(1024, body.size)
        // First byte of the pattern.
        assertEquals(0, body[0].toInt())
        assertEquals(250, body[250].toInt() and 0xFF)
    }

    @Test
    fun servesByteRange() {
        val target = open()
        val conn = connection(target, "bytes=100-199")
        assertEquals(206, conn.responseCode)
        assertEquals(100L, conn.getHeaderField("Content-Length").toLong())
        assertEquals("bytes 100-199/1024", conn.getHeaderField("Content-Range"))
        val body = readAll(conn.inputStream)
        assertEquals(100, body.size)
        // 100 % 251 == 100, which is the first byte of the slice.
        assertEquals(100, body[0].toInt() and 0xFF)
    }

    @Test
    fun servesOpenEndedRange() {
        val target = open()
        val conn = connection(target, "bytes=1000-")
        assertEquals(206, conn.responseCode)
        assertEquals(24L, conn.getHeaderField("Content-Length").toLong())
        assertEquals(24, readAll(conn.inputStream).size)
    }

    @Test
    fun servesSuffixRange() {
        val target = open()
        val conn = connection(target, "bytes=-10")
        assertEquals(206, conn.responseCode)
        assertEquals(10L, conn.getHeaderField("Content-Length").toLong())
        assertEquals("bytes 1014-1023/1024", conn.getHeaderField("Content-Range"))
    }

    @Test
    fun rejectsRangeBeyondEnd() {
        val target = open()
        val conn = connection(target, "bytes=5000-6000")
        assertEquals(416, conn.responseCode)
        assertEquals("bytes */1024", conn.getHeaderField("Content-Range"))
    }

    @Test
    fun headRequestHasNoBodyButRealLength() {
        val target = open()
        val conn = connection(target)
        conn.requestMethod = "HEAD"
        assertEquals(200, conn.responseCode)
        assertEquals(1024L, conn.getHeaderField("Content-Length").toLong())
    }

    @Test
    fun unknownTokenReturns404() {
        open()
        val conn = connection("http://127.0.0.1:${URI(url!!).port}/media/does-not-exist")
        assertEquals(404, conn.responseCode)
    }

    @Test
    fun healthEndpointAnswers() {
        val target = open()
        val conn = connection("http://127.0.0.1:${URI(target).port}/health")
        assertEquals(200, conn.responseCode)
        assertEquals("ok", readAll(conn.inputStream).toString(Charsets.UTF_8))
    }

    @Test
    fun registeredReadersGetDistinctUrls() {
        val first = server.register(PatternReader(16), "video/mp4", "same.mp4")
        val second = server.register(PatternReader(16), "video/mp4", "same.mp4")
        assertTrue(first != second)
        server.unregister(first)
        server.unregister(second)
    }
}
