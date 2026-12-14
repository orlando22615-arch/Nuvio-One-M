package com.nuvio.app.cast

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteOrder

/**
 * Gives a Cast device stereo sound for a live channel that sends 5.1 AAC. Each HLS segment passes through here on its
 * way from the provider: when its sound has more than two channels, the sound is decoded, folded into stereo and
 * encoded again as AAC, and put back in the segment; the picture is not touched. Segments that already have stereo
 * pass straight through.
 *
 * One per cast: the decoder and encoder carry on from one segment to the next, so the sound stays seamless.
 */
internal class StereoAudio {
    private companion object {
        const val TAG = "NuvioCast"
        const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        const val TIMEOUT_US = 10_000L
    }

    private var decoder: MediaCodec? = null
    private var encoder: MediaCodec? = null
    private var sampleRateIndex = -1
    private var inputChannels = -1
    private var decodedChannels = 2
    private var lastInputPts = Long.MIN_VALUE
    private var audioPid: Int? = null
    private val continuity = IntArray(1)
    private val pending = ArrayList<TsAudio.Frame>()
    private var failed = false
    private val recent = LinkedHashMap<String, ByteArray>()

    /** [segment] with stereo sound, or as it came when it has stereo already (or anything goes wrong). */
    @Synchronized
    fun process(key: String, segment: ByteArray): ByteArray {
        recent[key]?.let { return it }
        if (failed) return segment
        val parsed = TsAudio.parse(segment, audioPid) ?: return segment
        if (parsed.channels <= 2) return segment
        audioPid = parsed.audioPid
        val result = runCatching {
            val frames = transcode(parsed)
            TsAudio.rebuild(segment, parsed, frames, continuity)
        }.getOrElse {
            Log.w(TAG, "Couldn't turn the ${parsed.channels}-channel sound into stereo; sending it as it is", it)
            failed = true
            release()
            segment
        }
        recent[key] = result
        while (recent.size > 2) recent.remove(recent.keys.first())
        return result
    }

    private fun transcode(segment: TsAudio.Segment): List<TsAudio.Frame> {
        val first = segment.frames.first()
        val channels = segment.channels
        val rateIndex = segment.sampleRateIndex
        // A new channel, a jump in time or another sound format: start over.
        val jumped = lastInputPts != Long.MIN_VALUE && (first.pts < lastInputPts - 90_000L || first.pts > lastInputPts + 5 * 90_000L)
        if (decoder == null || channels != inputChannels || rateIndex != sampleRateIndex || jumped) {
            release()
            start(first.bytes, channels, rateIndex)
            Log.i(TAG, "Sound is $channels channels at ${TsAudio.SAMPLE_RATES.getOrElse(rateIndex) { 0 }} Hz; sending stereo to the Cast device")
        }
        val dec = decoder!!
        for (frame in segment.frames) {
            val header = TsAudio.headerSize(frame.bytes)
            val size = frame.bytes.size - header
            var queued = false
            while (!queued) {
                val index = dec.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) {
                    val buffer = dec.getInputBuffer(index)!!
                    buffer.clear()
                    buffer.put(frame.bytes, header, size)
                    dec.queueInputBuffer(index, 0, size, frame.pts * 100 / 9, 0)
                    queued = true
                }
                drain(0)
            }
            lastInputPts = frame.pts
        }
        // Let what's still inside come out; the rest follows with the next segment.
        repeat(3) { drain(TIMEOUT_US) }
        val out = ArrayList(pending)
        pending.clear()
        return out
    }

    private fun start(firstFrame: ByteArray, channels: Int, rateIndex: Int) {
        val rate = TsAudio.SAMPLE_RATES.getOrElse(rateIndex) { 48000 }
        val profile = ((firstFrame[2].toInt() and 0xC0) ushr 6) + 1
        val config = byteArrayOf(
            ((profile shl 3) or (rateIndex ushr 1)).toByte(),
            (((rateIndex and 1) shl 7) or (channels shl 3)).toByte(),
        )
        val decoderFormat = MediaFormat.createAudioFormat(MIME, rate, channels).apply {
            setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(config))
            // Newer decoders can fold the channels into stereo themselves; others give all of them, which is handled below.
            setInteger("max-output-channel-count", 2)
        }
        decoder = MediaCodec.createDecoderByType(MIME).apply {
            configure(decoderFormat, null, null, 0)
            start()
        }
        val encoderFormat = MediaFormat.createAudioFormat(MIME, rate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        encoder = MediaCodec.createEncoderByType(MIME).apply {
            configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        inputChannels = channels
        decodedChannels = channels
        sampleRateIndex = rateIndex
        lastInputPts = Long.MIN_VALUE
    }

    /** Moves decoded sound into the encoder, and encoded sound into [pending]. */
    private fun drain(timeoutUs: Long) {
        val dec = decoder ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = dec.dequeueOutputBuffer(info, timeoutUs)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                    decodedChannels = dec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                index >= 0 -> {
                    val buffer = dec.getOutputBuffer(index)!!
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val samples = ShortArray(info.size / 2)
                    buffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(samples)
                    val pts = info.presentationTimeUs
                    dec.releaseOutputBuffer(index, false)
                    if (samples.isNotEmpty()) encode(TsAudio.downmix(samples, decodedChannels), pts)
                }
                else -> break
            }
        }
        drainEncoder()
    }

    private fun encode(stereo: ShortArray, ptsUs: Long) {
        val enc = encoder ?: return
        val rate = TsAudio.SAMPLE_RATES.getOrElse(sampleRateIndex) { 48000 }
        var offset = 0
        while (offset < stereo.size) {
            val index = enc.dequeueInputBuffer(TIMEOUT_US)
            if (index < 0) {
                drainEncoder()
                continue
            }
            val buffer = enc.getInputBuffer(index)!!
            buffer.clear()
            val count = minOf(stereo.size - offset, buffer.capacity() / 2) and 1.inv()
            buffer.order(ByteOrder.nativeOrder()).asShortBuffer().put(stereo, offset, count)
            val time = ptsUs + (offset / 2) * 1_000_000L / rate
            enc.queueInputBuffer(index, 0, count * 2, time, 0)
            offset += count
            drainEncoder()
        }
    }

    private fun drainEncoder() {
        val enc = encoder ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val index = enc.dequeueOutputBuffer(info, 0)
            if (index < 0) break
            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                val buffer = enc.getOutputBuffer(index)!!
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val raw = ByteArray(info.size)
                buffer.get(raw)
                val frame = TsAudio.adtsHeader(raw.size, sampleRateIndex, 2) + raw
                pending += TsAudio.Frame(info.presentationTimeUs * 9 / 100, frame)
            }
            enc.releaseOutputBuffer(index, false)
        }
    }

    @Synchronized
    fun release() {
        runCatching { decoder?.stop() }
        runCatching { decoder?.release() }
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        decoder = null
        encoder = null
        pending.clear()
        lastInputPts = Long.MIN_VALUE
    }
}
