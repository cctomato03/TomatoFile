package com.cctomato.tomatofile.ui.player

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cctomato.tomatofile.ui.components.GradientButton
import com.cctomato.tomatofile.ui.theme.TomatoAccents
import com.cctomato.tomatofile.ui.tv.LocalTvMode
import com.cctomato.tomatofile.ui.tv.tvFocus
import com.cctomato.tomatofile.util.findActivity
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f)

/** Which control sheet is currently open. Only one can be open at a time. */
private enum class PlayerSheet { NONE, SPEED, AUDIO, SUBTITLE, PLAYLIST, LYRICS }

@Composable
fun PlayerScreen(
    onBack: () -> Unit,
    mediaType: String = "auto",
    viewModel: PlayerViewModel = viewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val videoMode = when (mediaType) {
        "video" -> true
        "audio" -> false
        else -> state.isVideo
    }
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val tvMode = LocalTvMode.current
    val focusRoot = remember { FocusRequester() }

    var controlsVisible by remember { mutableStateOf(true) }
    var sliderPosition by remember { mutableStateOf<Float?>(null) }
    var dragging by remember { mutableStateOf(false) }
    var dragAmount by remember { mutableFloatStateOf(0f) }
    var widthPx by remember { mutableIntStateOf(1) }
    var sheet by remember { mutableStateOf(PlayerSheet.NONE) }

    // Brief on-screen feedback for double-tap play/pause and TV seek keys.
    var toast by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        val previous = activity?.requestedOrientation
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity?.requestedOrientation =
                previous ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            viewModel.pause()
        }
    }

    LaunchedEffect(videoMode, activity) {
        if (videoMode) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }

    // Auto-hide controls while playing. Paused playback keeps them on screen so the user can act.
    LaunchedEffect(controlsVisible, state.playing, videoMode) {
        if (controlsVisible && state.playing && videoMode) {
            delay(4500L)
            controlsVisible = false
        }
    }

    // The system status / navigation bars follow the on-screen controls: they stay visible together
    // with the title bar and hide with it, so playback can use the whole display.
    DisposableEffect(activity, controlsVisible, videoMode, sheet) {
        val window = activity?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            val showBars = controlsVisible || !videoMode || sheet != PlayerSheet.NONE
            if (showBars) {
                controller.show(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { }
    }

    // Leaving the player must restore the bars for the rest of the app.
    DisposableEffect(activity) {
        onDispose {
            val window = activity?.window ?: return@onDispose
            WindowCompat.getInsetsController(window, window.decorView)
                .show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // Give the D-pad an initial target on TV so the first arrow key lands on the toolbar.
    LaunchedEffect(tvMode, videoMode) {
        if (tvMode) runCatching { focusRoot.requestFocus() }
    }

    LaunchedEffect(toast) {
        if (toast != null) {
            delay(1200L)
            toast = null
        }
    }

    BackHandler {
        if (sheet != PlayerSheet.NONE) sheet = PlayerSheet.NONE else onBack()
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusRoot)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    // D-pad centre toggles the toolbar first, then play/pause.
                    Key.DirectionCenter, Key.Enter -> {
                        if (!controlsVisible) {
                            controlsVisible = true
                        } else {
                            viewModel.togglePlayPause()
                            toast = if (state.playing) "已暂停" else "继续播放"
                        }
                        true
                    }
                    // Left/Right seek, which is the fastest way to scrub with a remote.
                    Key.DirectionLeft -> {
                        viewModel.seekBy(-10_000L)
                        toast = "快退 10 秒"
                        controlsVisible = true
                        true
                    }
                    Key.DirectionRight -> {
                        viewModel.seekBy(10_000L)
                        toast = "快进 10 秒"
                        controlsVisible = true
                        true
                    }
                    Key.DirectionUp, Key.DirectionDown -> {
                        controlsVisible = !controlsVisible
                        true
                    }
                    Key.MediaPlayPause -> {
                        viewModel.togglePlayPause()
                        true
                    }
                    Key.MediaFastForward -> {
                        viewModel.seekBy(10_000L)
                        true
                    }
                    Key.MediaRewind -> {
                        viewModel.seekBy(-10_000L)
                        true
                    }
                    Key.Back -> {
                        if (sheet != PlayerSheet.NONE) sheet = PlayerSheet.NONE else onBack()
                        true
                    }
                    else -> false
                }
            }
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .pointerInput(state.durationMs, state.playing) {
                // Single tap toggles the toolbar, double tap toggles play/pause.
                detectTapGestures(
                    onTap = { controlsVisible = !controlsVisible },
                    onDoubleTap = {
                        viewModel.togglePlayPause()
                        toast = if (state.playing) "已暂停" else "继续播放"
                        controlsVisible = true
                    }
                )
            }
            .pointerInput(state.durationMs) {
                detectHorizontalDragGestures(
                    onDragStart = {
                        dragging = true
                        dragAmount = 0f
                        controlsVisible = true
                    },
                    onHorizontalDrag = { _, amount -> dragAmount += amount },
                    onDragEnd = {
                        if (abs(dragAmount) > 16f && state.durationMs > 0L) {
                            viewModel.seekBy((dragAmount / widthPx * state.durationMs).toLong())
                        }
                        dragging = false
                        dragAmount = 0f
                    },
                    onDragCancel = {
                        dragging = false
                        dragAmount = 0f
                    }
                )
            }
    ) {
        if (videoMode) {
            VideoSurface(viewModel = viewModel)
        } else {
            AudioBackdrop(state)
        }

        if (dragging) {
            val delta = if (state.durationMs > 0) {
                (dragAmount / widthPx * state.durationMs).toLong()
            } else {
                0L
            }
            Box(
                Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = 24.dp, vertical = 16.dp)
            ) {
                Text(
                    if (delta >= 0) "快进 ${formatMs(abs(delta))}" else "快退 ${formatMs(abs(delta))}",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }

        toast?.let { message ->
            Box(
                Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.68f))
                    .padding(horizontal = 22.dp, vertical = 12.dp)
            ) {
                Text(message, color = Color.White, style = MaterialTheme.typography.titleMedium)
            }
        }

        when {
            state.loading -> CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center),
                color = Color.White
            )
            state.error != null && !videoMode -> ErrorPane(
                message = state.error ?: "",
                onRetry = { viewModel.retry() },
                modifier = Modifier.align(Alignment.Center)
            )
        }

        // A codec problem must not hide the video behind a modal error; show it as a slim banner.
        if (state.error != null && videoMode) {
            Text(
                state.error ?: "",
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            )
        }

        AnimatedVisibility(
            visible = controlsVisible || !videoMode,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Box(Modifier.fillMaxSize()) {
                PlayerTopBar(
                    state = state,
                    onBack = onBack
                )

                PlayerBottomBar(
                    state = state,
                    videoMode = videoMode,
                    sliderPosition = sliderPosition,
                    onSliderPosition = {
                        sliderPosition = it
                        controlsVisible = true
                    },
                    onSeekFinished = {
                        sliderPosition?.let { viewModel.seekTo(it.toLong()) }
                        sliderPosition = null
                    },
                    onToggle = { viewModel.togglePlayPause() },
                    onRewind = { viewModel.seekBy(-10_000L) },
                    onForward = { viewModel.seekBy(10_000L) },
                    onSpeed = { sheet = PlayerSheet.SPEED },
                    onAudio = { sheet = PlayerSheet.AUDIO },
                    onSubtitle = { sheet = PlayerSheet.SUBTITLE },
                    onPlaylist = { sheet = PlayerSheet.PLAYLIST },
                    onLyrics = { sheet = PlayerSheet.LYRICS },
                    onPrev = { viewModel.previous() },
                    onNext = { viewModel.next() },
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }

    when (sheet) {
        PlayerSheet.SPEED -> ControlSheet(
            title = "播放速度",
            onDismiss = { sheet = PlayerSheet.NONE }
        ) {
            SPEEDS.forEach { speed ->
                SheetRow(
                    label = formatSpeed(speed),
                    selected = abs(speed - state.speed) < 0.01f,
                    onClick = {
                        viewModel.setSpeed(speed)
                        sheet = PlayerSheet.NONE
                    }
                )
            }
        }

        PlayerSheet.AUDIO -> ControlSheet(
            title = "音轨",
            subtitle = if (state.audioTracks.isEmpty()) "这个文件没有可选音轨" else null,
            onDismiss = { sheet = PlayerSheet.NONE }
        ) {
            state.audioTracks.forEach { track ->
                SheetRow(
                    label = track.name,
                    selected = track.id == state.selectedAudioId,
                    onClick = { viewModel.selectAudio(track.id) }
                )
            }
        }

        PlayerSheet.SUBTITLE -> ControlSheet(
            title = "字幕",
            subtitle = if (state.subtitleTracks.isEmpty()) "这个文件没有内嵌字幕" else null,
            onDismiss = { sheet = PlayerSheet.NONE }
        ) {
            SheetRow(
                label = "关闭字幕",
                selected = state.selectedSubtitleId <= 0,
                onClick = {
                    viewModel.selectSubtitleById(0)
                    sheet = PlayerSheet.NONE
                }
            )
            state.subtitleTracks.forEach { track ->
                SheetRow(
                    label = track.name,
                    selected = track.id == state.selectedSubtitleId,
                    onClick = { viewModel.selectSubtitleById(track.id) }
                )
            }
        }

        PlayerSheet.PLAYLIST -> ControlSheet(
            title = "播放列表 · ${state.playlist.size} 首",
            onDismiss = { sheet = PlayerSheet.NONE }
        ) {
            state.playlist.forEachIndexed { index, item ->
                SheetRow(
                    label = item.title,
                    selected = index == state.playlistIndex,
                    onClick = {
                        viewModel.playPlaylist(index)
                        sheet = PlayerSheet.NONE
                    },
                    leadingIcon = Icons.Rounded.MusicNote
                )
            }
        }

        PlayerSheet.LYRICS -> ControlSheet(
            title = "歌词",
            onDismiss = { sheet = PlayerSheet.NONE }
        ) {
            when {
                state.lyricsLoading -> Text(
                    "正在匹配歌词…",
                    color = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                )
                state.lyrics != null -> Text(
                    state.lyrics ?: "",
                    color = Color.White,
                    modifier = Modifier
                        .height(360.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodyLarge
                )
                else -> Text(
                    state.lyricsError ?: "暂无歌词",
                    color = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                )
            }
        }

        PlayerSheet.NONE -> Unit
    }
}

/**
 * mpv renders into a [SurfaceView]. The surface is handed to the view model as soon as it exists
 * and detached on dispose so a configuration change cannot leave a dangling reference.
 */
@Composable
private fun VideoSurface(viewModel: PlayerViewModel) {
    AndroidView(
        factory = { ctx ->
            FrameLayout(ctx).apply {
                setBackgroundColor(android.graphics.Color.BLACK)
                val surfaceView = SurfaceView(ctx)
                addView(
                    surfaceView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                var current: Surface? = null
                surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) {
                        current = holder.surface
                        current?.let(viewModel::attachSurface)
                    }

                    override fun surfaceChanged(
                        holder: SurfaceHolder,
                        format: Int,
                        width: Int,
                        height: Int
                    ) = Unit

                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                        viewModel.detachSurface(current)
                        current = null
                    }
                })
            }
        },
        modifier = Modifier.fillMaxSize(),
        onRelease = { viewModel.detachSurface() }
    )
}

