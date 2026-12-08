package com.cctomato.tomatofile.data.subtitle

import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FileKinds
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.FsPaths
import com.cctomato.tomatofile.data.model.SourceType
import com.cctomato.tomatofile.data.player.RandomAccessReader
import com.cctomato.tomatofile.data.repo.FileRepository
import com.cctomato.tomatofile.data.subtitle.demux.MatroskaSubtitleReader
import com.cctomato.tomatofile.data.subtitle.demux.MpegTsSubtitleReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Discovers and loads subtitle tracks for one video.
 *
 * Tracks come from three places, in this order of preference:
 *  1. sidecar files in the same directory (`movie.zh.ass`, `movie.srt`, ...);
 *  2. subtitle streams embedded in the container (Matroska / MPEG-TS);
 *  3. a `.sup` file next to the video.
 *
 * Sidecars win because a user who bothered to put a subtitle next to a video almost always wants
 * it, and embedded ASS in remuxes is often the forced narrative track only.
 */
class SubtitleRepository(
    private val repository: FileRepository,
    private val source: FileSource,
    private val videoEntry: FileEntry,
    private val reader: RandomAccessReader
) {

    private val cachedCues = HashMap<String, List<SubtitleCue>>()

    /**
     * Lists every usable subtitle track. Network failures yield an empty list rather than an
     * error, because a missing subtitle directory must never block playback.
     */
    suspend fun discover(): List<SubtitleTrack> = withContext(Dispatchers.IO) {
        val tracks = LinkedHashMap<String, SubtitleTrack>()

        for (sidecar in findSidecars()) {
            tracks[sidecar.id] = sidecar
        }

        for (embedded in findEmbedded()) {
            val id = "embed:${embedded.trackId}"
            tracks[id] = SubtitleTrack(
                id = id,
                label = labelFor(embedded),
                codec = embedded.codec,
                language = embedded.language,
                source = SubtitleSource.Embedded(embedded.trackId),
                forced = embedded.forced
            )
        }
        tracks.values.toList()
    }

    private fun labelFor(track: EmbeddedSubtitleTrack): String {
        val parts = ArrayList<String>(3)
        parts += track.title?.takeIf { it.isNotBlank() }
            ?: languageName(track.language)
            ?: "内置字幕"
        if (track.language != null && track.title != null) {
            languageName(track.language)?.let { if (it != parts.first()) parts += it }
        }
        if (track.codec == SubtitleCodec.PGS) parts += "图形"
        if (track.forced) parts += "强制"
        return parts.joinToString(" · ")
    }

    /**
     * Sidecars are matched by base name: `movie.mp4` also accepts `movie.srt`, `movie.zh.ass` and
     * `movie.forced.sup`. Unrelated subtitles in the same folder are ignored.
     */
    private suspend fun findSidecars(): List<SubtitleTrack> {
        val baseName = videoEntry.name.substringBeforeLast('.').lowercase(Locale.ROOT)
        val siblings = runCatching {
            repository.list(source, FsPaths.parent(videoEntry.path))
        }.getOrDefault(emptyList())

        val candidates = siblings.filter { sibling ->
            !sibling.isDirectory &&
                sibling.path != videoEntry.path &&
                codecOfFile(sibling.name) != null &&
                matchesBaseName(sibling.name, baseName)
        }.sortedBy { it.name }

        return candidates.mapNotNull { sibling ->
            val codec = codecOfFile(sibling.name) ?: return@mapNotNull null
            val suffix = languageSuffix(sibling.name)
            SubtitleTrack(
                id = "file:${sibling.path}",
                label = buildString {
                    append(languageName(suffix) ?: "外挂字幕")
                    append(" · ")
                    append(codec.label)
                },
                codec = codec,
                language = suffix,
                source = if (codec == SubtitleCodec.PGS) {
                    SubtitleSource.SupFile(sibling.name)
                } else {
                    SubtitleSource.Sidecar(sibling.name, sibling.path)
                },
                forced = sibling.name.contains("forced", ignoreCase = true)
            )
        }
    }

    /**
     * Decides whether [fileName] belongs to the video whose base name is [videoBaseName].
     *
     * The part after the base name must look like subtitle tagging (`zh`, `zh-hans`, `en.forced`,
     * `sdh`) rather than another episode's name, so `movie.srt` and `movie.zh-Hans.ass` match
     * `movie.mkv` while `movie.2.srt` and `movie extra features.srt` do not.
     */
    private fun matchesBaseName(fileName: String, videoBaseName: String): Boolean {
        val base = fileName.substringBeforeLast('.').lowercase(Locale.ROOT)
        if (base == videoBaseName) return true
        if (!base.startsWith(videoBaseName)) return false

        val remainder = base.removePrefix(videoBaseName)
        if (remainder.isEmpty()) return true

        // The separator tells us a subtitle suffix follows rather than a longer file name.
        val separator = remainder.first()
        if (separator != '.' && separator != '_' && separator != '-') return false

        val tags = remainder.trimStart('.', '_', '-')
            .split('.', '_', '-')
            .filter { it.isNotEmpty() }
        if (tags.isEmpty()) return false

        // Only accept a handful of trailing tags, and each must be a known language or flag.
        if (tags.size > 3) return false
        return tags.all { tag -> tag in KNOWN_LANGUAGES || tag in SUBTITLE_FLAGS }
    }

    private fun codecOfFile(name: String): SubtitleCodec? {
        val extension = FileKinds.extension(name)
        return when (extension) {
            "srt" -> SubtitleCodec.SRT
            "vtt" -> SubtitleCodec.VTT
            "ass", "ssa" -> SubtitleCodec.ASS
            "sup" -> SubtitleCodec.PGS
            "sub", "idx" -> SubtitleCodec.VOBSUB
            else -> null
        }
    }

    private fun languageSuffix(fileName: String): String? {
        val base = fileName.substringBeforeLast('.')
        val segments = base.split('.', '_', '-')
        for (segment in segments.drop(1).reversed()) {
            val normalised = segment.lowercase(Locale.ROOT)
            if (normalised in KNOWN_LANGUAGES) return normalised
            if (normalised.length == 2 && normalised.all { it.isLetter() }) return normalised
            if (normalised.length == 3 && normalised.all { it.isLetter() }) return normalised
        }
        return null
    }

    private fun languageName(code: String?): String? {
        if (code.isNullOrBlank()) return null
        val key = code.lowercase(Locale.ROOT).take(3)
        return LANGUAGE_NAMES[key]
    }

    private suspend fun findEmbedded(): List<EmbeddedSubtitleTrack> = runCatching {
        val matroska = MatroskaSubtitleReader(reader)
        if (matroska.probe()) {
            matroska.subtitleTracks()
        } else {
            val ts = MpegTsSubtitleReader(reader)
            if (ts.probe()) ts.subtitleTracks() else emptyList()
        }
    }.getOrDefault(emptyList())

    /** Loads (and memoises) the cues for [track]. */
    suspend fun load(track: SubtitleTrack): List<SubtitleCue> = withContext(Dispatchers.IO) {
        cachedCues[track.id]?.let { return@withContext it }
        val cues = runCatching { readCues(track) }.getOrDefault(emptyList())
        cachedCues[track.id] = cues
        cues
    }

    private suspend fun readCues(track: SubtitleTrack): List<SubtitleCue> = when (val src = track.source) {
        is SubtitleSource.Sidecar -> {
            val bytes = readSidecarFile(src.path)
            when (track.codec) {
                SubtitleCodec.PGS -> PgsDecoder.decode(bytes)
                SubtitleCodec.VOBSUB -> emptyList()
                else -> TextSubtitleParser.parse(decodeText(bytes), track.codec)
            }
        }
        is SubtitleSource.SupFile -> {
            val sibling = findEntryByName(src.entryName)
            if (sibling == null) emptyList() else PgsDecoder.decode(readSidecarFile(sibling.path))
        }
        is SubtitleSource.Embedded -> {
            val matroska = MatroskaSubtitleReader(reader)
            if (matroska.probe()) {
                matroska.readCues(src.trackId)
            } else {
                MpegTsSubtitleReader(reader).readCues(src.trackId)
            }
        }
    }

    private suspend fun findEntryByName(name: String): FileEntry? = runCatching {
        repository.list(source, FsPaths.parent(videoEntry.path))
            .firstOrNull { it.name == name }
    }.getOrNull()

    private suspend fun readSidecarFile(path: String): ByteArray = withContext(Dispatchers.IO) {
        repository.openStream(source, path).use { input ->
            // Subtitles are small; cap the read so a mis-detected file cannot exhaust the heap.
            // InputStream.readNBytes is API 33+, so read into a growing buffer by hand.
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(16 * 1024)
            var total = 0
            while (total < MAX_SUBTITLE_BYTES) {
                val read = input.read(chunk)
                if (read < 0) break
                buffer.write(chunk, 0, read)
                total += read
            }
            buffer.toByteArray()
        }
    }

    /**
     * Subtitle text is UTF-8 in practice, but GB18030 files are common in Chinese media, so fall
     * back when the UTF-8 decode produces replacement characters.
     */
    private fun decodeText(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val utf8 = bytes.toString(Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8.removePrefix("\uFEFF")
        return runCatching {
            bytes.toString(charset("GB18030"))
        }.getOrDefault(utf8).removePrefix("\uFEFF")
    }

    private companion object {
        const val MAX_SUBTITLE_BYTES = 64 * 1024 * 1024

        val KNOWN_LANGUAGES = setOf(
            "zh", "chs", "cht", "chi", "zho", "zh-cn", "zh-tw", "zh-hans", "zh-hant",
            "en", "eng", "ja", "jpn", "ko", "kor", "fr", "fre", "fra", "de", "ger", "deu",
            "es", "spa", "it", "ita", "pt", "por", "ru", "rus", "th", "tha", "vi", "vie"
        )

        val LANGUAGE_NAMES = mapOf(
            "zh" to "中文", "chs" to "简体中文", "cht" to "繁体中文", "chi" to "中文",
            "zho" to "中文", "zh-" to "中文", "en" to "English", "eng" to "English",
            "ja" to "日本語", "jpn" to "日本語", "ko" to "한국어", "kor" to "한국어",
            "fr" to "Français", "fra" to "Français", "fre" to "Français",
            "de" to "Deutsch", "deu" to "Deutsch", "ger" to "Deutsch",
            "es" to "Español", "spa" to "Español", "it" to "Italiano", "ita" to "Italiano",
            "pt" to "Português", "por" to "Português", "ru" to "Русский", "rus" to "Русский",
            "th" to "ไทย", "tha" to "ไทย", "vi" to "Tiếng Việt", "vie" to "Tiếng Việt"
        )

        /** Non-language subtitle tags that legitimately follow a video's base name. */
        val SUBTITLE_FLAGS = setOf(
            "forced", "sdh", "cc", "hi", "default", "full", "sign", "signs", "songs",
            "commentary", "comment", "foreign", "dialogue", "sub", "subs", "subtitle",
            "subtitles"
        )
    }
}