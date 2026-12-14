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
    private val extractor: MediaExtractor,
    private val segmenter: VodSegmenter,
    private val description: String,
    /** The sound tracks it can carry (track number, name), and the one it carries. */
    val audioChoices: List<Pair<Int, String>>,
    val audioTrack: Int,
    /** The film's own text subtitle tracks, offered to the device as HLS subtitles. */
    val textTracks: List<TextTrack>,
    /** The picture's HLS codec name (such as hvc1.2.4.L153.B0), when it could be read from the file. */
    private val videoCodec: String?,
) {
    class TextTrack(val track: Int, val mime: String, val language: String?, val name: String)

    private val stereo = StereoAudio()
    @Volatile private var released = false
    /** The last segments made, as a subtitle request makes the picture's segment of the same span too. */
    private val made = object : LinkedHashMap<Int, ByteArray>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?) = size > 2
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
    fun segment(index: Int): ByteArray {
        check(!released) { "Casting ended" }
        require(index in 0 until segmenter.segmentCount) { "No segment $index" }
        made[index]?.let { return it }
        val started = System.currentTimeMillis()
        val ts = segmenter.segment(index)
        val out = stereo.process("v$index", ts)
        if (index < 3 || index % 50 == 0) Log.i(TAG, "VOD segment $index ($description): ${out.size / 1024} kB in ${System.currentTimeMillis() - started} ms")
        made[index] = out
        return out
    }

    /** Segment [index] of subtitle [track] as WebVTT; makes the picture's segment of that span when it isn't yet. */
    @Synchronized
    fun textSegment(track: Int, index: Int): String? {
        val t = textTracks.firstOrNull { it.track == track } ?: return null
        require(index in 0 until segmenter.segmentCount) { "No segment $index" }
        val samples = segmenter.textsOf(index) ?: run { segment(index); segmenter.textsOf(index).orEmpty() }
        // The line that ends a segment's last one can be in the next segment: use what was read there too.
        val after = segmenter.textsOf(index + 1).orEmpty()
        return segmenter.vttSegment(index, track, t.mime, samples + after)
    }

    fun release() {
        released = true
        synchronized(this) {
            runCatching { extractor.release() }
            stereo.release()
        }
    }

    companion object {
        private const val TAG = "NuvioCast"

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
            val extractor = MediaExtractor()
            return runCatching {
                extractor.setDataSource(url, headers)
                var video = -1
                var videoType = 0
                var durationUs = 0L
                class Audio(val track: Int, val type: Int, val channels: Int, val format: MediaFormat, val language: String?)
                val audios = ArrayList<Audio>()
                val allAudio = ArrayList<Int>()
                val texts = ArrayList<Triple<Int, String, String?>>()
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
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
                        mime in SubtitleText.MIMES -> {
                            val language = format.getString(MediaFormat.KEY_LANGUAGE)?.takeIf { it.isNotBlank() && it != "und" }
                            Log.i(TAG, "VOD subtitle track $i: $mime, language=$language")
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
                val videoFormat = extractor.getTrackFormat(video)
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
                extractor.selectTrack(video)
                extractor.selectTrack(audio.track)
                texts.forEach { extractor.selectTrack(it.first) }
                val textIds = texts.map { it.first }.toSet()
                val videoTrack = video
                val buffer = ByteBuffer.allocateDirect(16 * 1024 * 1024)
                val source = object : VodSegmenter.Source {
                    override fun seek(timeUs: Long) = extractor.seekTo(timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    override fun read(): VodSegmenter.Sample? {
                        while (true) {
                            val track = extractor.sampleTrackIndex
                            if (track < 0) return null
                            buffer.clear()
                            val size = extractor.readSampleData(buffer, 0)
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
                Log.i(TAG, "VOD remux for the Cast device: $description (track ${audio.track}, ${audio.language}), ${durationUs / 1_000_000} s")
                val choices = audios.map { a ->
                    val name = a.language?.let { java.util.Locale(it).displayLanguage.ifBlank { it } } ?: "Track ${allAudio.indexOf(a.track) + 1}"
                    val codec = when (a.type) { TsWriter.AAC -> "AAC"; TsWriter.AC3 -> "Dolby"; else -> "Dolby+" }
                    val layout = when (a.channels) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "${a.channels}ch" }
                    a.track to "$name · $codec $layout"
                }
                val textTracks = texts.mapIndexed { n, (track, mime, language) ->
                    val base = language?.let { java.util.Locale(it).displayLanguage.ifBlank { it } } ?: "Subtitles ${n + 1}"
                    val same = texts.take(n).count { it.third == language }
                    VodRemux.TextTrack(track, mime, language, if (same > 0) "$base (${same + 1})" else base)
                }
                val codec = TsWriter.hlsCodec(videoType, config)
                if (textTracks.isNotEmpty()) Log.i(TAG, "VOD subtitles for the Cast device: ${textTracks.map { it.name }}, codec=$codec")
                VodRemux(
                    extractor, VodSegmenter(source, durationUs, videoType, audio.type, config, aacConfig), description, choices, audio.track,
                    textTracks, codec,
                )
            }.getOrElse {
                Log.w(TAG, "Couldn't open the file for the Cast device; sending it as it is", it)
                runCatching { extractor.release() }
                null
            }
        }
    }
}
