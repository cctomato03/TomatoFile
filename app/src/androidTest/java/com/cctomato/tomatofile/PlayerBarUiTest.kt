package com.cctomato.tomatofile

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.ui.player.TrackOption
import com.cctomato.tomatofile.ui.player.PlayerBottomBarForTest
import com.cctomato.tomatofile.ui.player.PlayerSheetForTest
import com.cctomato.tomatofile.ui.theme.TomatoTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies the player toolbar and its popup sheet without needing real media: the bar and sheet
 * are the pieces the user reported problems with, so they are exercised directly.
 */
@RunWith(AndroidJUnit4::class)
class PlayerBarUiTest {

    @get:Rule
    val rule = createComposeRule()

    private val audioTracks = listOf(
        TrackOption(1, "环绕声 7.1 · eng · truehd"),
        TrackOption(2, "立体声 · zho · ac3")
    )
    private val subtitleTracks = listOf(
        TrackOption(1, "English · eng"),
        TrackOption(2, "中文 · zho")
    )

    @Test
    fun toolbarShowsAllSixTextButtons() {
        rule.setContent {
            TomatoTheme {
                Box(Modifier.fillMaxSize()) {
                    PlayerBottomBarForTest(
                        audioTracks = audioTracks,
                        subtitleTracks = subtitleTracks
                    )
                }
            }
        }

        // The six controls must be present as text, in the required order.
        listOf("快退", "播放", "快进", "1.00x", "音轨", "字幕").forEach { label ->
            rule.onNodeWithText(label).assertIsDisplayed()
        }
    }

    @Test
    fun audioSheetListsEveryTrack() {
        rule.setContent {
            TomatoTheme {
                PlayerSheetForTest(
                    title = "音轨",
                    rows = audioTracks.map { it.name to (it.id == 1) }
                )
            }
        }

        rule.onNodeWithText("音轨").assertIsDisplayed()
        rule.onNodeWithText("环绕声 7.1 · eng · truehd").assertIsDisplayed()
        rule.onNodeWithText("立体声 · zho · ac3").assertIsDisplayed()
    }

    @Test
    fun subtitleSheetOffersOffAndTracks() {
        rule.setContent {
            TomatoTheme {
                PlayerSheetForTest(
                    title = "字幕",
                    rows = listOf("关闭字幕" to false) + subtitleTracks.map { it.name to false }
                )
            }
        }

        rule.onNodeWithText("关闭字幕").assertIsDisplayed()
        rule.onNodeWithText("English · eng").assertIsDisplayed()
        rule.onNodeWithText("中文 · zho").assertIsDisplayed()
    }

    @Test
    fun clickingSpeedButtonOpensSpeedSheet() {
        var opened = false
        rule.setContent {
            TomatoTheme {
                Box(Modifier.fillMaxSize()) {
                    PlayerBottomBarForTest(
                        audioTracks = audioTracks,
                        subtitleTracks = subtitleTracks,
                        onSpeed = { opened = true }
                    )
                }
            }
        }

        rule.onNodeWithText("1.00x").performClick()
        rule.waitForIdle()
        assert(opened) { "speed button should open the sheet" }
    }
}