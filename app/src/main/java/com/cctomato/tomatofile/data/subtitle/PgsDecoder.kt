package com.cctomato.tomatofile.data.subtitle

/**
 * HDMV PGS (`.sup` / Blu-ray) bitmap subtitle decoder.
 *
 * The format is a sequence of segments. A *presentation composition segment* sets the palette id
 * and the on-screen objects, *object segments* carry run-length encoded bitmaps, and the *display
 * segment* marks when the composite becomes visible. There is no explicit end time: a presentation
 * with zero objects clears the screen, so this decoder closes the open cue whenever the visible
 * object set empties.
 *
 * Segment layout and RLE rules follow FFmpeg's `pgssubdec.c`.
 */
class PgsSubtitleDecoder {
    private class Palette(val colors: IntArray = IntArray(256) { 0xFF000000.toInt() })
    private class Obj(var width: Int = 0, var height: Int = 0, var pixels: ByteArray? = null)

    private val palettes = HashMap<Int, Palette>()
    private val objects = HashMap<Int, Obj>()

    private var currentPaletteId = -1
    private var pendingObjects: List<SubtitleBitmap> = emptyList()
    private var pendingStartMs = -1L
    private var pendingDurationMs = 0L
    private var videoHeight = 1080

    /** Cues produced so far, in presentation order. */
    val cues = ArrayList<SubtitleCue>()

    /**
     * Feeds one packet of raw segment data. [startMs] and [durationMs] come from the container;
     * a [durationMs] of 0 (PGS in Matroska often has none) means "until the next clear".
     */
    fun feed(data: ByteArray, startMs: Long, durationMs: Long) {
        pendingStartMs = startMs
        pendingDurationMs = durationMs
        processSegments(data, 0, data.size)
    }

    /** Parses a complete `.sup` file, which wraps each segment in a 13-byte header. */
    fun feedSupFile(data: ByteArray) {
        var offset = 0
        while (offset + 13 <= data.size) {
            val isHeader = data[offset] == 'P'.code.toByte() &&
                data[offset + 1] == 'G'.code.toByte()
            if (!isHeader) {
                processSegments(data, offset, data.size - offset)
                break
            }
            val ptsMs = readUInt32(data, offset + 2) / 90L
            val segmentLength = readUInt16(data, offset + 10)
            val segmentStart = offset + 13
            if (segmentStart + segmentLength > data.size) {
                // Header says 13 + 3 + length; the segment body starts after the 3-byte header.
                if (offset + 10 + 3 + segmentLength > data.size) break
            }
            pendingStartMs = ptsMs
            pendingDurationMs = 0L
            processSegments(data, offset + 10, 3 + segmentLength)
            offset = offset + 10 + 3 + segmentLength
        }
    }

    /**
     * Emits the final cue. Call once the whole track has been fed so the last subtitle gets a
     * finite end time.
     */
    fun finish(): List<SubtitleCue> {
        val last = cues.lastOrNull()
        if (last != null && last.endMs == Long.MAX_VALUE) {
            cues[cues.lastIndex] = last.copy(endMs = last.startMs + FINAL_CUE_MS)
        }
        return cues
    }

    private fun processSegments(data: ByteArray, start: Int, length: Int) {
        var offset = start
        val end = minOf(start + length, data.size)
        while (offset + 3 <= end) {
            val type = data[offset].toInt() and 0xFF
            val segmentLength = readUInt16(data, offset + 1)
            val payloadStart = offset + 3
            if (payloadStart + segmentLength > data.size) break
            val segmentEnd = payloadStart + segmentLength
            when (type) {
                SEGMENT_PALETTE -> parsePalette(data, payloadStart, segmentEnd)
                SEGMENT_OBJECT -> parseObject(data, payloadStart, segmentEnd)
                SEGMENT_PRESENTATION -> parsePresentation(data, payloadStart, segmentEnd)
                SEGMENT_WINDOW -> Unit // Window definitions only affect cropping.
                SEGMENT_DISPLAY -> onDisplay()
            }
            offset = segmentEnd
        }
    }

    private fun parsePalette(data: ByteArray, start: Int, end: Int) {
        if (end - start < 2) return
        var p = start
        val id = data[p].toInt() and 0xFF
        p += 2 // palette id + version
        val palette = palettes.getOrPut(id) { Palette() }
        while (p + 4 < end) {
            val colorId = data[p].toInt() and 0xFF
            val y = data[p + 1].toInt() and 0xFF
            val cr = data[p + 2].toInt() and 0xFF
            val cb = data[p + 3].toInt() and 0xFF
            val alpha = data[p + 4].toInt() and 0xFF
            palette.colors[colorId] = yuvToArgb(y, cb, cr, alpha)
            p += 5
        }
    }

