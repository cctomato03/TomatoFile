package com.cctomato.tomatofile.data.subtitle.demux

import com.cctomato.tomatofile.data.player.RandomAccessReader
import com.cctomato.tomatofile.data.subtitle.EmbeddedSubtitleTrack
import com.cctomato.tomatofile.data.subtitle.PgsSubtitleDecoder
import com.cctomato.tomatofile.data.subtitle.SubtitleBitmap
import com.cctomato.tomatofile.data.subtitle.SubtitleCodec
import com.cctomato.tomatofile.data.subtitle.SubtitleCue

/**
 * Extracts PGS subtitles from MPEG-TS / BDAV (`.ts`, `.m2ts`, `.mts`) files.
 *
 * Transport streams interleave fixed-size packets, so the reader walks the file packet by packet,
 * tracks the PID of every HDMV subtitle stream from the PMT, and reassembles the PES payload of
 * those PIDs only. Video and audio packets cost a header read and are skipped.
 *
 * DVB and teletext subtitles are bitmapped in a different, unpublished format and are reported but
 * not decoded; PGS covers Blu-ray discs, which is what the player is asked to handle.
 */
class MpegTsSubtitleReader(private val reader: RandomAccessReader) {

    private var packetSize = 188
    private var packetHeaderOffset = 0

    private class SubtitlePid(val pid: Int, val language: String?)

    private val subtitlePids = LinkedHashMap<Int, SubtitlePid>()

    /** True when the file looks like a transport stream. */
    fun probe(): Boolean {
        val head = reader.read(0L, 1024)
        if (head.size < 376) return false
        val ts188 = countSync(head, 188, 0)
        val ts192 = countSync(head, 192, 4)
        packetSize = when {
            ts192 >= 3 && ts192 >= ts188 -> 192
            ts188 >= 3 -> 188
            else -> return false
        }
        packetHeaderOffset = if (packetSize == 192) 4 else 0
        return true
    }

    private fun countSync(data: ByteArray, stride: Int, offset: Int): Int {
        var count = 0
        var index = offset
        repeat(5) {
            if (index < data.size && data[index] == 0x47.toByte()) count++
            index += stride
        }
        return count
    }

    /** Walks the PAT/PMT to find subtitle streams. */
    fun parseHeaders() {
        if (!probe()) throw IllegalStateException("不是有效的 MPEG-TS 文件")
        var pmtPid = -1
        var offset = 0L
        val maxBytes = minOf(reader.size, SCAN_LIMIT_BYTES)
        while (offset < maxBytes) {
            val packet = reader.read(offset, packetSize)
            if (packet.size < packetSize) break
            offset += packetSize
            val sync = packetHeaderOffset
            if (packet[sync] != 0x47.toByte()) continue
            val pid = ((packet[sync + 1].toInt() and 0x1F) shl 8) or
                (packet[sync + 2].toInt() and 0xFF)
            val payloadStart = (packet[sync + 1].toInt() and 0x40) != 0
            val adaptation = (packet[sync + 3].toInt() ushr 4) and 0x03
            var payloadOffset = sync + 4
            if (adaptation == 2 || adaptation == 3) {
                payloadOffset += 1 + (packet[sync + 4].toInt() and 0xFF)
            }
            if (adaptation == 2 || !payloadStart || payloadOffset >= packetSize) continue

            if (pid == 0) {
                pmtPid = findPmtPid(packet, payloadOffset)
            } else if (pmtPid >= 0 && pid == pmtPid) {
                parsePmt(packet, payloadOffset)
                if (subtitlePids.isNotEmpty()) return
            }
        }
    }

