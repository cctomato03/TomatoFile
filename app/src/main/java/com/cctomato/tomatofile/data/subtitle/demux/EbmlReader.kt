package com.cctomato.tomatofile.data.subtitle.demux

import com.cctomato.tomatofile.data.player.RandomAccessReader

/**
 * Tiny EBML cursor over a [RandomAccessReader].
 *
 * Only what the Matroska subtitle reader needs is implemented: read an element header, read its
 * payload as integer / string / bytes, and advance. Elements that are not interesting are skipped
 * by moving [position] to the element end, which costs no I/O past the header.
 */
class EbmlReader(private val reader: RandomAccessReader) {

    class Element(val id: Long, val dataStart: Long, val dataSize: Long) {
        val end: Long get() = if (dataSize < 0L) Long.MAX_VALUE else dataStart + dataSize
        val isUnknownSize: Boolean get() = dataSize < 0L
    }

    var position: Long = 0L

    /** Reads the element header at [position] and leaves [position] at its payload start. */
    fun readElement(): Element? {
        val head = reader.read(position, 12)
        if (head.size < 2) return null

        val idLength = vintLength(head[0].toInt() and 0xFF)
        if (idLength !in 1..4 || head.size < idLength + 1) return null

        var id = 0L
        for (i in 0 until idLength) id = (id shl 8) or (head[i].toLong() and 0xFF)

        val sizeFirst = head[idLength].toInt() and 0xFF
        val sizeLength = vintLength(sizeFirst)
        if (sizeLength !in 1..8 || head.size < idLength + sizeLength) return null

        val mask = 0xFF ushr sizeLength
        var size = (sizeFirst and mask).toLong()
        for (i in 1 until sizeLength) {
            size = (size shl 8) or (head[idLength + i].toLong() and 0xFF)
        }
        val allOnes = (1L shl (7 * sizeLength)) - 1L
        val effectiveSize = if (size == allOnes) -1L else size

        val dataStart = position + idLength + sizeLength
        position = dataStart
        return Element(id, dataStart, effectiveSize)
    }

    fun readUInt(count: Int): Long {
        if (count <= 0) return 0L
        val bytes = reader.read(position, count)
        position += bytes.size
        var value = 0L
        for (b in bytes) value = (value shl 8) or (b.toLong() and 0xFF)
        return value
    }

    fun readSigned(count: Int): Long {
        val value = readUInt(count)
        val shift = 64 - count * 8
        return if (shift == 0) value else (value shl shift) shr shift
    }

    fun readFloat(count: Int): Double = when (count) {
        4 -> java.lang.Float.intBitsToFloat(readUInt(4).toInt()).toDouble()
        8 -> java.lang.Double.longBitsToDouble(readUInt(8))
        else -> {
            readUInt(count)
            0.0
        }
    }

    fun readString(count: Int): String {
        if (count <= 0) return ""
        return readBytes(count).toString(Charsets.UTF_8).trimEnd('\u0000')
    }

    fun readBytes(count: Int): ByteArray {
        if (count <= 0) return ByteArray(0)
        val bytes = reader.read(position, count)
        position += bytes.size
        return bytes
    }

    fun enter(element: Element) {
        position = element.dataStart
    }

    fun skip(element: Element) {
        position = element.end
    }

    fun atEnd(element: Element): Boolean = position >= element.end

    private fun vintLength(first: Int): Int {
        if (first == 0) return 0
        return Integer.numberOfLeadingZeros(first) - 23
    }
}