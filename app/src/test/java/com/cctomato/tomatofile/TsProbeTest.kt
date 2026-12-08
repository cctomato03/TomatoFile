package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.player.RandomAccessReader
import com.cctomato.tomatofile.data.subtitle.SubtitleCodec
import com.cctomato.tomatofile.data.subtitle.demux.MpegTsSubtitleReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Builds a minimal MPEG-TS with a PAT/PMT and a PGS subtitle PID, then reads it back. */
class TsProbeTest {

    private class MemoryReader(private val data: ByteArray) : RandomAccessReader {
        override val size: Long get() = data.size.toLong()
        override fun read(offset: Long, length: Int): ByteArray {
            if (offset >= size) return ByteArray(0)
            val start = offset.toInt()
            return data.copyOfRange(start, minOf(start + length, data.size))
        }
        override fun close() = Unit
    }

    private fun tsPacket(pid: Int, payload: ByteArray, payloadUnitStart: Boolean): ByteArray {
        require(payload.size <= 184)
        val packet = ByteArray(188)
        packet[0] = 0x47
        packet[1] = ((if (payloadUnitStart) 0x40 else 0) or ((pid shr 8) and 0x1F)).toByte()
        packet[2] = (pid and 0xFF).toByte()
        // adaptation field present, payload present; stuff the field to fill the packet
        val pad = 184 - payload.size
        if (pad > 0) {
            packet[3] = 0x30
            packet[4] = (pad - 1).toByte()
            for (i in 0 until pad - 1) packet[5 + i] = 0xFF.toByte()
            System.arraycopy(payload, 0, packet, 4 + pad, payload.size)
        } else {
            packet[3] = 0x10
            System.arraycopy(payload, 0, packet, 4, payload.size)
        }
        return packet
    }

    private fun pat(): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(0x00) // pointer field
            write(0x00) // table id PAT
            write(0xB0); write(0x0D) // section length 13
            write(0x00); write(0x01) // transport stream id
            write(0xC1) // version/current
            write(0x00); write(0x00) // section number, last
            write(0x00); write(0x01) // program 1
            write(0xE1); write(0x00) // PMT pid = 0x100
            write(0x00); write(0x00); write(0x00); write(0x00) // CRC
        }.toByteArray()
        return tsPacket(0, body, payloadUnitStart = true)
    }

    private fun pmt(): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write(0x00) // pointer field
            write(0x02) // table id PMT
            write(0xB0); write(0x17) // section length
            write(0x00); write(0x01) // program number
            write(0xC1)
            write(0x00); write(0x00)
            write(0xE1); write(0x00) // PCR pid
            write(0xF0); write(0x00) // program info length 0
            // stream: HDMV PGS, pid 0x101, ES info with language descriptor
            write(0x90)
            write(0xE1); write(0x01)
            write(0xF0); write(0x08)
            write(0x0A); write(0x04); write('z'.code); write('h'.code); write('c'.code); write(0x00)
            write(0x00); write(0x00); write(0x00); write(0x00) // CRC
        }.toByteArray()
        return tsPacket(0x100, body, payloadUnitStart = true)
    }

    private fun pesWithDisplaySegment(): List<ByteArray> {
        // One PGS display segment with no objects: it should simply be accepted as a packet.
        val segment = byteArrayOf(0x80.toByte(), 0x00, 0x00)

        val pesHeader = java.io.ByteArrayOutputStream().apply {
            write(0x00); write(0x00); write(0x01) // start code
            write(0xBD) // private stream 1
            write(0x00); write(0x00) // packet length (0 means unbounded for our purposes)
            write(0x80) // flags: PTS present
            write(0x05) // header data length
            // PTS ticks at 90 kHz: 2 seconds == 180000.
            val pts = 180000L
            write((0x21 or ((pts shr 29) and 0x0E).toInt()) and 0xFF)
            write(((pts shr 22) and 0xFF).toInt())
            write((0x01 or ((pts shr 14) and 0xFE).toInt()) and 0xFF)
            write(((pts shr 7) and 0xFF).toInt())
            write((0x01 or ((pts shl 1) and 0xFE).toInt()) and 0xFF)
            write(segment, 0, segment.size)
        }.toByteArray()

        val chunks = ArrayList<ByteArray>()
        var offset = 0
        var first = true
        while (offset < pesHeader.size) {
            val take = minOf(184, pesHeader.size - offset)
            chunks += tsPacket(0x101, pesHeader.copyOfRange(offset, offset + take), first)
            first = false
            offset += take
        }
        return chunks
    }

    @Test
    fun findsPgsSubtitleTrackAndReadsPackets() {
        val out = ByteArrayOutputStream()
        out.write(pat())
        out.write(pmt())
        pesWithDisplaySegment().forEach { out.write(it) }
        // A few empty packets so the scanner has data past the header.
        repeat(4) { out.write(tsPacket(0x102, ByteArray(184), payloadUnitStart = true)) }

        val reader = MpegTsSubtitleReader(MemoryReader(out.toByteArray()))
        assertTrue(reader.probe())

        val tracks = reader.subtitleTracks()
        assertEquals(1, tracks.size)
        assertEquals(SubtitleCodec.PGS, tracks[0].codec)
        assertEquals("zhc", tracks[0].language)

        // A display-only packet has no objects, so it yields no visible cue.
        val cues = reader.readCues("257")
        assertTrue(cues.isEmpty())
    }
}
