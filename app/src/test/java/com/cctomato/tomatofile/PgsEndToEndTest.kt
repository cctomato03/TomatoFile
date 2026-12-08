package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.subtitle.PgsSubtitleDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Drives the PGS decoder with a full palette + object + presentation + display sequence. */
class PgsEndToEndTest {

    private fun seg(type: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(type); out.write((payload.size shr 8) and 0xFF); out.write(payload.size and 0xFF)
        out.write(payload, 0, payload.size)
        return out.toByteArray()
    }

    private fun palette(): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(0) // palette id
            write(0) // version
            // colour 1: white-ish, alpha 255
            write(1); write(235); write(128); write(128); write(255)
            // colour 2: red-ish, alpha 255
            write(2); write(81); write(90); write(240); write(255)
        }.toByteArray()
        return seg(0x14, body)
    }

    private fun obj(): ByteArray {
        // 4x2 bitmap: row0 = two 1s then two 2s, row1 = four 2s.
        val rle = byteArrayOf(1, 1, 2, 2, 0x00, 0x00, 2, 2, 2, 2)
        val storedLength = 4 + rle.size
        val body = ByteArrayOutputStream().apply {
            write(0); write(1) // object id 1
            write(0) // version
            write(0xC0.toInt()) // first and last chunk
            write((storedLength shr 16) and 0xFF); write((storedLength shr 8) and 0xFF)
            write(storedLength and 0xFF)
            write(0); write(4) // width 4
            write(0); write(2) // height 2
            write(rle, 0, rle.size)
        }.toByteArray()
        return seg(0x15, body)
    }

    private fun presentation(objectCount: Int): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(0x07); write(0x80); write(0x04); write(0x38) // 1920x1080
            write(0) // frame rate
            write(0); write(0) // composition number
            write(0) // state: normal
            write(0) // palette update flag
            write(0) // palette id
            write(objectCount)
            if (objectCount > 0) {
                write(0); write(1) // object id 1
                write(0) // window id
                write(0) // composition flag
                write(0); write(0x64) // x = 100
                write(0); write(0xC8) // y = 200
            }
        }.toByteArray()
        return seg(0x16, body)
    }

    private val display = byteArrayOf(0x80.toByte(), 0x00, 0x00)

    @Test
    fun decodesFullSequenceIntoOneBitmapCue() {
        val decoder = PgsSubtitleDecoder()
        val packet = palette() + obj() + presentation(1) + display
        decoder.feed(packet, 1000L, 0L)
        val cues = decoder.finish()

        assertEquals(1, cues.size)
        assertEquals(1000L, cues[0].startMs)
        val bitmap = cues[0].bitmaps.single()
        assertEquals(4, bitmap.width)
        assertEquals(2, bitmap.height)
        assertEquals(100, bitmap.x)
        assertEquals(200, bitmap.y)
        assertTrue(bitmap.hasVisiblePixels)
        // First two pixels are palette colour 1, next two are colour 2.
        assertEquals(bitmap.argb[0], bitmap.argb[1])
        assertEquals(bitmap.argb[2], bitmap.argb[3])
        assertTrue(bitmap.argb[0] != bitmap.argb[2])
    }

    @Test
    fun secondPresentationClosesFirstCue() {
        val decoder = PgsSubtitleDecoder()
        decoder.feed(palette() + obj() + presentation(1) + display, 1000L, 0L)
        // A presentation with no objects clears the screen at 3 s.
        decoder.feed(presentation(0) + display, 3000L, 0L)
        val cues = decoder.finish()

        assertEquals(1, cues.size)
        assertEquals(1000L, cues[0].startMs)
        assertEquals(3000L, cues[0].endMs)
    }

    @Test
    fun parsesSupFileWithPgsHeaders() {
        // Wrap one inner segment in a .sup header: "PG" + pts + dts + segment type + length.
        val inner = presentation(0) + display
        val out = ByteArrayOutputStream()
        out.write('P'.code); out.write('G'.code)
        out.write(0); out.write(0); out.write(0); out.write(0) // pts = 0
        out.write(0); out.write(0); out.write(0); out.write(0) // dts = 0
        out.write(inner, 0, inner.size)
        val decoder = PgsSubtitleDecoder()
        decoder.feedSupFile(out.toByteArray())
        // A clear-only stream has nothing to show.
        assertTrue(decoder.finish().isEmpty())
    }
}
