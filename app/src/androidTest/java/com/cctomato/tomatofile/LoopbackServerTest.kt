package com.cctomato.tomatofile

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cctomato.tomatofile.data.player.MediaStreamServer
import com.cctomato.tomatofile.data.player.RandomAccessReader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI

/**
 * Runs the real loopback server on a device. This is where IPv6/IPv4 loopback differences show
 * up: JVM unit tests on the host can succeed while the same code fails on Android.
 */
@RunWith(AndroidJUnit4::class)
class LoopbackServerTest {

    private class PatternReader(size: Int) : RandomAccessReader {
        private val data = ByteArray(size) { (it % 251).toByte() }
        override val size: Long get() = data.size.toLong()
        override fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || offset >= data.size) return ByteArray(0)
            return data.copyOfRange(offset.toInt(), minOf(offset.toInt() + length, data.size))
        }
        override fun close() = Unit
    }

    private val server = MediaStreamServer()

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun loopbackAddressResolvesToAReachableFamily() {
        val loopback = InetAddress.getLoopbackAddress()
        println("LOOPBACK=${loopback.hostAddress} ipv6=${loopback is java.net.Inet6Address}")
        assertTrue("loopback must report an address", loopback.hostAddress.isNotEmpty())
    }

    @Test
    fun servesRangedBytesOverTheRealSocket() {
        val url = server.register(PatternReader(1024), "video/x-matroska", "1.mkv")
        println("URL=$url")
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        conn.setRequestProperty("Range", "bytes=100-199")
        assertEquals(206, conn.responseCode)
        val body = conn.inputStream.readBytes()
        assertEquals(100, body.size)
        assertEquals(100, body[0].toInt() and 0xFF)
    }

    @Test
    fun headReportsRealLength() {
        val url = server.register(PatternReader(4096), "video/x-matroska", "movie.mkv")
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = "HEAD"
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        assertEquals(200, conn.responseCode)
        assertEquals(4096L, conn.getHeaderField("Content-Length").toLong())
    }

    @Test
    fun ipv4LoopbackIsReachable() {
        val url = server.register(PatternReader(64), "video/mp4", "a.mp4")
        val port = URI(url).port
        // The URL the app hands to ijkplayer must be connectable from this process.
        val socket = java.net.Socket()
        socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 3000)
        socket.close()
    }
}
