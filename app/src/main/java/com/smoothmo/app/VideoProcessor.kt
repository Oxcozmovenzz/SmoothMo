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
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.RandomAccessFile

class Options(
    val curve: SpeedCurve,
    val startSec: Double,
    val endSec: Double,
    val fps: Int,
    val shortSide: Int,
    val motionBlur: Boolean,
    val inputFps: Double,      // 0 = use the file's timestamps
    val sensitivity: Int,
    val blendMode: Int,
    val bpm: Int,
    val loops: Int,
    val shake: Boolean,
)

/** Streams the clip: decode two frames at a time, interpolate, encode. */
class VideoProcessor(private val context: Context) {
    @Volatile var cancelled = false

    fun process(uri: Uri, o: Options, out: File, progress: (Int) -> Unit) {
        val cacheFile = File(context.cacheDir, "frames.yuv")
        var cache: FrameCache? = null
        var writer: Writer? = null
        var interp: FlowInterpolator? = null
        try {
            // pass 1: decode the selected part to storage, so it can be played in any direction
            val reader = Reader(context, uri, o.startSec) { cancelled }
            var w = 0
            var h = 0
            val rotation: Int
            try {
                var previous: Frame? = null
                var origin = 0.0
                while (!cancelled) {
                    var f = reader.next() ?: break
                    if (previous == null) {
                        val scale = minOf(1.0, o.shortSide.toDouble() / minOf(reader.width, reader.height))
                        w = (reader.width * scale).toInt() / 2 * 2
                        h = (reader.height * scale).toInt() / 2 * 2
                        origin = f.time
                        cache = FrameCache(cacheFile, w, h)
                    }
                    f = resize(f, w, h)
                    f.time -= origin
                    // phone clips often repeat a frame, which looks like a stutter in slow motion
                    if (previous == null || !same(previous, f)) {
                        check(context.cacheDir.usableSpace > 300_000_000L) { "Not enough free storage. Select a shorter part." }
                        // Twixtor's "input frame rate": space the real frames evenly
                        val stamp = f.time
                        if (o.inputFps > 0) f.time = cache!!.size / o.inputFps
                        cache!!.add(f)
                        f.time = stamp
                        previous?.release()
                        previous = f
                    } else f.release()
                    val done = previous!!.time / (o.endSec - o.startSec)
                    progress((done * 20).toInt().coerceIn(0, 20))
                    if (done >= 1.0) break
                }
                previous?.release()
                rotation = reader.rotation
            } finally {
                reader.release()
            }
            if (cancelled) return
            val frames = cache ?: error("No frames in the selected part")
            check(frames.size >= 2) { "The selected part has no movement or is too short" }

            // pass 2: render the time map
            val flow = FlowInterpolator(w, h, o.sensitivity, o.blendMode).also { interp = it }
            val enc = Writer(out, w, h, o.fps, rotation).also { writer = it }
            val length = minOf(o.endSec - o.startSec, frames.time(frames.size - 1))
            val microwave = o.curve.motion == Motion.MICROWAVE
            val times = if (microwave) o.curve.microwaveMap(length, o.fps, o.bpm, o.loops)
            else o.curve.timeMap(length, o.fps)
            val perBeat = times.size / o.loops
            val frame = blank(w, h)
            val sample = blank(w, h)
            var pair = -1

            for ((i, s) in times.withIndex()) {
                if (cancelled) break
                val n = frames.indexBefore(s)
                val span = (frames.time(n + 1) - frames.time(n)).coerceAtLeast(1e-6)
                val step = kotlin.math.abs(times[(i + 1) % times.size] - s).coerceAtMost(length / 3)

                if (o.motionBlur && step > span) {
                    // very fast section: smear the real frames passed during the shutter
                    for (k in 0 until 5) {
                        val at = (s + (k - 2) * step / 8).coerceIn(0.0, length)
                        val f = frames.get(frames.indexBefore(at))
                        if (k == 0) flow.copy(f, frame) else mix(frame, f, 1.0 / (k + 1))
                    }
                } else {
                    val a = frames.get(n)
                    val b = frames.get(n + 1)
                    if (n != pair) { flow.setPair(a, b); pair = n }
                    val t = ((s - a.time) / span).coerceIn(0.0, 1.0)
                    if (o.motionBlur) {
                        val d = step / span / 4
                        flow.render(a, b, (t - d).coerceIn(0.0, 1.0), frame)
                        flow.render(a, b, t, sample)
                        mix(frame, sample, 0.5)
                        flow.render(a, b, (t + d).coerceIn(0.0, 1.0), sample)
                        mix(frame, sample, 1.0 / 3)
                    } else flow.render(a, b, t, frame)
                }

                if (microwave && o.shake) {
                    // zoom punch and spin that follow the speed spikes
                    val u = (i % perBeat).toDouble() / perBeat
                    val speed = (step / length * perBeat / 6).coerceIn(0.0, 1.0)
                    val angle = 5.0 * speed * if (u < 0.5) 1 else -1
                    zoomSpin(frame, sample, angle, 1.0 + 0.18 * speed)
                    enc.write(sample, i)
                } else enc.write(frame, i)
                progress(20 + (i + 1) * 80 / times.size)
            }
            enc.finish()
            frame.release(); sample.release()
        } finally {
            interp?.release()
            writer?.release()
            cache?.close()
            cacheFile.delete()
        }
    }

