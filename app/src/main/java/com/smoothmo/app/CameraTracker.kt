package com.smoothmo.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video
import java.io.File
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin

/** 2D movement since the first frame: x' = a*x - b*y + tx, y' = b*x + a*y + ty. */
private class Move(val a: Double, val b: Double, val tx: Double, val ty: Double) {
    fun x(px: Double, py: Double) = a * px - b * py + tx
    fun y(px: Double, py: Double) = b * px + a * py + ty
    infix fun after(o: Move) = Move(a * o.a - b * o.b, b * o.a + a * o.b, x(o.tx, o.ty), y(o.tx, o.ty))
    fun inverse(): Move {
        val d = a * a + b * b
        val ia = a / d
        val ib = -b / d
        return Move(ia, ib, -(ia * tx - ib * ty), -(ib * tx + ia * ty))
    }
    fun mat() = Mat(2, 3, CvType.CV_64F).also { it.put(0, 0, a, -b, tx, b, a, ty) }
    /** The same movement on a half-size (colour) plane. */
    fun half() = Move(a, b, tx / 2, ty / 2)
}

class CameraTracker(private val context: Context) {
    @Volatile var cancelled = false

    /** Pass 1 measures the camera movement, pass 2 applies it. */
    fun process(
        uri: Uri, start: Double, end: Double, shortSide: Int, mode: Int,
        px: Float, py: Float, text: String, out: File, progress: (Int) -> Unit,
    ) {
        val moves = ArrayList<Move>()
        var previous: Mat? = null
        var points = MatOfPoint2f()
        var first = 0.0
        var last = 0.0
        var total = Move(1.0, 0.0, 0.0, 0.0)

        read(uri, start, end, shortSide) { f ->
            val gray = f.y.clone()
            val spot = Point(px * gray.cols().toDouble(), py * gray.rows().toDouble())
            val prev = previous
            if (prev == null) first = f.time else {
                val step = measure(prev, gray, points)
                total = step.first after total
                points.release()
                points = step.second
                prev.release()
            }
            last = f.time
            moves.add(total)
            if (points.rows() < 30) {
                points.release()
                val here = if (mode == STABILIZE) null else Point(total.x(spot.x, spot.y), total.y(spot.x, spot.y))
                points = features(gray, here)
            }
            previous = gray
            f.release()
            progress((((f.time - start) / (end - start)) * 50).toInt().coerceIn(0, 50))
        }
        previous?.release()
        points.release()
        if (cancelled) return
        check(moves.size >= 2) { "The selected part is too short" }
        val fps = Math.round((moves.size - 1) / (last - first)).toInt().coerceIn(15, 60)
        val smooth = if (mode == STABILIZE) smooth(moves, fps) else moves

        var writer: Writer? = null
        var layer: Mat? = null
        var i = 0
        try {
            read(uri, start, end, shortSide) { f ->
                val w = f.y.cols()
                val h = f.y.rows()
                val enc = writer ?: Writer(out, w, h, fps, 0).also { writer = it }
                val n = minOf(i, moves.size - 1)
                val spot = Point(px * w.toDouble(), py * h.toDouble())
                val result = if (mode == TEXT) {
                    val t = layer ?: textLayer(w, h, spot, text).also { layer = it }
                    stamp(f, t, moves[n])
                    f
                } else {
                    val correction = if (mode == STABILIZE) smooth[n] after moves[n].inverse()
                    else {
                        // keep the tracked spot where it started
                        val m = moves[n]
                        Move(1.0, 0.0, spot.x - m.x(spot.x, spot.y), spot.y - m.y(spot.x, spot.y))
                    }
                    // slight zoom to hide the moving edges
                    val z = if (mode == STABILIZE) 1.08 else 1.2
                    val zoom = Move(z, 0.0, w / 2.0 * (1 - z), h / 2.0 * (1 - z))
                    warp(f, zoom after correction)
                }
                enc.write(result, i)
                if (result !== f) result.release()
                f.release()
                i++
                progress(50 + (i * 50 / moves.size).coerceAtMost(50))
            }
            if (!cancelled) writer?.finish()
        } finally {
            writer?.release()
            layer?.release()
        }
    }

    /** Decodes the trimmed part, turned upright, at the export size. */
    private fun read(uri: Uri, start: Double, end: Double, shortSide: Int, each: (Frame) -> Unit) {
        val reader = Reader(context, uri, start) { cancelled }
        try {
            while (!cancelled) {
                val f = reader.next() ?: break
                if (f.time > end) { f.release(); break }
                val scale = minOf(1.0, shortSide.toDouble() / minOf(f.y.cols(), f.y.rows()))
                val w = (f.y.cols() * scale).toInt() / 2 * 2
                val h = (f.y.rows() * scale).toInt() / 2 * 2
                each(upright(resize(f, w, h), reader.rotation))
            }
        } finally {
            reader.release()
        }
    }

