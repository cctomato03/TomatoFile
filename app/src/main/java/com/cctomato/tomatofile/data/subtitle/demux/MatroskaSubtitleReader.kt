package com.cctomato.tomatofile.data.subtitle.demux

import com.cctomato.tomatofile.data.player.RandomAccessReader
import com.cctomato.tomatofile.data.subtitle.EmbeddedSubtitleTrack
import com.cctomato.tomatofile.data.subtitle.OverrideTagParser
import com.cctomato.tomatofile.data.subtitle.PgsSubtitleDecoder
import com.cctomato.tomatofile.data.subtitle.SubtitleCodec
import com.cctomato.tomatofile.data.subtitle.SubtitleCue
import com.cctomato.tomatofile.data.subtitle.SubtitleLine
import com.cctomato.tomatofile.data.subtitle.SubtitleRun
import com.cctomato.tomatofile.data.subtitle.SubtitleTextStyle

/**
 * Reads subtitle tracks out of a Matroska file without decoding any video.
 *
 * The file is walked from the EBML header. `Info` supplies the timestamp scale, `Tracks` supplies
 * codec ids, languages and the ASS header in `CodecPrivate`, then every cluster is scanned for the
 * blocks of the selected track. Block payloads are only fetched for the selected track, so a
 * multi-gigabyte remux costs header reads for the skipped frames.
 */
class MatroskaSubtitleReader(private val reader: RandomAccessReader) {

    private class TrackEntry(
        val trackNumber: Long,
        val codecId: String,
        val language: String?,
        val title: String?,
        val forced: Boolean
    )

    private class Block(val startMs: Long, val durationMs: Long, val payload: ByteArray)

    private var segmentStart = 0L
    private var segmentEnd = Long.MAX_VALUE
    private var timestampScaleNs = 1_000_000L
    private val tracks = LinkedHashMap<Long, TrackEntry>()
    private var headersParsed = false

    /** True when the file starts with the Matroska / WebM signature. */
    fun probe(): Boolean {
        val head = reader.read(0L, 4)
        return head.size == 4 &&
            head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
            head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
    }

    /** Parses the segment header, `Info` and `Tracks`; safe to call repeatedly. */
    fun parseHeaders() {
        if (headersParsed) return
        val ebml = EbmlReader(reader)
        ebml.position = 0L

        var foundSegment = false
        while (true) {
            val element = ebml.readElement() ?: break
            if (element.id == ID_SEGMENT) {
                segmentStart = element.dataStart
                segmentEnd = if (element.dataSize < 0L || element.end > reader.size) {
                    reader.size
                } else {
                    element.end
                }
                foundSegment = true
                break
            }
            if (element.dataSize < 0L) break
            ebml.skip(element)
        }
        if (!foundSegment) throw IllegalStateException("不是有效的 Matroska 文件")

        // Metadata lives before the first cluster; stop there so this never scans the whole file.
        ebml.position = segmentStart
        var visited = 0
        while (ebml.position < segmentEnd && visited < MAX_METADATA_ELEMENTS) {
            visited++
            val element = ebml.readElement() ?: break
            when (element.id) {
                ID_INFO -> parseInfo(ebml, element)
                ID_TRACKS -> parseTracks(ebml, element)
                ID_CLUSTER -> break
                else -> {
                    if (element.dataSize < 0L) break
                    ebml.skip(element)
                }
            }
        }
        headersParsed = true
    }

    private fun parseInfo(ebml: EbmlReader, info: EbmlReader.Element) {
        ebml.enter(info)
        while (!ebml.atEnd(info)) {
            val child = ebml.readElement() ?: break
            if (child.id == ID_TIMESTAMP_SCALE) {
                timestampScaleNs = ebml.readUInt(child.dataSize.toInt()).coerceAtLeast(1L)
            } else {
                ebml.skip(child)
            }
        }
        ebml.skip(info)
    }

