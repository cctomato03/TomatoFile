package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.player.RandomAccessReader
import com.cctomato.tomatofile.data.subtitle.SubtitleCodec
import com.cctomato.tomatofile.data.subtitle.demux.MatroskaSubtitleReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Builds a minimal Matroska file by hand and reads its subtitle track back. */
class MkvProbeTest {

    private class MemoryReader(private val data: ByteArray) : RandomAccessReader {
        override val size: Long get() = data.size.toLong()
        override fun read(offset: Long, length: Int): ByteArray {
            if (offset >= size) return ByteArray(0)
            val start = offset.toInt()
            val end = minOf(start + length, data.size)
            return data.copyOfRange(start, end)
        }
        override fun close() = Unit
    }

    private fun id(vararg bytes: Int): ByteArray = bytes.map { it.toByte() }.toByteArray()

    private fun size(value: Int): ByteArray {
        // EBML sizes are VINTs: the first byte carries a length marker above the value bits.
        if (value < 0x7F) return byteArrayOf((0x80 or value).toByte())
        if (value < 0x3FFF) {
            return byteArrayOf(
                (0x40 or (value shr 8)).toByte(),
                (value and 0xFF).toByte()
            )
        }
        return byteArrayOf(
            (0x20 or (value shr 16)).toByte(),
            ((value shr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte()
        )
    }

    private fun element(idBytes: ByteArray, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(idBytes); out.write(size(payload.size)); out.write(payload)
        return out.toByteArray()
    }

    private fun uint(idBytes: ByteArray, value: Long): ByteArray {
        var width = 1
        while (width < 8 && value >= (1L shl (width * 8))) width++
        val payload = ByteArray(width)
        for (i in 0 until width) payload[width - 1 - i] = ((value shr (i * 8)) and 0xFF).toByte()
        return element(idBytes, payload)
    }

    private fun string(idBytes: ByteArray, value: String): ByteArray =
        element(idBytes, value.toByteArray(Charsets.UTF_8))

    @Test
    fun readsEmbeddedSubripTrack() {
        val dialogue = "第一句字幕"

        // SimpleBlock: track 2, timecode 0, keyframe flag.
        val blockPayload = ByteArrayOutputStream().apply {
            write(0x82) // track number 2 as VINT
            write(0x00); write(0x00) // relative timecode 0
            write(0x80) // flags: keyframe
            write(dialogue.toByteArray(Charsets.UTF_8))
        }.toByteArray()
        val simpleBlock = element(id(0xA3), blockPayload)
        val cluster = element(
            id(0x1F, 0x43, 0xB6, 0x75),
            uint(id(0xE7), 1000).plus(simpleBlock)
        )

        val trackEntry = element(
            id(0xAE),
            uint(id(0xD7), 2).plus(
                uint(id(0x83), 0x11).plus(
                    string(id(0x86), "S_TEXT/UTF8").plus(
                        string(id(0x22, 0xB5, 0x9C), "zh")
                    )
                )
            )
        )
        val tracks = element(id(0x16, 0x54, 0xAE, 0x6B), trackEntry)
        val info = element(id(0x15, 0x49, 0xA9, 0x66), uint(id(0x2A, 0xD7, 0xB1), 1_000_000))

        val segment = element(
            id(0x18, 0x53, 0x80, 0x67),
            info.plus(tracks).plus(cluster)
        )
        val header = element(
            id(0x1A, 0x45, 0xDF, 0xA3),
            string(id(0x42, 0x86), "matroska")
        )

        val file = header.plus(segment)
        val reader = MatroskaSubtitleReader(MemoryReader(file))

        assertTrue(reader.probe())
        val tracksFound = reader.subtitleTracks()
        assertEquals(1, tracksFound.size)
        assertEquals(SubtitleCodec.SRT, tracksFound[0].codec)
        assertEquals("zh", tracksFound[0].language)

        val cues = reader.readCues("2")
        assertEquals(1, cues.size)
        assertEquals(1000L, cues[0].startMs)
        assertEquals("第一句字幕", cues[0].lines.single().text)
    }
}
