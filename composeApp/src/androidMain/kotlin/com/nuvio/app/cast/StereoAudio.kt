package com.nuvio.app.cast

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteOrder

/**
 * Gives a Cast device stereo AAC for a live channel that sends 5.1 AAC or Dolby (AC-3 / E-AC-3). Each HLS segment
 * passes through here on its way from the provider: when its sound needs it, the sound is decoded (AAC by the
 * phone's own decoder, Dolby by the app's FFmpeg decoder), folded into stereo, encoded again as AAC and put back in
 * the segment; the picture is not touched. Segments that already have stereo AAC pass straight through.
 *
 * One per cast: the decoder and encoder carry on from one segment to the next, so the sound stays seamless.
 */
internal class StereoAudio {
    companion object {
        private const val TAG = "NuvioCast"

        /**
         * Moves the sound against the picture (ms, positive is later), for when they don't quite match on a device;
         * set from the cast screen, and used for every segment made from then on.
         */
        @Volatile var offsetMs: Int = 0

        /** Whether the sound now going to the Cast device is being made here (so moving it does something). */
        @Volatile var transcoding: Boolean = false
        private const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val TIMEOUT_US = 10_000L
        /** AAC encoders put this much silence (samples) in front; most say how much, this is the usual amount. */
        private const val DEFAULT_ENCODER_DELAY = 2048
    }

    private var decoder: MediaCodec? = null
    private var dolby: androidx.media3.decoder.ffmpeg.NuvioFfmpegAudio? = null
    private var codec: TsAudio.Codec? = null
    private var encoder: MediaCodec? = null
    private var sampleRateIndex = -1
    private var inputChannels = -1
    private var decodedChannels = 2
    private var lastInputPts = Long.MIN_VALUE
    private var track: TsAudio.Track? = null
    private val continuity = IntArray(1)
    private val pending = ArrayList<TsAudio.Frame>()
    private var failed = false
    private var encoderDelay = DEFAULT_ENCODER_DELAY
    private val recent = LinkedHashMap<String, ByteArray>()

    /** [segment] with stereo sound, or as it came when it has stereo already (or anything goes wrong). */
    @Synchronized
    fun process(key: String, segment: ByteArray): ByteArray {
        recent[key]?.let { return it }
        if (failed) return segment
        val parsed = TsAudio.parse(segment, track) ?: return segment
        if (!parsed.needsStereo) return segment
        track = parsed.track
        val result = runCatching {
            val frames = transcode(parsed)
            transcoding = true
            TsAudio.rebuild(segment, parsed, frames, continuity)
        }.getOrElse {
            Log.w(TAG, "Couldn't turn the ${parsed.codec} sound into stereo; sending it as it is", it)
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
        val rate = segment.sampleRate
        val rateIndex = if (segment.codec == TsAudio.Codec.AAC) segment.sampleRateIndex else TsAudio.SAMPLE_RATES.indexOf(rate)
        // A new channel, a jump in time or another sound format: start over.
        val jumped = lastInputPts != Long.MIN_VALUE && (first.pts < lastInputPts - 90_000L || first.pts > lastInputPts + 5 * 90_000L)
        if (encoder == null || segment.codec != codec || channels != inputChannels || rateIndex != sampleRateIndex || jumped) {
            release()
            start(segment.codec, first.bytes, channels, rate, rateIndex)
            Log.i(TAG, "Sound is ${segment.codec} at $rate Hz; sending stereo AAC to the Cast device")
        }
        if (segment.codec != TsAudio.Codec.AAC) return transcodeDolby(segment)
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

    /** Dolby: FFmpeg decodes (and folds to stereo), the phone's encoder makes AAC of it. */
    private fun transcodeDolby(segment: TsAudio.Segment): List<TsAudio.Frame> {
        val dec = dolby!!
        for (frame in segment.frames) {
            for ((timeUs, pcm) in dec.decode(frame.bytes, frame.pts * 100 / 9)) {
                encode(TsAudio.downmix(pcm, dec.channels), timeUs)
            }
            lastInputPts = frame.pts
        }
        drainEncoder()
        val out = ArrayList(pending)
        pending.clear()
        return out
    }

    private fun start(codec: TsAudio.Codec, firstFrame: ByteArray, channels: Int, rate: Int, rateIndex: Int) {
        require(rateIndex >= 0) { "Unsupported sample rate $rate" }
        this.codec = codec
        if (codec != TsAudio.Codec.AAC) {
            val mime = if (codec == TsAudio.Codec.AC3) "audio/ac3" else "audio/eac3"
            check(androidx.media3.decoder.ffmpeg.NuvioFfmpegAudio.isAvailable(mime)) { "No FFmpeg decoder for $mime" }
            dolby = androidx.media3.decoder.ffmpeg.NuvioFfmpegAudio(mime, rate, channels)
            startEncoder(rate)
            inputChannels = channels
            sampleRateIndex = rateIndex
            lastInputPts = Long.MIN_VALUE
            return
        }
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
        startEncoder(rate)
        inputChannels = channels
        decodedChannels = channels
        sampleRateIndex = rateIndex
        lastInputPts = Long.MIN_VALUE
    }

    private fun startEncoder(rate: Int) {
        val encoderFormat = MediaFormat.createAudioFormat(MIME, rate, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        encoder = MediaCodec.createEncoderByType(MIME).apply {
            configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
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
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // The encoder's own silence at the start: the sound it encodes comes out that much later.
                val format = enc.outputFormat
                if (format.containsKey("encoder-delay")) encoderDelay = format.getInteger("encoder-delay")
                Log.i(TAG, "AAC encoder delay: $encoderDelay samples")
                continue
            }
            if (index < 0) break
            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                val buffer = enc.getOutputBuffer(index)!!
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                val raw = ByteArray(info.size)
                buffer.get(raw)
                val frame = TsAudio.adtsHeader(raw.size, sampleRateIndex, 2) + raw
                // The encoder's reported delay is only logged: moving the sound back by it made the Shield worse (tested
                // in 3.3), so its timestamps already account for it. Only the user's own correction is applied.
                val pts = info.presentationTimeUs * 9 / 100 + offsetMs * 90L
                pending += TsAudio.Frame(pts, frame)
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
        dolby?.release()
        dolby = null
        decoder = null
        encoder = null
        codec = null
        pending.clear()
        lastInputPts = Long.MIN_VALUE
    }
}
