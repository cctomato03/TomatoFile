package com.cctomato.tomatofile.data.subtitle

import java.util.Locale

/**
 * Parsers for the text subtitle formats. All three normalise into [SubtitleCue] using ASS numpad
 * alignment, so the renderer only ever deals with one model.
 */
object TextSubtitleParser {

    fun parse(content: String, codec: SubtitleCodec): List<SubtitleCue> = when (codec) {
        SubtitleCodec.SRT -> parseSrt(content)
        SubtitleCodec.VTT -> parseVtt(content)
        SubtitleCodec.ASS -> AssParser.parse(content)
        else -> emptyList()
    }

    // ------------------------------------------------------------------ SubRip

    private val srtTime = Regex(
        """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})"""
    )

    fun parseSrt(raw: String): List<SubtitleCue> {
        val text = normaliseNewlines(raw)
        val cues = ArrayList<SubtitleCue>()
        for (block in text.split(Regex("\n{2,}"))) {
            val lines = block.trim().lines()
            if (lines.isEmpty()) continue
            val timeIndex = lines.indexOfFirst { srtTime.containsMatchIn(it) }
            if (timeIndex < 0) continue
            val match = srtTime.find(lines[timeIndex]) ?: continue
            val start = timestamp(match, 1)
            val end = timestamp(match, 5)
            if (end <= start) continue
            val body = stripMarkup(lines.drop(timeIndex + 1).joinToString("\n")).trim()
            if (body.isEmpty()) continue
            val style = SubtitleTextStyle()
            cues += SubtitleCue(
                startMs = start,
                endMs = end,
                lines = body.split('\n').map { line ->
                    SubtitleLine(listOf(SubtitleRun(line, style)))
                }
            )
        }
        return cues.sortedBy { it.startMs }
    }

    private fun timestamp(match: MatchResult, group: Int): Long {
        val hours = match.groupValues[group].toLongOrNull() ?: 0L
        val minutes = match.groupValues[group + 1].toLongOrNull() ?: 0L
        val seconds = match.groupValues[group + 2].toLongOrNull() ?: 0L
        val fraction = match.groupValues[group + 3].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
        return ((hours * 60 + minutes) * 60 + seconds) * 1000 + fraction
    }

    /** Drops inline markup (`<i>`, `<font ...>`, `{\an8}`) but keeps the words. */
    private fun stripMarkup(text: String): String {
        var out = text.replace(Regex("""\{\\[^}]*\}"""), "")
        out = out.replace(Regex("""</?[a-zA-Z][^>]*>"""), "")
        return out.replace(Regex("""&(#\d+|#x[0-9a-fA-F]+|[a-zA-Z]+);""")) { entity ->
            val name = entity.value.removePrefix("&").removeSuffix(";")
            when {
                name == "amp" -> "&"
                name == "lt" -> "<"
                name == "gt" -> ">"
                name == "quot" -> "\""
                name == "apos" -> "'"
                name == "nbsp" -> " "
                name.startsWith("#x") || name.startsWith("#X") ->
                    name.drop(2).toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: entity.value
                name.startsWith("#") ->
                    name.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) } ?: entity.value
                else -> entity.value
            }
        }
    }

    // ------------------------------------------------------------------ WebVTT

    private val vttTime = Regex(
        """((?:\d{1,2}:)?\d{2}:\d{2}[.,]\d{1,3})\s*-->\s*((?:\d{1,2}:)?\d{2}:\d{2}[.,]\d{1,3})"""
    )

    fun parseVtt(raw: String): List<SubtitleCue> {
        val text = normaliseNewlines(raw)
        val cues = ArrayList<SubtitleCue>()
        for (block in text.split(Regex("\n{2,}"))) {
            val lines = block.trim().lines().filterNot { it.isBlank() }
            if (lines.isEmpty()) continue
            val first = lines.first()
            if (first.startsWith("WEBVTT") || first.startsWith("NOTE") ||
                first.startsWith("STYLE") || first.startsWith("REGION")
            ) {
                continue
            }
            val timeIndex = lines.indexOfFirst { vttTime.containsMatchIn(it) }
            if (timeIndex < 0) continue
            val match = vttTime.find(lines[timeIndex]) ?: continue
            val start = vttTimestamp(match.groupValues[1])
            val end = vttTimestamp(match.groupValues[2])
            if (end <= start) continue
            val settings = lines[timeIndex].substringAfter("-->")
            val alignment = parseVttAlignment(settings)
            val body = stripMarkup(lines.drop(timeIndex + 1).joinToString("\n")).trim()
            if (body.isEmpty()) continue
            val style = SubtitleTextStyle()
            cues += SubtitleCue(
                startMs = start,
                endMs = end,
                lines = body.split('\n').map { line ->
                    SubtitleLine(listOf(SubtitleRun(line, style)), alignment = alignment)
                }
            )
        }
        return cues.sortedBy { it.startMs }
    }

    private fun parseVttAlignment(settings: String): Int {
        val align = Regex("""align:(\w+)""").find(settings)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        val base = when (align) {
            "start", "left" -> 1
            "end", "right" -> 3
            else -> 2
        }
        val line = Regex("""line:(-?[\d.]+)%""").find(settings)?.groupValues?.get(1)?.toFloatOrNull()
        return if (line != null && line < 50f) base + 6 else base
    }

    private fun vttTimestamp(value: String): Long {
        val parts = value.replace(',', '.').split(':')
        val seconds = parts.last().toDoubleOrNull() ?: 0.0
        val minutes = if (parts.size >= 2) parts[parts.size - 2].toLongOrNull() ?: 0L else 0L
        val hours = if (parts.size >= 3) parts[0].toLongOrNull() ?: 0L else 0L
        return ((hours * 60 + minutes) * 60 * 1000) + (seconds * 1000).toLong()
    }

    private fun normaliseNewlines(raw: String): String =
        raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
}