@Composable
private fun AudioBackdrop(state: PlayerUiState) {
    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF231312), Color(0xFF090909), Color.Black)
                )
            )
    ) {
        state.albumArt?.let { art ->
            Image(
                bitmap = art.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black),
                contentScale = ContentScale.Crop,
                alpha = 0.28f
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.Black.copy(alpha = 0.25f),
                                Color.Black.copy(alpha = 0.86f)
                            )
                        )
                    )
            )
        }
        Column(
            Modifier
                .align(Alignment.Center)
                .fillMaxWidth()
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier
                    .size(248.dp)
                    .clip(RoundedCornerShape(30.dp))
                    .background(TomatoAccents.Local.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center
            ) {
                if (state.albumArt != null) {
                    Image(
                        bitmap = state.albumArt.asImageBitmap(),
                        contentDescription = "专辑封面",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Icon(
                        Icons.Rounded.MusicNote,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.72f),
                        modifier = Modifier.size(92.dp)
                    )
                }
            }
            Spacer(Modifier.height(22.dp))
            Text(
                state.title.ifBlank { "未知曲目" },
                color = Color.White,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(6.dp))
            Text(
                listOf(state.artist, state.album).filter { it.isNotBlank() }
                    .joinToString(" · ").ifBlank { state.sourceName },
                color = Color.White.copy(alpha = 0.68f),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PlayerTopBar(state: PlayerUiState, onBack: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)
                )
            )
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onBack, modifier = Modifier.tvFocus(CircleShape)) {
            Icon(Icons.Rounded.ArrowBack, contentDescription = "返回", tint = Color.White)
        }
        Column(Modifier.weight(1f)) {
            Text(
                state.title.ifBlank { "正在播放" },
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                listOf(state.artist, state.sourceName).filter { it.isNotBlank() }
                    .joinToString(" · "),
                color = Color.White.copy(alpha = 0.62f),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
/**
 * Single toolbar holding every playback control.
 *
 * The controls are plain text buttons laid out edge to edge: each one takes an equal share of the
 * available width (`weight(1f)`) and centres its label, so the bar scales from a phone in
 * portrait to a TV without hard-coded sizes. Order is fixed: rewind, play/pause, forward, speed,
 * audio, subtitles.
 */
@Composable
private fun PlayerBottomBar(
    state: PlayerUiState,
    videoMode: Boolean,
    sliderPosition: Float?,
    onSliderPosition: (Float) -> Unit,
    onSeekFinished: () -> Unit,
    onToggle: () -> Unit,
    onRewind: () -> Unit,
    onForward: () -> Unit,
    onSpeed: () -> Unit,
    onAudio: () -> Unit,
    onSubtitle: () -> Unit,
    onPlaylist: () -> Unit,
    onLyrics: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tv = LocalTvMode.current
    val duration = state.durationMs
    val shown = sliderPosition ?: state.positionMs.toFloat()

    Column(
        modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.88f))
                )
            )
            .navigationBarsPadding()
            .padding(horizontal = if (tv) 24.dp else 14.dp, vertical = 8.dp)
    ) {
        // The slider owns the only copy of the elapsed position.
        Slider(
            value = shown.coerceIn(0f, maxOf(duration.toFloat(), 1f)),
            onValueChange = onSliderPosition,
            onValueChangeFinished = onSeekFinished,
            valueRange = 0f..maxOf(duration.toFloat(), 1f),
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = Color.White.copy(alpha = 0.24f)
            )
        )

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                formatMs(shown.toLong()),
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.labelMedium
            )
            Spacer(Modifier.weight(1f))
            Text(
                formatMs(duration),
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.labelMedium
            )
        }

        // Equal-width text buttons. Video keeps the six playback actions; audio swaps the seek
        // pair for track navigation, since seeking 10 s inside a song is not useful.
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (videoMode) {
                BarTextButton("快退", Modifier.weight(1f), onRewind)
                BarTextButton(
                    if (state.playing) "暂停" else "播放",
                    Modifier.weight(1f),
                    onToggle,
                    emphasised = true
                )
                BarTextButton("快进", Modifier.weight(1f), onForward)
                BarTextButton(
                    formatSpeed(state.speed),
                    Modifier.weight(1f),
                    onSpeed,
                    active = abs(state.speed - 1f) > 0.01f
                )
                BarTextButton(
                    "音轨",
                    Modifier.weight(1f),
                    onAudio,
                    active = state.audioTracks.isNotEmpty()
                )
                BarTextButton(
                    "字幕",
                    Modifier.weight(1f),
                    onSubtitle,
                    active = state.selectedSubtitleId > 0
                )
            } else {
                BarTextButton("上一首", Modifier.weight(1f), onPrev)
                BarTextButton(
                    if (state.playing) "暂停" else "播放",
                    Modifier.weight(1f),
                    onToggle,
                    emphasised = true
                )
                BarTextButton("下一首", Modifier.weight(1f), onNext)
                BarTextButton(
                    formatSpeed(state.speed),
                    Modifier.weight(1f),
                    onSpeed,
                    active = abs(state.speed - 1f) > 0.01f
                )
                BarTextButton("列表", Modifier.weight(1f), onPlaylist)
                BarTextButton("歌词", Modifier.weight(1f), onLyrics, active = state.lyrics != null)
            }
        }
    }
}

