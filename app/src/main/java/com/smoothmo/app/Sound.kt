package com.smoothmo.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** 16 bit sound, channels interleaved. */
class Pcm(val data: ShortArray, val rate: Int, val channels: Int) {
    val length get() = data.size / channels
}

/** Makes the clip's sound follow the same speed changes as the picture. */
object Sound {
    /**
     * map = the source time in seconds (from `start`) at every millisecond of the output.
     * Returns without changing the video if the source has no sound.
     */
    fun add(context: Context, source: Uri, start: Double, end: Double, map: DoubleArray, video: File, cancelled: () -> Boolean) {
        val pcm = read(context, source, start, end, cancelled) ?: return
        if (cancelled()) return
        write(video, retime(pcm, map))
    }

    fun retime(p: Pcm, map: DoubleArray): Pcm {
        val n = ((map.size - 1) / 1000.0 * p.rate).toInt()
        val out = ShortArray(n * p.channels)
        var before = map[0] * p.rate
        for (i in 0 until n) {
            val ms = i * 1000.0 / p.rate
            val k = ms.toInt().coerceAtMost(map.size - 2)
            val at = (map[k] + (map[k + 1] - map[k]) * (ms - k)) * p.rate
            // nearly frozen sound is only a hum, so it fades out
            val gain = if (i == 0) 1.0 else minOf(1.0, abs(at - before) * 5)
            before = at
            val j = at.toInt().coerceIn(0, maxOf(0, p.length - 2))
            val f = (at - j).coerceIn(0.0, 1.0)
            for (c in 0 until p.channels) {
                val a = p.data[j * p.channels + c]
                val b = p.data[minOf(j + 1, p.length - 1) * p.channels + c]
                out[i * p.channels + c] = ((a + (b - a) * f) * gain).toInt().toShort()
            }
        }
        return Pcm(out, p.rate, p.channels)
    }

    private fun read(context: Context, uri: Uri, start: Double, end: Double, cancelled: () -> Boolean): Pcm? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { decoder = it }
            codec.configure(format, null, null, 0)
            codec.start()
            extractor.seekTo((start * 1e6).toLong(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val chunks = ArrayList<ShortArray>()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var quiet = 0
            while (!cancelled() && quiet < 500) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0 || extractor.sampleTime > end * 1e6) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
                if (o < 0) { quiet++; continue }
                quiet = 0
                if (info.size > 0) {
                    val buffer = codec.getOutputBuffer(o)!!
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val samples = ShortArray(info.size / 2)
                    buffer.order(ByteOrder.nativeOrder()).asShortBuffer().get(samples)
                    // drop what comes before the selected part
                    val skip = ((start - info.presentationTimeUs / 1e6) * rate).toInt().coerceIn(0, samples.size / channels)
                    chunks.add(samples.copyOfRange(skip * channels, samples.size))
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
            val keep = minOf(2, channels)
            val frames = minOf(chunks.sumOf { it.size } / channels, ((end - start) * rate).toInt())
            if (frames < 2) return null
            val data = ShortArray(frames * keep)
            var at = 0
            for (chunk in chunks) {
                var i = 0
                while (i + channels <= chunk.size && at < frames) {
                    for (c in 0 until keep) data[at * keep + c] = chunk[i + c]
                    i += channels
                    at++
                }
            }
            return Pcm(data, rate, keep)
        } finally {
            decoder?.let { runCatching { it.stop() }; it.release() }
            extractor.release()
        }
    }

    private class Packet(val data: ByteArray, val time: Long, val flags: Int)

    /** Encodes the sound and puts it next to the video's picture track. */
    fun write(video: File, sound: Pcm) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sound.rate, sound.channels)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 96_000 * sound.channels)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val packets = ArrayList<Packet>()
        var encoded: MediaFormat? = null
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            val info = MediaCodec.BufferInfo()
            var sent = 0
            var inputDone = false
            while (true) {
                if (!inputDone) {
                    val i = encoder.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val buffer = encoder.getInputBuffer(i)!!.order(ByteOrder.nativeOrder())
                        val n = minOf(buffer.capacity() / 2 / sound.channels, 4096, sound.length - sent)
                        val time = sent * 1_000_000L / sound.rate
                        if (n <= 0) {
                            encoder.queueInputBuffer(i, 0, 0, time, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            buffer.asShortBuffer().put(sound.data, sent * sound.channels, n * sound.channels)
                            encoder.queueInputBuffer(i, 0, n * sound.channels * 2, time, 0)
                            sent += n
                        }
                    }
                }
                val o = encoder.dequeueOutputBuffer(info, 5000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) encoded = encoder.outputFormat
                if (o < 0) continue
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val data = ByteArray(info.size)
                    encoder.getOutputBuffer(o)!!.apply { position(info.offset) }.get(data)
                    packets.add(Packet(data, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()))
                }
                encoder.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } finally {
            runCatching { encoder.stop() }
            encoder.release()
        }
        merge(video, encoded ?: error("Could not encode the sound"), packets)
    }

    private fun merge(video: File, sound: MediaFormat, packets: List<Packet>) {
        val meta = MediaMetadataRetriever()
        meta.setDataSource(video.path)
        val rotation = meta.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
        meta.release()
        val out = File(video.path + ".sound.mp4")
        val extractor = MediaExtractor()
        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            extractor.setDataSource(video.path)
            val picture = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
            }
            extractor.selectTrack(picture)
            val v = muxer.addTrack(extractor.getTrackFormat(picture))
            val a = muxer.addTrack(sound)
            muxer.setOrientationHint(rotation)
            muxer.start()
            val buffer = ByteBuffer.allocate(8 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val n = extractor.readSampleData(buffer, 0)
                if (n < 0) break
                val key = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, n, extractor.sampleTime, key)
                muxer.writeSampleData(v, buffer, info)
                extractor.advance()
            }
            for (p in packets) {
                info.set(0, p.data.size, p.time, p.flags)
                muxer.writeSampleData(a, ByteBuffer.wrap(p.data), info)
            }
            muxer.stop()
        } finally {
            extractor.release()
            runCatching { muxer.release() }
        }
        check(out.renameTo(video)) { "Could not save the sound" }
    }
}