    private fun parseObject(data: ByteArray, start: Int, end: Int) {
        if (end - start < 4) return
        var p = start
        val id = readUInt16(data, p)
        p += 2 + 1 // object id + version
        val sequence = data[p].toInt() and 0xFF
        p += 1
        val obj = objects.getOrPut(id) { Obj() }

        if (sequence and 0x80 == 0) {
            // Continuation chunk: the object was already decoded from its first chunk. FFmpeg
            // appends these, but every encoder seen in the wild fits the bitmap in one chunk.
            return
        }
        if (p + 3 > end) return
        val totalLength = readUInt24(data, p) - 4
        p += 3
        if (p + 4 > end) return
        val width = readUInt16(data, p)
        p += 2
        val height = readUInt16(data, p)
        p += 2
        if (width !in 1..4096 || height !in 1..4096) return

        val rleLength = minOf(totalLength, end - p).coerceAtLeast(0)
        if (rleLength <= 0) return
        obj.width = width
        obj.height = height
        obj.pixels = decodeRle(data, p, rleLength, width, height)
    }

    private fun parsePresentation(data: ByteArray, start: Int, end: Int) {
        var p = start
        if (end - p >= 5) videoHeight = readUInt16(data, p + 2)
        p += 5 // width, height, frame rate
        if (p + 4 > end) return
        p += 2 // composition number
        val state = (data[p].toInt() and 0xFF) ushr 6
        p += 1
        if (state != 0) {
            // Epoch boundary: previously defined objects and palettes are released.
            objects.clear()
            palettes.clear()
        }
        p += 1 // palette update flag
        currentPaletteId = data[p].toInt() and 0xFF
        p += 1
        val objectCount = data[p].toInt() and 0xFF
        p += 1

        val rects = ArrayList<SubtitleBitmap>(objectCount)
        for (i in 0 until objectCount) {
            if (p + 8 > end) break
            val objectId = readUInt16(data, p)
            p += 2
            p += 1 // window id
            val compositionFlag = data[p].toInt() and 0xFF
            p += 1
            val x = readUInt16(data, p)
            p += 2
            val y = readUInt16(data, p)
            p += 2

            var cropX = 0
            var cropY = 0
            var cropW = 0
            var cropH = 0
            if (compositionFlag and 0x80 != 0) {
                if (p + 8 > end) break
                cropX = readUInt16(data, p)
                cropY = readUInt16(data, p + 2)
                cropW = readUInt16(data, p + 4)
                cropH = readUInt16(data, p + 6)
                p += 8
            }

            val obj = objects[objectId] ?: continue
            val pixels = obj.pixels ?: continue
            val palette = palettes[currentPaletteId] ?: continue
            compose(obj, pixels, palette, x, y, cropX, cropY, cropW, cropH)?.let(rects::add)
        }
        pendingObjects = rects
    }

    private fun onDisplay() {
        val previous = cues.lastOrNull()
        val hasPreviousOpen = previous != null && previous.endMs == Long.MAX_VALUE
        val startMs = if (pendingStartMs >= 0L) pendingStartMs else (previous?.startMs ?: 0L)
        val closeAt = if (pendingDurationMs > 0L) {
            maxOf(startMs + pendingDurationMs, startMs + 1L)
        } else {
            maxOf(startMs, (previous?.startMs ?: 0L) + 1L)
        }

        if (pendingObjects.isEmpty()) {
            if (hasPreviousOpen) {
                cues[cues.lastIndex] = previous!!.copy(endMs = closeAt)
            }
            pendingStartMs = -1L
            pendingDurationMs = 0L
            return
        }

        if (hasPreviousOpen) {
            cues[cues.lastIndex] = previous!!.copy(endMs = closeAt)
        }
        cues += SubtitleCue(
            startMs = startMs.coerceAtLeast(0L),
            endMs = Long.MAX_VALUE,
            bitmaps = pendingObjects
        )
        pendingStartMs = -1L
        pendingDurationMs = 0L
    }

    /** Applies optional cropping and converts the object bitmap into ARGB pixels. */
    private fun compose(
        obj: Obj,
        pixels: ByteArray,
        palette: Palette,
        x: Int,
        y: Int,
        cropX: Int,
        cropY: Int,
        cropW: Int,
        cropH: Int
    ): SubtitleBitmap? {
        val sourceW = obj.width
        val sourceH = obj.height
        if (sourceW <= 0 || sourceH <= 0) return null

        val useCrop = cropW in 1..sourceW && cropH in 1..sourceH
        val outW = if (useCrop) cropW else sourceW
        val outH = if (useCrop) cropH else sourceH
        val originX = if (useCrop) cropX.coerceIn(0, sourceW - outW) else 0
        val originY = if (useCrop) cropY.coerceIn(0, sourceH - outH) else 0

        val argb = IntArray(outW * outH)
        var visible = false
        for (row in 0 until outH) {
            val sourceRowOffset = (originY + row) * sourceW + originX
            val destRowOffset = row * outW
            for (col in 0 until outW) {
                val index = sourceRowOffset + col
                if (index < 0 || index >= pixels.size) continue
                val color = palette.colors[pixels[index].toInt() and 0xFF]
                argb[destRowOffset + col] = color
                if ((color ushr 24) != 0) visible = true
            }
        }
        if (!visible) return null
        return SubtitleBitmap(outW, outH, argb, x, y)
    }

