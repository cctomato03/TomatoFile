package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.subtitle.SubtitleCue
import com.cctomato.tomatofile.data.subtitle.SubtitleLine
import com.cctomato.tomatofile.data.subtitle.SubtitleRun
import com.cctomato.tomatofile.data.subtitle.SubtitleTextStyle
import com.cctomato.tomatofile.ui.player.findActiveCue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Covers the cue lookup used by the subtitle overlay; overlaps and gaps are the tricky parts. */
class SubtitleCueLookupTest {

    private fun cue(startMs: Long, endMs: Long, text: String = "line"): SubtitleCue =
        SubtitleCue(
            startMs = startMs,
            endMs = endMs,
            lines = listOf(
                SubtitleLine(listOf(SubtitleRun(text, SubtitleTextStyle(fontSize = 40f))))
            )
        )

    @Test
    fun findsTheOnlyCue() {
        val cues = listOf(cue(1000, 2000, "a"), cue(3000, 4000, "b"))
        assertEquals("a", findActiveCue(cues, 1500)?.lines?.single()?.text)
        assertEquals("b", findActiveCue(cues, 3000)?.lines?.single()?.text)
        assertEquals("b", findActiveCue(cues, 3999)?.lines?.single()?.text)
    }

    @Test
    fun returnsNullBetweenCues() {
        val cues = listOf(cue(1000, 2000), cue(3000, 4000))
        assertNull(findActiveCue(cues, 0))
        assertNull(findActiveCue(cues, 2000))
        assertNull(findActiveCue(cues, 2500))
        assertNull(findActiveCue(cues, 5000))
    }

    @Test
    fun prefersOverlappingCueThatStartedLater() {
        // A long cue under a short one: the short one must win while it runs.
        val cues = listOf(cue(1000, 10_000, "long"), cue(3000, 4000, "short"))
        assertEquals("short", findActiveCue(cues, 3500)?.lines?.single()?.text)
        // After the short cue ends the long one is visible again.
        assertEquals("long", findActiveCue(cues, 5000)?.lines?.single()?.text)
    }

    @Test
    fun treatsOpenEndedCueAsRunning() {
        // PGS cues have no end time until a later presentation clears them.
        val cues = listOf(cue(1000, Long.MAX_VALUE, "bitmap"))
        assertEquals("bitmap", findActiveCue(cues, 1000)?.lines?.single()?.text)
        assertEquals("bitmap", findActiveCue(cues, 60 * 60 * 1000L)?.lines?.single()?.text)
    }

    @Test
    fun handlesEmptyList() {
        assertNull(findActiveCue(emptyList(), 1000))
    }
}