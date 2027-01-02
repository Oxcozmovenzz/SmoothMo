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
import java.io.RandomAccessFile
import kotlin.math.abs

class Options(
    val remap: Remap,
    val outSeconds: Double,
    val startSec: Double,
    val endSec: Double,
    val fps: Int,
    val shortSide: Int,
    val inputFps: Double,      // 0 = use the file's timestamps
    val vectors: Int,
    val interp: Int,
    val sensitivity: Int,
    val imagePrep: Boolean,
    val dedupe: Boolean = true,
    val blur: Float = 0f,      // motion blur shutter, negative trails forward
    val sound: Boolean = false, // keep the sound, following the same speed changes
)

/** Streams the clip: cache the frames, interpolate, encode. */
class VideoProcessor(private val context: Context) {
    @Volatile var cancelled = false

    fun process(uri: Uri, o: Options, out: File, progress: (Int) -> Unit) {
        val cacheFile = File(context.cacheDir, "frames.yuv")
        var cache: FrameCache? = null
        var writer: Writer? = null
        var interp: FlowInterpolator? = null
        var source: Source? = null
        var a: Frame? = null
        var b: Frame? = null
        try {
            val src = Source(uri, o).also { source = it }
            // a remap that only moves forward can be rendered while decoding, with no length limit from storage
            val order = o.remap.timeMap(1.0, o.outSeconds, o.fps)
            val streaming = o.inputFps == 0.0 && (1 until order.size).all { order[it] >= order[it - 1] }
            var length = o.endSec - o.startSec
            val first = src.next() ?: error("No frames in the selected part")
            if (streaming) {
                a = first
                b = src.next() ?: error("The selected part is too short")
            } else {
                // pass 1: decode the selected part to storage, so it can be played in any direction
                val frames = FrameCache(cacheFile, src.w, src.h).also { cache = it }
                var f: Frame? = first
                while (f != null && !cancelled) {
                    check(context.cacheDir.usableSpace > 300_000_000L) { "Not enough free storage. Select a shorter part." }
                    val done = f.time / length
                    // Twixtor's "input frame rate": space the real frames evenly
                    if (o.inputFps > 0) f.time = frames.size / o.inputFps
                    frames.add(f)
                    f.release()
                    progress((done * 20).toInt().coerceIn(0, 20))
                    if (done >= 1.0) break
                    f = src.next()
                }
                if (cancelled) return
                check(frames.size >= 2) { "The selected part has no movement or is too short" }
                length = minOf(length, frames.time(frames.size - 1))
            }
            val rotation = src.rotation
            val w = src.w
            val h = src.h

            // pass 2: render the time map
            val flow = FlowInterpolator(w, h, o.vectors, o.interp, o.sensitivity, o.imagePrep).also { interp = it }
            val enc = Writer(out, w, h, o.fps, rotation).also { writer = it }
            val times = o.remap.timeMap(length, o.outSeconds, o.fps)
            val frame = blank(w, h)
            var pair = -1
            var passed = 0
            val start = if (streaming) 0 else 20

            for ((i, s) in times.withIndex()) {
                if (cancelled) break
                val x: Frame
                val y: Frame
                val n: Int
                if (streaming) {
                    while (s >= b!!.time) {
                        val next = src.next() ?: break
                        a!!.release(); a = b; b = next; passed++
                    }
                    x = a!!; y = b!!; n = passed
                } else {
                    val frames = cache!!
                    n = frames.indexBefore(s)
                    x = frames.get(n)
                    y = frames.get(n + 1)
                }
                if (n != pair) { flow.setPair(x, y); pair = n }
                val span = (y.time - x.time).coerceAtLeast(1e-6)
                flow.render(x, y, ((s - x.time) / span).coerceIn(0.0, 1.0), frame)
                if (o.blur != 0f) {
                    // the faster the remap is playing here, the longer the streak
                    val step = if (i > 0) s - times[i - 1] else times[1] - s
                    flow.motionBlur(frame, step / span * abs(o.blur), o.blur < 0)
                }
                enc.write(frame, i)
                progress(start + (i + 1) * (99 - start) / times.size)
            }
            frame.release()
            if (cancelled) return
            enc.finish()
            enc.release()
            writer = null
            if (o.sound) {
                val map = o.remap.timeMap(length, o.outSeconds, 1000)
                Sound.add(context, uri, o.startSec, o.endSec, map, out) { cancelled }
            }
            progress(100)
        } finally {
            a?.release()
            b?.release()
            source?.release()
            interp?.release()
            writer?.release()
            cache?.close()
            cacheFile.delete()
        }
    }