/**
 * ASS / SSA parser. Keeps `[V4+ Styles]` so subtitles use the file's own fonts, colours and
 * margins, and converts override tags (`\an8`, `\i1`, `\c&H00FF00&`, `\fad`, ...) into runs.
 */
object AssParser {

    private val timePattern = Regex("""(\d+):(\d{2}):(\d{2})[.:](\d{1,2})""")

    /** Used when a cue references a style the file does not define. */
    private val fallbackStyle = SubtitleTextStyle(
        fontSize = 54f,
        outlineWidth = 2f,
        shadowDepth = 1f
    )

    fun parse(raw: String): List<SubtitleCue> {
        val text = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        val styles = LinkedHashMap<String, SubtitleTextStyle>()
        val cues = ArrayList<SubtitleCue>()

        var section = ""
        var styleFormat: List<String> = emptyList()
        var eventFormat: List<String> = emptyList()

        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith(";") && section != "events") continue
            if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                section = trimmed.trim('[', ']').lowercase(Locale.ROOT)
                continue
            }
            when (section) {
                "v4+ styles", "v4 styles", "v4 styles+" -> when {
                    trimmed.startsWith("Format:", ignoreCase = true) ->
                        styleFormat = splitFields(trimmed.substringAfter(':'))
                    trimmed.startsWith("Style:", ignoreCase = true) -> {
                        val values = splitValues(trimmed.substringAfter(':'), styleFormat.size)
                        val name = values.firstOrNull()?.trim().orEmpty()
                        if (name.isNotEmpty()) styles[name] = buildStyle(styleFormat, values)
                    }
                }
                "events" -> when {
                    trimmed.startsWith("Format:", ignoreCase = true) ->
                        eventFormat = splitFields(trimmed.substringAfter(':'))
                    trimmed.startsWith("Dialogue:", ignoreCase = true) ->
                        parseDialogue(trimmed.substringAfter(':'), eventFormat, styles, cues)
                }
            }
        }
        return cues.filter { it.endMs > it.startMs }.sortedBy { it.startMs }
    }

    private fun splitFields(raw: String): List<String> =
        raw.split(',').map { it.trim().lowercase(Locale.ROOT) }

    /** Splits at most [limit] commas so the text field keeps any commas it contains. */
    fun splitValues(raw: String, limit: Int): List<String> {
        if (limit <= 0) return raw.split(',').map { it.trim() }
        val parts = ArrayList<String>(limit)
        var start = 0
        for (i in raw.indices) {
            if (raw[i] == ',' && parts.size < limit - 1) {
                parts += raw.substring(start, i).trim()
                start = i + 1
            }
        }
        parts += raw.substring(start).trim()
        return parts
    }

    private fun buildStyle(fields: List<String>, values: List<String>): SubtitleTextStyle {
        fun value(name: String): String? = values.getOrNull(fields.indexOf(name))

        return SubtitleTextStyle(
            fontName = value("fontname")?.takeIf { it.isNotBlank() },
            fontSize = value("fontsize")?.toFloatOrNull() ?: 54f,
            primaryColor = parseAssColor(value("primarycolour")) ?: 0xFFFFFFFF.toInt(),
            outlineColor = parseAssColor(value("outlinecolour")) ?: 0xFF000000.toInt(),
            shadowColor = parseAssColor(value("backcolour")) ?: 0x80000000.toInt(),
            bold = value("bold")?.let { it.toIntOrNull() == -1 || it.toIntOrNull() == 1 } ?: false,
            italic = value("italic")?.let { it.toIntOrNull() == -1 || it.toIntOrNull() == 1 } ?: false,
            underline = value("underline")?.let { it.toIntOrNull() == -1 || it.toIntOrNull() == 1 }
                ?: false,
            strikeout = value("strikeout")?.let { it.toIntOrNull() == -1 || it.toIntOrNull() == 1 }
                ?: false,
            outlineWidth = value("outline")?.toFloatOrNull() ?: 2f,
            shadowDepth = value("shadow")?.toFloatOrNull() ?: 0f
        )
    }

    /**
     * ASS colours are `&HAABBGGRR`: BGR order with the alpha inverted (0x00 is opaque). Returns a
     * straight ARGB int that the renderer can use directly.
     */
    fun parseAssColor(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().removePrefix("&H").removePrefix("&h").removeSuffix("&").trim()
        if (cleaned.isEmpty()) return null
        val value = cleaned.toLongOrNull(16) ?: return null
        val blue = (value shr 16).toInt() and 0xFF
        val green = (value shr 8).toInt() and 0xFF
        val red = value.toInt() and 0xFF
        val alpha = if (cleaned.length > 6) 255 - ((value shr 24).toInt() and 0xFF) else 255
        return (alpha shl 24) or (red shl 16) or (green shl 8) or blue
    }

    private fun parseTime(raw: String): Long? {
        val match = timePattern.find(raw.trim()) ?: return null
        val hours = match.groupValues[1].toLongOrNull() ?: return null
        val minutes = match.groupValues[2].toLongOrNull() ?: 0L
        val seconds = match.groupValues[3].toLongOrNull() ?: 0L
        val centis = match.groupValues[4].padEnd(2, '0').take(2).toLongOrNull() ?: 0L
        return ((hours * 60 + minutes) * 60 + seconds) * 1000 + centis * 10
    }

    private fun parseDialogue(
        raw: String,
        fields: List<String>,
        styles: Map<String, SubtitleTextStyle>,
        out: MutableList<SubtitleCue>
    ) {
        val effective = fields.ifEmpty { DEFAULT_EVENT_FIELDS }
        val values = splitValues(raw, effective.size)
        fun field(name: String): String? = values.getOrNull(effective.indexOf(name))

        val start = parseTime(field("start") ?: return) ?: return
        val end = parseTime(field("end") ?: return) ?: return
        val styleName = field("style")?.trim().orEmpty()
        val baseStyle = styles[styleName] ?: styles.values.firstOrNull() ?: fallbackStyle
        val text = field("text").orEmpty().replace("\\N", "\n").replace("\\n", "\n")
        if (text.isBlank()) return

        val built = OverrideTagParser.parse(text, baseStyle)
        if (built.lines.isEmpty()) return
        out += SubtitleCue(
            startMs = start,
            endMs = end,
            lines = built.lines,
            layer = field("layer")?.toIntOrNull() ?: 0
        )
    }

    private val DEFAULT_EVENT_FIELDS = listOf(
        "layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text"
    )
}

