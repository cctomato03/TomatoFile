package com.cctomato.tomatofile.ui.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import com.cctomato.tomatofile.data.subtitle.SubtitleBitmap
import com.cctomato.tomatofile.data.subtitle.SubtitleCue
import com.cctomato.tomatofile.data.subtitle.SubtitleLine
import com.cctomato.tomatofile.data.subtitle.SubtitleRun

/**
 * Draws the active subtitle cue over the video surface.
 *
 * Positions come from the subtitle's own coordinate space (ASS `PlayResX/Y`, 1920x1080 for SRT and
 * PGS), so one scale factor maps them onto the surface. Each draw pass builds its own [Paint]
 * objects; nothing is cached globally, which keeps a long playback session allocation-flat.
 */
@Composable
fun SubtitleOverlay(state: PlayerUiState) {
    if (!state.isVideo) return
    val cues = state.subtitleCues
    if (cues.isEmpty()) return

    val cue = remember(cues, state.positionMs) { findActiveCue(cues, state.positionMs) } ?: return
    val elapsedMs = state.positionMs - cue.startMs

    Canvas(Modifier.fillMaxSize()) {
        val width = size.width
        val height = size.height
        if (width <= 0f || height <= 0f) return@Canvas

        val factor = minOf(width / SCRIPT_WIDTH, height / SCRIPT_HEIGHT)
        val offsetX = (width - SCRIPT_WIDTH * factor) / 2f
        val offsetY = (height - SCRIPT_HEIGHT * factor) / 2f

        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            drawBitmaps(native, cue.bitmaps, factor, offsetX, offsetY)

            if (cue.lines.isEmpty()) return@drawIntoCanvas
            val globalAlpha = cueAlpha(cue, elapsedMs)
            if (globalAlpha <= 0f) return@drawIntoCanvas

            val bottomStack = ArrayList<Float>(cue.lines.size)
            val topStack = ArrayList<Float>(cue.lines.size)
            for (line in cue.lines) {
                drawLine(
                    canvas = native,
                    line = line,
                    factor = factor,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    globalAlpha = globalAlpha,
                    bottomStack = bottomStack,
                    topStack = topStack
                )
            }
        }
    }
}

private const val SCRIPT_WIDTH = 1920f
private const val SCRIPT_HEIGHT = 1080f

/** Default glyph height in script units, used when a format carries no size of its own. */
private const val DEFAULT_FONT_SIZE = 54f

/** Extra margin in script units so text never touches the screen edge. */
private const val SAFE_MARGIN = 24f

/** How far back to look for an overlapping cue when the newest one has already ended. */
private const val OVERLAP_SCAN = 16

/**
 * Finds the cue that should be on screen at [positionMs].
 *
 * A backwards scan from the newest started cue is required because cues may overlap (ASS layers,
 * or a long cue underneath a short one), so the latest start is not always the visible one.
 */