    /** The selected part's frames in order, resized, with repeated ones left out. */
    private inner class Source(uri: Uri, private val o: Options) {
        private val reader = Reader(context, uri, o.startSec) { cancelled }
        private var previous: Frame? = null
        private var origin = 0.0
        private var ended = false
        var w = 0
            private set
        var h = 0
            private set
        val rotation get() = reader.rotation

        fun next(): Frame? {
            var skipped = 0
            while (!ended && !cancelled) {
                var f = reader.next() ?: break
                val before = previous
                if (before == null) {
                    val scale = minOf(1.0, o.shortSide.toDouble() / minOf(reader.width, reader.height))
                    w = (reader.width * scale).toInt() / 2 * 2
                    h = (reader.height * scale).toInt() / 2 * 2
                    origin = f.time
                }
                f = resize(f, w, h)
                f.time -= origin
                // phone clips often repeat a frame, which looks like a stutter in slow motion.
                // Only short repeats are dropped, so a real pause stays a pause
                if (o.dedupe && before != null && skipped < 3 && same(before, f)) {
                    skipped++
                    f.release()
                    continue
                }
                // the first frame past the end is still needed to interpolate up to the end
                if (f.time >= o.endSec - o.startSec) ended = true
                before?.release()
                previous = Frame(f.y.clone(), f.u.clone(), f.v.clone(), f.time)
                return f
            }
            return null
        }

        fun release() {
            previous?.release()
            reader.release()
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
    private val planes = Array(3) { ByteArray(0) }
    private var line = ByteArray(0)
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
            if (planes[n].size != pw * ph) planes[n] = ByteArray(pw * ph)
            val data = planes[n]
            val span = (pw - 1) * p.pixelStride + 1
            if (line.size < span) line = ByteArray(span)
            val row = line
            val buf = p.buffer
            for (y in 0 until ph) {
                buf.position((y + crop.top / div) * p.rowStride + (crop.left / div) * p.pixelStride)
                if (p.pixelStride == 1) { buf.get(data, y * pw, pw); continue }
                buf.get(row, 0, span)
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
    private val planes = Array(3) { ByteArray(0) }
    private var line = ByteArray(0)

    init {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        f.setInteger(MediaFormat.KEY_BIT_RATE, minOf(w.toLong() * h * fps / 5, 40_000_000L).toInt())
        // only a hint for the encoder; the timestamps set the real rate, and some refuse 90 or 120 here
        f.setInteger(MediaFormat.KEY_FRAME_RATE, minOf(fps, 60))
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
            val cols = m.cols()
            val step = p.pixelStride
            if (planes[n].size != cols * m.rows()) planes[n] = ByteArray(cols * m.rows())
            val data = planes[n]
            m.get(0, 0, data)
            val buf = p.buffer
            val span = (cols - 1) * step + 1
            if (line.size < span) line = ByteArray(span)
            for (y in 0 until m.rows()) {
                buf.position(y * p.rowStride)
                if (step == 1) {
                    buf.put(data, y * cols, cols)
                    continue
                }
                // U and V share a row on many phones: copy it out, fill every other byte, copy it back
                buf.get(line, 0, span)
                for (x in 0 until cols) line[x * step] = data[y * cols + x]
                buf.position(y * p.rowStride)
                buf.put(line, 0, span)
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
