package com.nuvio.app.cast

/**
 * Reads an MKV file's keyframe list (its Cues) for the picture track only. Media3 hands out the cue times of every
 * track together, subtitle cues included, and a segment that starts on a subtitle cue has no keyframe of its own.
 *
 * Reads only small pieces of the file through [read] (offset, length; it may return fewer bytes): the start, to find
 * where the Cues and Tracks lie, and then those elements themselves. Plain Kotlin on purpose, so it can be tested
 * without a device.
 */
internal object MkvCues {
    private const val SEGMENT = 0x18538067L
    private const val SEEK_HEAD = 0x114D9B74L
    private const val SEEK = 0x4DBBL
    private const val SEEK_ID = 0x53ABL
    private const val SEEK_POSITION = 0x53ACL
    private const val INFO = 0x1549A966L
    private const val TIMECODE_SCALE = 0x2AD7B1L
    private const val TRACKS = 0x1654AE6BL
    private const val TRACK_ENTRY = 0xAEL
    private const val TRACK_NUMBER = 0xD7L
    private const val TRACK_TYPE = 0x83L
    private const val CUES = 0x1C53BB6BL
    private const val CUE_POINT = 0xBBL
    private const val CUE_TIME = 0xB3L
    private const val CUE_TRACK_POSITIONS = 0xB7L
    private const val CUE_TRACK = 0xF7L
    private const val CLUSTER = 0x1F43B675L

    private const val HEAD_BYTES = 256 * 1024
    private const val MAX_ELEMENT = 16 * 1024 * 1024

    /** The picture track's keyframe times in µs, sorted, or null when the file doesn't list them. */
    fun videoKeyframesUs(read: (offset: Long, length: Int) -> ByteArray): LongArray? {
        val head = read(0, HEAD_BYTES)
        var p = 0
        // EBML header, then the Segment.
        val ebml = element(head, p) ?: return null
        p = ebml.dataStart + ebml.size.toInt()
        val segment = element(head, p)?.takeIf { it.id == SEGMENT } ?: return null
        val segmentStart = segment.dataStart.toLong()
        var cuesAt = -1L
        var tracksAt = -1L
        var scale = 1_000_000L
        var tracks: ByteArray? = null
        // The Segment's first elements: SeekHead, Info, Tracks... up to the first Cluster or the end of what was read.
        p = segment.dataStart
        while (true) {
            val e = element(head, p) ?: break
            if (e.id == CLUSTER) break
            val end = e.dataStart.toLong() + e.size
            if (end > head.size) {
                // Too big to be here whole: Tracks can still be fetched on its own below.
                if (e.id == TRACKS) tracksAt = p.toLong()
                break
            }
            val data = head.copyOfRange(e.dataStart, end.toInt())
            when (e.id) {
                SEEK_HEAD -> children(data).filter { it.first == SEEK }.forEach { (_, seek) ->
                    val fields = children(seek)
                    val id = fields.firstOrNull { it.first == SEEK_ID }?.second?.let { uint(it) }
                    val at = fields.firstOrNull { it.first == SEEK_POSITION }?.second?.let { uint(it) } ?: return@forEach
                    when (id) {
                        CUES -> cuesAt = segmentStart + at
                        TRACKS -> if (tracksAt < 0) tracksAt = segmentStart + at
                    }
                }
                INFO -> children(data).firstOrNull { it.first == TIMECODE_SCALE }?.let { scale = uint(it.second) }
                TRACKS -> tracks = data
                CUES -> cuesAt = p.toLong()
            }
            p = end.toInt()
        }
        if (cuesAt < 0) return null
        val trackData = tracks ?: tracksAt.takeIf { it >= 0 }?.let { whole(read, it, TRACKS) } ?: return null
        val video = children(trackData).filter { it.first == TRACK_ENTRY }.map { children(it.second) }
            .firstOrNull { entry -> entry.firstOrNull { it.first == TRACK_TYPE }?.second?.let { uint(it) } == 1L }
            ?.firstOrNull { it.first == TRACK_NUMBER }?.second?.let { uint(it) } ?: return null
        val cues = whole(read, cuesAt, CUES) ?: return null
        val times = ArrayList<Long>()
        children(cues).forEach { (id, point) ->
            if (id != CUE_POINT) return@forEach
            val fields = children(point)
            val time = fields.firstOrNull { it.first == CUE_TIME }?.second?.let { uint(it) } ?: return@forEach
            val forVideo = fields.any { (fid, positions) ->
                fid == CUE_TRACK_POSITIONS && children(positions).any { it.first == CUE_TRACK && uint(it.second) == video }
            }
            if (forVideo) times += time * scale / 1000
        }
        return times.sorted().distinct().toLongArray().takeIf { it.size > 1 }
    }

    /** The data of the element of type [id] at [offset], read whole, or null. */
    private fun whole(read: (Long, Int) -> ByteArray, offset: Long, id: Long): ByteArray? {
        val header = read(offset, 16)
        val e = element(header, 0)?.takeIf { it.id == id } ?: return null
        if (e.size <= 0 || e.size > MAX_ELEMENT) return null
        val length = e.dataStart + e.size.toInt()
        val bytes = readFully(read, offset, length) ?: return null
        return bytes.copyOfRange(e.dataStart, length)
    }

    private fun readFully(read: (Long, Int) -> ByteArray, offset: Long, length: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream(length)
        while (out.size() < length) {
            val part = read(offset + out.size(), length - out.size())
            if (part.isEmpty()) return null
            out.write(part, 0, minOf(part.size, length - out.size()))
        }
        return out.toByteArray()
    }

    private class Element(val id: Long, val dataStart: Int, val size: Long)

    /** The element starting at [p] in [b] (its id, where its data starts, its size), or null when it doesn't fit. */
    private fun element(b: ByteArray, p: Int): Element? {
        if (p >= b.size) return null
        val idLength = vintLength(b[p]) ?: return null
        if (idLength > 4 || p + idLength > b.size) return null
        var id = 0L
        for (i in 0 until idLength) id = (id shl 8) or (b[p + i].toLong() and 0xFF)
        val q = p + idLength
        if (q >= b.size) return null
        val sizeLength = vintLength(b[q]) ?: return null
        if (q + sizeLength > b.size) return null
        var size = (b[q].toLong() and 0xFF) and (0xFF shr sizeLength).toLong()
        var unknown = size == (0xFF shr sizeLength).toLong()
        for (i in 1 until sizeLength) {
            val v = b[q + i].toLong() and 0xFF
            if (v != 0xFFL) unknown = false
            size = (size shl 8) or v
        }
        // A Segment of unknown size (live-written files) just runs to the end.
        if (unknown) size = Long.MAX_VALUE / 4
        return Element(id, q + sizeLength, size)
    }

    private fun vintLength(first: Byte): Int? {
        val v = first.toInt() and 0xFF
        if (v == 0) return null
        return Integer.numberOfLeadingZeros(v) - 23
    }

    /** The child elements of [data], as (id, data). */
    private fun children(data: ByteArray): List<Pair<Long, ByteArray>> {
        val out = ArrayList<Pair<Long, ByteArray>>()
        var p = 0
        while (p < data.size) {
            val e = element(data, p) ?: break
            val end = e.dataStart.toLong() + e.size
            if (end > data.size) break
            out += e.id to data.copyOfRange(e.dataStart, end.toInt())
            p = end.toInt()
        }
        return out
    }

    private fun uint(b: ByteArray): Long = b.fold(0L) { acc, x -> (acc shl 8) or (x.toLong() and 0xFF) }
}