/**
 * Converts an ASS dialogue payload into [SubtitleLine]s, applying inline override tags.
 *
 * Presentation-affecting tags are honoured; karaoke, drawing and clip tags are skipped so text
 * still shows sensibly instead of vanishing.
 */
object OverrideTagParser {

    class Result(val lines: List<SubtitleLine>)

    fun parse(text: String, baseStyle: SubtitleTextStyle): Result {
        val lines = ArrayList<SubtitleLine>()
        // `\N` and `\n` are hard and soft line breaks in ASS; `\h` is a non-breaking space.
        // Callers pass raw dialogue text, so normalise them here rather than at every call site.
        val normalised = text
            .replace("\\N", "\n")
            .replace("\\n", "\n")
            .replace("\\h", "\u00A0")
        // Alignment and \pos belong to the whole event, so they survive line breaks.
        var alignment = 2
        var posX: Float? = null
        var posY: Float? = null
        var fadeIn = 0
        var fadeOut = 0
        var sharedStyle = baseStyle

        for (rawLine in normalised.split('\n')) {
            val runs = ArrayList<SubtitleRun>()
            var style = sharedStyle
            val pending = StringBuilder()
            var index = 0

            fun flush() {
                if (pending.isNotEmpty()) {
                    runs += SubtitleRun(pending.toString(), style)
                    pending.clear()
                }
            }

            while (index < rawLine.length) {
                val ch = rawLine[index]
                if (ch != '{') {
                    pending.append(ch)
                    index++
                    continue
                }
                val close = rawLine.indexOf('}', index + 1)
                if (close < 0) {
                    pending.append(rawLine.substring(index))
                    break
                }
                flush()
                val result = applyTags(
                    rawLine.substring(index + 1, close),
                    style,
                    alignment,
                    posX,
                    posY,
                    fadeIn,
                    fadeOut
                )
                style = result.style
                alignment = result.alignment
                posX = result.posX
                posY = result.posY
                fadeIn = result.fadeIn
                fadeOut = result.fadeOut
                index = close + 1
            }
            flush()
            sharedStyle = style
            if (runs.isEmpty()) continue

            lines += SubtitleLine(
                runs = runs,
                alignment = alignment,
                positionX = posX,
                positionY = posY,
                fadeInMs = fadeIn,
                fadeOutMs = fadeOut
            )
        }
        return Result(lines)
    }

