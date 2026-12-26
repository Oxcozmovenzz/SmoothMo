package com.smoothmo.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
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
import org.opencv.core.Rect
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
class Move(val a: Double, val b: Double, val tx: Double, val ty: Double) {
    fun x(px: Double, py: Double) = a * px - b * py + tx
    fun y(px: Double, py: Double) = b * px + a * py + ty
    infix fun after(o: Move) = Move(a * o.a - b * o.b, b * o.a + a * o.b, x(o.tx, o.ty), y(o.tx, o.ty))
    fun inverse(): Move {
        val d = a * a + b * b
        val ia = a / d
        val ib = -b / d
        return Move(ia, ib, -(ia * tx - ib * ty), -(ib * tx + ia * ty))
    }
    fun scaled(k: Double) = Move(a, b, tx * k, ty * k)
    fun matrix() = Matrix().apply {
        setValues(floatArrayOf(a.toFloat(), -b.toFloat(), tx.toFloat(), b.toFloat(), a.toFloat(), ty.toFloat(), 0f, 0f, 1f))
    }
    fun mat() = Mat(2, 3, CvType.CV_64F).also { it.put(0, 0, a, -b, tx, b, a, ty) }

    companion object { val STILL = Move(1.0, 0.0, 0.0, 0.0) }
}

/** Text to attach: size is a fraction of the frame's short side. */
class Title(val text: String, val size: Float, val color: Int)

/** Result of tracking: movement per frame, and where the target is in each. */
class Track(
    val mode: Int, val moves: List<Move>, val centre: PointF, val width: Int, val height: Int,
    val lostFrames: Int,
) {
    fun point(i: Int) = PointF(
        moves[i].x(centre.x.toDouble(), centre.y.toDouble()).toFloat(),
        moves[i].y(centre.x.toDouble(), centre.y.toDouble()).toFloat()
    )

    private val smooth by lazy {
        val angle = moves.map { atan2(it.b, it.a) }
        val scale = moves.map { ln(hypot(it.a, it.b)) }
        moves.indices.map { i ->
            val range = maxOf(0, i - 15)..minOf(moves.size - 1, i + 15)
            val s = exp(range.map { scale[it] }.average())
            val t = range.map { angle[it] }.average()
            Move(s * cos(t), s * sin(t), range.map { moves[it].tx }.average(), range.map { moves[it].ty }.average())
        }
    }

    /** Picture correction for stabilize and lock, in tracking-size pixels. */
    fun correction(i: Int): Move {
        val zoom = if (mode == STABILIZE) 1.08 else 1.2
        val c = if (mode == STABILIZE) smooth[i] after moves[i].inverse() else {
            val p = point(i)
            Move(1.0, 0.0, (centre.x - p.x).toDouble(), (centre.y - p.y).toDouble())
        }
        return Move(zoom, 0.0, width / 2.0 * (1 - zoom), height / 2.0 * (1 - zoom)) after c
    }

    companion object {
        const val TEXT = 0
        const val STABILIZE = 1
        const val LOCK = 2

        /** Follows corners inside the box, checking each one forwards and backwards. */
        fun analyse(frames: List<Bitmap>, box: RectF, mode: Int, progress: (Int) -> Unit): Track {
            val w = frames[0].width
            val h = frames[0].height
            val region = if (mode == STABILIZE) RectF(0f, 0f, w.toFloat(), h.toFloat()) else box
            val centre = PointF(region.centerX(), region.centerY())
            var total = Move.STILL
            var lost = 0
            var previous = gray(frames[0])
            var points = corners(previous, region, total)
            val moves = arrayListOf(total)
            for (i in 1 until frames.size) {
                val current = gray(frames[i])
                if (points.rows() < 12) {
                    points.release()
                    points = corners(previous, region, total)
                }
                val (step, kept) = measure(previous, current, points)
                if (step == null) lost++ else total = step after total
                moves.add(total)
                points.release()
                points = kept
                previous.release()
                previous = current
                progress(i * 100 / (frames.size - 1))
            }
            previous.release()
            points.release()
            return Track(mode, moves, centre, w, h, lost)
        }

        private fun gray(b: Bitmap): Mat {
            val rgba = Mat()
            val out = Mat()
            Utils.bitmapToMat(b, rgba)
            Imgproc.cvtColor(rgba, out, Imgproc.COLOR_RGBA2GRAY)
            rgba.release()
            return out
        }

        private fun corners(image: Mat, region: RectF, move: Move): MatOfPoint2f {
            val cx = move.x(region.centerX().toDouble(), region.centerY().toDouble())
            val cy = move.y(region.centerX().toDouble(), region.centerY().toDouble())
            val s = hypot(move.a, move.b)
            val x0 = (cx - region.width() * s / 2).toInt().coerceIn(0, image.cols() - 1)
            val y0 = (cy - region.height() * s / 2).toInt().coerceIn(0, image.rows() - 1)
            val x1 = (cx + region.width() * s / 2).toInt().coerceIn(x0 + 1, image.cols())
            val y1 = (cy + region.height() * s / 2).toInt().coerceIn(y0 + 1, image.rows())
            val mask = Mat.zeros(image.size(), CvType.CV_8UC1)
            val inside = mask.submat(Rect(x0, y0, x1 - x0, y1 - y0))
            inside.setTo(Scalar(255.0))
            val found = MatOfPoint()
            Imgproc.goodFeaturesToTrack(image, found, 150, 0.01, 4.0, mask)
            val result = if (found.empty()) MatOfPoint2f() else MatOfPoint2f(*found.toArray())
            found.release(); inside.release(); mask.release()
            return result
        }

        private fun measure(a: Mat, b: Mat, from: MatOfPoint2f): Pair<Move?, MatOfPoint2f> {
            if (from.rows() < 3) return null to MatOfPoint2f()
            val to = MatOfPoint2f()
            val back = MatOfPoint2f()
            val ok = MatOfByte()
            val okBack = MatOfByte()
            val err = MatOfFloat()
            Video.calcOpticalFlowPyrLK(a, b, from, to, ok, err, Size(21.0, 21.0), 3)
            Video.calcOpticalFlowPyrLK(b, a, to, back, okBack, err, Size(21.0, 21.0), 3)
            val p = from.toArray()
            val q = to.toArray()
            val r = back.toArray()
            val s0 = ok.toArray()
            val s1 = okBack.toArray()
            val good = p.indices.filter {
                s0[it].toInt() == 1 && s1[it].toInt() == 1 && hypot(p[it].x - r[it].x, p[it].y - r[it].y) < 1.0
            }
            to.release(); back.release(); ok.release(); okBack.release(); err.release()
            if (good.size < 3) return null to MatOfPoint2f()
            val src = MatOfPoint2f(*good.map { p[it] }.toTypedArray())
            val dst = MatOfPoint2f(*good.map { q[it] }.toTypedArray())
            val m = Calib3d.estimateAffinePartial2D(src, dst)
            src.release()
            val move = if (m.empty()) null
            else Move(m.get(0, 0)[0], m.get(1, 0)[0], m.get(0, 2)[0], m.get(1, 2)[0])
            m.release()
            return move to dst
        }

        /** Draws the title at the tracked place. Used for both the preview and the export. */
        fun drawTitle(canvas: Canvas, title: Title, at: PointF, shortSide: Int, move: Move, outline: Boolean, fill: Boolean) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = shortSide * title.size
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            canvas.save()
            canvas.concat(move.matrix())
            if (outline) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = paint.textSize / 8
                paint.color = Color.BLACK
                canvas.drawText(title.text, at.x, at.y, paint)
            }
            if (fill) {
                paint.style = Paint.Style.FILL
                paint.color = title.color
                canvas.drawText(title.text, at.x, at.y, paint)
            }
            canvas.restore()
        }
    }
}

