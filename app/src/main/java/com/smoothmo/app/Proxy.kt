package com.smoothmo.app

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/** Turns a decoded frame the right way up. */
fun upright(f: Frame, rotation: Int): Frame {
    val code = when (rotation) {
        90 -> Core.ROTATE_90_CLOCKWISE
        180 -> Core.ROTATE_180
        270 -> Core.ROTATE_90_COUNTERCLOCKWISE
        else -> return f
    }
    val r = Frame(Mat(), Mat(), Mat(), f.time)
    Core.rotate(f.y, r.y, code)
    Core.rotate(f.u, r.u, code)
    Core.rotate(f.v, r.v, code)
    f.release()
    return r
}

/** Decodes the trimmed part, upright, at the given size. Stops when each() returns false. */
fun readUpright(
    context: Context, uri: Uri, start: Double, end: Double, shortSide: Int,
    cancelled: () -> Boolean, each: (Frame) -> Boolean,
) {
    val reader = Reader(context, uri, start, cancelled)
    try {
        while (!cancelled()) {
            val f = reader.next() ?: break
            if (f.time > end + 0.001) { f.release(); break }
            val scale = minOf(1.0, shortSide.toDouble() / minOf(f.y.cols(), f.y.rows()))
            val w = (f.y.cols() * scale).toInt() / 2 * 2
            val h = (f.y.rows() * scale).toInt() / 2 * 2
            if (!each(upright(resize(f, w, h), reader.rotation))) break
        }
    } finally {
        reader.release()
    }
}

/** Small copies of the clip's frames in memory, so playback and scrubbing are instant. */
class Proxy(val frames: List<Bitmap>, private val times: DoubleArray) {
    fun index(sec: Double): Int {
        val i = times.binarySearch(sec)
        return (if (i >= 0) i else -i - 2).coerceIn(0, frames.size - 1)
    }

    val length get() = times.last()

    companion object {
        const val MAX_FRAMES = 300

        fun load(context: Context, uri: Uri, start: Double, end: Double, cancelled: () -> Boolean): Proxy {
            val frames = ArrayList<Bitmap>()
            val times = ArrayList<Double>()
            var origin = 0.0
            var tooLong = false
            readUpright(context, uri, start, end, 360, cancelled) { f ->
                if (frames.size >= MAX_FRAMES) {
                    tooLong = true
                    f.release()
                    return@readUpright false
                }
                if (frames.isEmpty()) origin = f.time
                frames.add(bitmap(f))
                times.add(f.time - origin)
                f.release()
                true
            }
            check(!tooLong) { "Trim the clip shorter (up to $MAX_FRAMES frames)" }
            check(frames.size >= 2) { "Select a longer part" }
            return Proxy(frames, times.toDoubleArray())
        }

        private fun bitmap(f: Frame): Bitmap {
            val w = f.y.cols()
            val h = f.y.rows()
            val data = ByteArray(w * h * 3 / 2)
            val y = ByteArray(w * h)
            val c = ByteArray(w * h / 4)
            f.y.get(0, 0, y); y.copyInto(data)
            f.u.get(0, 0, c); c.copyInto(data, w * h)
            f.v.get(0, 0, c); c.copyInto(data, w * h + w * h / 4)
            val yuv = Mat(h * 3 / 2, w, CvType.CV_8UC1)
            yuv.put(0, 0, data)
            val rgb = Mat()
            Imgproc.cvtColor(yuv, rgb, Imgproc.COLOR_YUV2RGB_I420)
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
            Utils.matToBitmap(rgb, out)
            yuv.release(); rgb.release()
            return out
        }
    }
}
