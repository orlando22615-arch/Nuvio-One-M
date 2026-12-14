package com.nuvio.app.cast

import java.io.ByteArrayOutputStream

/**
 * Reads and rewrites the sound of an MPEG-TS segment (the kind HLS live channels are made of), leaving the picture
 * and everything else exactly as it was. Used to hand a Cast device stereo AAC when the channel sends 5.1 AAC or
 * Dolby (AC-3 / E-AC-3), which many Cast receivers (the Shield's among them) can't play: they stop at once and only
 * show the Cast logo.
 *
 * Plain Kotlin on purpose, so it can be tested without a device.
 */
internal object TsAudio {
    private const val PACKET = 188
    private const val STREAM_TYPE_AAC_ADTS = 0x0F
    private const val STREAM_TYPE_AC3 = 0x81
    private const val STREAM_TYPE_EAC3 = 0x87
    private const val STREAM_TYPE_PRIVATE = 0x06

    enum class Codec { AAC, AC3, EAC3 }

    /** One audio frame (an ADTS frame with its header, or a Dolby sync frame) and its time on the 90 kHz clock. */
    class Frame(val pts: Long, val bytes: ByteArray)

    /** Where the sound is: the PMT's PID, the sound's PID and its format. */
    class Track(val pmtPid: Int, val audioPid: Int, val codec: Codec)

    class Segment(
        val track: Track,
        /** The audio PES packets: where each one started (packet index) and its time. */
        val pesStarts: List<Pair<Int, Long>>,
        val frames: List<Frame>,
    ) {
        val audioPid: Int get() = track.audioPid
        val codec: Codec get() = track.codec
        /** Channels of the sound: for Dolby the most it may have, as it's turned into AAC either way. */
        val channels: Int get() = if (codec == Codec.AAC) frames.firstOrNull()?.let { channelsOf(it.bytes) } ?: 0 else 6
        val sampleRateIndex: Int get() = frames.firstOrNull()?.let { (it.bytes[2].toInt() shr 2) and 0x0F } ?: 0
        val sampleRate: Int get() = frames.firstOrNull()?.let {
            if (codec == Codec.AAC) SAMPLE_RATES.getOrElse((it.bytes[2].toInt() shr 2) and 0x0F) { 48000 } else dolbyRate(it.bytes)
        } ?: 48000
        /** Whether a Cast device needs stereo AAC instead. */
        val needsStereo: Boolean get() = codec != Codec.AAC || channels > 2
    }

