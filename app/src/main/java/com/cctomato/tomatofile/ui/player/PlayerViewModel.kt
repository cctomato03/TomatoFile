package com.cctomato.tomatofile.ui.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.FsPaths
import com.cctomato.tomatofile.data.model.PreviewKind
import com.cctomato.tomatofile.data.model.SourceType
import com.cctomato.tomatofile.data.player.MediaStreamServer
import com.cctomato.tomatofile.data.player.MpegTsDuration
import com.cctomato.tomatofile.data.player.RandomAccessReader
import com.cctomato.tomatofile.data.player.RandomAccessReaders
import com.cctomato.tomatofile.data.subtitle.SubtitleCodec
import com.cctomato.tomatofile.data.subtitle.SubtitleCue
import com.cctomato.tomatofile.data.subtitle.SubtitleRepository
import com.cctomato.tomatofile.data.subtitle.SubtitleTrack
import com.cctomato.tomatofile.tomatoContainer
import com.cctomato.tomatofile.ui.nav.Routes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import tv.danmaku.ijk.media.player.IMediaPlayer
import tv.danmaku.ijk.media.player.IjkMediaPlayer

import tv.danmaku.ijk.media.player.misc.ITrackInfo
import java.io.File
import java.net.URLEncoder
import java.util.Locale

data class TrackOption(val id: Int, val name: String)

data class PlayerPlaylistItem(
    val entry: FileEntry,
    val title: String,
    val artist: String
)

data class PlayerUiState(
    val loading: Boolean = true,
    val sourceName: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val isVideo: Boolean = false,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val speed: Float = 1f,
    val error: String? = null,
    val audioTracks: List<TrackOption> = emptyList(),
    val subtitleTracks: List<TrackOption> = emptyList(),
    val selectedAudioId: Int = -1,
    val selectedSubtitleId: Int = -1,
    val subtitleCues: List<SubtitleCue> = emptyList(),
    val selectedSubtitleTrackId: String? = null,
    val subtitleLoading: Boolean = false,
    val albumArt: Bitmap? = null,
    val playlist: List<PlayerPlaylistItem> = emptyList(),
    val playlistIndex: Int = 0,
    val lyrics: String? = null,
    val lyricsLoading: Boolean = false,
    val lyricsError: String? = null
)

/**
 * ijkplayer-backed media engine.
 *
 * Every source (local, WebDAV, SMB, FTP) is served to ijkplayer through a loopback HTTP server
 * ([MediaStreamServer]) fed by a [RandomAccessReader]. That gives ijk a seekable `http://` URL for
 * files it could not otherwise reach (SMB), and lets the subtitle pipeline read the same bytes.
 *
 * Subtitles are decoded here rather than by ijk because its bundled FFmpeg has no libass and cannot
 * render bitmap subtitles: SRT / VTT / ASS are parsed in Kotlin and drawn over the video surface,
 * and PGS is decoded into ARGB bitmaps.
 */
