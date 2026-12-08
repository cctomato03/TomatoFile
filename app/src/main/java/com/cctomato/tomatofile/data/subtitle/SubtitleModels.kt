package com.cctomato.tomatofile.data.subtitle

/**
 * A single subtitle event, normalised across every supported format.
 *
 * Times are milliseconds from the start of the media. [endMs] of [Long.MAX_VALUE] marks an
 * open-ended cue (PGS keeps a subtitle on screen until the next presentation clears it).
 */
data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val lines: List<SubtitleLine> = emptyList(),
    val bitmaps: List<SubtitleBitmap> = emptyList(),
    /** ASS layer / drawing order; higher values draw last. */
    val layer: Int = 0
) {
    fun isActiveAt(positionMs: Long): Boolean = positionMs >= startMs && positionMs < endMs
}

/**
 * One rendered line of text. [alignment] uses ASS numpad notation (1 = bottom-left, 2 =
 * bottom-centre, 3 = bottom-right, 4 = middle-left, ... 7 = top-left, 8 = top-centre, 9 =
 * top-right).
 */
data class SubtitleLine(
    val runs: List<SubtitleRun>,
    val alignment: Int = 2,
    val marginLeft: Float = 0f,
    val marginRight: Float = 0f,
    val marginVertical: Float = 0f,
    /** Absolute position in script coordinates, used by `\pos`. */
    val positionX: Float? = null,
    val positionY: Float? = null,
    /** Fade-in / fade-out times from `\fad`, in milliseconds. */
    val fadeInMs: Int = 0,
    val fadeOutMs: Int = 0
) {
    val text: String get() = runs.joinToString("") { it.text }
}

/** A styled span of text inside a [SubtitleLine]. */
data class SubtitleRun(
    val text: String,
    val style: SubtitleTextStyle = SubtitleTextStyle()
)

/**
 * Visual attributes for a run of subtitle text. Colours are ARGB ints; sizes, outlines and shadows
 * are expressed in script-resolution units so they scale with the video surface.
 */
data class SubtitleTextStyle(
    val fontName: String? = null,
    val fontSize: Float = 0f,
    val primaryColor: Int = 0xFFFFFFFF.toInt(),
    val outlineColor: Int = 0xFF000000.toInt(),
    val shadowColor: Int = 0x80000000.toInt(),
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strikeout: Boolean = false,
    val outlineWidth: Float = 0f,
    val shadowDepth: Float = 0f,
    val blurRadius: Float = 0f,
    val alpha: Int = 255,
    /** Horizontal stretch used by ASS `\fscx`. */
    val scaleX: Float = 1f
)

/** A bitmap subtitle rectangle (PGS / VobSub), positioned in script coordinates. */
class SubtitleBitmap(
    val width: Int,
    val height: Int,
    /** ARGB pixels, row-major, [width] * [height] entries. */
    val argb: IntArray,
    val x: Int,
    val y: Int
) {
    val hasVisiblePixels: Boolean get() = argb.any { (it ushr 24) != 0 }
}

/** Where a subtitle track came from, so the UI can label it and reload on demand. */
sealed interface SubtitleSource {
    /** A file next to the video (`movie.srt`, `movie.zh.ass`, ...). */
    data class Sidecar(val entryName: String, val path: String) : SubtitleSource

    /** A stream inside the container, identified by its track id. */
    data class Embedded(val trackId: String) : SubtitleSource

    /** A `.sup` bitmap subtitle file sitting next to the video. */
    data class SupFile(val entryName: String) : SubtitleSource
}

/** A selectable subtitle track as offered in the player UI. */
data class SubtitleTrack(
    val id: String,
    val label: String,
    val codec: SubtitleCodec,
    val language: String?,
    val source: SubtitleSource,
    val forced: Boolean = false
)

enum class SubtitleCodec(val label: String) {
    SRT("SubRip"),
    VTT("WebVTT"),
    ASS("ASS/SSA"),
    PGS("PGS 图形"),
    VOBSUB("VobSub 图形")
}

/** Container demuxers report tracks with the metadata the UI needs. */
data class EmbeddedSubtitleTrack(
    val trackId: String,
    val codec: SubtitleCodec,
    val language: String?,
    val forced: Boolean,
    val title: String?
)