    private class Overrides(
        val style: SubtitleTextStyle,
        val alignment: Int,
        val posX: Float?,
        val posY: Float?,
        val fadeIn: Int,
        val fadeOut: Int
    )

    private fun applyTags(
        block: String,
        baseStyle: SubtitleTextStyle,
        alignmentIn: Int,
        posXIn: Float?,
        posYIn: Float?,
        fadeInIn: Int,
        fadeOutIn: Int
    ): Overrides {
        var style = baseStyle
        var alignment = alignmentIn
        var posX = posXIn
        var posY = posYIn
        var fadeIn = fadeInIn
        var fadeOut = fadeOutIn

        for (segment in block.split('\\')) {
            if (segment.isEmpty()) continue
            val name = segment.takeWhile { it.isLetter() }.lowercase(Locale.ROOT)
            val argument = segment.drop(name.length).trim()
            when (name) {
                "an" -> argument.toIntOrNull()?.let { alignment = it.coerceIn(1, 11) }
                "a" -> argument.toIntOrNull()?.let { alignment = legacyAlignment(it) }
                "i" -> style = style.copy(italic = flag(argument, style.italic))
                "b" -> style = style.copy(bold = flag(argument, style.bold))
                "u" -> style = style.copy(underline = flag(argument, style.underline))
                "s" -> style = style.copy(strikeout = flag(argument, style.strikeout))
                "fs" -> argument.toFloatOrNull()?.let { style = style.copy(fontSize = it) }
                "fn" -> if (argument.isNotEmpty()) style = style.copy(fontName = argument)
                "fscx", "fsc" -> argument.toFloatOrNull()?.let {
                    style = style.copy(scaleX = (it / 100f).coerceIn(0.1f, 5f))
                }
                "c", "1c" -> AssParser.parseAssColor(argument)
                    ?.let { style = style.copy(primaryColor = it) }
                "3c" -> AssParser.parseAssColor(argument)
                    ?.let { style = style.copy(outlineColor = it) }
                "4c" -> AssParser.parseAssColor(argument)
                    ?.let { style = style.copy(shadowColor = it) }
                "alpha", "1a" -> argument.toLongOrNull(16)
                    ?.let { style = style.copy(alpha = 255 - (it.toInt() and 0xFF)) }
                "bord" -> argument.toFloatOrNull()?.let { style = style.copy(outlineWidth = it) }
                "shad" -> argument.toFloatOrNull()?.let { style = style.copy(shadowDepth = it) }
                "be" -> argument.toFloatOrNull()?.let { style = style.copy(blurRadius = it) }
                "pos" -> twoNumbers(argument)?.let { (x, y) ->
                    posX = x
                    posY = y
                }
                "fad" -> twoInts(argument)?.let { (inn, out) ->
                    fadeIn = inn
                    fadeOut = out
                }
                else -> Unit
            }
        }
        return Overrides(style, alignment, posX, posY, fadeIn, fadeOut)
    }

    private fun flag(argument: String, current: Boolean): Boolean {
        if (argument.isEmpty()) return true // `\b` alone turns bold on.
        return argument.toIntOrNull()?.let { it != 0 } ?: current
    }

    private fun twoNumbers(argument: String): Pair<Float, Float>? {
        val parts = argument.trim('(', ')').split(',')
        if (parts.size < 2) return null
        val x = parts[0].trim().toFloatOrNull() ?: return null
        val y = parts[1].trim().toFloatOrNull() ?: return null
        return x to y
    }

    private fun twoInts(argument: String): Pair<Int, Int>? {
        val parts = argument.trim('(', ')').split(',')
        if (parts.size < 2) return null
        val a = parts[0].trim().toIntOrNull() ?: return null
        val b = parts[1].trim().toIntOrNull() ?: return null
        return a to b
    }

    /** Legacy SSA `\a` values map onto numpad alignment. */
    private fun legacyAlignment(value: Int): Int = when (value) {
        1, 2, 3 -> 1
        5, 6, 7 -> 7
        9, 10, 11 -> 5
        else -> 2
    }
}