internal fun findActiveCue(cues: List<SubtitleCue>, positionMs: Long): SubtitleCue? {
    var low = 0
    var high = cues.size - 1
    var candidate = -1
    while (low <= high) {
        val mid = (low + high) ushr 1
        if (cues[mid].startMs <= positionMs) {
            candidate = mid
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    var index = candidate
    var inspected = 0
    while (index >= 0 && inspected < OVERLAP_SCAN) {
        val cue = cues[index]
        if (cue.isActiveAt(positionMs) || cue.endMs == Long.MAX_VALUE) return cue
        index--
        inspected++
    }
    return null
}

/** Applies `\fad` fades; returns 1 when the cue has none. */
private fun cueAlpha(cue: SubtitleCue, elapsedMs: Long): Float {
    val fadeIn = cue.lines.firstOrNull()?.fadeInMs ?: 0
    val fadeOut = cue.lines.firstOrNull()?.fadeOutMs ?: 0
    if (fadeIn > 0 && elapsedMs < fadeIn) {
        return (elapsedMs.toFloat() / fadeIn).coerceIn(0f, 1f)
    }
    if (fadeOut > 0 && cue.endMs != Long.MAX_VALUE) {
        val remaining = cue.endMs - cue.startMs - elapsedMs
        if (remaining < fadeOut) {
            return (remaining.toFloat() / fadeOut).coerceIn(0f, 1f)
        }
    }
    return 1f
}

/** Draws PGS / VobSub planes, scaled from script space onto the surface. */
private fun drawBitmaps(
    canvas: Canvas,
    bitmaps: List<SubtitleBitmap>,
    factor: Float,
    offsetX: Float,
    offsetY: Float
) {
    if (bitmaps.isEmpty()) return
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    for (rect in bitmaps) {
        val bitmap = bitmapFor(rect)
        val target = RectF(
            offsetX + rect.x * factor,
            offsetY + rect.y * factor,
            offsetX + (rect.x + rect.width) * factor,
            offsetY + (rect.y + rect.height) * factor
        )
        canvas.drawBitmap(bitmap, null, target, paint)
    }
}

/**
 * Lays out and draws one line: splits it into runs, measures them, then positions the line
 * according to its ASS numpad alignment. Lines sharing an alignment stack so multi-line cues do
 * not overlap.
 */
private fun drawLine(
    canvas: Canvas,
    line: SubtitleLine,
    factor: Float,
    offsetX: Float,
    offsetY: Float,
    globalAlpha: Float,
    bottomStack: MutableList<Float>,
    topStack: MutableList<Float>
) {
    val runs = line.runs.filter { it.text.isNotEmpty() }
    if (runs.isEmpty()) return

    val glyphs = runs.map { run -> Glyph(run, buildPaint(run, factor)) }
    val widths = glyphs.map { glyph -> glyph.paint.measureText(glyph.run.text) }
    val totalWidth = widths.sum()
    if (totalWidth <= 0f) return

    val metrics = glyphs.first().paint.fontMetrics
    val lineHeight = metrics.descent - metrics.ascent

    val alignment = line.alignment.coerceIn(1, 9)
    val horizontal = ((alignment - 1) % 3) + 1 // 1 left, 2 centre, 3 right
    val band = when {
        alignment <= 3 -> 3 // bottom
        alignment <= 6 -> 2 // middle
        else -> 1 // top
    }

    val startX: Float
    val centerY: Float

    if (line.positionX != null && line.positionY != null) {
        // \pos pins the line's anchor point, not its top-left corner.
        val anchorX = offsetX + line.positionX * factor
        val anchorY = offsetY + line.positionY * factor
        startX = when (horizontal) {
            1 -> anchorX
            3 -> anchorX - totalWidth
            else -> anchorX - totalWidth / 2f
        }
        centerY = when (band) {
            3 -> anchorY - lineHeight / 2f
            1 -> anchorY + lineHeight / 2f
            else -> anchorY
        }
    } else {
        val marginLeft = line.marginLeft * factor
        val marginRight = line.marginRight * factor
        val marginV = line.marginVertical * factor + SAFE_MARGIN * factor
        val scriptWidth = SCRIPT_WIDTH * factor
        val scriptHeight = SCRIPT_HEIGHT * factor

        startX = when (horizontal) {
            1 -> offsetX + marginLeft
            3 -> offsetX + scriptWidth - marginRight - totalWidth
            else -> offsetX + (scriptWidth - totalWidth) / 2f
        }
        centerY = when (band) {
            3 -> {
                val stacked = bottomStack.sum()
                val y = offsetY + scriptHeight - marginV - stacked - lineHeight / 2f
                bottomStack += lineHeight
                y
            }
            1 -> {
                val stacked = topStack.sum()
                val y = offsetY + marginV + stacked + lineHeight / 2f
                topStack += lineHeight
                y
            }
            else -> offsetY + scriptHeight / 2f
        }
    }

    val baseline = centerY - (metrics.ascent + metrics.descent) / 2f

    var cursor = startX
    for (index in glyphs.indices) {
        val glyph = glyphs[index]
        drawGlyph(canvas, glyph, cursor, baseline, globalAlpha)
        cursor += widths[index]
    }
}

private class Glyph(val run: SubtitleRun, val paint: Paint)

/**
 * Builds the paint for one run, storing outline/shadow metrics on the paint itself via a small
 * side struct so [drawGlyph] does not need a global table.
 */
private fun buildPaint(run: SubtitleRun, factor: Float): Paint {
    val textStyle = run.style
    val size = (if (textStyle.fontSize > 0f) textStyle.fontSize else DEFAULT_FONT_SIZE) * factor
    return Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size.coerceAtLeast(1f)
        isFakeBoldText = textStyle.bold
        textSkewX = if (textStyle.italic) -0.25f else 0f
        textScaleX = textStyle.scaleX
        typeface = resolveTypeface(textStyle.fontName, textStyle.bold, textStyle.italic)
        color = textStyle.primaryColor
    }
}

/**
 * Draws one run: shadow first, then the outline as a stroke, then the fill. This gives ASS and SRT
 * text crisp PGS-like edges without needing libass.
 */
private fun drawGlyph(canvas: Canvas, glyph: Glyph, x: Float, baseline: Float, alpha: Float) {
    val style = glyph.run.style
    val paint = glyph.paint
    val text = glyph.run.text
    val effectiveAlpha = (style.alpha / 255f) * alpha

    val shadow = style.shadowDepth
    if (shadow > 0.1f) {
        paint.style = Paint.Style.FILL
        paint.color = withAlpha(style.shadowColor, effectiveAlpha)
        canvas.drawText(text, x + shadow, baseline + shadow, paint)
    }

    val outline = style.outlineWidth
    if (outline > 0.1f) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = outline * 2f
        paint.strokeJoin = Paint.Join.ROUND
        paint.color = withAlpha(style.outlineColor, effectiveAlpha)
        canvas.drawText(text, x, baseline, paint)
    }

    paint.style = Paint.Style.FILL
    paint.color = withAlpha(style.primaryColor, effectiveAlpha)
    canvas.drawText(text, x, baseline, paint)
}

private fun withAlpha(color: Int, alpha: Float): Int {
    val scaled = ((color ushr 24) and 0xFF) * alpha.coerceIn(0f, 1f)
    return (scaled.toInt().coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)
}

private val typefaceCache = HashMap<String, Typeface>()

private fun resolveTypeface(fontName: String?, bold: Boolean, italic: Boolean): Typeface {
    val key = "${fontName.orEmpty()}|$bold|$italic"
    return typefaceCache.getOrPut(key) {
        val base = if (fontName.isNullOrBlank()) {
            Typeface.DEFAULT
        } else {
            runCatching { Typeface.create(fontName, Typeface.NORMAL) }
                .getOrDefault(Typeface.DEFAULT)
        }
        val style = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        runCatching { Typeface.create(base, style) }.getOrDefault(base)
    }
}

/**
 * Bitmaps are rebuilt per draw because a PGS plane is a small ARGB rectangle and only the active
 * cue is ever drawn. Caching them globally would pin megabytes for the life of the screen.
 */
private fun bitmapFor(rect: SubtitleBitmap): Bitmap {
    val bitmap = Bitmap.createBitmap(rect.width, rect.height, Bitmap.Config.ARGB_8888)
    bitmap.setPixels(rect.argb, 0, rect.width, 0, 0, rect.width, rect.height)
    return bitmap
}