    private fun parseTracks(ebml: EbmlReader, tracksElement: EbmlReader.Element) {
        ebml.enter(tracksElement)
        while (!ebml.atEnd(tracksElement)) {
            val entry = ebml.readElement() ?: break
            if (entry.id != ID_TRACK_ENTRY) {
                ebml.skip(entry)
                continue
            }
            var number = 0L
            var codec = ""
            var language: String? = null
            var title: String? = null
            var forced = false

            ebml.enter(entry)
            while (!ebml.atEnd(entry)) {
                val field = ebml.readElement() ?: break
                when (field.id) {
                    ID_TRACK_NUMBER -> number = ebml.readUInt(field.dataSize.toInt())
                    ID_CODEC_ID -> codec = ebml.readString(field.dataSize.toInt())
                    ID_TRACK_LANGUAGE -> language = ebml.readString(field.dataSize.toInt())
                    ID_TRACK_NAME -> title = ebml.readString(field.dataSize.toInt())
                    ID_TRACK_FLAG_FORCED -> forced = ebml.readUInt(field.dataSize.toInt()) != 0L
                    else -> ebml.skip(field)
                }
            }
            if (number > 0L && codec.startsWith("S_")) {
                tracks[number] = TrackEntry(number, codec, language, title, forced)
            }
            ebml.skip(entry)
        }
        ebml.skip(tracksElement)
    }

    fun subtitleTracks(): List<EmbeddedSubtitleTrack> {
        parseHeaders()
        return tracks.values.map { track ->
            EmbeddedSubtitleTrack(
                trackId = track.trackNumber.toString(),
                codec = codecOf(track.codecId),
                language = track.language?.takeIf { it.isNotBlank() && it != "und" },
                forced = track.forced,
                title = track.title?.takeIf { it.isNotBlank() }
            )
        }
    }

    private fun codecOf(codecId: String): SubtitleCodec = when {
        codecId.contains("PGS", ignoreCase = true) -> SubtitleCodec.PGS
        codecId.contains("VOBSUB", ignoreCase = true) -> SubtitleCodec.VOBSUB
        codecId.contains("ASS", ignoreCase = true) || codecId.contains("SSA", ignoreCase = true) ->
            SubtitleCodec.ASS
        codecId.contains("VTT", ignoreCase = true) -> SubtitleCodec.VTT
        else -> SubtitleCodec.SRT
    }

    /** Every subtitle packet of [trackId], decoded into cues. */
    fun readCues(trackId: String): List<SubtitleCue> {
        parseHeaders()
        val number = trackId.toLongOrNull() ?: return emptyList()
        val track = tracks[number] ?: return emptyList()
        val codec = codecOf(track.codecId)

        val blocks = readBlocks(number)
        if (codec == SubtitleCodec.PGS) {
            val decoder = PgsSubtitleDecoder()
            for (block in blocks) {
                if (block.payload.isEmpty()) {
                    // An empty Matroska subtitle block clears the screen.
                    decoder.feed(ByteArray(0), block.startMs, 1L)
                } else {
                    decoder.feed(block.payload, block.startMs, block.durationMs)
                }
            }
            return decoder.finish()
        }
        if (codec == SubtitleCodec.VOBSUB) return emptyList()

        val cues = ArrayList<SubtitleCue>(blocks.size)
        for (block in blocks) {
            val text = block.payload.toString(Charsets.UTF_8).trim()
            if (text.isEmpty()) continue
            val lines = if (codec == SubtitleCodec.ASS) parseAssBlock(text) else parsePlainBlock(text)
            if (lines.isEmpty()) continue
            cues += SubtitleCue(
                startMs = block.startMs,
                endMs = block.startMs + block.durationMs.coerceAtLeast(1L),
                lines = lines
            )
        }
        return cues.sortedBy { it.startMs }
    }

