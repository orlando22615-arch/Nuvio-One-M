package com.nuvio.app.cast

/**
 * Subtitle lines from a film's own subtitle tracks (3GPP timed text in MP4, SubRip, SSA/ASS or WebVTT in MKV),
 * as WebVTT cue text. Plain Kotlin, so it can be tested without a device.
 */
internal object SubtitleText {
    /** The subtitle track types this can turn into WebVTT (picture subtitles, such as PGS, can't). */
    val MIMES = setOf("text/3gpp-tt", "application/x-subrip", "text/vtt", "text/x-ssa", "text/x-ass")

    /** One sample's text as WebVTT cue text, or null when it's empty (3GPP text marks a line's end that way). */
    fun decode(mime: String, data: ByteArray): String? {
        val raw = when (mime) {
            "text/3gpp-tt" -> {
                if (data.size < 2) return null
                val length = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                val end = minOf(data.size, 2 + length)
                if (end - 2 >= 2 && (data[2].toInt() and 0xFF) == 0xFE && (data[3].toInt() and 0xFF) == 0xFF) {
                    String(data, 4, end - 4, Charsets.UTF_16BE)
                } else {
                    String(data, 2, end - 2, Charsets.UTF_8)
                }
            }
            "text/x-ssa", "text/x-ass" -> {
                // ReadOrder, Layer, Style, Name, MarginL, MarginR, MarginV, Effect, Text: the text is after 8 commas.
                val line = String(data, Charsets.UTF_8)
                var at = 0
                repeat(8) {
                    val comma = line.indexOf(',', at)
                    if (comma < 0) return null
                    at = comma + 1
                }
                line.substring(at).replace(Regex("""\{[^}]*}"""), "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
            }
            else -> String(data, Charsets.UTF_8)
        }
        val text = raw.trimEnd('\u0000').replace("\r\n", "\n").replace('\r', '\n')
            .lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
        if (text.isEmpty()) return null
        return clean(text)
    }

    /** Keeps italics, bold and underline, drops other tags (such as SubRip's font colours), and escapes the rest. */
    private fun clean(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '<') {
                val close = text.indexOf('>', i)
                val next = text.getOrNull(i + 1)
                if (close > i && next != null && (next.isLetter() || next == '/')) {
                    val tag = text.substring(i + 1, close).trim().lowercase()
                    if (tag in setOf("i", "b", "u", "/i", "/b", "/u")) out.append('<').append(tag).append('>')
                    i = close + 1
                    continue
                }
                out.append("&lt;")
            } else if (c == '&') {
                out.append("&amp;")
            } else if (c == '>') {
                out.append("&gt;")
            } else {
                out.append(c)
            }
            i++
        }
        // A blank line would end the cue; "-->" would read as timing.
        return out.toString().replace("-->", "--&gt;")
    }

    /** A time in µs as WebVTT's hh:mm:ss.ttt. */
    fun clock(us: Long): String {
        val ms = (us / 1000).coerceAtLeast(0)
        return String.format(java.util.Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
    }
}
