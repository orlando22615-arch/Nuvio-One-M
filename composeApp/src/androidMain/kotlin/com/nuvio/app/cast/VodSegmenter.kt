package com.nuvio.app.cast

import java.io.ByteArrayOutputStream

/**
 * Cuts a film or episode into HLS segments of MPEG-TS, read on demand from a [Source] (on the phone: Android's
 * MediaExtractor over the stream's link). Segment n holds the pictures whose group starts in [n*length, (n+1)*length)
 * and the sound from its first keyframe up to the next segment's, so segments follow each other without gaps or
 * overlap whatever the keyframes are, and the Cast device can jump to any of them.
 *
 * Plain Kotlin on purpose, so it can be tested without a device.
 */
internal class VodSegmenter(
    private val source: Source,
    val durationUs: Long,
    private val videoStreamType: Int,
    private val audioStreamType: Int,
    /** SPS/PPS (and VPS) in Annex-B, put in front of every keyframe. */
    private val videoConfig: ByteArray?,
    /** AAC's AudioSpecificConfig, to give each AAC frame its ADTS header; null for Dolby. */
    private val aacConfig: ByteArray?,
    val segmentUs: Long = 4_000_000L,
    /** Waits before reading again after the link dropped (a test passes a no-op). */
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val log: (String) -> Unit = {},
    /**
     * The film's keyframe times when the file lists them (an MKV's cues). Segments then start exactly on keyframes,
     * at least [segmentUs] apart, so each segment's picture and sound cover just what the playlist says. Without
     * them segments are [segmentUs] each, which a player only keeps in step when keyframes are close together.
     */
    keyframesUs: LongArray? = null,
) {
    /** A sample of the picture, the sound, or (with [text] its track number) a subtitle track. */
    class Sample(val video: Boolean, val timeUs: Long, val keyframe: Boolean, val data: ByteArray, val text: Int = -1)

    interface Source {
        /** Goes to the keyframe at or before [timeUs]. */
        fun seek(timeUs: Long)
        /** The next sample of the picture or sound track, or null at the end. */
        fun read(): Sample?
    }

    private companion object {
        const val OFFSET = 90_000L // one second, so decode times never go below zero
        const val READ_AHEAD_US = 30_000_000L
        const val MAX_LINE_US = 7_000_000L
        const val RETRIES = 3
        const val RETRY_WAIT_MS = 1_500L
    }

    /**
     * Every sample the last segment read, in the order read, and the segment that may go on from it: reading straight
     * on, rather than jumping back, keeps one link to the provider instead of opening a new one for every segment.
     */
    private var history: List<Sample> = emptyList()
    private var historyNext = -1

    /** What the last segment holds, for the log: its pictures, their times, and whether the reader jumped. */
    @Volatile var lastInfo = ""
        private set

    /** Whether the last segment made was read whole (false: the link kept dropping, and it was cut short). */
    @Volatile var lastComplete = true
        private set

    private val writer = TsWriter(videoStreamType, audioStreamType)
    private var decodeDelay = 9_000L

    /**
     * The subtitle samples read while making each segment (all text tracks), with the ones just after it, so a
     * line's end is known. Small, so kept for the whole film.
     */
    private val texts = java.util.concurrent.ConcurrentHashMap<Int, List<Sample>>()

    /** The subtitle samples of segment [index], or null when that segment hasn't been made yet. */
    fun textsOf(index: Int): List<Sample>? = texts[index]

    /** Where each segment starts, on keyframes; null: every [segmentUs]. */
    private val starts: LongArray? = keyframesUs?.let { keys ->
        val out = ArrayList<Long>()
        out += 0L
        for (key in keys.sorted()) {
            if (key >= durationUs - segmentUs / 2) break
            if (key - out.last() >= segmentUs) out += key
        }
        out.toLongArray().takeIf { it.size > 1 }
    }

    /** How far a keyframe may lie from a listed one and still count as it (the lists round to the millisecond). */
    private val slack = if (starts != null) 50_000L else 0L

    val segmentCount: Int = starts?.size ?: ((durationUs + segmentUs - 1) / segmentUs).toInt().coerceAtLeast(1)

    /** Whether segments follow the film's keyframes. */
    val onKeyframes: Boolean get() = starts != null

    fun startOf(index: Int): Long = starts?.get(index) ?: (index * segmentUs)
    fun endOf(index: Int): Long = if (index >= segmentCount - 1) durationUs else startOf(index + 1)

    /** The HLS playlist; segment n is at "v/n.ts" next to it. */
    fun playlist(): String = playlist("v/", ".ts")

    /** The HLS playlist of a subtitle track: segment n is at "[dir]n.vtt", the same spans as the picture's. */
    fun playlist(dir: String, extension: String): String = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:3\n")
        val longest = (0 until segmentCount).maxOf { endOf(it) - startOf(it) }
        append("#EXT-X-TARGETDURATION:").append(maxOf((segmentUs / 1_000_000L) * 3, longest / 1_000_000L + 1)).append('\n')
        append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n")
        for (n in 0 until segmentCount) {
            // Ends rounded, not lengths, so the playlist's clock never drifts from the film's over many segments.
            val ms = ((endOf(n) + 500) / 1000 - (startOf(n) + 500) / 1000).coerceAtLeast(1L)
            append("#EXTINF:").append(String.format(java.util.Locale.ROOT, "%.3f", ms / 1000.0)).append(",\n")
            append(dir).append(n).append(extension).append('\n')
        }
        append("#EXT-X-ENDLIST\n")
    }

    /**
     * Segment [index] of subtitle [track] as WebVTT, from the samples read for that segment ([textsOf]); times are
     * mapped onto the TS segments' clock. A line ends where the track's next sample starts (3GPP text marks ends with
     * an empty sample), at most [MAX_LINE_US] on.
     */
    fun vttSegment(
        index: Int,
        track: Int,
        mime: String,
        samples: List<Sample>,
        /** A sample's cue text and, when the sample carries it, its length in µs. */
        decode: (String, Sample) -> Pair<String, Long?>? = { m, s -> SubtitleText.decode(m, s.data)?.let { it to SubtitleText.durationOf(m, s.data) } },
    ): String = buildString {
        append("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:").append(OFFSET).append(",LOCAL:00:00:00.000\n\n")
        val start = if (index == 0) Long.MIN_VALUE else startOf(index)
        val end = if (index >= segmentCount - 1) Long.MAX_VALUE else startOf(index + 1)
        // Neighbouring segments read some of the same samples: each once.
        val own = samples.filter { it.text == track }.distinctBy { it.timeUs }.sortedBy { it.timeUs }
        own.forEachIndexed { i, sample ->
            if (sample.timeUs < start || sample.timeUs >= end) return@forEachIndexed
            val (text, length) = decode(mime, sample) ?: return@forEachIndexed
            val next = own.getOrNull(i + 1)?.timeUs ?: Long.MAX_VALUE
            val until = if (length != null) minOf(sample.timeUs + length, durationUs)
                else minOf(next, sample.timeUs + MAX_LINE_US, durationUs)
            if (until <= sample.timeUs) return@forEachIndexed
            append(SubtitleText.clock(sample.timeUs)).append(" --> ").append(SubtitleText.clock(until)).append('\n')
            append(text).append("\n\n")
        }
    }

    /**
     * Where the sound of the segment starting at [segmentStart] begins: at its first keyframe when it has one
     * (one segment length at most past the start), otherwise at the start itself. Both neighbours work this out
     * the same way, so the sound has no gaps or overlap.
     */
    private fun soundBoundary(segmentStart: Long, keyframe: Long): Long =
        if (keyframe >= segmentStart - slack && keyframe < segmentStart + segmentUs) keyframe else segmentStart

    private fun ticks(us: Long) = us * 9 / 100 + OFFSET

    /**
     * Segment [index]. A read that ends well before the film does means the link dropped (a provider that allows few
     * connections at once refuses one now and then): it's read again a few times, after a pause, unless [giveUp].
     */
    fun segment(index: Int, giveUp: () -> Boolean = { false }): ByteArray {
        var attempt = 0
        while (true) {
            val (bytes, complete) = make(index)
            if (complete || attempt >= RETRIES || giveUp()) {
                lastComplete = complete
                return bytes
            }
            attempt++
            log("Segment $index cut short (the link dropped); reading it again, try $attempt")
            pause(RETRY_WAIT_MS * attempt)
        }
    }

    private fun make(index: Int): Pair<ByteArray, Boolean> {
        val start = startOf(index)
        val end = if (index >= segmentCount - 1) Long.MAX_VALUE else startOf(index + 1)
        // The segment after the last one: its first group was read already, so go on from there without a jump.
        val from = if (index == historyNext) history.indexOfLast { it.video && it.keyframe && it.timeUs <= start + slack } else -1
        // Sound and subtitles of this segment can lie in the file just before its keyframe: those are taken along.
        val replay = if (from >= 0) history.filterIndexed { i, s -> i >= from || (!s.video && s.timeUs >= history[from].timeUs) }.iterator() else null
        // Should this read fail halfway, the next try doesn't go on from the wrong place.
        historyNext = -1
        if (replay == null) source.seek(start + slack)
        val all = ArrayList<Sample>()
        val pictures = ArrayList<Sample>()
        val heard = ArrayList<Sample>()
        val read = ArrayList<Sample>()
        var inGroup = false
        var firstKey = -1L // first keyframe in [start, end): where this segment's sound starts
        var nextKey = -1L // first keyframe at or after end: where the next segment's sound starts
        var videoDone = false
        var ended = false
        var lastTime = -1L
        while (true) {
            val sample = if (replay?.hasNext() == true) replay.next() else source.read()
            if (sample == null) { ended = true; break }
            all += sample
            lastTime = maxOf(lastTime, sample.timeUs)
            if (sample.text >= 0) {
                read += sample
                continue
            }
            if (sample.video) {
                if (videoDone) continue
                if (sample.keyframe) {
                    if (sample.timeUs >= end - slack) { videoDone = true; nextKey = sample.timeUs; continue }
                    inGroup = index == 0 || sample.timeUs >= start - slack
                    if (inGroup && firstKey < 0 && sample.timeUs >= start - slack) firstKey = sample.timeUs
                }
                if (inGroup) pictures += sample
            } else {
                heard += sample
            }
            if (end == Long.MAX_VALUE) continue
            // Done once the next segment's start is known and the sound has got past it. A group of pictures this
            // segment started is read to its end, however long (films with keyframes 10 s apart): the following
            // segments carry no pictures of their own until the next keyframe.
            val soundEnd = soundBoundary(end, nextKey)
            if ((videoDone || (!inGroup && sample.timeUs > end + segmentUs)) && heard.isNotEmpty() && heard.last().timeUs >= soundEnd) break
            if (sample.timeUs > end + READ_AHEAD_US) break
        }
        // Sound starts and ends where the pictures' groups do, so both tracks of a segment cover the same time
        // span. A player that lines each segment up on its own (the Shield's) then keeps them in sync.
        val soundStart = if (index == 0) Long.MIN_VALUE else soundBoundary(start, firstKey)
        val soundEnd = if (end == Long.MAX_VALUE) Long.MAX_VALUE else soundBoundary(end, nextKey)
        val sounds = heard.filter { it.timeUs >= soundStart && it.timeUs < soundEnd }
        // The file ended for the reader well before the film does: the link dropped.
        val complete = !(ended && end != Long.MAX_VALUE && lastTime < durationUs - 2 * segmentUs)
        if (complete || texts[index] == null) texts[index] = read
        // What was read before but not needed this time still comes before the reader's place: kept for the next.
        replay?.forEachRemaining { all += it }
        history = all
        lastInfo = "starts ${start / 1000} ms, ${pictures.size} pictures" +
            (if (pictures.isEmpty()) "" else " ${pictures.first().timeUs / 1000} to ${pictures.last().timeUs / 1000} ms") +
            ", sound from ${sounds.firstOrNull()?.timeUs?.div(1000)} ms" +
            (if (replay == null) ", jumped" else ", read on")
        historyNext = if (complete && !ended) index + 1 else -1

        val (decodeTimes, delay) = TsWriter.decodeTimes(pictures.map { ticks(it.timeUs) }, decodeDelay)
        decodeDelay = delay
        val out = ByteArrayOutputStream(pictures.sumOf { it.data.size } + sounds.sumOf { it.data.size } * 2 + 64 * 1024)
        writer.writeTables(out)
        // Picture and sound in time order, as a player reads them.
        var v = 0
        var a = 0
        while (v < pictures.size || a < sounds.size) {
            val videoNext = a >= sounds.size || (v < pictures.size && decodeTimes[v] <= ticks(sounds[a].timeUs))
            if (videoNext) {
                val p = pictures[v]
                writer.writeVideo(out, ticks(p.timeUs), decodeTimes[v], p.keyframe, TsWriter.annexB(p.data), videoConfig)
                v++
            } else {
                val s = sounds[a]
                val frame = if (aacConfig != null) TsWriter.adtsFor(aacConfig, s.data.size) + s.data else s.data
                writer.writeAudio(out, ticks(s.timeUs), frame)
                a++
            }
        }
        return out.toByteArray() to complete
    }
}
