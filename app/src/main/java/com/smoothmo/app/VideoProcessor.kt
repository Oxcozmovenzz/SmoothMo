package com.smoothmo.app

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File

class Options(
    val curve: SpeedCurve,
    val startSec: Double,
    val endSec: Double,
    val fps: Int,
    val shortSide: Int,
    val motionBlur: Boolean,
)

/** Streams the clip: decode two frames at a time, interpolate, encode. */
class VideoProcessor(private val context: Context) {
    @Volatile var cancelled = false

    fun process(uri: Uri, o: Options, out: File, progress: (Int) -> Unit) {
        val reader = Reader(uri, o.startSec)
        var writer: Writer? = null
        var interp: FlowInterpolator? = null
        try {
            var a = reader.next() ?: error("No frames in the selected part")
            var b = reader.next() ?: error("The selected part is too short")
            val scale = minOf(1.0, o.shortSide.toDouble() / minOf(reader.width, reader.height))
            val w = (reader.width * scale).toInt() / 2 * 2
            val h = (reader.height * scale).toInt() / 2 * 2
            a = resize(a, w, h)
            b = resize(b, w, h)

            val flow = FlowInterpolator(w, h).also { interp = it }
            val enc = Writer(out, w, h, o.fps, reader.rotation).also { writer = it }
            val origin = a.time
            val times = o.curve.timeMap(o.endSec - o.startSec, o.fps)
            val frame = blank(w, h)
            val sample = blank(w, h)
            flow.setPair(a, b)

            for ((i, s) in times.withIndex()) {
                if (cancelled) break
                val target = origin + s
                var moved = false
                var ended = false
                while (target > b.time) {
                    val n = reader.next()
                    if (n == null) { ended = true; break }
                    a.release()
                    a = b
                    b = resize(n, w, h)
                    moved = true
                }
                if (ended) break
                if (moved) flow.setPair(a, b)
                val span = (b.time - a.time).coerceAtLeast(1e-6)
                val t = ((target - a.time) / span).coerceIn(0.0, 1.0)

                if (o.motionBlur) {
                    // average 3 samples across half a frame of shutter time
                    val step = o.curve.speedAt((s / (o.endSec - o.startSec)).toFloat()) / o.fps / span / 4
                    flow.render(a, b, (t - step).coerceIn(0.0, 1.0), frame)
                    flow.render(a, b, t, sample)
                    mix(frame, sample, 0.5)
                    flow.render(a, b, (t + step).coerceIn(0.0, 1.0), sample)
                    mix(frame, sample, 1.0 / 3)
                } else flow.render(a, b, t, frame)

                enc.write(frame, i)
                progress((i + 1) * 100 / times.size)
            }
            enc.finish()
            a.release(); b.release(); frame.release(); sample.release()
        } finally {
            interp?.release()
            writer?.release()
            reader.release()
        }
    }

    private fun mix(into: Frame, other: Frame, weight: Double) {
        Core.addWeighted(into.y, 1 - weight, other.y, weight, 0.0, into.y)
        Core.addWeighted(into.u, 1 - weight, other.u, weight, 0.0, into.u)
        Core.addWeighted(into.v, 1 - weight, other.v, weight, 0.0, into.v)
    }

    private fun blank(w: Int, h: Int) = Frame(
        Mat(h, w, CvType.CV_8UC1), Mat(h / 2, w / 2, CvType.CV_8UC1), Mat(h / 2, w / 2, CvType.CV_8UC1)
    )

    private fun resize(f: Frame, w: Int, h: Int): Frame {
        if (f.y.cols() == w && f.y.rows() == h) return f
        val r = blank(w, h)
        Imgproc.resize(f.y, r.y, r.y.size(), 0.0, 0.0, Imgproc.INTER_AREA)
        val c = Size((w / 2).toDouble(), (h / 2).toDouble())
        Imgproc.resize(f.u, r.u, c, 0.0, 0.0, Imgproc.INTER_AREA)
        Imgproc.resize(f.v, r.v, c, 0.0, 0.0, Imgproc.INTER_AREA)
        r.time = f.time
        f.release()
        return r
    }