    /** Mirrored edges so zooming and spinning never show black borders. */
    private fun zoomSpin(src: Frame, dst: Frame, angle: Double, zoom: Double) {
        for ((from, to) in listOf(src.y to dst.y, src.u to dst.u, src.v to dst.v)) {
            val m = Imgproc.getRotationMatrix2D(Point(from.cols() / 2.0, from.rows() / 2.0), angle, zoom)
            Imgproc.warpAffine(from, to, m, from.size(), Imgproc.INTER_LINEAR, Core.BORDER_REFLECT_101)
            m.release()
        }
    }

    private fun same(a: Frame, b: Frame): Boolean {
        val diff = Mat()
        Core.absdiff(a.y, b.y, diff)
        val mean = Core.mean(diff).`val`[0]
        diff.release()
        return mean < 0.3
    }

    /** Raw frames on disk, with the last few kept in memory. */
    private inner class FrameCache(file: File, private val w: Int, private val h: Int) {
        private val disk = RandomAccessFile(file, "rw").apply { setLength(0) }
        private val times = ArrayList<Double>()
        private val recent = LinkedHashMap<Int, Frame>(8, 0.75f, true)
        private val luma = ByteArray(w * h)
        private val chroma = ByteArray(w * h / 4)
        private val bytes = w * h * 3L / 2
        val size get() = times.size

        fun time(i: Int) = times[i]

        fun add(f: Frame) {
            disk.seek(times.size * bytes)
            f.y.get(0, 0, luma); disk.write(luma)
            f.u.get(0, 0, chroma); disk.write(chroma)
            f.v.get(0, 0, chroma); disk.write(chroma)
            times.add(f.time)
        }

        /** Index of the frame at or before t, always leaving one frame after it. */
        fun indexBefore(t: Double): Int {
            val i = times.binarySearch(t)
            return (if (i >= 0) i else -i - 2).coerceIn(0, times.size - 2)
        }

        fun get(i: Int): Frame = recent[i] ?: blank(w, h).also { f ->
            disk.seek(i * bytes)
            disk.readFully(luma); f.y.put(0, 0, luma)
            disk.readFully(chroma); f.u.put(0, 0, chroma)
            disk.readFully(chroma); f.v.put(0, 0, chroma)
            f.time = times[i]
            recent[i] = f
            if (recent.size > 4) {
                val oldest = recent.keys.first()
                recent.remove(oldest)!!.release()
            }
        }

        fun close() {
            recent.values.forEach { it.release() }
            recent.clear()
            disk.close()
        }
    }
}

internal fun mix(into: Frame, other: Frame, weight: Double) {
    Core.addWeighted(into.y, 1 - weight, other.y, weight, 0.0, into.y)
    Core.addWeighted(into.u, 1 - weight, other.u, weight, 0.0, into.u)
    Core.addWeighted(into.v, 1 - weight, other.v, weight, 0.0, into.v)
}

internal fun blank(w: Int, h: Int) = Frame(
    Mat(h, w, CvType.CV_8UC1), Mat(h / 2, w / 2, CvType.CV_8UC1), Mat(h / 2, w / 2, CvType.CV_8UC1)
)

internal fun resize(f: Frame, w: Int, h: Int): Frame {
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

internal class Reader(
    context: Context, uri: Uri, private val startSec: Double, private val cancelled: () -> Boolean,
) {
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
        while (!outputDone && !cancelled()) {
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

internal class Writer(out: File, private val w: Int, private val h: Int, private val fps: Int, rotation: Int) {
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
