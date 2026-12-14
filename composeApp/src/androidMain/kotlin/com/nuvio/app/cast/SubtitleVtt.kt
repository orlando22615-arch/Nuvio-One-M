package com.nuvio.app.cast

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Subtitles for a Cast device, which reads WebVTT only: SRT (what add-ons such as OpenSubtitles mostly give) is turned
 * into WebVTT, a gzip'ed file is unpacked, and text that isn't UTF-8 (older Dutch subtitles are often Windows-1252)
 * is read as Windows-1252.
 *
 * Plain Kotlin on purpose, so it can be tested without a device.
 */
internal object SubtitleVtt {
    private val SRT_TIME = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")

    /** [data] as WebVTT, or null when it isn't a subtitle format we can turn into it. */
    fun convert(data: ByteArray): ByteArray? {
        val raw = if (data.size > 2 && data[0] == 0x1F.toByte() && data[1] == 0x8B.toByte()) {
            java.util.zip.GZIPInputStream(data.inputStream()).use { it.readBytes() }
        } else data
        val text = decode(raw).removePrefix("﻿").replace("\r\n", "\n").replace('\r', '\n')
        if (text.trimStart().startsWith("WEBVTT")) return text.toByteArray(Charsets.UTF_8)
        if (!SRT_TIME.containsMatchIn(text)) return null
        val out = StringBuilder("WEBVTT\n\n")
        for (block in text.split(Regex("\n\\s*\n"))) {
            val lines = block.trim('\n').lines()
            val timeLine = lines.indexOfFirst { SRT_TIME.containsMatchIn(it) }
            if (timeLine < 0) continue
            val m = SRT_TIME.find(lines[timeLine])!!.groupValues
            out.append(stamp(m[1], m[2], m[3], m[4])).append(" --> ").append(stamp(m[5], m[6], m[7], m[8])).append('\n')
            lines.drop(timeLine + 1).filter { it.isNotBlank() }.forEach { line ->
                // SRT's {\an8}-style tags mean nothing to a Cast device; <i>, <b> and <u> are kept, as WebVTT has them.
                out.append(line.replace(Regex("""\{\\[^}]*\}"""), "").replace(Regex("""</?font[^>]*>""", RegexOption.IGNORE_CASE), "")).append('\n')
            }
            out.append('\n')
        }
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun stamp(h: String, m: String, s: String, ms: String) =
        "%02d:%s:%s.%s".format(h.toInt(), m, s, ms.padEnd(3, '0'))

    private fun decode(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        String(bytes, Charset.forName("windows-1252"))
    }
}