class PlayerViewModel(
    application: Application,
    savedStateHandle: SavedStateHandle
) : AndroidViewModel(application) {
    private val container = application.tomatoContainer
    private val sourceId: String = savedStateHandle.get<String>("sourceId").orEmpty()
    private val path: String = Routes.decodePath(savedStateHandle.get<String>("path"))
    private val requestedKind: String = savedStateHandle.get<String>("kind") ?: "auto"
    private val app = getApplication<Application>()

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private var player: IjkMediaPlayer? = null
    private var streamServer: MediaStreamServer? = null
    private var mediaUrl: String? = null
    private var mediaReader: RandomAccessReader? = null
    private var subtitleRepository: SubtitleRepository? = null

    private var currentSource: FileSource? = null
    private var currentEntry: FileEntry? = null
    private var surface: Surface? = null


    private var infoJob: Job? = null
    private var lyricsJob: Job? = null
    private var durationJob: Job? = null
    private var subtitleJob: Job? = null
    private var fallbackDurationMs = 0L
    private val http = OkHttpClient()

    /** Embedded subtitle tracks reported by ijk, kept so the "关闭字幕" entry stays consistent. */


    init {
        IjkMediaPlayer.loadLibrariesOnce(null)
        IjkMediaPlayer.native_setLogLevel(LOG_LEVEL_SILENT)
        load()
        viewModelScope.launch {
            while (isActive) {
                syncProgress()
                delay(500L)
            }
        }
    }

    // ---------------------------------------------------------------- loading

    private fun load() {
        viewModelScope.launch {
            val source = container.sources.get(sourceId)
            if (source == null) {
                _state.value = PlayerUiState(loading = false, error = "存储配置已不存在")
                return@launch
            }
            currentSource = source

            val entry = runCatching {
                container.repository.list(source, FsPaths.parent(path))
                    .firstOrNull { it.path == path }
            }.getOrNull() ?: FileEntry(
                name = FsPaths.name(path),
                path = path,
                isDirectory = false,
                mimeType = ""
            )
            if (entry.isDirectory) {
                _state.value = PlayerUiState(loading = false, error = "无法播放一个目录")
                return@launch
            }

            val isVideo = requestedKind == "video" ||
                (requestedKind == "auto" && entry.kind == PreviewKind.VIDEO)
            val siblings = runCatching {
                container.repository.list(source, FsPaths.parent(path))
            }.getOrDefault(emptyList())
            val audioEntries = if (isVideo) emptyList() else siblings
                .filter { it.kind == PreviewKind.AUDIO }
                .sortedWith(compareBy<FileEntry> { it.name.lowercase() })
            val playlistEntries = if (isVideo) listOf(entry) else audioEntries.ifEmpty { listOf(entry) }
            val index = playlistEntries.indexOfFirst { it.path == entry.path }.coerceAtLeast(0)

            _state.update {
                it.copy(
                    loading = false,
                    sourceName = source.name,
                    title = titleFor(entry, isVideo),
                    isVideo = isVideo,
                    playlist = playlistEntries.map { item -> PlayerPlaylistItem(item, item.name, "") },
                    playlistIndex = index
                )
            }
            prepare(source, entry, playlistEntries, index)
        }
    }

    private fun titleFor(entry: FileEntry, isVideo: Boolean): String =
        if (entry.kind == PreviewKind.VIDEO || isVideo) entry.name.substringBeforeLast('.')
        else entry.name

    private fun prepare(
        source: FileSource,
        entry: FileEntry,
        playlistEntries: List<FileEntry>,
        index: Int
    ) {
        viewModelScope.launch {
            currentSource = source
            currentEntry = entry
            infoJob?.cancel()
            lyricsJob?.cancel()
            durationJob?.cancel()
            subtitleJob?.cancel()
            fallbackDurationMs = 0L

            val isVideo = requestedKind == "video" ||
                (requestedKind == "auto" && entry.kind == PreviewKind.VIDEO)

            _state.update {
                it.copy(
                    loading = false,
                    title = titleFor(entry, isVideo),
                    isVideo = isVideo,
                    playing = false,
                    buffering = true,
                    positionMs = 0L,
                    durationMs = 0L,
                    error = null,
                    audioTracks = emptyList(),
                    subtitleTracks = emptyList(),
                    selectedAudioId = -1,
                    selectedSubtitleId = -1,
                    subtitleCues = emptyList(),
                    selectedSubtitleTrackId = null,
                    subtitleLoading = isVideo,
                    albumArt = null,
                    artist = "",
                    album = "",
                    lyrics = null,
                    lyricsError = null,
                    playlistIndex = index,
                    playlist = playlistEntries.map { PlayerPlaylistItem(it, it.name, "") }
                )
            }

            val reader = runCatching {
                RandomAccessReaders.open(container.repository, source, entry)
            }.getOrElse { error ->
                _state.update {
                    it.copy(
                        loading = false,
                        buffering = false,
                        subtitleLoading = false,
                        error = error.message ?: "无法打开文件"
                    )
                }
                return@launch
            }

            val url = runCatching {
                val server = streamServer ?: MediaStreamServer().also { streamServer = it }
                server.register(reader, mimeFor(entry), entry.name)
            }.getOrElse { error ->
                runCatching { reader.close() }
                _state.update {
                    it.copy(
                        loading = false,
                        buffering = false,
                        subtitleLoading = false,
                        error = error.message ?: "无法提供媒体流"
                    )
                }
                return@launch
            }

            val previousUrl = mediaUrl
            val previousReader = mediaReader

            // Point ijk at the new stream before tearing the old one down, so switching tracks or
            // playlist items never leaves the player reading a closed reader.
            openPlayer(url, isVideo)
            mediaUrl = url
            mediaReader = reader

            previousUrl?.let { old -> streamServer?.unregister(old) }
            // unregister() closes the reader registered under that URL. The old reader belongs to
            // the previous media item, so closing it here is correct; the new reader stays live.
            if (previousReader !== reader) runCatching { previousReader?.close() }

            if (isVideo) {
                loadVideoDuration(source, entry)
                loadSubtitles(source, entry, reader)
            } else {
                loadAudioInfo(source, entry)
            }
        }
    }

    private fun mimeFor(entry: FileEntry): String = when (entry.extension.lowercase(Locale.ROOT)) {
        "mkv" -> "video/x-matroska"
        "mp4", "m4v" -> "video/mp4"
        "ts", "m2ts", "mts" -> "video/mp2t"
        "webm" -> "video/webm"
        "avi" -> "video/x-msvideo"
        "flv" -> "video/x-flv"
        "mov" -> "video/quicktime"
        "wmv" -> "video/x-ms-wmv"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a" -> "audio/mp4"
        "ogg", "oga" -> "audio/ogg"
        "wav" -> "audio/wav"
        "wma" -> "audio/x-ms-wma"
        else -> "application/octet-stream"
    }

    private fun openPlayer(url: String, isVideo: Boolean) {
        releasePlayer()
        val mediaPlayer = IjkMediaPlayer().apply {
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "soundtouch", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "packet-buffering", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "framedrop", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-auto-rotate", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-hevc", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec-handle-resolution-change", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "reconnect", 1L)
            setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "timeout", 15_000_000L)
            // Bitmap subtitles cannot be drawn by ijk, and decoding text here would duplicate the
            // overlay renderer; keep ijk's subtitle pipeline completely out of the way.
            setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "subtitle", 0L)
            setOnPreparedListener { mp ->
                mp.setVolume(1f, 1f)
                // setSpeed lives on IjkMediaPlayer, not on the IMediaPlayer interface.
                (mp as? IjkMediaPlayer)?.setSpeed(_state.value.speed)
                // Audio playback has no surface; video picks it up whenever it is ready.
                surface?.let { mp.setSurface(it) }
                mp.start()
                _state.update { it.copy(buffering = false) }
                refreshTracks()
            }
            setOnCompletionListener { onCompletion() }
            setOnErrorListener { _, what, extra ->
                _state.update {
                    it.copy(
                        loading = false,
                        playing = false,
                        buffering = false,
                        subtitleLoading = false,
                        error = errorMessage(what, extra)
                    )
                }
                true
            }
            setOnInfoListener { _, what, _ ->
                when (what) {
                    IMediaPlayer.MEDIA_INFO_BUFFERING_START ->
                        _state.update { it.copy(buffering = true) }
                    IMediaPlayer.MEDIA_INFO_BUFFERING_END ->
                        _state.update { it.copy(buffering = false) }
                    IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START ->
                        _state.update { it.copy(buffering = false, playing = true) }
                    IMediaPlayer.MEDIA_INFO_AUDIO_RENDERING_START ->
                        _state.update { it.copy(playing = true) }
                    else -> Unit
                }
                true
            }
            setOnVideoSizeChangedListener { _, _, _, _, _ -> Unit }
        }

        player = mediaPlayer
        runCatching { mediaPlayer.setDataSource(url) }
            .onFailure { error ->
                _state.update {
                    it.copy(
                        loading = false,
                        buffering = false,
                        subtitleLoading = false,
                        error = error.message ?: "无法打开媒体"
                    )
                }
                return
            }
        mediaPlayer.prepareAsync()
    }

    private fun releasePlayer() {
        val existing = player ?: return
        player = null
        runCatching { existing.setOnPreparedListener(null) }
        runCatching { existing.setOnCompletionListener(null) }
        runCatching { existing.setOnErrorListener(null) }
        runCatching { existing.setOnInfoListener(null) }
        runCatching { existing.setOnTimedTextListener(null) }
        runCatching { existing.stop() }
        runCatching { existing.release() }
    }

    private fun errorMessage(what: Int, extra: Int): String = when (what) {
        IMediaPlayer.MEDIA_ERROR_UNSUPPORTED, IMediaPlayer.MEDIA_ERROR_MALFORMED ->
            "这个媒体无法解码或格式不受支持"
        IMediaPlayer.MEDIA_ERROR_IO -> "读取媒体失败，请检查网络或权限"
        IMediaPlayer.MEDIA_ERROR_TIMED_OUT -> "读取超时，请重试"
        else -> "播放失败（$what/$extra）"
    }

    // ---------------------------------------------------------------- surface

    fun attachSurface(surface: Surface) {
        this.surface = surface
        player?.setSurface(surface)
    }

    fun detachSurface(target: Surface? = null) {
        if (target != null && surface !== target) return
        player?.setSurface(null)
        surface = null
    }

    // ---------------------------------------------------------------- tracks

    private fun refreshTracks() {
        val mediaPlayer = player ?: return
        val tracks = runCatching { mediaPlayer.trackInfo }.getOrNull() ?: return

        // getTrackInfo() returns one entry per container stream in order, so the array position is
        // the same stream index that selectTrack() and getSelectedTrack() expect.
        val audio = ArrayList<TrackOption>()
        tracks.forEachIndexed { index, track ->
            val type = runCatching { track.trackType }
                .getOrDefault(ITrackInfo.MEDIA_TRACK_TYPE_UNKNOWN)
            if (type == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                audio += TrackOption(index, trackName(track, index, "音轨"))
            }
        }
        val selectedAudio = runCatching {
            mediaPlayer.getSelectedTrack(ITrackInfo.MEDIA_TRACK_TYPE_AUDIO)
        }.getOrDefault(-1)

        _state.update { it.copy(audioTracks = audio, selectedAudioId = selectedAudio) }
    }

    private fun trackName(track: ITrackInfo, index: Int, fallback: String): String {
        val language = runCatching { track.language }.getOrNull()
        val inline = runCatching { track.infoInline }.getOrNull()
        val codec = inline?.split(',')?.getOrNull(1)?.trim()
        val parts = buildList {
            if (!language.isNullOrBlank() && language != "und") add(language)
            if (!codec.isNullOrBlank()) add(codec)
            if (isEmpty()) add("$fallback ${index + 1}")
        }
        return parts.joinToString(" · ")
    }

    // ---------------------------------------------------------------- subtitles

    private fun loadSubtitles(source: FileSource, entry: FileEntry, reader: RandomAccessReader) {
        val repository = SubtitleRepository(container.repository, source, entry, reader)
        subtitleRepository = repository
        subtitleJob = viewModelScope.launch {
            val tracks = withContext(Dispatchers.IO) { repository.discover() }
            if (currentEntry?.path != entry.path) return@launch

            // Publish the catalog before the state so a UI tap can never outrun it.
            subtitleCatalog = tracks
            val options = tracks.mapIndexed { index, track ->
                TrackOption(index, track.label)
            }
            _state.update {
                it.copy(
                    subtitleTracks = options,
                    subtitleLoading = false
                )
            }

            // The preferred track is chosen after discovery finishes; selecting inside this job
            // would cancel the very coroutine doing the selecting.
            val preferred = tracks.firstOrNull { it.codec != SubtitleCodec.PGS && it.isChinese() }
                ?: tracks.firstOrNull { it.codec != SubtitleCodec.PGS && it.isEnglish() }
                ?: tracks.firstOrNull { it.codec != SubtitleCodec.PGS }
            preferred?.let { selectSubtitleTrack(it) }
        }.also { subtitleJob }
    }


    /** Subtitle tracks discovered for the current media, in the order shown in the menu. */
    private var subtitleCatalog: List<SubtitleTrack> = emptyList()
    private fun SubtitleTrack.isChinese(): Boolean {
        val code = language?.lowercase(Locale.ROOT).orEmpty()
        return code.startsWith("zh") || code in setOf("chs", "cht", "chi", "zho")
    }

    private fun SubtitleTrack.isEnglish(): Boolean {
        val code = language?.lowercase(Locale.ROOT).orEmpty()
        return code == "en" || code == "eng"
    }

    /**
     * Selects a subtitle track from a fresh coroutine rather than the discovery job, because
     * [selectSubtitleTrack] cancels the job it runs in.
     */
    private fun launchSelectLater(track: SubtitleTrack) {
        viewModelScope.launch {
            kotlinx.coroutines.yield()
            subtitleJob?.cancel()
            selectSubtitleTrack(track)
        }
    }

    fun selectSubtitleTrack(track: SubtitleTrack) {
        val repository = subtitleRepository ?: return
        subtitleJob?.cancel()
        subtitleJob = viewModelScope.launch {
            _state.update {
                it.copy(
                    subtitleLoading = true,
                    selectedSubtitleTrackId = track.id,
                    selectedSubtitleId = subtitleCatalog.indexOf(track),
                    subtitleCues = emptyList()
                )
            }
            val cues = withContext(Dispatchers.IO) { repository.load(track) }
            _state.update {
                it.copy(
                    subtitleCues = cues,
                    subtitleLoading = false,
                    error = if (cues.isEmpty()) null else it.error
                )
            }
        }
    }

    fun selectSubtitle(index: Int) {
        if (index < 0 || index >= subtitleCatalog.size) {
            disableSubtitle()
            return
        }
        selectSubtitleTrack(subtitleCatalog[index])
    }

    fun disableSubtitle() {
        subtitleJob?.cancel()
        _state.update {
            it.copy(
                subtitleCues = emptyList(),
                selectedSubtitleTrackId = null,
                selectedSubtitleId = -1,
                subtitleLoading = false
            )
        }
    }

    // ---------------------------------------------------------------- audio hardware tracks

    fun selectAudio(streamId: Int) {
        val mediaPlayer = player ?: return
        runCatching { mediaPlayer.selectTrack(streamId) }
        refreshTracks()
    }

    // ---------------------------------------------------------------- transport

    fun togglePlayPause() {
        val mediaPlayer = player ?: return
        if (mediaPlayer.isPlaying) mediaPlayer.pause() else mediaPlayer.start()
        syncProgress()
    }

    fun seekTo(positionMs: Long) {
        val mediaPlayer = player ?: return
        val target = positionMs.coerceAtLeast(0L)
        val duration = mediaPlayer.duration.coerceAtLeast(0L)
        val clamped = if (duration > 0L) target.coerceAtMost(duration) else target
        runCatching { mediaPlayer.seekTo(clamped) }
        _state.update { it.copy(positionMs = clamped, buffering = true) }
    }

    fun seekBy(deltaMs: Long) {
        val mediaPlayer = player ?: return
        val current = mediaPlayer.currentPosition.coerceAtLeast(0L)
        val duration = mediaPlayer.duration.coerceAtLeast(0L)
        val target = (current + deltaMs).coerceAtLeast(0L)
        val clamped = if (duration > 0L) target.coerceAtMost(duration) else target
        runCatching { mediaPlayer.seekTo(clamped) }
        _state.update { it.copy(positionMs = clamped) }
    }

    fun setSpeed(speed: Float) {
        val value = speed.coerceIn(0.5f, 3f)
        player?.let { mediaPlayer -> runCatching { mediaPlayer.setSpeed(value) } }
        _state.update { it.copy(speed = value) }
    }

    private fun syncProgress() {
        val mediaPlayer = player ?: return
        val native = runCatching { mediaPlayer.duration }.getOrDefault(0L)
        val duration = native.takeIf { it > 0L } ?: fallbackDurationMs
        val position = runCatching { mediaPlayer.currentPosition }.getOrDefault(0L)
        val playing = runCatching { mediaPlayer.isPlaying }.getOrDefault(false)
        _state.update {
            it.copy(
                durationMs = duration,
                positionMs = if (duration > 0L) position.coerceIn(0L, duration) else position,
                playing = playing
            )
        }
    }

    private fun onCompletion() {
        val current = _state.value
        _state.update { it.copy(playing = false, buffering = false) }
        if (!current.isVideo && current.playlist.size > 1) {
            val next = (current.playlistIndex + 1) % current.playlist.size
            playPlaylist(next)
        }
    }

    fun playPlaylist(index: Int) {
        val current = _state.value
        val item = current.playlist.getOrNull(index) ?: return
        val source = currentSource ?: return
        val entries = current.playlist.map { it.entry }
        prepare(source, item.entry, entries, index)
    }

    fun next() {
        val current = _state.value
        if (current.playlist.size <= 1) return
        playPlaylist((current.playlistIndex + 1) % current.playlist.size)
    }

    fun previous() {
        val current = _state.value
        if (current.playlist.size <= 1) return
        val size = current.playlist.size
        playPlaylist((current.playlistIndex - 1 + size) % size)
    }

    fun retry() = load()

    fun pause() {
        runCatching { player?.pause() }
    }

    // ---------------------------------------------------------------- media info

    private fun loadVideoDuration(source: FileSource, entry: FileEntry) {
        if (source.type != SourceType.LOCAL) return
        durationJob = viewModelScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching { container.repository.localFile(source, entry) }.getOrNull()
            } ?: return@launch
            val extension = file.extension.lowercase(Locale.ROOT)
            val pcrDuration = if (extension in setOf("ts", "m2ts", "mts")) {
                MpegTsDuration.probe(file)
            } else {
                null
            }
            val retrieverDuration = if (pcrDuration == null) {
                retrieverDuration(file)
            } else {
                0L
            }
            val duration = pcrDuration ?: retrieverDuration
            if (currentEntry?.path != entry.path || duration <= 0L) return@launch
            fallbackDurationMs = duration
            _state.update { it.copy(durationMs = if (it.durationMs > 0L) it.durationMs else duration) }
        }
    }

    private fun retrieverDuration(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun loadAudioInfo(source: FileSource, entry: FileEntry) {
        val targetPath = entry.path
        infoJob = viewModelScope.launch {
            val file = runCatching {
                withContext(Dispatchers.IO) { container.repository.localFile(source, entry) }
            }.getOrNull()
            if (currentEntry?.path != targetPath) return@launch

            var title = entry.name
            var artist = ""
            var album = ""
            var art: Bitmap? = null
            if (file != null) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                        ?.takeIf { it.isNotBlank() } ?: title
                    artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                        .orEmpty()
                    album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                        .orEmpty()
                    retriever.embeddedPicture?.let { bytes ->
                        art = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                } catch (_: Throwable) {
                    // Keep the filename fallbacks.
                } finally {
                    runCatching { retriever.release() }
                }
            }
            if (currentEntry?.path != targetPath) return@launch
            _state.update {
                it.copy(title = title, artist = artist, album = album, albumArt = art)
            }
            loadLyrics(entry, title, artist)
        }
    }

    private fun loadLyrics(entry: FileEntry, title: String, artist: String) {
        lyricsJob?.cancel()
        lyricsJob = viewModelScope.launch {
            _state.update { it.copy(lyricsLoading = true, lyricsError = null) }
            val queryTitle = title.ifBlank { entry.name.substringBeforeLast('.') }
            val text = runCatching {
                withContext(Dispatchers.IO) {
                    val url = "https://lrclib.net/api/search?track_name=" +
                        URLEncoder.encode(queryTitle, "UTF-8") +
                        "&artist_name=" + URLEncoder.encode(artist, "UTF-8")
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", "TomatoFile/1.0 (Android)")
                        .build()
                    http.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) return@withContext null
                        val array = JSONArray(response.body?.string().orEmpty())
                        if (array.length() == 0) return@withContext null
                        val item = array.optJSONObject(0) ?: return@withContext null
                        item.optString("syncedLyrics").ifBlank {
                            item.optString("plainLyrics")
                        }.ifBlank { null }
                    }
                }
            }.getOrNull()
            if (currentEntry?.path != entry.path) return@launch
            _state.update {
                it.copy(
                    lyrics = text,
                    lyricsLoading = false,
                    lyricsError = if (text == null) "没有找到匹配的歌词" else null
                )
            }
        }
    }

    override fun onCleared() {
        infoJob?.cancel()
        lyricsJob?.cancel()
        durationJob?.cancel()
        subtitleJob?.cancel()
        releasePlayer()
        mediaUrl?.let { streamServer?.unregister(it) }
        mediaUrl = null
        runCatching { mediaReader?.close() }
        mediaReader = null
        runCatching { streamServer?.releaseAll() }
        runCatching { streamServer?.close() }
        streamServer = null
        super.onCleared()
    }

    private companion object {
        const val LOG_LEVEL_SILENT = 0
    }
}