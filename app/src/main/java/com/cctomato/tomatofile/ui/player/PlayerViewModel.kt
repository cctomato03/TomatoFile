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
import com.cctomato.tomatofile.data.player.MpvPlayer
import com.cctomato.tomatofile.data.player.MpegTsDuration
import com.cctomato.tomatofile.data.player.RandomAccessReader
import com.cctomato.tomatofile.data.player.RandomAccessReaders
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
    val albumArt: Bitmap? = null,
    val playlist: List<PlayerPlaylistItem> = emptyList(),
    val playlistIndex: Int = 0,
    val lyrics: String? = null,
    val lyricsLoading: Boolean = false,
    val lyricsError: String? = null
)

/**
 * mpv-backed media engine.
 *
 * mpv is the playback engine because its bundled FFmpeg decodes the full Blu-ray audio set
 * (AC3 / EAC3 / TrueHD / DTS) and it embeds libass, so video, audio and subtitles all work in one
 * player with realtime seek and rate changes. ijkplayer's public builds lacked both.
 *
 * Every source is served to mpv through a loopback HTTP server ([MediaStreamServer]) fed by a
 * [RandomAccessReader], which gives local, WebDAV, SMB and FTP the same seekable `http://` URL.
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

    private val mpv = MpvPlayer(app, object : MpvPlayer.Callback {
        override fun onPropertyChanged(name: String) = onMpvProperty(name)
        override fun onEvent(eventId: Int) = onMpvEvent(eventId)
        override fun onLog(message: String) = Unit
    })

    private var streamServer: MediaStreamServer? = null
    private var mediaUrl: String? = null
    private var mediaReader: RandomAccessReader? = null

    private var currentSource: FileSource? = null
    private var currentEntry: FileEntry? = null
    private var surface: Surface? = null

    /** mpv track ids mapped to the entries exposed in the UI. */
    private var audioTrackIds: List<Int> = emptyList()
    private var subtitleTrackIds: List<Int> = emptyList()

    private var infoJob: Job? = null
    private var lyricsJob: Job? = null
    private var durationJob: Job? = null
    private var progressJob: Job? = null
    private var fallbackDurationMs = 0L
    private val http = OkHttpClient()

    init {
        mpv.init()
        mpv.observe("time-pos", MPV_FORMAT_DOUBLE)
        mpv.observe("duration", MPV_FORMAT_DOUBLE)
        mpv.observe("pause", MPV_FORMAT_FLAG)
        mpv.observe("track-list")
        mpv.observe("speed", MPV_FORMAT_DOUBLE)
        mpv.observe("paused-for-cache", MPV_FORMAT_FLAG)
        load()
        progressJob = viewModelScope.launch {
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
            val playlistEntries =
                if (isVideo) listOf(entry) else audioEntries.ifEmpty { listOf(entry) }
            val index = playlistEntries.indexOfFirst { it.path == entry.path }.coerceAtLeast(0)

            _state.update {
                it.copy(
                    loading = false,
                    sourceName = source.name,
                    title = titleFor(entry, isVideo),
                    isVideo = isVideo,
                    playlist = playlistEntries.map { item ->
                        PlayerPlaylistItem(item, item.name, "")
                    },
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
                        error = error.message ?: "无法提供媒体流"
                    )
                }
                return@launch
            }

            mediaUrl?.let { previous -> streamServer?.unregister(previous) }
            if (mediaReader !== reader) runCatching { mediaReader?.close() }
            mediaUrl = url
            mediaReader = reader

            surface?.let { mpv.attachSurface(it) }
            mpv.setSpeed(_state.value.speed)
            mpv.play(url)

            if (isVideo) {
                loadVideoDuration(source, entry)
            } else {
                loadAudioInfo(source, entry)
            }
        }
    }

    private fun mimeFor(entry: FileEntry): String =
        when (entry.extension.lowercase(Locale.ROOT)) {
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

    // ---------------------------------------------------------------- mpv events

    private fun onMpvProperty(name: String) {
        when (name) {
            "track-list", "current-tracks/audio", "current-tracks/sub" -> refreshTracks()
            "duration" -> {
                val duration = mpv.durationMs()
                if (duration > 0L) {
                    _state.update { it.copy(durationMs = duration, buffering = false) }
                }
            }
            "pause" -> _state.update { it.copy(playing = !isPaused()) }
            "speed" -> Unit
            "paused-for-cache" -> Unit
        }
    }

    private fun onMpvEvent(eventId: Int) {
        when (eventId) {
            MPV_EVENT_FILE_LOADED -> {
                _state.update { it.copy(buffering = false, loading = false) }
                refreshTracks()
            }
            MPV_EVENT_END_FILE -> onCompletion()
        }
    }

    private fun isPaused(): Boolean = runCatching {
        _state.value.playing.not()
    }.getOrDefault(false)

    // ---------------------------------------------------------------- surface

    fun attachSurface(surface: Surface) {
        this.surface = surface
        mpv.attachSurface(surface)
    }

    fun detachSurface(target: Surface? = null) {
        if (target != null && surface !== target) return
        mpv.detachSurface()
        surface = null
    }

    // ---------------------------------------------------------------- tracks

    /**
     * Rebuilds the track menus from mpv's `track-list` property.
     *
     * That property is a single-line JSON array, so it has to be parsed as JSON rather than as
     * text. Note that track ids are only unique *within* a type (audio and subtitle ids both start
     * at 1), which is why the selected values are compared per list.
     */
    private fun refreshTracks() {
        val audio = ArrayList<TrackOption>()
        val subs = ArrayList<TrackOption>()
        val audioIds = ArrayList<Int>()
        val subIds = ArrayList<Int>()

        val tracks = runCatching {
            JSONArray(mpv.trackList().orEmpty())
        }.getOrNull()

        if (tracks != null) {
            for (i in 0 until tracks.length()) {
                val track = tracks.optJSONObject(i) ?: continue
                val type = track.optString("type")
                val id = track.optInt("id", -1)
                if (id < 0) continue
                val lang = track.optString("lang")
                val title = track.optString("title")
                val codec = track.optString("codec-desc").ifBlank {
                    track.optString("codec")
                }
                val channels = track.optString("demux-channels")
                val label = buildList {
                    if (title.isNotBlank()) add(title)
                    if (lang.isNotBlank() && lang != "und") add(langLabel(lang))
                    if (channels.isNotBlank()) add(channels)
                    if (codec.isNotBlank()) add(codec)
                    if (isEmpty()) add("轨道 $id")
                }.joinToString(" · ")

                when (type) {
                    "audio" -> {
                        audio += TrackOption(id, label)
                        audioIds += id
                    }
                    "sub" -> {
                        subs += TrackOption(id, label)
                        subIds += id
                    }
                }
            }
        }

        audioTrackIds = audioIds
        subtitleTrackIds = subIds
        val currentAudio = mpv.getPropertyStringSafe("current-tracks/audio/id")?.toIntOrNull() ?: -1
        val currentSub = mpv.getPropertyStringSafe("current-tracks/sub/id")?.toIntOrNull() ?: -1

        _state.update {
            it.copy(
                audioTracks = audio,
                subtitleTracks = subs,
                selectedAudioId = currentAudio,
                selectedSubtitleId = currentSub
            )
        }
    }

    private fun langLabel(code: String): String = when (code.lowercase(Locale.ROOT)) {
        "chi", "zho", "zh", "chs", "cht" -> "中文"
        "eng", "en" -> "English"
        "jpn", "ja" -> "日本語"
        "kor", "ko" -> "한국어"
        else -> code
    }

    fun selectAudio(streamId: Int) {
        mpv.selectAudio(streamId)
        refreshTracks()
    }

    fun selectSubtitle(index: Int) {
        val id = if (index < 0) 0 else subtitleTrackIds.getOrNull(index) ?: 0
        mpv.selectSubtitle(id)
        refreshTracks()
    }

    fun selectSubtitleById(id: Int) {
        mpv.selectSubtitle(id)
        refreshTracks()
    }

    // ---------------------------------------------------------------- transport

    fun togglePlayPause() {
        val playing = !mpv.isPlaying()
        mpv.pause(!playing)
        _state.update { it.copy(playing = playing) }
        syncProgress()
    }

    fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        mpv.seekTo(target)
        _state.update { it.copy(positionMs = target, buffering = true) }
    }

    fun seekBy(deltaMs: Long) {
        mpv.seekBy(deltaMs)
        _state.update { it.copy(buffering = true) }
    }

    fun setSpeed(speed: Float) {
        val value = speed.coerceIn(0.5f, 3f)
        mpv.setSpeed(value)
        _state.update { it.copy(speed = value) }
    }

    private fun syncProgress() {
        val duration = mpv.durationMs().takeIf { it > 0L } ?: fallbackDurationMs
        val position = mpv.currentPositionMs()
        val playing = mpv.isPlaying()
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
            playPlaylist((current.playlistIndex + 1) % current.playlist.size)
        }
    }

    fun playPlaylist(index: Int) {
        val current = _state.value
        val item = current.playlist.getOrNull(index) ?: return
        val source = currentSource ?: return
        prepare(source, item.entry, current.playlist.map { it.entry }, index)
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
        mpv.pause(true)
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
            val retrieverDuration = if (pcrDuration == null) retrieverDuration(file) else 0L
            val duration = pcrDuration ?: retrieverDuration
            if (currentEntry?.path != entry.path || duration <= 0L) return@launch
            fallbackDurationMs = duration
            _state.update {
                it.copy(durationMs = if (it.durationMs > 0L) it.durationMs else duration)
            }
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
        progressJob?.cancel()
        mpv.destroy()
        mediaUrl?.let { streamServer?.unregister(it) }
        mediaUrl = null
        runCatching { mediaReader?.close() }
        mediaReader = null
        runCatching { streamServer?.close() }
        streamServer = null
        super.onCleared()
    }

    private companion object {
        const val MPV_FORMAT_DOUBLE = 5
        const val MPV_FORMAT_FLAG = 3
        const val MPV_EVENT_END_FILE = 7
        const val MPV_EVENT_FILE_LOADED = 8
    }
}