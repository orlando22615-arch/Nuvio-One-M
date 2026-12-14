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
) {
    private val stereo = StereoAudio()
    @Volatile private var released = false

    fun playlist(): String = segmenter.playlist()

    @Synchronized
    fun segment(index: Int): ByteArray {
        check(!released) { "Casting ended" }
        require(index in 0 until segmenter.segmentCount) { "No segment $index" }
        val started = System.currentTimeMillis()
        val ts = segmenter.segment(index)
        val out = stereo.process("v$index", ts)
        if (index < 3 || index % 50 == 0) Log.i(TAG, "VOD segment $index ($description): ${out.size / 1024} kB in ${System.currentTimeMillis() - started} ms")
        return out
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

        /**
         * Opens [url] (with the provider's [headers]) and returns a remux when the Cast device needs one and it can
         * be made: H.264 or HEVC picture and AAC, AC-3 or E-AC-3 sound. Null otherwise, so the file is sent as before.
         * Runs off the main thread: it reads the start of the file.
         */
        fun open(url: String, headers: Map<String, String>, containerMime: String): VodRemux? {
            val extractor = MediaExtractor()
            return runCatching {
                extractor.setDataSource(url, headers)
                var video = -1
                var videoType = 0
                var durationUs = 0L
                class Audio(val track: Int, val type: Int, val channels: Int, val format: MediaFormat)
                val audios = ArrayList<Audio>()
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
                            Log.i(TAG, "VOD sound track $i: $mime, $channels channels")
                            if (type != 0) audios += Audio(i, type, channels, format)
                        }
                    }
                }
                // The first sound track we can carry, as the file lists it (usually the main language).
                val audio = audios.firstOrNull()
                val plainStereo = audio != null && audio.type == TsWriter.AAC && audio.channels <= 2
                val needed = !plainStereo || containerMime != "video/mp4"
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
                            return VodSegmenter.Sample(track == videoTrack, time, key, data)
                        }
                    }
                }
                val description = "${if (videoType == TsWriter.HEVC) "HEVC" else "H.264"} + " +
                    "${when (audio.type) { TsWriter.AAC -> "AAC"; TsWriter.AC3 -> "AC-3"; else -> "E-AC-3" }} ${audio.channels}ch"
                Log.i(TAG, "VOD remux for the Cast device: $description, ${durationUs / 1_000_000} s")
                VodRemux(extractor, VodSegmenter(source, durationUs, videoType, audio.type, config, aacConfig), description)
            }.getOrElse {
                Log.w(TAG, "Couldn't open the file for the Cast device; sending it as it is", it)
                runCatching { extractor.release() }
                null
            }
        }
    }
}