    /**
     * Matroska wraps ASS dialogues as
     * `ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text`, so the first eight fields
     * are dropped and the remainder is fed through the ordinary ASS tag parser.
     */
    private fun parseAssBlock(text: String): List<SubtitleLine> {
        val body = if (text.count { it == ',' } >= 8) text.split(',', limit = 9).last() else text
        return OverrideTagParser.parse(body.replace("\\N", "\n"), defaultStyle()).lines
    }

    private fun parsePlainBlock(text: String): List<SubtitleLine> {
        val style = defaultStyle()
        return text.split('\n').map { line -> SubtitleLine(listOf(SubtitleRun(line, style))) }
    }

    private fun defaultStyle() = SubtitleTextStyle(
        fontSize = 54f,
        outlineWidth = 2f,
        shadowDepth = 1f
    )

    /** Walks clusters in file order, decoding only the blocks of [trackNumber]. */
    private fun readBlocks(trackNumber: Long): List<Block> {
        val ebml = EbmlReader(reader)
        val result = ArrayList<Block>()
        ebml.position = segmentStart

        var clustersSeen = 0
        while (ebml.position < segmentEnd && clustersSeen < MAX_CLUSTERS) {
            val element = ebml.readElement() ?: break
            if (element.id != ID_CLUSTER) {
                if (element.dataSize < 0L) break
                ebml.skip(element)
                continue
            }
            clustersSeen++
            if (!parseCluster(ebml, element, trackNumber, result)) break
        }
        return result
    }

    /** Returns false when an unknown-size boundary made the remaining structure unreadable. */
    private fun parseCluster(
        ebml: EbmlReader,
        cluster: EbmlReader.Element,
        trackNumber: Long,
        out: MutableList<Block>
    ): Boolean {
        val clusterEnd = if (cluster.dataSize < 0L) segmentEnd else cluster.end
        var clusterTimestamp = 0L
        ebml.enter(cluster)

        while (ebml.position < clusterEnd) {
            val beforeHeader = ebml.position
            val element = ebml.readElement() ?: return false
            when (element.id) {
                ID_CLUSTER_TIMESTAMP ->
                    clusterTimestamp = ebml.readUInt(element.dataSize.toInt())
                ID_SIMPLE_BLOCK ->
                    readBlock(ebml, element, clusterTimestamp, trackNumber, out)
                ID_BLOCK_GROUP -> {
                    if (!readBlockGroup(ebml, element, clusterTimestamp, trackNumber, out)) {
                        return false
                    }
                }
                ID_CLUSTER, ID_SEGMENT -> {
                    // A new cluster begins here; rewind so the outer loop reads it fresh.
                    ebml.position = beforeHeader
                    return true
                }
                else -> {
                    if (element.dataSize < 0L) return false
                    ebml.skip(element)
                }
            }
        }
        return true
    }

    private fun readBlockGroup(
        ebml: EbmlReader,
        group: EbmlReader.Element,
        clusterTimestamp: Long,
        trackNumber: Long,
        out: MutableList<Block>
    ): Boolean {
        var duration = 0L
        val startIndex = out.size
        ebml.enter(group)
        while (!ebml.atEnd(group)) {
            val child = ebml.readElement() ?: return false
            when (child.id) {
                ID_BLOCK -> readBlock(ebml, child, clusterTimestamp, trackNumber, out)
                ID_BLOCK_DURATION -> duration = ebml.readUInt(child.dataSize.toInt())
                else -> {
                    if (child.dataSize < 0L) return false
                    ebml.skip(child)
                }
            }
        }
        // BlockDuration follows the block it applies to, so patch the block just appended.
        if (duration > 0L && out.size > startIndex) {
            val last = out[out.size - 1]
            out[out.size - 1] = Block(last.startMs, duration, last.payload)
        }
        ebml.skip(group)
        return true
    }