    private fun findPmtPid(packet: ByteArray, payloadOffset: Int): Int {
        if (payloadOffset >= packet.size) return -1
        val pointer = packet[payloadOffset].toInt() and 0xFF
        var p = payloadOffset + 1 + pointer
        if (p + 8 > packet.size) return -1
        if (packet[p] != 0x00.toByte()) return -1 // table_id must be PAT
        val sectionLength = ((packet[p + 1].toInt() and 0x0F) shl 8) or
            (packet[p + 2].toInt() and 0xFF)
        val end = minOf(p + 3 + sectionLength - 4, packet.size)
        p += 8 // table header up to and including the last section number
        while (p + 4 <= end) {
            val programNumber = ((packet[p].toInt() and 0xFF) shl 8) or
                (packet[p + 1].toInt() and 0xFF)
            val pid = ((packet[p + 2].toInt() and 0x1F) shl 8) or
                (packet[p + 3].toInt() and 0xFF)
            if (programNumber != 0) return pid
            p += 4
        }
        return -1
    }

    private fun parsePmt(packet: ByteArray, payloadOffset: Int) {
        if (payloadOffset >= packet.size) return
        val pointer = packet[payloadOffset].toInt() and 0xFF
        var p = payloadOffset + 1 + pointer
        if (p + 12 > packet.size) return
        if (packet[p] != 0x02.toByte()) return // table_id must be PMT
        val sectionLength = ((packet[p + 1].toInt() and 0x0F) shl 8) or
            (packet[p + 2].toInt() and 0xFF)
        val end = minOf(p + 3 + sectionLength - 4, packet.size)
        val programInfoLength = ((packet[p + 10].toInt() and 0x0F) shl 8) or
            (packet[p + 11].toInt() and 0xFF)
        p += 12 + programInfoLength
        while (p + 5 <= end) {
            val streamType = packet[p].toInt() and 0xFF
            val pid = ((packet[p + 1].toInt() and 0x1F) shl 8) or
                (packet[p + 2].toInt() and 0xFF)
            val esInfoLength = ((packet[p + 3].toInt() and 0x0F) shl 8) or
                (packet[p + 4].toInt() and 0xFF)
            if (streamType == STREAM_TYPE_HDMV_PGS) {
                val language = findLanguage(packet, p + 5, p + 5 + esInfoLength)
                subtitlePids[pid] = SubtitlePid(pid, language)
            }
            p += 5 + esInfoLength
        }
    }

    /** Reads the ISO-639 language descriptor (0x0A) out of an ES descriptor loop. */
    private fun findLanguage(packet: ByteArray, start: Int, end: Int): String? {
        var p = start
        val limit = minOf(end, packet.size)
        while (p + 2 <= limit) {
            val tag = packet[p].toInt() and 0xFF
            val length = packet[p + 1].toInt() and 0xFF
            if (tag == 0x0A && length >= 3 && p + 4 <= limit) {
                val code = byteArrayOf(packet[p + 2], packet[p + 3], packet[p + 4])
                val text = code.toString(Charsets.US_ASCII).trim()
                if (text.length == 3) return text
            }
            p += 2 + length
        }
        return null
    }

    fun subtitleTracks(): List<EmbeddedSubtitleTrack> {
        parseHeaders()
        return subtitlePids.values.map { stream ->
            EmbeddedSubtitleTrack(
                trackId = stream.pid.toString(),
                codec = SubtitleCodec.PGS,
                language = stream.language,
                forced = false,
                title = null
            )
        }
    }

