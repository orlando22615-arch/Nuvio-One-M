@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.app.cast

import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.extractor.DefaultExtractorsFactory
import java.nio.ByteBuffer

/**
 * Reads a film's samples. Android's own MediaExtractor reads MP4, and a film's subtitles on their own (3GPP text), but
 * it never lists an MKV file's subtitle tracks; Media3's extractor (the one the phone's player uses) does, so an MKV
 * with subtitles is read whole with that: picture, sound and subtitles over one link.
 */
internal interface TextReader {
    val trackCount: Int
    fun format(track: Int): MediaFormat
    fun select(track: Int)
    fun unselect(track: Int)
    fun seekTo(timeUs: Long)
    /** The time of the next sample in µs, or a negative number at the end. */
    val sampleTime: Long
    val sampleTrack: Int
    /** The next sample's flags (MediaExtractor.SAMPLE_FLAG_SYNC for a keyframe). */
    val sampleFlags: Int
    fun read(buffer: ByteBuffer): Int
    fun advance()
    fun release()
    /** The keyframe times the file lists (an MKV's cues), or null. */
    val keyframeTimesUs: LongArray? get() = null

    companion object {
        /** Android's own reader (MP4). */
        fun platform(url: String, headers: Map<String, String>): TextReader {
            val extractor = MediaExtractor().apply { setDataSource(url, headers) }
            return object : TextReader {
                override val trackCount get() = extractor.trackCount
                override fun format(track: Int): MediaFormat = extractor.getTrackFormat(track)
                override fun select(track: Int) = extractor.selectTrack(track)
                override fun unselect(track: Int) = extractor.unselectTrack(track)
                override fun seekTo(timeUs: Long) = extractor.seekTo(timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                override val sampleTime get() = extractor.sampleTime
                override val sampleTrack get() = extractor.sampleTrackIndex
                override val sampleFlags get() = extractor.sampleFlags
                override fun read(buffer: ByteBuffer) = extractor.readSampleData(buffer, 0)
                override fun advance() { extractor.advance() }
                override fun release() = extractor.release()
            }
        }

        /** Media3's reader (MKV, whose subtitle tracks Android's own reader leaves out). */
        fun media3(url: String, headers: Map<String, String>): TextReader {
            val userAgent = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
            val http = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(headers.filterKeys { !it.equals("User-Agent", true) })
                .apply { if (userAgent != null) setUserAgent(userAgent) }
            // Raw SubRip/SSA samples (which SubtitleText reads), not Media3's own parsed form.
            val extractor = MediaExtractorCompat(DefaultExtractorsFactory().setTextTrackTranscodingEnabled(false), http)
            extractor.setDataSource(Uri.parse(url), 0L)
            return object : TextReader {
                override val trackCount get() = extractor.trackCount
                override fun format(track: Int): MediaFormat = extractor.getTrackFormat(track)
                override fun select(track: Int) = extractor.selectTrack(track)
                override fun unselect(track: Int) = extractor.unselectTrack(track)
                override fun seekTo(timeUs: Long) = extractor.seekTo(timeUs, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
                override val sampleTime get() = extractor.sampleTime
                override val sampleTrack get() = extractor.sampleTrackIndex
                override val sampleFlags get() = extractor.sampleFlags
                override fun read(buffer: ByteBuffer) = extractor.readSampleData(buffer, 0)
                override fun advance() { extractor.advance() }
                override fun release() = extractor.release()
                // Media3 keeps the cues in its seek map, which MediaExtractorCompat doesn't hand out: read it there.
                override val keyframeTimesUs: LongArray? get() = runCatching {
                    val field = MediaExtractorCompat::class.java.declaredFields
                        .first { androidx.media3.extractor.SeekMap::class.java.isAssignableFrom(it.type) }
                    field.isAccessible = true
                    (field.get(extractor) as? androidx.media3.extractor.ChunkIndex)?.timesUs?.copyOf()
                }.getOrNull()
            }
        }

        /** Media3's own form of subtitle samples, when its extractor has already parsed them. */
        const val MEDIA3_CUES = "application/x-media3-cues"

        /** A Media3 cues sample as plain text and its length in µs, or null. */
        fun media3Cues(timeUs: Long, data: ByteArray): Pair<String, Long>? = runCatching {
            val cues = androidx.media3.extractor.text.CueDecoder().decode(timeUs, data, 0, data.size)
            val text = cues.cues.mapNotNull { it.text?.toString()?.takeIf { t -> t.isNotBlank() } }.joinToString("\n")
            text.takeIf { it.isNotBlank() }?.let { it to cues.durationUs }
        }.getOrNull()
    }
}
