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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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
 * Single toolbar holding every playback control, so nothing is duplicated elsewhere on screen.
 *
 * Layout: the seek bar with one time pair above it, then one row with rewind / play / forward and
 * the secondary actions. The same tree serves phone and TV; on TV the controls are larger and get
 * D-pad focus rings via [tvFocus].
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
                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.86f))
                )
            )
            .navigationBarsPadding()
            .padding(horizontal = if (tv) 32.dp else 20.dp, vertical = 10.dp)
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

        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!videoMode) {
                ControlButton(
                    icon = Icons.Rounded.SkipPrevious,
                    description = "上一首",
                    size = if (tv) 56 else 44,
                    onClick = onPrev
                )
            } else {
                ControlButton(
                    icon = Icons.Rounded.Replay10,
                    description = "快退 10 秒",
                    size = if (tv) 56 else 44,
                    onClick = onRewind
                )
            }

            ControlButton(
                icon = if (state.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                description = if (state.playing) "暂停" else "播放",
                size = if (tv) 72 else 60,
                filled = true,
                onClick = onToggle
            )

            if (!videoMode) {
                ControlButton(
                    icon = Icons.Rounded.SkipNext,
                    description = "下一首",
                    size = if (tv) 56 else 44,
                    onClick = onNext
                )
            } else {
                ControlButton(
                    icon = Icons.Rounded.Forward10,
                    description = "快进 10 秒",
                    size = if (tv) 56 else 44,
                    onClick = onForward
                )
            }

            Spacer(Modifier.weight(1f))

            // Secondary actions live here too, so the toolbar is the single place to look.
            CompactAction("${formatSpeed(state.speed)}", onSpeed, Icons.Rounded.Speed)
            if (videoMode) {
                CompactAction(
                    label = if (state.audioTracks.isEmpty()) "音轨" else "${state.audioTracks.size} 音轨",
                    onClick = onAudio,
                    icon = Icons.Rounded.VolumeUp
                )
                CompactAction(
                    label = subtitleLabel(state),
                    onClick = onSubtitle,
                    icon = Icons.Rounded.Subtitles
                )
            } else {
                CompactAction("列表", onPlaylist, Icons.Rounded.MusicNote)
                CompactAction("歌词", onLyrics, Icons.Rounded.Subtitles)
            }
        }
    }
}

private fun subtitleLabel(state: PlayerUiState): String {
    if (state.selectedSubtitleId <= 0) return "字幕"
    val track = state.subtitleTracks.firstOrNull { it.id == state.selectedSubtitleId }
    return track?.name?.substringBefore(" · ") ?: "字幕"
}

@Composable
private fun ControlButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    size: Int,
    filled: Boolean = false,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(size.dp)
            .clip(CircleShape)
            .background(
                Color.White.copy(alpha = if (filled) 0.22f else 0.10f)
            )
            .tvFocus(CircleShape)
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = Color.White,
            modifier = Modifier.size((size * 0.5f).dp)
        )
    }
}

/** Icon + label action for the secondary controls on the right of the toolbar. */
@Composable
private fun CompactAction(
    label: String,
    onClick: () -> Unit,
    icon: androidx.compose.ui.graphics.vector.ImageVector
) {
    val tv = LocalTvMode.current
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .padding(start = if (tv) 14.dp else 6.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (focused) Color.White.copy(alpha = 0.26f) else Color.White.copy(alpha = 0.10f)
            )
            .onFocusChanged { focused = it.isFocused }
            .tvFocus(RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(
                horizontal = if (tv) 14.dp else 10.dp,
                vertical = if (tv) 10.dp else 7.dp
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(5.dp))
        Text(
            label,
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ControlSheet(
    title: String,
    subtitle: String? = null,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1C1B1B),
        contentColor = Color.White
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 20.dp)
        ) {
            Text(
                title,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium
            )
            subtitle?.let {
                Text(
                    it,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                    color = Color.White.copy(alpha = 0.62f),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            LazyColumn(contentPadding = PaddingValues(vertical = 6.dp)) {
                item { content() }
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
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .focusable()
            .onFocusChanged { focused = it.isFocused }
            .clickable { onClick() }
            .background(
                when {
                    focused -> Color.White.copy(alpha = 0.16f)
                    selected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                    else -> Color.Transparent
                }
            )
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        leadingIcon?.let {
            Icon(it, contentDescription = null, tint = Color.White.copy(alpha = 0.7f))
            Spacer(Modifier.width(12.dp))
        }
        Text(
            label,
            modifier = Modifier.weight(1f),
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyLarge
        )
        if (selected) {
            Text("✓", color = MaterialTheme.colorScheme.primary)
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