    /** Scans the stream and decodes the PGS payload of [trackId] (a PID as string). */
    fun readCues(trackId: String): List<SubtitleCue> {
        parseHeaders()
        val pid = trackId.toIntOrNull() ?: return emptyList()
        if (!subtitlePids.containsKey(pid)) return emptyList()

        val decoder = PgsSubtitleDecoder()
        val pesBuffer = ByteArrayOutputStream()

        var offset = 0L
        val total = reader.size
        val chunk = packetSize * CHUNK_PACKETS
        var pendingPtsMs = -1L

        while (offset < total) {
            val block = reader.read(offset, minOf(chunk.toLong(), total - offset).toInt())
            if (block.size < packetSize) break
            var p = 0
            while (p + packetSize <= block.size) {
                val sync = p + packetHeaderOffset
                if (block[sync] != 0x47.toByte()) {
                    p += packetSize
                    continue
                }
                val packetPid = ((block[sync + 1].toInt() and 0x1F) shl 8) or
                    (block[sync + 2].toInt() and 0xFF)
                if (packetPid == pid) {
                    val payloadStart = (block[sync + 1].toInt() and 0x40) != 0
                    val adaptation = (block[sync + 3].toInt() ushr 4) and 0x03
                    var payloadOffset = sync + 4
                    if (adaptation == 2 || adaptation == 3) {
                        payloadOffset += 1 + (block[sync + 4].toInt() and 0xFF)
                    }
                    if (adaptation != 2 && payloadOffset < p + packetSize) {
                        if (payloadStart) {
                            // Flush the previous PES packet before starting a new one.
                            if (pesBuffer.size() > 0) {
                                emitPes(decoder, pesBuffer, pendingPtsMs)
                                pesBuffer.reset()
                            }
                            val header = parsePesHeader(block, payloadOffset, p + packetSize)
                            pendingPtsMs = header.first
                            pesBuffer.write(block, header.second, p + packetSize - header.second)
                        } else if (!payloadStart && payloadOffset < p + packetSize) {
                            pesBuffer.write(block, payloadOffset, p + packetSize - payloadOffset)
                        }
                    }
                }
                p += packetSize
            }
            offset += block.size
        }
        if (pesBuffer.size() > 0) emitPes(decoder, pesBuffer, pendingPtsMs)
        return decoder.finish()
    }

    private fun emitPes(
        decoder: PgsSubtitleDecoder,
        buffer: ByteArrayOutputStream,
        ptsMs: Long
    ) {
        if (buffer.size() <= 0) return
        val data = buffer.toByteArray()
        // Strip the trailing stuffing bytes ffmpeg callers ignore anyway.
        decoder.feed(data, ptsMs.coerceAtLeast(0L), 0L)
    }

    /** Returns the PTS in milliseconds plus the offset where PES payload starts. */
    private fun parsePesHeader(packet: ByteArray, start: Int, limit: Int): Pair<Long, Int> {
        if (start + 9 > limit) return -1L to start
        if (packet[start] != 0x00.toByte() || packet[start + 1] != 0x00.toByte() ||
            packet[start + 2] != 0x01.toByte()
        ) {
            return -1L to start
        }
        val flags = packet[start + 7].toInt() and 0xFF
        val headerLength = packet[start + 8].toInt() and 0xFF
        val payloadStart = start + 9 + headerLength
        val hasPts = flags and 0x80 != 0
        if (!hasPts || start + 14 > limit) return -1L to payloadStart

        val b = start + 9
        val pts = ((packet[b].toLong() and 0x0E) shl 29) or
            ((packet[b + 1].toLong() and 0xFF) shl 22) or
            ((packet[b + 2].toLong() and 0xFE) shl 14) or
            ((packet[b + 3].toLong() and 0xFF) shl 7) or
            ((packet[b + 4].toLong() and 0xFE) ushr 1)
        return (pts / 90L) to payloadStart
    }

    private companion object {
        const val STREAM_TYPE_HDMV_PGS = 0x90
        const val SCAN_LIMIT_BYTES = 32L * 1024 * 1024
        const val CHUNK_PACKETS = 2_048
    }
}

/** Small growable byte buffer; avoids depending on the JVM-only ByteArrayOutputStream semantics. */
private class ByteArrayOutputStream {
    private var data = ByteArray(64 * 1024)
    private var count = 0

    fun size(): Int = count

    fun write(source: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        if (count + length > data.size) {
            var capacity = data.size
            while (capacity < count + length) capacity *= 2
            data = data.copyOf(capacity)
        }
        System.arraycopy(source, offset, data, count, length)
        count += length
    }

    fun reset() {
        count = 0
    }

    fun toByteArray(): ByteArray = data.copyOf(count)
}

/** Shared accessor so the media engine can list bitmap rectangles without decoding again. */
internal fun SubtitleCue.bitmapRects(): List<SubtitleBitmap> = bitmaps