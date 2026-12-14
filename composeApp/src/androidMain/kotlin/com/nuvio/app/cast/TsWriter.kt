package com.nuvio.app.cast

import java.io.ByteArrayOutputStream

/**
 * Writes picture (H.264 / HEVC, Annex-B) and sound (ADTS AAC, AC-3 or E-AC-3 sync frames) as MPEG-TS, one HLS
 * segment at a time. Used to turn a film or episode (MKV, MP4) into an HLS stream a Cast device can play; the sound
 * is then made stereo AAC by [StereoAudio] like a live channel's.
 *
 * Plain Kotlin on purpose, so it can be tested without a device.
 */
internal class TsWriter(private val videoStreamType: Int, private val audioStreamType: Int) {
    companion object {
        const val H264 = 0x1B
        const val HEVC = 0x24
        const val AAC = 0x0F
        const val AC3 = 0x81
        const val EAC3 = 0x87
        private const val PACKET = 188
        private const val PMT_PID = 0x1000
        const val VIDEO_PID = 0x100
        const val AUDIO_PID = 0x101
        private val AUD_H264 = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())
        private val AUD_HEVC = byteArrayOf(0, 0, 0, 1, 0x46, 0x01, 0x50)

        /**
         * Decode times for pictures given in decode order with their presentation times ([pts]). MKV and MP4 readers
         * give only the latter; with B-frames the decode time has to run ahead of it. Returns the decode times and the
         * delay used, which is at least [minDelay] and grows when the pictures need it (pass it back in next time).
         */
        fun decodeTimes(pts: List<Long>, minDelay: Long): Pair<List<Long>, Long> {
            val sorted = pts.sorted()
            var delay = minDelay
            for (i in pts.indices) delay = maxOf(delay, sorted[i] - pts[i])
            return sorted.map { it - delay } to delay
        }

        /** [data] in Annex-B: kept when it already is, otherwise 4-byte NAL lengths turned into start codes. */
        fun annexB(data: ByteArray): ByteArray {
            if (data.size >= 4 && data[0].toInt() == 0 && data[1].toInt() == 0 &&
                (data[2].toInt() == 1 || (data[2].toInt() == 0 && data[3].toInt() == 1))
            ) return data
            val out = ByteArrayOutputStream(data.size + 16)
            var p = 0
            while (p + 4 <= data.size) {
                val length = ((data[p].toInt() and 0xFF) shl 24) or ((data[p + 1].toInt() and 0xFF) shl 16) or
                    ((data[p + 2].toInt() and 0xFF) shl 8) or (data[p + 3].toInt() and 0xFF)
                if (length <= 0 || p + 4 + length > data.size) return data
                out.write(byteArrayOf(0, 0, 0, 1))
                out.write(data, p + 4, length)
                p += 4 + length
            }
            return out.toByteArray()
        }

