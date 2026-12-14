package androidx.media3.decoder.ffmpeg

import androidx.media3.common.C
import androidx.media3.common.Format
import java.nio.ByteOrder

/**
 * The app's own FFmpeg audio decoder (the one the player uses for Dolby), opened outside the player so casting can
 * turn Dolby (AC-3 / E-AC-3) sound into PCM. It lives in this package because media3 keeps the decoder class
 * package-private. FFmpeg folds the channels into stereo itself.
 */
class NuvioFfmpegAudio(mimeType: String, sampleRate: Int, channelCount: Int) {
    private val decoder: FfmpegAudioDecoder

    init {
        val format = Format.Builder()
            .setSampleMimeType(mimeType)
            .setSampleRate(sampleRate)
            .setChannelCount(channelCount)
            .build()
        decoder = FfmpegAudioDecoder(format, 16, 16, 8 * 1024, 2, null, C.ENCODING_PCM_16BIT)
    }

    /** Channels in what comes out (2 once FFmpeg has folded them). */
    val channels: Int get() = decoder.channelCount.takeIf { it > 0 } ?: 2

    /** Decodes one frame; returns the PCM (16-bit, interleaved) that is ready, with its time in microseconds. */
    fun decode(frame: ByteArray, timeUs: Long): List<Pair<Long, ShortArray>> {
        val out = ArrayList<Pair<Long, ShortArray>>()
        var input = decoder.dequeueInputBuffer()
        while (input == null) {
            drain(out)
            Thread.sleep(2)
            input = decoder.dequeueInputBuffer()
        }
        input.ensureSpaceForWrite(frame.size)
        input.data!!.put(frame)
        input.timeUs = timeUs
        input.flip()
        decoder.queueInputBuffer(input)
        // Give the decoder's own thread a moment, then take what it has.
        repeat(20) {
            if (drain(out)) return out
            Thread.sleep(1)
        }
        return out
    }

    private fun drain(out: MutableList<Pair<Long, ShortArray>>): Boolean {
        var any = false
        while (true) {
            val buffer = decoder.dequeueOutputBuffer() ?: break
            val data = buffer.data
            if (data != null && data.remaining() > 0) {
                val samples = ShortArray(data.remaining() / 2)
                data.order(ByteOrder.nativeOrder()).asShortBuffer().get(samples)
                out += buffer.timeUs to samples
                any = true
            }
            buffer.release()
        }
        return any
    }

    fun release() {
        runCatching { decoder.release() }
    }

    companion object {
        fun isAvailable(mimeType: String): Boolean = runCatching { FfmpegLibrary.supportsFormat(mimeType) }.getOrDefault(false)
    }
}
