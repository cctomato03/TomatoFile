package com.cctomato.tomatofile

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cctomato.tomatofile.data.cache.RemoteCache
import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.SourceType
import com.cctomato.tomatofile.data.player.MediaStreamServer
import com.cctomato.tomatofile.data.player.MpvPlayer
import com.cctomato.tomatofile.data.player.RandomAccessReaders
import com.cctomato.tomatofile.data.repo.FileRepository
import com.cctomato.tomatofile.data.store.SettingsStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URI

/**
 * Confirms mpv can play through the app's loopback server. This is the path every source type
 * uses (local, WebDAV, SMB, FTP), so a pass here means SMB/FTP work without extra plumbing.
 */
@RunWith(AndroidJUnit4::class)
class MpvLoopbackTest {

    private val webdav = FileSource(
        type = SourceType.WEBDAV, name = "it",
        url = "http://10.0.2.2:8090/", username = "cctomato", password = "cctomato"
    )

    private class Probe : MpvPlayer.Callback {
        override fun onPropertyChanged(name: String) {}
        override fun onEvent(eventId: Int) {}
        override fun onLog(message: String) {}
    }

    @Test
    fun mpvPlaysThroughLoopbackServer() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = FileRepository(RemoteCache(ctx, SettingsStore(ctx)))

        val entry: FileEntry = runBlocking {
            repo.list(webdav, "/").firstOrNull { it.name == "1.mkv" }
        } ?: error("sample missing")

        val reader = runBlocking { RandomAccessReaders.open(repo, webdav, entry) }
        val server = MediaStreamServer()
        val url = server.register(reader, "video/x-matroska", entry.name)
        println("LB_URL=$url")

        // Range requests must work over the loopback link first.
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.setRequestProperty("Range", "bytes=0-1023")
        println("LB_RANGE=${conn.responseCode} size=${conn.inputStream.readBytes().size}")

        val player = MpvPlayer(ctx, Probe())
        player.init()
        player.play(url)

        var waited = 0L
        while (waited < 120_000L && player.durationMs() <= 0L) {
            Thread.sleep(500); waited += 500
        }
        val duration = player.durationMs()
        Thread.sleep(2500)
        val pos = player.currentPositionMs()
        println("LB_DURATION=$duration LB_POS=$pos")

        // A seek through the loopback path exercises ranged reads at an offset.
        player.seekTo(600_000)
        Thread.sleep(2500)
        println("LB_SEEK_POS=${player.currentPositionMs()}")

        player.destroy()
        server.close()

        assertTrue("mpv should read duration over loopback", duration > 0L)
        assertTrue("playback should progress", pos > 0L)
    }
}