    private fun upright(f: Frame, rotation: Int): Frame {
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

    /** Corners to follow: around the chosen spot, or across the whole picture. */
    private fun features(gray: Mat, spot: Point?): MatOfPoint2f {
        val mask = if (spot == null) Mat() else Mat.zeros(gray.size(), CvType.CV_8UC1).also {
            Imgproc.circle(it, spot, minOf(gray.cols(), gray.rows()) / 4, Scalar(255.0), -1)
        }
        val corners = MatOfPoint()
        Imgproc.goodFeaturesToTrack(gray, corners, 200, 0.01, 8.0, mask)
        val result = if (corners.empty()) MatOfPoint2f() else MatOfPoint2f(*corners.toArray())
        corners.release()
        mask.release()
        return result
    }

    private fun measure(a: Mat, b: Mat, from: MatOfPoint2f): Pair<Move, MatOfPoint2f> {
        val still = Move(1.0, 0.0, 0.0, 0.0)
        if (from.rows() < 4) return still to MatOfPoint2f()
        val to = MatOfPoint2f()
        val ok = MatOfByte()
        val err = MatOfFloat()
        Video.calcOpticalFlowPyrLK(a, b, from, to, ok, err, Size(21.0, 21.0), 3)
        val p = from.toArray()
        val q = to.toArray()
        val good = ok.toArray().indices.filter { ok.toArray()[it].toInt() == 1 }
        to.release(); ok.release(); err.release()
        if (good.size < 4) return still to MatOfPoint2f()
        val src = MatOfPoint2f(*good.map { p[it] }.toTypedArray())
        val dst = MatOfPoint2f(*good.map { q[it] }.toTypedArray())
        val m = Calib3d.estimateAffinePartial2D(src, dst)
        src.release()
        val move = if (m.empty()) still
        else Move(m.get(0, 0)[0], m.get(1, 0)[0], m.get(0, 2)[0], m.get(1, 2)[0])
        m.release()
        return move to dst
    }

    /** Averages the camera path over about one second. */
    private fun smooth(moves: List<Move>, fps: Int): List<Move> {
        val angle = moves.map { atan2(it.b, it.a) }
        val scale = moves.map { ln(hypot(it.a, it.b)) }
        val r = fps / 2
        return moves.indices.map { i ->
            val range = maxOf(0, i - r)..minOf(moves.size - 1, i + r)
            val s = exp(range.map { scale[it] }.average())
            val t = range.map { angle[it] }.average()
            Move(s * cos(t), s * sin(t), range.map { moves[it].tx }.average(), range.map { moves[it].ty }.average())
        }
    }

    /** White text with a dark outline, as brightness + opacity. */
    private fun textLayer(w: Int, h: Int, at: Point, text: String): Mat {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = minOf(w, h) / 10f
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            style = Paint.Style.STROKE
            strokeWidth = textSize / 8
            color = Color.BLACK
        }
        canvas.drawText(text, at.x.toFloat(), at.y.toFloat(), paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawText(text, at.x.toFloat(), at.y.toFloat(), paint)
        val rgba = Mat()
        Utils.bitmapToMat(bitmap, rgba)
        bitmap.recycle()
        return rgba
    }

    private fun stamp(f: Frame, rgba: Mat, move: Move) {
        val moved = Mat()
        val m = move.mat()
        Imgproc.warpAffine(rgba, moved, m, f.y.size())
        val channels = ArrayList<Mat>()
        Core.split(moved, channels)
        blend(f.y, channels[0], channels[3], true)
        val smallAlpha = Mat()
        Imgproc.resize(channels[3], smallAlpha, f.u.size())
        val grey = Mat(f.u.size(), CvType.CV_8UC1, Scalar(128.0))
        blend(f.u, grey, smallAlpha, false)
        blend(f.v, grey, smallAlpha, false)
        channels.forEach { it.release() }
        moved.release(); m.release(); smallAlpha.release(); grey.release()
    }

    /** target = colour + target * (1 - alpha). The colour is already multiplied by alpha for luma. */
    private fun blend(target: Mat, colour: Mat, alpha: Mat, premultiplied: Boolean) {
        val a = Mat()
        val t = Mat()
        val c = Mat()
        alpha.convertTo(a, CvType.CV_32F, 1.0 / 255)
        target.convertTo(t, CvType.CV_32F)
        colour.convertTo(c, CvType.CV_32F)
        if (!premultiplied) Core.multiply(c, a, c)
        val keep = Mat()
        Core.subtract(Mat(a.size(), a.type(), Scalar(1.0)), a, keep)
        Core.multiply(t, keep, t)
        Core.add(t, c, t)
        t.convertTo(target, CvType.CV_8U)
        a.release(); t.release(); c.release(); keep.release()
    }

    private fun warp(f: Frame, move: Move): Frame {
        val r = Frame(Mat(), Mat(), Mat(), f.time)
        val full = move.mat()
        val half = move.half().mat()
        Imgproc.warpAffine(f.y, r.y, full, f.y.size(), Imgproc.INTER_LINEAR, Core.BORDER_REFLECT_101)
        Imgproc.warpAffine(f.u, r.u, half, f.u.size(), Imgproc.INTER_LINEAR, Core.BORDER_REFLECT_101)
        Imgproc.warpAffine(f.v, r.v, half, f.v.size(), Imgproc.INTER_LINEAR, Core.BORDER_REFLECT_101)
        full.release(); half.release()
        return r
    }

    companion object {
        const val TEXT = 0
        const val STABILIZE = 1
        const val LOCK = 2
    }
}