        /**
         * The picture's codec as HLS names it, read from its SPS ([config] in Annex-B): avc1.PPCCLL for H.264,
         * hvc1.P.C.TL.B for HEVC. Null when it can't be read; the playlist then leaves CODECS out.
         */
        fun hlsCodec(videoType: Int, config: ByteArray?): String? = runCatching {
            config ?: return null
            val nals = splitAnnexB(config)
            if (videoType == H264) {
                val sps = nals.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1F) == 7 } ?: return null
                return String.format(java.util.Locale.ROOT, "avc1.%02X%02X%02X", sps[1].toInt() and 0xFF, sps[2].toInt() and 0xFF, sps[3].toInt() and 0xFF)
            }
            val sps = nals.firstOrNull { it.size > 2 && ((it[0].toInt() shr 1) and 0x3F) == 33 } ?: return null
            val rbsp = ArrayList<Byte>()
            var zeros = 0
            for (i in 2 until sps.size) {
                val b = sps[i].toInt() and 0xFF
                if (zeros >= 2 && b == 3) { zeros = 0; continue }
                zeros = if (b == 0) zeros + 1 else 0
                rbsp += sps[i]
            }
            if (rbsp.size < 13) return null
            val b = rbsp.map { it.toInt() and 0xFF }
            // b[0]: VPS id, sub-layers, nesting. Then profile_tier_level: space/tier/profile, 32 compatibility
            // flags, 48 constraint bits, level.
            val space = b[1] shr 6
            val tier = (b[1] shr 5) and 1
            val profile = b[1] and 0x1F
            val flags = (b[2].toLong() shl 24) or (b[3].toLong() shl 16) or (b[4].toLong() shl 8) or b[5].toLong()
            var reversed = 0L
            for (bit in 0 until 32) if ((flags shr bit) and 1L == 1L) reversed = reversed or (1L shl (31 - bit))
            val constraints = b.subList(6, 12).toMutableList()
            while (constraints.isNotEmpty() && constraints.last() == 0) constraints.removeAt(constraints.size - 1)
            val level = b[12]
            buildString {
                append("hvc1.")
                if (space > 0) append('A' + space - 1)
                append(profile).append('.').append(java.lang.Long.toHexString(reversed).uppercase())
                append('.').append(if (tier == 1) 'H' else 'L').append(level)
                constraints.forEach { append('.').append(String.format(java.util.Locale.ROOT, "%X", it)) }
            }
        }.getOrNull()

        /** The NAL units of Annex-B [data], without their start codes. */
        fun splitAnnexB(data: ByteArray): List<ByteArray> {
            val starts = ArrayList<Pair<Int, Int>>() // where a start code is, and where its NAL unit begins
            var i = 0
            while (i + 2 < data.size) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                    val at = if (i > 0 && data[i - 1].toInt() == 0) i - 1 else i
                    starts += at to i + 3
                    i += 3
                } else i++
            }
            return starts.mapIndexed { n, (_, begin) ->
                val end = starts.getOrNull(n + 1)?.first ?: data.size
                data.copyOfRange(begin, maxOf(begin, end))
            }
        }

        /** An ADTS header (7 bytes) for [rawSize] bytes of AAC described by an AudioSpecificConfig ([config]). */
        fun adtsFor(config: ByteArray, rawSize: Int): ByteArray {
            var objectType = (config[0].toInt() and 0xF8) ushr 3
            val rateIndex = ((config[0].toInt() and 0x07) shl 1) or ((config[1].toInt() and 0x80) ushr 7)
            val channels = (config[1].toInt() and 0x78) ushr 3
            // HE-AAC: ADTS carries it as plain AAC at the core rate (given first in its config); the decoder finds the SBR.
            if (objectType == 5 || objectType == 29) objectType = 2
            val profile = (objectType - 1).coerceIn(0, 3)
            val length = rawSize + 7
            return byteArrayOf(
                0xFF.toByte(), 0xF1.toByte(),
                ((profile shl 6) or (rateIndex shl 2) or (channels ushr 2)).toByte(),
                (((channels and 3) shl 6) or (length ushr 11)).toByte(),
                ((length ushr 3) and 0xFF).toByte(),
                (((length and 7) shl 5) or 0x1F).toByte(),
                0xFC.toByte(),
            )
        }
    }

    private val continuity = HashMap<Int, Int>()

    /** PAT and PMT: every segment starts with them, so each can be played on its own. */
    fun writeTables(out: ByteArrayOutputStream) {
        val pat = byteArrayOf(
            0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, (0xE0 or (PMT_PID ushr 8)).toByte(), PMT_PID.toByte(),
        )
        writeSection(out, 0, pat)
        val streams = ByteArrayOutputStream()
        streams.write(byteArrayOf(videoStreamType.toByte(), (0xE0 or (VIDEO_PID ushr 8)).toByte(), VIDEO_PID.toByte(), 0xF0.toByte(), 0x00))
        streams.write(byteArrayOf(audioStreamType.toByte(), (0xE0 or (AUDIO_PID ushr 8)).toByte(), AUDIO_PID.toByte(), 0xF0.toByte(), 0x00))
        val body = streams.toByteArray()
        val length = 9 + body.size + 4
        val pmt = byteArrayOf(
            0x02, (0xB0 or (length ushr 8)).toByte(), length.toByte(), 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            (0xE0 or (VIDEO_PID ushr 8)).toByte(), VIDEO_PID.toByte(), 0xF0.toByte(), 0x00,
        ) + body
        writeSection(out, PMT_PID, pmt)
    }

    private fun writeSection(out: ByteArrayOutputStream, pid: Int, section: ByteArray) {
        val crc = crc32Mpeg(section)
        val packet = ByteArray(PACKET) { 0xFF.toByte() }
        packet[0] = 0x47
        packet[1] = (0x40 or (pid ushr 8)).toByte()
        packet[2] = pid.toByte()
        packet[3] = (0x10 or nextCounter(pid)).toByte()
        packet[4] = 0
        System.arraycopy(section, 0, packet, 5, section.size)
        var q = 5 + section.size
        for (shift in intArrayOf(24, 16, 8, 0)) packet[q++] = (crc ushr shift).toByte()
        out.write(packet)
    }

    /** One picture: [data] in Annex-B; a keyframe gets [config] (SPS/PPS, and VPS for HEVC) in front of it. */
    fun writeVideo(out: ByteArrayOutputStream, pts: Long, dts: Long, keyframe: Boolean, data: ByteArray, config: ByteArray?) {
        val aud = if (videoStreamType == HEVC) AUD_HEVC else AUD_H264
        val payload = ByteArrayOutputStream(data.size + 256)
        payload.write(aud)
        if (keyframe && config != null) payload.write(config)
        payload.write(data)
        val body = payload.toByteArray()
        val header = ByteArray(19)
        header[2] = 1
        header[3] = 0xE0.toByte()
        // PES_packet_length 0: unbounded, as video PES packets may be.
        header[6] = 0x80.toByte()
        header[7] = 0xC0.toByte()
        header[8] = 10
        writeTimestamp(header, 9, 0x30, pts)
        writeTimestamp(header, 14, 0x10, dts)
        writePes(out, VIDEO_PID, header + body, pcr = maxOf(0L, dts - 9_000L), randomAccess = keyframe)
    }

    /** One or more sound frames that start at [pts]. */
    fun writeAudio(out: ByteArrayOutputStream, pts: Long, data: ByteArray) {
        val header = ByteArray(14)
        header[2] = 1
        header[3] = (if (audioStreamType == AAC) 0xC0 else 0xBD).toByte()
        val pesLength = 8 + data.size
        if (pesLength <= 0xFFFF) {
            header[4] = (pesLength ushr 8).toByte()
            header[5] = pesLength.toByte()
        }
        header[6] = 0x80.toByte()
        header[7] = 0x80.toByte()
        header[8] = 5
        writeTimestamp(header, 9, 0x20, pts)
        writePes(out, AUDIO_PID, header + data, pcr = null, randomAccess = false)
    }

    private fun writeTimestamp(b: ByteArray, at: Int, marker: Int, value: Long) {
        val t = value and 0x1FFFFFFFFL
        b[at] = (marker or ((t ushr 29).toInt() and 0x0E) or 0x01).toByte()
        b[at + 1] = (t ushr 22).toByte()
        b[at + 2] = (((t ushr 14).toInt() and 0xFE) or 0x01).toByte()
        b[at + 3] = (t ushr 7).toByte()
        b[at + 4] = (((t shl 1).toInt() and 0xFE) or 0x01).toByte()
    }

    private fun nextCounter(pid: Int): Int {
        val value = continuity[pid] ?: 0
        continuity[pid] = (value + 1) and 0x0F
        return value
    }

    private fun writePes(out: ByteArrayOutputStream, pid: Int, pes: ByteArray, pcr: Long?, randomAccess: Boolean) {
        var offset = 0
        var first = true
        while (offset < pes.size) {
            val packet = ByteArray(PACKET)
            packet[0] = 0x47
            packet[1] = ((if (first) 0x40 else 0) or ((pid ushr 8) and 0x1F)).toByte()
            packet[2] = pid.toByte()
            // The first packet may carry the clock (PCR) and the random-access mark.
            val fields = if (first && (pcr != null || randomAccess)) {
                val f = ByteArray(if (pcr != null) 7 else 1)
                f[0] = ((if (randomAccess) 0x40 else 0) or (if (pcr != null) 0x10 else 0)).toByte()
                if (pcr != null) {
                    val base = pcr and 0x1FFFFFFFFL
                    f[1] = (base ushr 25).toByte()
                    f[2] = (base ushr 17).toByte()
                    f[3] = (base ushr 9).toByte()
                    f[4] = (base ushr 1).toByte()
                    f[5] = (((base and 1L) shl 7).toInt() or 0x7E).toByte()
                    f[6] = 0
                }
                f
            } else null
            val room = 184 - (if (fields != null) 1 + fields.size else 0)
            val remaining = pes.size - offset
            val counter = nextCounter(pid)
            if (fields == null && remaining >= 184) {
                packet[3] = (0x10 or counter).toByte()
                System.arraycopy(pes, offset, packet, 4, 184)
                offset += 184
            } else {
                val take = minOf(room, remaining)
                // Adaptation field: the flags (and PCR), then stuffing so the packet is full.
                val adaptationLength = 183 - take
                packet[3] = (0x30 or counter).toByte()
                packet[4] = adaptationLength.toByte()
                var p = 5
                if (adaptationLength > 0) {
                    if (fields != null) {
                        System.arraycopy(fields, 0, packet, p, fields.size)
                        p += fields.size
                    } else {
                        packet[p++] = 0
                    }
                    while (p < 5 + adaptationLength) packet[p++] = 0xFF.toByte()
                }
                System.arraycopy(pes, offset, packet, 5 + adaptationLength, take)
                offset += take
            }
            out.write(packet)
            first = false
        }
    }

    private fun crc32Mpeg(data: ByteArray): Int {
        var crc = -1
        for (byte in data) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return crc
    }
}