    // AC-3 bit rates (kbit/s) by frmsizecod / 2.
    private val AC3_BITRATES = intArrayOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 576, 640)

    private fun dolbyRate(frame: ByteArray): Int {
        val fscod = (frame[4].toInt() and 0xC0) ushr 6
        val bsid = (frame[5].toInt() and 0xF8) ushr 3
        if (fscod == 3) return if (bsid > 10) intArrayOf(24000, 22050, 16000).getOrElse((frame[4].toInt() and 0x30) ushr 4) { 48000 } else 48000
        return intArrayOf(48000, 44100, 32000)[fscod]
    }

    /** Size in bytes and samples of the Dolby sync frame at [pos], or null when it isn't one. */
    private fun dolbyFrame(b: ByteArray, pos: Int): Pair<Int, Int>? {
        if (pos + 6 > b.size || b[pos] != 0x0B.toByte() || b[pos + 1] != 0x77.toByte()) return null
        val bsid = (b[pos + 5].toInt() and 0xF8) ushr 3
        val fscod = (b[pos + 4].toInt() and 0xC0) ushr 6
        return if (bsid <= 10) {
            if (fscod == 3) return null
            val code = b[pos + 4].toInt() and 0x3F
            if (code / 2 >= AC3_BITRATES.size) return null
            val rate = intArrayOf(48000, 44100, 32000)[fscod]
            val words = (AC3_BITRATES[code / 2] * 1000L * 1536L / (rate * 16L)).toInt() + if (fscod == 1) code and 1 else 0
            words * 2 to 1536
        } else if (bsid <= 16) {
            val words = (((b[pos + 2].toInt() and 0x07) shl 8) or (b[pos + 3].toInt() and 0xFF)) + 1
            val blocks = if (fscod == 3) 6 else intArrayOf(1, 2, 3, 6)[(b[pos + 4].toInt() and 0x30) ushr 4]
            words * 2 to blocks * 256
        } else {
            null
        }
    }

    /** E-AC-3 dependent substreams belong with the frame before them. */
    private fun isDependent(b: ByteArray, pos: Int): Boolean =
        ((b[pos + 5].toInt() and 0xF8) ushr 3) > 10 && ((b[pos + 2].toInt() and 0xC0) ushr 6) == 1

    fun channelsOf(adts: ByteArray): Int = ((adts[2].toInt() and 0x01) shl 2) or ((adts[3].toInt() and 0xC0) ushr 6)

    fun headerSize(adts: ByteArray): Int = if ((adts[1].toInt() and 0x01) == 1) 7 else 9

    val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    private fun pid(ts: ByteArray, at: Int) = ((ts[at + 1].toInt() and 0x1F) shl 8) or (ts[at + 2].toInt() and 0xFF)
    private fun pusi(ts: ByteArray, at: Int) = (ts[at + 1].toInt() and 0x40) != 0

    /** Where the payload of the packet at [at] starts, or -1 when it has none. */
    private fun payloadStart(ts: ByteArray, at: Int): Int {
        val control = (ts[at + 3].toInt() ushr 4) and 0x03
        if (control == 0 || control == 2) return -1
        val start = if (control == 3) at + 5 + (ts[at + 4].toInt() and 0xFF) else at + 4
        return if (start < at + PACKET) start else -1
    }

    private fun firstSync(ts: ByteArray): Int {
        for (i in 0 until minOf(ts.size, PACKET)) {
            if (ts[i] == 0x47.toByte() && (i + PACKET >= ts.size || ts[i + PACKET] == 0x47.toByte())) return i
        }
        return -1
    }

    /** Finds the sound in [ts]; null when there is none we can read (or it isn't a TS segment at all). */
    fun parse(ts: ByteArray, known: Track? = null): Segment? {
        val first = firstSync(ts)
        if (first < 0) return null
        var pmtPid = known?.pmtPid ?: -1
        var track: Track? = known
        var audioPid = known?.audioPid ?: -1
        val pesStarts = ArrayList<Pair<Int, Long>>()
        val frames = ArrayList<Frame>()
        var pes: ByteArrayOutputStream? = null
        var pesIndex = -1
        var carry = ByteArray(0)
        var nextPts = -1L

        fun finishPes() {
            val data = pes?.toByteArray() ?: return
            pes = null
            if (data.size < 9 || data[0].toInt() != 0 || data[1].toInt() != 0 || data[2].toInt() != 1) return
            val flags = data[7].toInt() and 0xFF
            val headerLength = data[8].toInt() and 0xFF
            var pts = if ((flags and 0x80) != 0 && data.size >= 14) readPts(data, 9) else nextPts
            if (pts < 0) pts = 0
            pesStarts += pesIndex to pts
            val payload = carry + data.copyOfRange(minOf(9 + headerLength, data.size), data.size)
            var pos = 0
            var framePts = pts
            if (track?.codec != Codec.AAC) {
                while (pos + 6 <= payload.size) {
                    val (size, samples) = dolbyFrame(payload, pos) ?: run { pos++; null } ?: continue
                    if (pos + size > payload.size) break
                    val frame = payload.copyOfRange(pos, pos + size)
                    if (isDependent(payload, pos) && frames.isNotEmpty()) {
                        val last = frames.removeAt(frames.size - 1)
                        frames += Frame(last.pts, last.bytes + frame)
                    } else {
                        frames += Frame(framePts, frame)
                        framePts += samples * 90000L / dolbyRate(frame)
                    }
                    pos += size
                }
                carry = payload.copyOfRange(pos, payload.size)
                nextPts = framePts
                return
            }
            while (pos + 7 <= payload.size) {
                if (payload[pos] != 0xFF.toByte() || (payload[pos + 1].toInt() and 0xF6) != 0xF0) { pos++; continue }
                val length = ((payload[pos + 3].toInt() and 0x03) shl 11) or
                    ((payload[pos + 4].toInt() and 0xFF) shl 3) or ((payload[pos + 5].toInt() and 0xE0) ushr 5)
                if (length < 7) { pos++; continue }
                if (pos + length > payload.size) break
                val frame = payload.copyOfRange(pos, pos + length)
                frames += Frame(framePts, frame)
                val rate = SAMPLE_RATES.getOrElse((frame[2].toInt() shr 2) and 0x0F) { 48000 }
                framePts += 1024L * 90000L / rate
                pos += length
            }
            carry = payload.copyOfRange(pos, payload.size)
            nextPts = framePts
        }

        var at = first
        var index = 0
        while (at + PACKET <= ts.size) {
            if (ts[at] != 0x47.toByte()) return null
            val pid = pid(ts, at)
            val start = payloadStart(ts, at)
            if (start >= 0) when {
                pid == 0 && pusi(ts, at) && pmtPid < 0 -> pmtPid = patPmtPid(ts, start, at + PACKET)
                pid == pmtPid && pusi(ts, at) && audioPid < 0 -> {
                    track = pmtAudio(ts, start, at + PACKET)?.let { (audio, codec) -> Track(pmtPid, audio, codec) }
                    audioPid = track?.audioPid ?: -1
                }
                pid == audioPid && audioPid >= 0 -> {
                    if (pusi(ts, at)) {
                        finishPes()
                        pes = ByteArrayOutputStream()
                        pesIndex = index
                    }
                    pes?.write(ts, start, at + PACKET - start)
                }
            }
            at += PACKET
            index++
        }
        finishPes()
        val found = track ?: return null
        if (frames.isEmpty()) return null
        return Segment(found, pesStarts, frames)
    }

    private fun patPmtPid(ts: ByteArray, payload: Int, end: Int): Int {
        val section = payload + 1 + (ts[payload].toInt() and 0xFF)
        if (section + 8 > end) return -1
        val sectionLength = ((ts[section + 1].toInt() and 0x0F) shl 8) or (ts[section + 2].toInt() and 0xFF)
        var p = section + 8
        val last = minOf(section + 3 + sectionLength - 4, end)
        while (p + 4 <= last) {
            val program = ((ts[p].toInt() and 0xFF) shl 8) or (ts[p + 1].toInt() and 0xFF)
            val pid = ((ts[p + 2].toInt() and 0x1F) shl 8) or (ts[p + 3].toInt() and 0xFF)
            if (program != 0) return pid
            p += 4
        }
        return -1
    }

    /** The first sound stream the PMT lists that we can read: AAC, AC-3 or E-AC-3. */
    private fun pmtAudio(ts: ByteArray, payload: Int, end: Int): Pair<Int, Codec>? {
        val section = payload + 1 + (ts[payload].toInt() and 0xFF)
        if (section + 12 > end) return null
        val sectionLength = ((ts[section + 1].toInt() and 0x0F) shl 8) or (ts[section + 2].toInt() and 0xFF)
        val programInfo = ((ts[section + 10].toInt() and 0x0F) shl 8) or (ts[section + 11].toInt() and 0xFF)
        var p = section + 12 + programInfo
        val last = minOf(section + 3 + sectionLength - 4, end)
        while (p + 5 <= last) {
            val type = ts[p].toInt() and 0xFF
            val pid = ((ts[p + 1].toInt() and 0x1F) shl 8) or (ts[p + 2].toInt() and 0xFF)
            val info = ((ts[p + 3].toInt() and 0x0F) shl 8) or (ts[p + 4].toInt() and 0xFF)
            val codec = when (type) {
                STREAM_TYPE_AAC_ADTS -> Codec.AAC
                STREAM_TYPE_AC3 -> Codec.AC3
                STREAM_TYPE_EAC3 -> Codec.EAC3
                STREAM_TYPE_PRIVATE -> privateDolby(ts, p + 5, minOf(p + 5 + info, last))
                else -> null
            }
            if (codec != null) return pid to codec
            p += 5 + info
        }
        return null
    }

    /** DVB marks Dolby in a private stream with a descriptor (0x6A AC-3, 0x7A E-AC-3, or a registration "AC-3"/"EAC3"). */
    private fun privateDolby(ts: ByteArray, from: Int, to: Int): Codec? {
        var d = from
        while (d + 2 <= to) {
            val tag = ts[d].toInt() and 0xFF
            val length = ts[d + 1].toInt() and 0xFF
            when (tag) {
                0x6A -> return Codec.AC3
                0x7A -> return Codec.EAC3
                0x05 -> if (d + 6 <= to) {
                    val id = String(ts, d + 2, 4, Charsets.US_ASCII)
                    if (id == "AC-3") return Codec.AC3
                    if (id == "EAC3") return Codec.EAC3
                }
            }
            d += 2 + length
        }
        return null
    }

    /**
     * A PMT packet with the sound stream turned into AAC (stream type 0x0F, its descriptors left out), for when Dolby
     * sound is replaced by AAC. Other packets, and PMTs that span more than one packet, come back unchanged.
     */
    private fun pmtAsAac(ts: ByteArray, at: Int, audioPid: Int): ByteArray {
        val packet = ts.copyOfRange(at, at + PACKET)
        val payload = payloadStart(packet, 0)
        if (payload < 0 || !pusi(packet, 0)) return packet
        val section = payload + 1 + (packet[payload].toInt() and 0xFF)
        if (section + 12 > PACKET) return packet
        val sectionLength = ((packet[section + 1].toInt() and 0x0F) shl 8) or (packet[section + 2].toInt() and 0xFF)
        val sectionEnd = section + 3 + sectionLength
        if (sectionEnd > PACKET) return packet
        val programInfo = ((packet[section + 10].toInt() and 0x0F) shl 8) or (packet[section + 11].toInt() and 0xFF)
        val body = ByteArrayOutputStream()
        body.write(packet, section, 12 + programInfo)
        var p = section + 12 + programInfo
        while (p + 5 <= sectionEnd - 4) {
            val pid = ((packet[p + 1].toInt() and 0x1F) shl 8) or (packet[p + 2].toInt() and 0xFF)
            val info = ((packet[p + 3].toInt() and 0x0F) shl 8) or (packet[p + 4].toInt() and 0xFF)
            if (pid == audioPid) {
                body.write(STREAM_TYPE_AAC_ADTS)
                body.write(packet, p + 1, 2)
                body.write(0xF0)
                body.write(0x00)
            } else {
                body.write(packet, p, 5 + info)
            }
            p += 5 + info
        }
        val newSection = body.toByteArray()
        val newLength = newSection.size - 3 + 4
        newSection[1] = ((newSection[1].toInt() and 0xF0) or ((newLength ushr 8) and 0x0F)).toByte()
        newSection[2] = newLength.toByte()
        val crc = crc32Mpeg(newSection)
        System.arraycopy(newSection, 0, packet, section, newSection.size)
        var q = section + newSection.size
        for (shift in intArrayOf(24, 16, 8, 0)) packet[q++] = (crc ushr shift).toByte()
        while (q < PACKET) packet[q++] = 0xFF.toByte()
        return packet
    }

    private fun crc32Mpeg(data: ByteArray): Int {
        var crc = -1
        for (byte in data) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return crc
    }

    private fun readPts(b: ByteArray, at: Int): Long =
        ((b[at].toLong() and 0x0E) shl 29) or
            ((b[at + 1].toLong() and 0xFF) shl 22) or
            ((b[at + 2].toLong() and 0xFE) shl 14) or
            ((b[at + 3].toLong() and 0xFF) shl 7) or
            ((b[at + 4].toLong() and 0xFE) ushr 1)

    private fun writePts(out: ByteArray, at: Int, pts: Long) {
        out[at] = (0x21 or ((pts ushr 29).toInt() and 0x0E)).toByte()
        out[at + 1] = (pts ushr 22).toByte()
        out[at + 2] = (((pts ushr 14).toInt() and 0xFE) or 0x01).toByte()
        out[at + 3] = (pts ushr 7).toByte()
        out[at + 4] = (((pts shl 1).toInt() and 0xFE) or 0x01).toByte()
    }

    /**
     * [ts] with its sound replaced by [frames]: every other packet stays where it was, and the new sound goes where the
     * old sound's PES packets began, each frame at the place its time belongs. [continuity] carries the audio
     * packets' counter from one segment to the next.
     */
    fun rebuild(ts: ByteArray, segment: Segment, frames: List<Frame>, continuity: IntArray): ByteArray {
        val first = firstSync(ts)
        val out = ByteArrayOutputStream(ts.size + 4096)
        if (first > 0) out.write(ts, 0, first)
        val starts = segment.pesStarts
        var nextFrame = 0
        var startIdx = 0
        var at = first
        var index = 0
        while (at + PACKET <= ts.size) {
            val packetPid = pid(ts, at)
            if (packetPid == segment.track.pmtPid && segment.codec != Codec.AAC) {
                out.write(pmtAsAac(ts, at, segment.audioPid))
            } else if (packetPid == segment.audioPid) {
                if (startIdx < starts.size && starts[startIdx].first == index) {
                    val until = starts.getOrNull(startIdx + 1)?.second
                    val group = ArrayList<Frame>()
                    while (nextFrame < frames.size && (until == null || frames[nextFrame].pts < until)) group += frames[nextFrame++]
                    if (group.isNotEmpty()) writePes(out, segment.audioPid, group, continuity)
                    startIdx++
                }
            } else {
                out.write(ts, at, PACKET)
            }
            at += PACKET
            index++
        }
        if (nextFrame < frames.size) writePes(out, segment.audioPid, frames.subList(nextFrame, frames.size), continuity)
        return out.toByteArray()
    }

    private fun writePes(out: ByteArrayOutputStream, pid: Int, frames: List<Frame>, continuity: IntArray) {
        val payloadSize = frames.sumOf { it.bytes.size }
        val pes = ByteArray(14 + payloadSize)
        pes[2] = 1
        pes[3] = 0xC0.toByte()
        val pesLength = 8 + payloadSize
        if (pesLength <= 0xFFFF) {
            pes[4] = (pesLength ushr 8).toByte()
            pes[5] = pesLength.toByte()
        }
        pes[6] = 0x80.toByte()
        pes[7] = 0x80.toByte()
        pes[8] = 5
        writePts(pes, 9, frames.first().pts and 0x1FFFFFFFFL)
        var p = 14
        for (f in frames) {
            System.arraycopy(f.bytes, 0, pes, p, f.bytes.size)
            p += f.bytes.size
        }
        var offset = 0
        var firstPacket = true
        while (offset < pes.size) {
            val packet = ByteArray(PACKET)
            val remaining = pes.size - offset
            packet[0] = 0x47
            packet[1] = ((if (firstPacket) 0x40 else 0) or ((pid ushr 8) and 0x1F)).toByte()
            packet[2] = pid.toByte()
            val cc = continuity[0] and 0x0F
            continuity[0] = (continuity[0] + 1) and 0x0F
            if (remaining >= 184) {
                packet[3] = (0x10 or cc).toByte()
                System.arraycopy(pes, offset, packet, 4, 184)
                offset += 184
            } else {
                // The last piece: an adaptation field fills the packet up.
                packet[3] = (0x30 or cc).toByte()
                val adaptationLength = 183 - remaining
                packet[4] = adaptationLength.toByte()
                if (adaptationLength > 0) {
                    packet[5] = 0
                    for (i in 6 until 5 + adaptationLength) packet[i] = 0xFF.toByte()
                }
                System.arraycopy(pes, offset, packet, 5 + adaptationLength, remaining)
                offset += remaining
            }
            out.write(packet)
            firstPacket = false
        }
    }

    /** An ADTS header (7 bytes, AAC LC) for [rawSize] bytes of AAC. */
    fun adtsHeader(rawSize: Int, sampleRateIndex: Int, channels: Int): ByteArray {
        val length = rawSize + 7
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(),
            ((1 shl 6) or (sampleRateIndex shl 2) or (channels ushr 2)).toByte(),
            (((channels and 3) shl 6) or (length ushr 11)).toByte(),
            ((length ushr 3) and 0xFF).toByte(),
            (((length and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

    /** 5.1 (Android's order: FL FR FC LFE BL BR) and other layouts folded into stereo, 16-bit interleaved. */
    fun downmix(input: ShortArray, channels: Int): ShortArray {
        if (channels == 2) return input
        val frames = input.size / channels
        val out = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val b = i * channels
            val l: Float
            val r: Float
            when {
                channels == 1 -> { l = input[b].toFloat(); r = l }
                channels >= 6 -> {
                    val c = 0.7071f * input[b + 2]
                    l = (input[b] + c + 0.7071f * input[b + 4]) * 0.6f
                    r = (input[b + 1] + c + 0.7071f * input[b + 5]) * 0.6f
                }
                channels == 5 -> {
                    val c = 0.7071f * input[b + 2]
                    l = (input[b] + c + 0.7071f * input[b + 3]) * 0.6f
                    r = (input[b + 1] + c + 0.7071f * input[b + 4]) * 0.6f
                }
                channels >= 3 -> {
                    val c = 0.7071f * input[b + 2]
                    l = (input[b] + c) * 0.7f
                    r = (input[b + 1] + c) * 0.7f
                }
                else -> { l = input[b].toFloat(); r = input[b + 1].toFloat() }
            }
            out[i * 2] = l.toInt().coerceIn(-32768, 32767).toShort()
            out[i * 2 + 1] = r.toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }
}