    /**
     * Parses a (Simple)Block payload: track VINT, a signed 16-bit timecode relative to the cluster,
     * one flags byte, then the frame data.
     *
     * Only the header is read first and the payload is only fetched for [trackNumber]. Video
     * frames are megabytes each, so pulling whole payloads to discard them would make subtitle
     * extraction unusable over a network.
     */
    private fun readBlock(
        ebml: EbmlReader,
        element: EbmlReader.Element,
        clusterTimestamp: Long,
        trackNumber: Long,
        out: MutableList<Block>
    ) {
        if (element.dataSize < 4L) {
            if (element.dataSize >= 0L) ebml.skip(element)
            return
        }
        val headerLimit = minOf(element.dataSize, 12L).toInt()
        val header = ebml.readBytes(headerLimit)
        if (header.size < 4) return

        val first = header[0].toInt() and 0xFF
        val trackLength = Integer.numberOfLeadingZeros(first) - 23
        if (trackLength !in 1..8 || header.size < trackLength + 3) return

        var track = first.toLong() and (0xFF ushr trackLength).toLong()
        for (i in 1 until trackLength) {
            track = (track shl 8) or (header[i].toLong() and 0xFF)
        }
        // Not our track: the caller skips the rest of the element.
        if (track != trackNumber) return

        var offset = trackLength
        val timecode = (((header[offset].toInt() and 0xFF) shl 8) or
            (header[offset + 1].toInt() and 0xFF)).toShort().toLong()
        offset += 2
        val flags = header[offset].toInt() and 0xFF
        offset += 1

        // Lacing: 0 means a single frame. Laced subtitle frames are rare, and the first frame is
        // the one worth keeping, so only its size prefix needs skipping.
        val lacing = (flags shr 1) and 0x03
        if (lacing != 0) {
            if (header.size <= offset) {
                ebml.position = element.end
                return
            }
            val frameCount = header[offset].toInt() and 0xFF
            offset += 1
            if (frameCount <= 0) {
                ebml.position = element.end
                return
            }
            var cursor = offset
            for (ignored in 0 until frameCount - 1) {
                val length = vintLengthAt(header, cursor)
                if (length == null) {
                    ebml.position = element.end
                    return
                }
                cursor += length
            }
            offset = cursor
        }

        val payloadStart = element.dataStart + offset
        val payloadLength = (element.end - payloadStart).toInt()
        ebml.position = payloadStart
        if (payloadLength <= 0) return
        val payload = ebml.readBytes(payloadLength)

        val startMs = (clusterTimestamp + timecode) * timestampScaleNs / 1_000_000L
        out += Block(startMs, 0L, payload)
        ebml.position = element.end
    }

    /** Returns the byte length of a VINT at [offset], or null when it does not fit. */
    private fun vintLengthAt(data: ByteArray, offset: Int): Int? {
        if (offset >= data.size) return null
        val first = data[offset].toInt() and 0xFF
        val length = Integer.numberOfLeadingZeros(first) - 23
        return if (length in 1..8 && offset + length <= data.size) length else null
    }

    private companion object {
        const val MAX_METADATA_ELEMENTS = 512
        const val MAX_CLUSTERS = 400_000

        const val ID_SEGMENT = 0x18538067L
        const val ID_INFO = 0x1549A966L
        const val ID_TIMESTAMP_SCALE = 0x2AD7B1L
        const val ID_TRACKS = 0x1654AE6BL
        const val ID_TRACK_ENTRY = 0xAEL
        const val ID_TRACK_NUMBER = 0xD7L
        const val ID_CODEC_ID = 0x86L
        const val ID_TRACK_LANGUAGE = 0x22B59CL
        const val ID_TRACK_NAME = 0x536EL
        const val ID_TRACK_FLAG_FORCED = 0x55AAL
        const val ID_CLUSTER = 0x1F43B675L
        const val ID_CLUSTER_TIMESTAMP = 0xE7L
        const val ID_SIMPLE_BLOCK = 0xA3L
        const val ID_BLOCK_GROUP = 0xA0L
        const val ID_BLOCK = 0xA1L
        const val ID_BLOCK_DURATION = 0x9BL
    }
}