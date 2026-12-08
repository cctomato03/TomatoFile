package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.subtitle.AssParser
import com.cctomato.tomatofile.data.subtitle.OverrideTagParser
import com.cctomato.tomatofile.data.subtitle.PgsSubtitleDecoder
import com.cctomato.tomatofile.data.subtitle.SubtitleCodec
import com.cctomato.tomatofile.data.subtitle.SubtitleTextStyle
import com.cctomato.tomatofile.data.subtitle.TextSubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleParserTest {

    // ---------------------------------------------------------------- SubRip

    @Test
    fun parsesSrtBlocksAndCommaFractions() {
        val srt = """
            1
            00:00:01,500 --> 00:00:04,000
            第一行
            第二行

            2
            00:01:02,250 --> 00:01:03,000
            <i>Styled</i> &amp; escaped
        """.trimIndent()

        val cues = TextSubtitleParser.parse(srt, SubtitleCodec.SRT)

        assertEquals(2, cues.size)
        assertEquals(1500L, cues[0].startMs)
        assertEquals(4000L, cues[0].endMs)
        assertEquals(listOf("第一行", "第二行"), cues[0].lines.map { it.text })
        assertEquals("Styled & escaped", cues[1].lines.single().text)
        assertEquals(62_250L, cues[1].startMs)
    }

    @Test
    fun rejectsSrtCueWithInvertedTimes() {
        val srt = """
            1
            00:00:10,000 --> 00:00:05,000
            backwards
        """.trimIndent()
        assertTrue(TextSubtitleParser.parse(srt, SubtitleCodec.SRT).isEmpty())
    }

    // ---------------------------------------------------------------- WebVTT

    @Test
    fun parsesVttWithHeaderAndCueSettings() {
        val vtt = """
            WEBVTT

            00:00:02.000 --> 00:00:05.000 align:start
            Left aligned

            00:00:06.000 --> 00:00:08.000 line:10%
            Top area
        """.trimIndent()

        val cues = TextSubtitleParser.parse(vtt, SubtitleCodec.VTT)

        assertEquals(2, cues.size)
        assertEquals(2000L, cues[0].startMs)
        assertEquals(1, cues[0].lines.single().alignment)
        // line:10% is in the top third, so it maps to the top row (numpad 7/8/9).
        assertEquals(8, cues[1].lines.single().alignment)
    }

    // ---------------------------------------------------------------- ASS

    private val assSample = """
        [Script Info]
        PlayResX: 1920
        PlayResY: 1080

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Default,Noto Sans,64,&H00FFFFFF,&H00000000,&H64000000,0,0,0,0,100,100,0,0,1,2.5,1,2,30,30,40,1
        Style: Top,Arial,48,&H0000FFFF,&H00000000,&H64000000,-1,0,0,0,100,100,0,0,1,1,0,8,20,20,20,1

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: 0,0:00:01.00,0:00:03.50,Default,,0,0,0,,Hello {\i1}world{\i0}!
        Dialogue: 0,0:00:04.00,0:00:06.00,Top,,0,0,0,,{\an8}Top line
        Dialogue: 1,0:00:07.00,0:00:09.00,Default,,0,0,0,,{\pos(960,540)\fad(200,300)}Positioned
    """.trimIndent()

    @Test
    fun parsesAssStylesTimesAndLayers() {
        val cues = AssParser.parse(assSample)

        assertEquals(3, cues.size)
        assertEquals(1000L, cues[0].startMs)
        assertEquals(3500L, cues[0].endMs)
        assertEquals("Hello world!", cues[0].lines.single().text)
        assertEquals(1, cues[2].layer)
    }

    @Test
    fun appliesAssStyleFontSize() {
        val cues = AssParser.parse(assSample)
        val run = cues[0].lines.single().runs.first()
        assertEquals(64f, run.style.fontSize)
        assertEquals("Noto Sans", run.style.fontName)
        // Outline and shadow come from the style definition.
        assertEquals(2.5f, run.style.outlineWidth)
        assertEquals(1f, run.style.shadowDepth)
    }

    @Test
    fun appliesInlineOverrideTags() {
        val cues = AssParser.parse(assSample)
        val runs = cues[0].lines.single().runs
        // The \i1 tag splits the line into a plain run, an italic run, and a closing plain run.
        assertEquals("Hello ", runs[0].text)
        assertTrue(runs[0].style.italic.not())
        assertEquals("world", runs[1].text)
        assertTrue(runs[1].style.italic)
    }

    @Test
    fun readsAssAlignmentAndPosition() {
        val cues = AssParser.parse(assSample)
        assertEquals(8, cues[1].lines.single().alignment)

        val positioned = cues[2].lines.single()
        assertEquals(960f, positioned.positionX)
        assertEquals(540f, positioned.positionY)
        assertEquals(200, positioned.fadeInMs)
        assertEquals(300, positioned.fadeOutMs)
    }

    @Test
    fun convertsAssBgrColoursWithInvertedAlpha() {
        // ASS stores colours as &HAABBGGRR, so the trailing byte is red. &H000000FF is opaque
        // pure red, not blue.
        val red = AssParser.parseAssColor("&H000000FF&")
        assertNotNull(red)
        assertEquals(0xFFFF0000.toInt(), red)

        // &H80FF0000 is &HAA FF 00 00: opaque blue in BGR, with 0x80 stored alpha. ASS inverts
        // the alpha channel, so the rendered alpha becomes 255 - 0x80.
        val translucentBlue = AssParser.parseAssColor("&H80FF0000")
        assertNotNull(translucentBlue)
        val alpha = (translucentBlue!! ushr 24) and 0xFF
        assertEquals(255 - 0x80, alpha)
        assertEquals(0xFF, translucentBlue and 0xFF)
        assertEquals(0x00, (translucentBlue shr 16) and 0xFF)
    }

    @Test
    fun keepsCommasInsideAssText() {
        val text = "one, two, three"
        val style = SubtitleTextStyle(fontSize = 40f)
        val lines = OverrideTagParser.parse(text, style).lines
        assertEquals("one, two, three", lines.single().text)
    }

    @Test
    fun splitsAssLineBreaks() {
        val style = SubtitleTextStyle(fontSize = 40f)
        val lines = OverrideTagParser.parse("first\\Nsecond", style).lines
        assertEquals(listOf("first", "second"), lines.map { it.text })
    }

    // ---------------------------------------------------------------- PGS RLE

    @Test
    fun pgsRleDecodesLiteralRuns() {
        val decoder = PgsSubtitleDecoder()
        // Three literal pixels of colour 1, then an extended run of 5 pixels of colour 2.
        val data = byteArrayOf(
            1, 1, 1,
            0x00, (0x05 or 0x80).toByte(), 2
        )

        val pixels = decoder.decodeRle(data, 0, data.size, width = 8, height = 1)

        assertEquals(8, pixels.size)
        assertEquals(listOf<Byte>(1, 1, 1, 2, 2, 2, 2, 2), pixels.toList())
    }

    @Test
    fun pgsRleHonoursNewLineMarker() {
        val decoder = PgsSubtitleDecoder()
        // Row 0: 4 pixels of colour 3, then a newline marker; row 1 starts with 4 pixels of 4.
        val data = byteArrayOf(
            3, 3, 3, 3,
            0x00, 0x00,
            4, 4, 4, 4
        ).map { it.toByte() }.toByteArray()

        val pixels = decoder.decodeRle(data, 0, data.size, width = 4, height = 2)

        assertEquals(listOf<Byte>(3, 3, 3, 3, 4, 4, 4, 4), pixels.toList())
    }

    @Test
    fun pgsDecodesPaletteAndObjectIntoBitmaps() {
        // Minimal presentation: 1920x1080, palette id 0, one object at (100, 200),
        // with a 2x1 bitmap of two colour-1 pixels and a semi-transparent palette entry.
        val palette = buildPaletteSegment(
            id = 0,
            entries = listOf(PaletteEntry(colorId = 1, y = 235, cb = 128, cr = 128, alpha = 255))
        )
        val obj = buildObjectSegment(
            id = 1,
            width = 2,
            height = 1,
            rle = byteArrayOf(1, 1)
        )
        val presentation = buildPresentationSegment(
            paletteId = 0,
            objects = listOf(ObjectRef(1, 100, 200))
        )
        val display = byteArrayOf(0x80.toByte(), 0x00, 0x00)

        val packet = palette + obj + presentation + display

        val decoder = PgsSubtitleDecoder()
        decoder.feed(packet, startMs = 1234L, durationMs = 0L)
        val cues = decoder.finish()

        assertEquals(1, cues.size)
        assertEquals(1234L, cues[0].startMs)
        val bitmap = cues[0].bitmaps.single()
        assertEquals(2, bitmap.width)
        assertEquals(1, bitmap.height)
        assertEquals(100, bitmap.x)
        assertEquals(200, bitmap.y)
        assertTrue(bitmap.hasVisiblePixels)
    }

    @Test
    fun pgsEmptyPresentationClearsPreviousCue() {
        val palette = buildPaletteSegment(
            0,
            listOf(PaletteEntry(colorId = 1, y = 235, cb = 128, cr = 128, alpha = 255))
        )
        val obj = buildObjectSegment(1, 2, 1, byteArrayOf(1, 1))
        val showAt1s = buildPresentationSegment(0, listOf(ObjectRef(1, 0, 0)))
        val clearAt3s = buildPresentationSegment(0, emptyList())
        val display = byteArrayOf(0x80.toByte(), 0x00, 0x00)

        val decoder = PgsSubtitleDecoder()
        decoder.feed(palette + obj + showAt1s + display, 1000L, 0L)
        decoder.feed(palette + obj + clearAt3s + display, 3000L, 0L)
        val cues = decoder.finish()

        assertEquals(1, cues.size)
        assertEquals(1000L, cues[0].startMs)
        assertEquals(3000L, cues[0].endMs)
    }

// ---------------------------------------------------------------- helpers

    private class PaletteEntry(val colorId: Int, val y: Int, val cb: Int, val cr: Int, val alpha: Int)

    private class ObjectRef(val id: Int, val x: Int, val y: Int)

    private fun buildPaletteSegment(id: Int, entries: List<PaletteEntry>): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        body.write(id)
        body.write(0) // version
        for (entry in entries) {
            body.write(entry.colorId)
            body.write(entry.y)
            body.write(entry.cr)
            body.write(entry.cb)
            body.write(entry.alpha)
        }
        return segment(0x14, body.toByteArray())
    }

    /**
     * Builds an object segment. The stored bitmap length includes the 2x2 dimension bytes, which
     * the decoder subtracts before reading the RLE payload.
     */
    private fun buildObjectSegment(id: Int, width: Int, height: Int, rle: ByteArray): ByteArray {
        val storedLength = 4 + rle.size
        val body = java.io.ByteArrayOutputStream()
        body.write((id shr 8) and 0xFF)
        body.write(id and 0xFF)
        body.write(0) // version
        body.write(0xC0) // sequence descriptor: first and last chunk
        body.write((storedLength shr 16) and 0xFF)
        body.write((storedLength shr 8) and 0xFF)
        body.write(storedLength and 0xFF)
        body.write((width shr 8) and 0xFF)
        body.write(width and 0xFF)
        body.write((height shr 8) and 0xFF)
        body.write(height and 0xFF)
        body.write(rle, 0, rle.size)
        return segment(0x15, body.toByteArray())
    }

    private fun buildPresentationSegment(paletteId: Int, objects: List<ObjectRef>): ByteArray {
        val body = java.io.ByteArrayOutputStream()
        body.write(0x07) // width = 1920
        body.write(0x80)
        body.write(0x04) // height = 1080
        body.write(0x38)
        body.write(0) // frame rate
        body.write(0) // composition number high byte
        body.write(1) // composition number low byte
        body.write(0) // state: normal, objects and palettes stay valid
        body.write(0) // palette update flag
        body.write(paletteId)
        body.write(objects.size)
        for (ref in objects) {
            body.write((ref.id shr 8) and 0xFF)
            body.write(ref.id and 0xFF)
            body.write(0) // window id
            body.write(0) // composition flag
            body.write((ref.x shr 8) and 0xFF)
            body.write(ref.x and 0xFF)
            body.write((ref.y shr 8) and 0xFF)
            body.write(ref.y and 0xFF)
        }
        return segment(0x16, body.toByteArray())
    }

    private fun segment(type: Int, payload: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(type)
        out.write((payload.size shr 8) and 0xFF)
        out.write(payload.size and 0xFF)
        out.write(payload, 0, payload.size)
        return out.toByteArray()
    }
}