    private inner class Reader(uri: Uri, private val startSec: Double) {
        private val extractor = MediaExtractor()
        private val decoder: MediaCodec
        private val info = MediaCodec.BufferInfo()
        private var inputDone = false
        private var outputDone = false
        var width = 0
        var height = 0
        val rotation: Int

        init {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
            } ?: error("No video track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            decoder.configure(format, null, null, 0)
            decoder.start()
            extractor.seekTo((startSec * 1e6).toLong(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }

        fun next(): Frame? {
            while (!outputDone && !cancelled) {
                if (!inputDone) {
                    val i = decoder.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val n = extractor.readSampleData(decoder.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = decoder.dequeueOutputBuffer(info, 5000)
                if (o < 0) continue
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                val time = info.presentationTimeUs / 1e6
                var frame: Frame? = null
                if (info.size > 0 && time >= startSec - 0.001) {
                    decoder.getOutputImage(o)!!.use { frame = read(it) }
                    frame!!.time = time
                }
                decoder.releaseOutputBuffer(o, false)
                frame?.let { return it }
            }
            return null
        }

        private fun read(img: Image): Frame {
            val crop = img.cropRect
            width = crop.width() / 2 * 2
            height = crop.height() / 2 * 2
            fun plane(n: Int): Mat {
                val p = img.planes[n]
                val div = if (n == 0) 1 else 2
                val pw = width / div
                val ph = height / div
                val data = ByteArray(pw * ph)
                val row = ByteArray((pw - 1) * p.pixelStride + 1)
                val buf = p.buffer
                for (y in 0 until ph) {
                    buf.position((y + crop.top / div) * p.rowStride + (crop.left / div) * p.pixelStride)
                    if (p.pixelStride == 1) { buf.get(data, y * pw, pw); continue }
                    buf.get(row)
                    for (x in 0 until pw) data[y * pw + x] = row[x * p.pixelStride]
                }
                return Mat(ph, pw, CvType.CV_8UC1).also { it.put(0, 0, data) }
            }
            return Frame(plane(0), plane(1), plane(2))
        }

        fun release() {
            runCatching { decoder.stop() }
            decoder.release()
            extractor.release()
        }
    }

    private class Writer(out: File, private val w: Int, private val h: Int, private val fps: Int, rotation: Int) {
        private val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        private val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        private val info = MediaCodec.BufferInfo()
        private var track = -1
        private var frames = 0

        init {
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            f.setInteger(MediaFormat.KEY_BIT_RATE, (w.toLong() * h * fps / 5).toInt())
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            muxer.setOrientationHint(rotation)
        }

        private fun inputIndex(): Int {
            while (true) {
                val i = encoder.dequeueInputBuffer(5000)
                if (i >= 0) return i
                drain(false)
            }
        }

        fun write(frame: Frame, index: Int) {
            val i = inputIndex()
            val img = encoder.getInputImage(i)!!
            listOf(frame.y, frame.u, frame.v).forEachIndexed { n, m ->
                val p = img.planes[n]
                val data = ByteArray(m.cols() * m.rows())
                m.get(0, 0, data)
                val buf = p.buffer
                for (y in 0 until m.rows()) {
                    if (p.pixelStride == 1) {
                        buf.position(y * p.rowStride)
                        buf.put(data, y * m.cols(), m.cols())
                    } else for (x in 0 until m.cols()) {
                        buf.put(y * p.rowStride + x * p.pixelStride, data[y * m.cols() + x])
                    }
                }
            }
            encoder.queueInputBuffer(i, 0, w * h * 3 / 2, index * 1_000_000L / fps, 0)
            frames++
            drain(false)
        }

        fun finish() {
            val i = inputIndex()
            encoder.queueInputBuffer(i, 0, 0, frames * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
            check(track >= 0) { "Encoder produced no video" }
            muxer.stop()
        }

        private fun drain(toEnd: Boolean) {
            while (true) {
                val o = encoder.dequeueOutputBuffer(info, if (toEnd) 10000 else 0)
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (toEnd) continue else return
                }
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                } else if (o >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        muxer.writeSampleData(track, encoder.getOutputBuffer(o)!!, info)
                    }
                    encoder.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }

        fun release() {
            runCatching { encoder.stop() }
            encoder.release()
            runCatching { muxer.release() }
        }
    }
}