    /**
     * PGS run-length encoding. A literal colour byte means a run of one. A `0x00` prefix switches
     * to the extended form: the next byte holds the run length in its low six bits, bit `0x40`
     * widens the length with a following byte, and bit `0x80` marks a following colour byte. A run
     * length of zero advances to the next line.
     */
    fun decodeRle(data: ByteArray, start: Int, length: Int, width: Int, height: Int): ByteArray {
        val total = width * height
        val output = ByteArray(total)
        val end = minOf(start + length, data.size)
        var p = start
        var pixel = 0
        var line = 0

        while (p < end && line < height) {
            val color = data[p].toInt() and 0xFF
            p++
            if (color != 0x00) {
                if (pixel < total) output[pixel++] = color.toByte()
                continue
            }
            if (p >= end) break
            val flags = data[p].toInt() and 0xFF
            p++
            var run = flags and 0x3F
            if (flags and 0x40 != 0) {
                if (p >= end) break
                run = (run shl 8) + (data[p].toInt() and 0xFF)
                p++
            }
            var value = 0
            if (flags and 0x80 != 0) {
                if (p >= end) break
                value = data[p].toInt() and 0xFF
                p++
            }
            if (run > 0) {
                val limit = minOf(run, total - pixel)
                if (limit > 0) {
                    java.util.Arrays.fill(output, pixel, pixel + limit, value.toByte())
                    pixel += limit
                }
            } else {
                line++
                val aligned = line * width
                if (aligned >= total) break
                if (pixel < aligned) pixel = aligned
            }
        }
        return output
    }

    // ------------------------------------------------------------------ helpers

    private fun readUInt16(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 8) or (buffer[offset + 1].toInt() and 0xFF)

    private fun readUInt24(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 16) or
            ((buffer[offset + 1].toInt() and 0xFF) shl 8) or
            (buffer[offset + 2].toInt() and 0xFF)

    private fun readUInt32(buffer: ByteArray, offset: Int): Long =
        ((buffer[offset].toLong() and 0xFF) shl 24) or
            ((buffer[offset + 1].toLong() and 0xFF) shl 16) or
            ((buffer[offset + 2].toLong() and 0xFF) shl 8) or
            (buffer[offset + 3].toLong() and 0xFF)

    /**
     * BT.709 YUV to ARGB, FFmpeg's default for HD PGS palettes; BT.601 below 576 lines. Alpha is
     * stored directly, where 0 means fully transparent.
     */
    private fun yuvToArgb(y: Int, cb: Int, cr: Int, alpha: Int): Int {
        val yf = y.toDouble()
        val cbF = cb - 128.0
        val crF = cr - 128.0
        val r: Double
        val g: Double
        val b: Double
        if (videoHeight > 576) {
            r = yf + 1.5748 * crF
            g = yf - 0.1873 * cbF - 0.4681 * crF
            b = yf + 1.8556 * cbF
        } else {
            r = 1.164 * (yf - 16.0) + 1.596 * crF
            g = 1.164 * (yf - 16.0) - 0.392 * cbF - 0.813 * crF
            b = 1.164 * (yf - 16.0) + 2.017 * cbF
        }
        return (alpha.coerceIn(0, 255) shl 24) or
            (r.toInt().coerceIn(0, 255) shl 16) or
            (g.toInt().coerceIn(0, 255) shl 8) or
            b.toInt().coerceIn(0, 255)
    }

    private companion object {
        const val SEGMENT_PALETTE = 0x14
        const val SEGMENT_OBJECT = 0x15
        const val SEGMENT_PRESENTATION = 0x16
        const val SEGMENT_WINDOW = 0x17
        const val SEGMENT_DISPLAY = 0x80
        const val FINAL_CUE_MS = 8_000L
    }
}

/** Convenience wrapper for standalone `.sup` files. */
object PgsDecoder {
    fun decode(data: ByteArray): List<SubtitleCue> {
        val decoder = PgsSubtitleDecoder()
        decoder.feedSupFile(data)
        return decoder.finish()
    }
}