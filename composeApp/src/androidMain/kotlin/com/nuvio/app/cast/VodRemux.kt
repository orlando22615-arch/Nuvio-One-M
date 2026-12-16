package com.nuvio.app.cast

import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer

/**
 * A film or episode made castable on the fly: the phone reads the file (MKV or MP4) itself and hands the Cast device
 * an HLS stream of it, the picture as it is and the sound as stereo AAC. Used when the Cast receiver couldn't play the
 * file as it is: Dolby or 5.1 sound (the Shield's receiver stops on those), or an MKV file. The Cast device can still
 * jump anywhere in it: each segment is read from that point on request.
 */
internal class VodRemux private constructor(
    /** The film's reader: Android's own, or Media3's for an MKV with subtitles (read along over the same link). */
    private val extractor: TextReader,
    private val segmenter: VodSegmenter,
    private val description: String,
    /** The sound tracks it can carry (track number, name), and the one it carries. */
    val audioChoices: List<Pair<Int, String>>,
    val audioTrack: Int,
    /** The film's own text subtitle tracks, offered to the device as HLS subtitles. */
    val textTracks: List<TextTrack>,
    /** The picture's HLS codec name (such as hvc1.2.4.L153.B0), when it could be read from the file. */
    private val videoCodec: String?,
    /**
     * Opens the file a second time, for subtitles read on their own (MP4: there its subtitle tracks lie apart from
     * the picture, and reading them along would make every segment jump all over the file). Null: they're read along
     * with the picture (MKV, where they're in between it anyway, and a second link may be refused by the provider).
     */
    private val openTextReader: (() -> TextReader)?,
) {
    class TextTrack(val track: Int, val mime: String, val language: String?, val name: String)

    private val stereo = StereoAudio()
    @Volatile private var released = false
    /** The last segments made, as a subtitle request makes the picture's segment of the same span too. */
    private val made = object : LinkedHashMap<Int, ByteArray>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?) =
            size > 2 && (size > 12 || values.sumOf { it.size } > MADE_BYTES)
    }

    /**
     * What the device is given first. Without subtitles: the picture's playlist itself, as before. With them: a
     * master playlist naming the picture's playlist and one subtitle playlist per track.
     */
    fun playlist(): String {
        if (textTracks.isEmpty()) return segmenter.playlist()
        return buildString {
            append("#EXTM3U\n#EXT-X-VERSION:3\n")
            textTracks.forEach { t ->
                append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"").append(t.name.replace("\"", "'")).append('"')
                hlsLanguage(t.language)?.let { append(",LANGUAGE=\"").append(it).append('"') }
                append(",DEFAULT=NO,AUTOSELECT=NO,URI=\"t").append(t.track).append(".m3u8\"\n")
            }
            append("#EXT-X-STREAM-INF:BANDWIDTH=40000000")
            videoCodec?.let { append(",CODECS=\"").append(it).append(",mp4a.40.2\"") }
            append(",SUBTITLES=\"subs\"\nv.m3u8\n")
        }
    }

    /** The picture and sound's own playlist (segments at v/N.ts). */
    fun mediaPlaylist(): String = segmenter.playlist()

    /** A subtitle track's playlist (segments at tT/N.vtt), or null when the film has no such track. */
    fun textPlaylist(track: Int): String? =
        textTracks.firstOrNull { it.track == track }?.let { segmenter.playlist("t$track/", ".vtt") }

    @Synchronized
    fun segment(index: Int, abandoned: () -> Boolean = { false }): ByteArray {
        check(!released) { "Casting ended" }
        require(index in 0 until segmenter.segmentCount) { "No segment $index" }
        made[index]?.let { return it }
        // After a jump the device gives up on what it asked for before; those requests wait here, and are skipped.
        if (abandoned()) throw Abandoned()
        val started = System.currentTimeMillis()
        // Stops reading again once casting ended or the device gave up on it.
        val ts = segmenter.segment(index) { released || abandoned() }
        // A short segment under its own name: the sound converter keeps results by name.
        val out = stereo.process(if (segmenter.lastComplete) "v$index" else "v$index-short-$started", ts)
        val took = System.currentTimeMillis() - started
        if (!segmenter.lastComplete) {
            // Not kept: asked again, it's read again, rather than staying short for the rest of the casting.
            Log.w(TAG, "VOD segment $index ($description) cut short: the link kept dropping (${out.size / 1024} kB in $took ms)")
            return out
        }
        // Every segment for now: where each starts is what keeps a jump in step.
        Log.i(TAG, "VOD segment $index ($description): ${out.size / 1024} kB in $took ms, ${segmenter.lastInfo}")
        made[index] = out
        return out
    }

    /** Segment [index] of subtitle [track] as WebVTT. */
    fun textSegment(track: Int, index: Int, abandoned: () -> Boolean = { false }): String? {
        val t = textTracks.firstOrNull { it.track == track } ?: return null
        require(index in 0 until segmenter.segmentCount) { "No segment $index" }
        if (openTextReader != null) {
            synchronized(vttMade) { vttMade["$track/$index"] }?.let { return it }
            val start = segmenter.startOf(index)
            val end = segmenter.endOf(index)
            val started = System.currentTimeMillis()
            val samples = readTexts(track, start, end, abandoned)
            var failed = 0
            val vtt = segmenter.vttSegment(index, track, t.mime, samples) { mime, sample ->
                decodeText(mime, sample).also { if (it == null && sample.data.size > 2) failed++ }
            }
            val lines = Regex(" --> ").findAll(vtt).count()
            Log.i(TAG, "VOD subtitles track $track segment $index: ${samples.size} samples, $lines lines, $failed not readable, ${System.currentTimeMillis() - started} ms")
            // An empty read may be a dropped link: kept only when something was read.
            if (samples.isNotEmpty()) synchronized(vttMade) { vttMade["$track/$index"] = vtt }
            return vtt
        }
        return synchronized(this) {
            // Read along with the picture: make that segment when it isn't made yet.
            val samples = segmenter.textsOf(index) ?: run { segment(index, abandoned); segmenter.textsOf(index).orEmpty() }
            // The line that ends a segment's last one can be in the next segment: use what was read there too.
            val after = segmenter.textsOf(index + 1).orEmpty()
            val vtt = segmenter.vttSegment(index, track, t.mime, samples + after, ::decodeText)
            if (index < 3 || index % 50 == 0) {
                Log.i(TAG, "VOD subtitles track $track segment $index (read along): ${samples.count { it.text == track }} samples, ${Regex(" --> ").findAll(vtt).count()} lines")
            }
            vtt
        }
    }

    /** A subtitle sample's text and, when the sample says, its length; Media3's parsed cues included. */
    private fun decodeText(mime: String, sample: VodSegmenter.Sample): Pair<String, Long?>? =
        if (mime == TextReader.MEDIA3_CUES) TextReader.media3Cues(sample.timeUs, sample.data)?.let { (text, us) ->
            SubtitleText.decode("text/vtt", text.toByteArray())?.let { it to us.takeIf { d -> d > 0 } }
        } else SubtitleText.decode(mime, sample.data)?.let { it to SubtitleText.durationOf(mime, sample.data) }

    /** Subtitle segments already made (small): the device asks for some more than once. */
    private val vttMade = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 300
    }

    /** A request the device has given up on, so it isn't made. */
    class Abandoned : Exception("The Cast device gave up on this request")

    private val segmentUs get() = segmenter.segmentUs
    private val durationUs get() = segmenter.durationUs
    private val textLock = Any()
    private var textReader: TextReader? = null
    private var textSelected = -1
    /** What the last read covered: a long silence is searched once, not again for every segment in it. */
    private class TextSpan(val track: Int, val fromUs: Long, val untilUs: Long, val samples: List<VodSegmenter.Sample>)
    private var lastTexts: TextSpan? = null

    /**
     * The samples of subtitle [track] from the one at or before [fromUs] up to the first at or after [toUs] (which
     * ends the line before it), read on their own, apart from the picture: only that track is selected.
     */
    private fun readTexts(track: Int, fromUs: Long, toUs: Long, abandoned: () -> Boolean): List<VodSegmenter.Sample> = synchronized(textLock) {
        check(!released) { "Casting ended" }
        if (abandoned()) throw Abandoned()
        lastTexts?.takeIf { it.track == track && fromUs >= it.fromUs && toUs <= it.untilUs }?.let { return@synchronized it.samples }
        val started = System.currentTimeMillis()
        val reader = textReader ?: openTextReader!!().also { textReader = it }
        if (textSelected != track) {
            if (textSelected >= 0) reader.unselect(textSelected)
            reader.select(track)
            textSelected = track
        }
        reader.seekTo(fromUs.coerceAtLeast(0L))
        val buffer = ByteBuffer.allocateDirect(64 * 1024)
        val out = ArrayList<VodSegmenter.Sample>()
        var untilUs = maxOf(toUs, fromUs + 60_000_000L) // no later line: the end of the film, or the link failed, so look again in a minute
        var dropped = false
        while (true) {
            val time = reader.sampleTime
            if (time < 0 || reader.sampleTrack < 0) {
                // The end, well before the film's: the link dropped. Not kept, and read again over a new link.
                dropped = toUs < durationUs - 2 * segmentUs
                break
            }
            buffer.clear()
            val size = reader.read(buffer)
            if (size > 0) {
                val data = ByteArray(size)
                buffer.position(0)
                buffer.get(data, 0, size)
                out += VodSegmenter.Sample(false, time, true, data, text = track)
            }
            reader.advance()
            if (time >= toUs) { untilUs = time; break }
        }
        if (dropped) {
            Log.w(TAG, "VOD subtitles track $track: the link dropped after ${System.currentTimeMillis() - started} ms")
            runCatching { reader.release() }
            textReader = null
            textSelected = -1
            lastTexts = null
        } else {
            lastTexts = TextSpan(track, fromUs, untilUs, out)
        }
        out
    }

    /** Ends it without waiting: a segment being read (up to half a minute on a slow link) is left to finish first. */
    fun release() {
        released = true
        Thread({
            synchronized(this) {
                runCatching { extractor.release() }
                stereo.release()
            }
            synchronized(textLock) {
                runCatching { textReader?.release() }
                textReader = null
            }
        }, "NuvioCastRelease").start()
    }

    companion object {
        private const val TAG = "NuvioCast"
        /** Segments kept at most (besides the last two): the Shield asks for subtitles a few segments ahead. */
        private const val MADE_BYTES = 40 * 1024 * 1024

        /** Reads [length] bytes of [url] from [offset] (fewer at the end), each over a link of its own, closed after. */
        private fun rangeReader(url: String, headers: Map<String, String>): (Long, Int) -> ByteArray = { offset, length ->
            val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.instanceFollowRedirects = true
                headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
                connection.setRequestProperty("Range", "bytes=$offset-${offset + length - 1}")
                val code = connection.responseCode
                // A server that ignores ranges sends the whole file: fine for its start only.
                if (code != 206 && !(code == 200 && offset == 0L)) throw java.io.IOException("HTTP $code")
                connection.inputStream.use { input ->
                    val buffer = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val n = input.read(buffer, read, length - read)
                        if (n < 0) break
                        read += n
                    }
                    buffer.copyOf(read)
                }
            } finally {
                connection.disconnect()
            }
        }

        private fun isText(format: MediaFormat): Boolean =
            format.getString(MediaFormat.KEY_MIME).orEmpty().lowercase().let { it in SubtitleText.MIMES || it == TextReader.MEDIA3_CUES }

        /** A language as HLS wants it (two letters where there are, such as "nl"), or null. */
        private fun hlsLanguage(language: String?): String? {
            val code = normalizeLanguage(language) ?: return null
            return java.util.Locale.getISOLanguages().firstOrNull { two ->
                runCatching { java.util.Locale(two).isO3Language }.getOrNull() == code
            } ?: code
        }


        /** A language as ISO 639-2/T ("nl", "dut", "nld" all become "nld"), or null when there's none. */
        fun normalizeLanguage(language: String?): String? {
            val code = language?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')?.takeIf { it.isNotBlank() && it != "und" }
                ?: return null
            val bibliographic = mapOf(
                "dut" to "nld", "ger" to "deu", "fre" to "fra", "chi" to "zho", "cze" to "ces", "gre" to "ell",
                "per" to "fas", "rum" to "ron", "slo" to "slk", "alb" to "sqi", "arm" to "hye", "baq" to "eus",
                "bur" to "mya", "geo" to "kat", "ice" to "isl", "mac" to "mkd", "mao" to "mri", "may" to "msa", "wel" to "cym",
            )
            bibliographic[code]?.let { return it }
            if (code.length == 3) return code
            return runCatching { java.util.Locale(code).isO3Language }.getOrNull()?.takeIf { it.isNotBlank() } ?: code
        }

        /**
         * Opens [url] (with the provider's [headers]) and returns a remux when the Cast device needs one and it can
         * be made: H.264 or HEVC picture and AAC, AC-3 or E-AC-3 sound. Null otherwise, so the file is sent as before.
         * Runs off the main thread: it reads the start of the file.
         */
        fun open(
            url: String,
            headers: Map<String, String>,
            containerMime: String,
            /** The sound chosen on the phone: its language, and where it is among the file's sound tracks. */
            preferredLanguage: String? = null,
            preferredPosition: Int = -1,
            /** A track picked on the cast screen, which wins over the above. */
            forcedTrack: Int? = null,
        ): VodRemux? {
            var opened: TextReader? = null
            return runCatching {
                // An MKV is read whole with Media3's reader: it lists the subtitles (Android's doesn't), which are then
                // read along over the same link (a second link fails with providers that allow few at once), and the
                // keyframes from the file's cues, so segments can start on them.
                // The picture's keyframes from the MKV's own cues, read first (a few small requests, one at a time,
                // before the reader holds its link): Media3's list mixes in the subtitles' cue points.
                val videoCues = if (containerMime == "video/x-matroska") runCatching { MkvCues.videoKeyframesUs(rangeReader(url, headers)) }
                    .onFailure { Log.w(TAG, "Couldn't read the MKV's cues: ${it::class.simpleName}") }.getOrNull() else null
                val media3 = if (containerMime == "video/x-matroska") runCatching { TextReader.media3(url, headers) }
                    .onFailure { Log.w(TAG, "Couldn't open the MKV with Media3's reader: ${it::class.simpleName}") }.getOrNull() else null
                val alongside = media3 != null
                val extractor = media3 ?: TextReader.platform(url, headers)
                opened = extractor
                var video = -1
                var videoType = 0
                var durationUs = 0L
                class Audio(val track: Int, val type: Int, val channels: Int, val format: MediaFormat, val language: String?)
                val audios = ArrayList<Audio>()
                val allAudio = ArrayList<Int>()
                val texts = ArrayList<Triple<Int, String, String?>>()
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.format(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()
                    if (format.containsKey(MediaFormat.KEY_DURATION)) durationUs = maxOf(durationUs, format.getLong(MediaFormat.KEY_DURATION))
                    when {
                        video < 0 && mime == MediaFormat.MIMETYPE_VIDEO_AVC -> { video = i; videoType = TsWriter.H264 }
                        video < 0 && (mime == MediaFormat.MIMETYPE_VIDEO_HEVC || mime == "video/dolby-vision") -> { video = i; videoType = TsWriter.HEVC }
                        mime.startsWith("audio/") -> {
                            val type = when (mime) {
                                MediaFormat.MIMETYPE_AUDIO_AAC -> TsWriter.AAC
                                "audio/ac3" -> TsWriter.AC3
                                "audio/eac3", "audio/eac3-joc" -> TsWriter.EAC3
                                else -> 0
                            }
                            val channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                            val language = format.getString(MediaFormat.KEY_LANGUAGE)?.takeIf { it.isNotBlank() && it != "und" }
                            Log.i(TAG, "VOD sound track $i: $mime, $channels channels, language=$language")
                            allAudio += i
                            if (type != 0) audios += Audio(i, type, channels, format, language)
                        }
                        isText(format) -> {
                            val language = format.getString(MediaFormat.KEY_LANGUAGE)?.takeIf { it.isNotBlank() && it != "und" }
                            Log.i(TAG, "VOD subtitle track $i${if (alongside) " (MKV, read along)" else ""}: $mime, language=$language")
                            texts += Triple(i, mime, language)
                        }
                        !mime.startsWith("video/") -> Log.i(TAG, "VOD other track $i: $mime, language=${format.getString(MediaFormat.KEY_LANGUAGE)}")
                    }
                }
                // The sound picked on the cast screen; else the one playing on the phone (by language, then by its
                // place among the tracks); else the first we can carry, as the file lists it (usually the main language).
                val wanted = normalizeLanguage(preferredLanguage)
                Log.i(TAG, "VOD sound wanted: language=$preferredLanguage ($wanted) position=$preferredPosition forced=$forcedTrack")
                val audio = audios.firstOrNull { it.track == forcedTrack }
                    ?: wanted?.let { w -> audios.firstOrNull { normalizeLanguage(it.language) == w } }
                    ?: allAudio.getOrNull(preferredPosition)?.let { track -> audios.firstOrNull { it.track == track } }
                    ?: audios.firstOrNull()
                val plainStereo = audio != null && audio.type == TsWriter.AAC && audio.channels <= 2
                // A sound track other than the file's first can only be had this way: the device plays the first.
                // So is a film's own subtitle track: the device only gets those from the phone.
                val needed = !plainStereo || containerMime != "video/mp4" || (allAudio.size > 1 && audio?.track != allAudio.first()) ||
                    texts.isNotEmpty()
                if (video < 0 || audio == null || !needed || durationUs <= 0L) {
                    Log.i(TAG, "VOD sent as it is (video=${video >= 0} audio=${audio?.type} needed=$needed duration=$durationUs)")
                    extractor.release()
                    return null
                }
                val videoFormat = extractor.format(video)
                val config = listOf("csd-0", "csd-1", "csd-2").mapNotNull { key ->
                    videoFormat.getByteBuffer(key)?.let { buffer ->
                        val bytes = ByteArray(buffer.remaining())
                        buffer.duplicate().get(bytes)
                        bytes
                    }
                }.takeIf { it.isNotEmpty() }?.reduce { a, b -> a + b }
                val aacConfig = if (audio.type == TsWriter.AAC) audio.format.getByteBuffer("csd-0")?.let { buffer ->
                    ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }
                } else null
                if (audio.type == TsWriter.AAC && aacConfig == null) error("AAC track without its config")
                extractor.select(video)
                extractor.select(audio.track)
                // MP4: subtitles are read on their own, only when the device asks for them; reading them along would
                // make every picture segment jump through the file for each subtitle track. MKV: they lie in between
                // the picture anyway, so they're read along.
                val textIds = if (alongside) texts.map { it.first }.toSet() else emptySet()
                textIds.forEach { extractor.select(it) }
                val videoTrack = video
                val buffer = ByteBuffer.allocateDirect(16 * 1024 * 1024)
                val source = object : VodSegmenter.Source {
                    override fun seek(timeUs: Long) = extractor.seekTo(timeUs)
                    override fun read(): VodSegmenter.Sample? {
                        while (true) {
                            val track = extractor.sampleTrack
                            if (track < 0) return null
                            buffer.clear()
                            val size = extractor.read(buffer)
                            val time = extractor.sampleTime
                            val key = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            extractor.advance()
                            if (size < 0) continue
                            val data = ByteArray(size)
                            buffer.position(0)
                            buffer.get(data, 0, size)
                            return VodSegmenter.Sample(track == videoTrack, time, key, data, text = if (track in textIds) track else -1)
                        }
                    }
                }
                val description = "${if (videoType == TsWriter.HEVC) "HEVC" else "H.264"} + " +
                    "${when (audio.type) { TsWriter.AAC -> "AAC"; TsWriter.AC3 -> "AC-3"; else -> "E-AC-3" }} ${audio.channels}ch"
                Log.i(TAG, "VOD remux for the Cast device: $description (track ${audio.track}, ${audio.language}), ${durationUs / 1_000_000} s, " +
                    "read with ${if (alongside) "Media3's reader, subtitles along" else "Android's reader"}")
                val choices = audios.map { a ->
                    val name = a.language?.let { java.util.Locale(it).displayLanguage.ifBlank { it } } ?: "Track ${allAudio.indexOf(a.track) + 1}"
                    val codec = when (a.type) { TsWriter.AAC -> "AAC"; TsWriter.AC3 -> "Dolby"; else -> "Dolby+" }
                    val layout = when (a.channels) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "${a.channels}ch" }
                    a.track to "$name · $codec $layout"
                }
                val textTracks = texts.mapIndexed { n, (track, mime, language) ->
                    // A track without a (readable) language is just numbered.
                    val base = language?.let { java.util.Locale(it).displayLanguage }
                        ?.takeIf { it.isNotBlank() && it.all { c -> c.isLetter() || c == ' ' } } ?: "Subtitles ${n + 1}"
                    val same = texts.take(n).count { it.third == language }
                    VodRemux.TextTrack(track, mime, language, if (same > 0) "$base (${same + 1})" else base)
                }
                val codec = TsWriter.hlsCodec(videoType, config)
                val keyframes = videoCues ?: extractor.keyframeTimesUs
                val segmenter = VodSegmenter(source, durationUs, videoType, audio.type, config, aacConfig, log = { Log.w(TAG, "VOD $it") }, keyframesUs = keyframes)
                Log.i(TAG, "VOD segments: ${segmenter.segmentCount}, " + if (segmenter.onKeyframes) {
                    val gaps = keyframes!!.sorted().zipWithNext { a, b -> b - a }
                    "on the film's keyframes (${keyframes.size} listed ${if (videoCues != null) "for the picture" else "by Media3, all tracks"}, " +
                        "up to ${(gaps.maxOrNull() ?: 0) / 1000} ms apart)"
                } else "every ${segmenter.segmentUs / 1000} ms (no keyframe list${keyframes?.let { ", ${it.size} listed" } ?: ""})")
                if (textTracks.isNotEmpty()) Log.i(TAG, "VOD subtitles for the Cast device: ${textTracks.map { it.name }}, codec=$codec")
                VodRemux(
                    extractor,
                    segmenter,
                    description, choices, audio.track, textTracks, codec,
                    if (textTracks.isEmpty() || alongside) null else { { TextReader.platform(url, headers) } },
                )
            }.getOrElse {
                Log.w(TAG, "Couldn't open the file for the Cast device; sending it as it is", it)
                runCatching { opened?.release() }
                null
            }
        }
    }
}