/**
 * One text button in the toolbar.
 *
 * [active] marks a control whose current value differs from the default (a non-1x speed, a chosen
 * subtitle) so the state is visible at a glance. On TV the focused button gets a brighter fill.
 */
@Composable
private fun BarTextButton(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    emphasised: Boolean = false,
    active: Boolean = false
) {
    val tv = LocalTvMode.current
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .padding(horizontal = 2.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(
                when {
                    focused -> Color.White.copy(alpha = 0.30f)
                    emphasised -> Color.White.copy(alpha = 0.18f)
                    else -> Color.Transparent
                }
            )
            .onFocusChanged { focused = it.isFocused }
            .tvFocus(RoundedCornerShape(9.dp))
            .clickable { onClick() }
            .padding(vertical = if (tv) 14.dp else 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = if (active) MaterialTheme.colorScheme.primary else Color.White,
            style = if (tv) {
                MaterialTheme.typography.titleSmall
            } else {
                MaterialTheme.typography.labelLarge
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}
/**
 * Compact list that pops up *above* the toolbar.
 *
 * A bottom sheet would stretch across the whole screen for what is usually three or four short
 * options, so this is a narrow card sized to its content and capped in height. The scrim behind it
 * dismisses on tap, and the rows are focusable so a TV remote can move through them.
 */
@Composable
private fun ControlSheet(
    title: String,
    subtitle: String? = null,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    val tv = LocalTvMode.current

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.32f))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() }
            ) { onDismiss() },
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            Modifier
                .widthIn(max = if (tv) 460.dp else 300.dp)
                .fillMaxWidth()
                .padding(horizontal = if (tv) 32.dp else 16.dp)
                // Clear the toolbar: roughly its height plus the navigation bar.
                .padding(bottom = if (tv) 116.dp else 100.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xF21C1B1B))
                // Swallow taps inside the card so they do not dismiss it.
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() }
                ) { }
                .padding(vertical = 6.dp)
        ) {
            Text(
                title,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                color = Color.White.copy(alpha = 0.72f),
                style = MaterialTheme.typography.labelLarge
            )
            subtitle?.let {
                Text(
                    it,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
                    color = Color.White.copy(alpha = 0.5f),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Column(
                Modifier
                    .heightIn(max = if (tv) 360.dp else 260.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                content()
            }
        }
    }
}

/** One selectable row in a control sheet, with D-pad focus highlighting. */
@Composable
private fun SheetRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    leadingIcon: androidx.compose.ui.graphics.vector.ImageVector? = null
) {
    val tv = LocalTvMode.current
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 1.dp)
            .clip(RoundedCornerShape(10.dp))
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .tvFocus(RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .background(
                when {
                    // On TV the focus highlight is the primary affordance, so it must be stronger
                    // than the "currently selected" tint.
                    focused -> Color.White.copy(alpha = if (tv) 0.28f else 0.16f)
                    selected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                    else -> Color.Transparent
                }
            )
            .padding(horizontal = 14.dp, vertical = if (tv) 16.dp else 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        leadingIcon?.let {
            Icon(it, contentDescription = null, tint = Color.White.copy(alpha = 0.7f))
            Spacer(Modifier.width(12.dp))
        }
        Text(
            label,
            modifier = Modifier.weight(1f),
            color = if (selected) MaterialTheme.colorScheme.primary else Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = if (tv) {
                MaterialTheme.typography.titleSmall
            } else {
                MaterialTheme.typography.bodyLarge
            }
        )
        if (selected) {
            Text(
                "✓",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleSmall
            )
        }
    }
}