/** Applies a finished track to the clip at export size. */
class TrackRenderer(private val context: Context) {
    @Volatile var cancelled = false

    fun render(
        uri: Uri, start: Double, end: Double, shortSide: Int, track: Track, title: Title,
        out: File, progress: (Int) -> Unit,
    ) {
        val count = track.moves.size
        val fps = (count - 1) / maxOf(0.1, end - start)
        var writer: Writer? = null
        var i = 0
        try {
            readUpright(context, uri, start, end, shortSide, { cancelled }) { f ->
                val w = f.y.cols()
                val h = f.y.rows()
                val enc = writer ?: Writer(out, w, h, Math.round(fps).toInt().coerceIn(15, 60), 0).also { writer = it }
                val n = minOf(i, count - 1)
                val k = w.toDouble() / track.width
                val result = if (track.mode == Track.TEXT) {
                    stamp(f, track, n, k, title)
                    f
                } else warp(f, track.correction(n).scaled(k))
                enc.write(result, i)
                if (result !== f) result.release()
                f.release()
                i++
                progress((i * 100 / count).coerceAtMost(100))
                true
            }
            if (!cancelled) writer?.finish()
        } finally {
            writer?.release()
        }
    }

    private fun stamp(f: Frame, track: Track, n: Int, k: Double, title: Title) {
        val w = f.y.cols()
        val h = f.y.rows()
        val at = PointF((track.centre.x * k).toFloat(), (track.centre.y * k).toFloat())
        val move = track.moves[n].scaled(k)
        for (fill in listOf(false, true)) {
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Track.drawTitle(Canvas(bitmap), title, at, minOf(w, h), move, !fill, fill)
            val rgba = Mat()
            Utils.bitmapToMat(bitmap, rgba)
            bitmap.recycle()
            val alpha = Mat()
            Core.extractChannel(rgba, alpha, 3)
            val small = Mat()
            Imgproc.resize(alpha, small, f.u.size())
            val c = if (fill) title.color else Color.BLACK
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            solid(f.y, 16 + 0.257 * r + 0.504 * g + 0.098 * b, alpha)
            solid(f.u, 128 - 0.148 * r - 0.291 * g + 0.439 * b, small)
            solid(f.v, 128 + 0.439 * r - 0.368 * g - 0.071 * b, small)
            rgba.release(); alpha.release(); small.release()
        }
    }

    /** Blends one flat value into a plane through an alpha mask. */
    private fun solid(target: Mat, value: Double, alpha: Mat) {
        val a = Mat()
        val t = Mat()
        alpha.convertTo(a, CvType.CV_32F, 1.0 / 255)
        target.convertTo(t, CvType.CV_32F)
        val d = Mat(t.size(), t.type(), Scalar(value))
        Core.subtract(d, t, d)
        Core.multiply(d, a, d)
        Core.add(t, d, t)
        t.convertTo(target, CvType.CV_8U)
        a.release(); t.release(); d.release()
    }

    private fun warp(f: Frame, move: Move): Frame {
        val r = Frame(Mat(), Mat(), Mat(), f.time)
        val full = move.mat()
        val half = Move(move.a, move.b, move.tx / 2, move.ty / 2).mat()
        Imgproc.warpAffine(f.y, r.y, full, f.y.size(), Imgproc.INTER_LINEAR, Core.BORDER_REFLECT_101)
        Imgproc.warpAffine(f.u, r.u, half, f.u.size(), Imgproc.INTER_LINEAR, Core.BORDER_REFLECT_101)
        Imgproc.warpAffine(f.v, r.v, half, f.v.size(), Imgproc.INTER_LINEAR, Core.BORDER_REFLECT_101)
        full.release(); half.release()
        return r
    }
}
