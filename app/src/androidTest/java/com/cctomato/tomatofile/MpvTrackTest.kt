package com.cctomato.tomatofile

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.cctomato.tomatofile.data.player.MpvPlayer
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies audio/subtitle switching and that the loopback stream path works end to end. */
@RunWith(AndroidJUnit4::class)
class MpvTrackTest {

    private val url = "http://cctomato:cctomato@10.0.2.2:8090/1.mkv"

    private class Probe : MpvPlayer.Callback {
        override fun onPropertyChanged(name: String) {}
        override fun onEvent(eventId: Int) {}
        override fun onLog(message: String) {}
    }

    @Test
    fun switchesAudioAndSubtitleTracks() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val player = MpvPlayer(ctx, Probe())
        player.init()
        player.play(url)

        var waited = 0L
        while (waited < 120_000L && player.durationMs() <= 0L) {
            Thread.sleep(500); waited += 500
        }
        Thread.sleep(2500)

        val tracks = player.trackList().orEmpty()
        println("TRK_LIST=${tracks.replace("\n", " | ")}")

        // Switch to the AC3 (second audio) and a Chinese subtitle.
        player.selectAudio(2)
        Thread.sleep(1200)
        println("TRK_AID=${player.getPropertyStringSafe("aid")}")

        player.selectSubtitle(3)
        Thread.sleep(1200)
        println("TRK_SID=${player.getPropertyStringSafe("sid")}")

        // Subtitle off must be accepted as well.
        player.selectSubtitle(0)
        Thread.sleep(800)
        println("TRK_SID_OFF=${player.getPropertyStringSafe("sid")}")

        val aid = player.getPropertyStringSafe("aid")
        val sidAfterOff = player.getPropertyStringSafe("sid")
        println("TRK_OK aid=$aid sid=$sidAfterOff")

        player.destroy()
        assertTrue("audio switch should apply", aid == "2")
        assertTrue("subtitle should be off", sidAfterOff == "no" || sidAfterOff == "0")
    }
}