@Composable
private fun ErrorPane(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("播放失败", color = Color.White, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(message, color = Color.White.copy(alpha = 0.7f))
        Spacer(Modifier.height(16.dp))
        GradientButton(text = "重试", onClick = onRetry)
    }
}

internal fun formatSpeed(speed: Float): String = String.format(Locale.US, "%.2fx", speed)

internal fun formatMs(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    val hours = total / 3600L
    val minutes = (total % 3600L) / 60L
    val seconds = total % 60L
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
/**
 * Test-only entry point for the toolbar. Kept next to the real composable so the tests exercise
 * the shipped layout instead of a copy.
 */
@Composable
internal fun PlayerBottomBarForTest(
    audioTracks: List<TrackOption>,
    subtitleTracks: List<TrackOption>,
    onSpeed: () -> Unit = {}
) {
    val state = PlayerUiState(
        loading = false,
        title = "测试",
        isVideo = true,
        playing = false,
        durationMs = 600_000L,
        positionMs = 120_000L,
        audioTracks = audioTracks,
        subtitleTracks = subtitleTracks,
        selectedAudioId = audioTracks.firstOrNull()?.id ?: -1,
        selectedSubtitleId = -1
    )
    PlayerBottomBar(
        state = state,
        videoMode = true,
        sliderPosition = null,
        onSliderPosition = {},
        onSeekFinished = {},
        onToggle = {},
        onRewind = {},
        onForward = {},
        onSpeed = onSpeed,
        onAudio = {},
        onSubtitle = {},
        onPlaylist = {},
        onLyrics = {},
        onPrev = {},
        onNext = {},
        modifier = Modifier
    )
}

/** Test-only entry point for the popup list, mirroring how the player builds it. */
@Composable
internal fun PlayerSheetForTest(title: String, rows: List<Pair<String, Boolean>>) {
    ControlSheet(title = title, onDismiss = {}) {
        rows.forEach { (label, selected) ->
            SheetRow(label = label, selected = selected, onClick = {})
        }
    }
}
