package com.smoothmo.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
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

/** 2D movement from the reference frame: x' = a*x - b*y + tx, y' = b*x + a*y + ty. */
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
    fun shifted(dx: Double, dy: Double) = Move(a, b, tx + dx, ty + dy)
    fun scaled(k: Double) = Move(a, b, tx * k, ty * k)
    fun matrix() = Matrix().apply {
        setValues(floatArrayOf(a.toFloat(), -b.toFloat(), tx.toFloat(), b.toFloat(), a.toFloat(), ty.toFloat(), 0f, 0f, 1f))
    }
    fun mat() = Mat(2, 3, CvType.CV_64F).also { it.put(0, 0, a, -b, tx, b, a, ty) }

    companion object { val STILL = Move(1.0, 0.0, 0.0, 0.0) }
}

/** Something connected to the track. size and lift are fractions of the frame's short side. */
class Sticker(val image: Bitmap, var size: Float = 0.3f, var lift: Float = 0f) {
    companion object {
        fun text(words: String, color: Int): Sticker {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = 120f
                typeface = Typeface.DEFAULT_BOLD
                strokeWidth = 14f
            }
            val w = (paint.measureText(words) + 40).toInt().coerceIn(1, 4000)
            val image = Bitmap.createBitmap(w, 170, Bitmap.Config.ARGB_8888)
            val c = Canvas(image)
            paint.style = Paint.Style.STROKE
            paint.color = Color.BLACK
            c.drawText(words, 20f, 125f, paint)
            paint.style = Paint.Style.FILL
            paint.color = color
            c.drawText(words, 20f, 125f, paint)
            // text size means the height of the letters, so long text grows wider
            return Sticker(image, 0.14f)
        }
    }
}

/** How stabilize and lock camera fill and move the picture. */
class Camera(
    var tiles: Boolean = true,      // fill the empty edges with copies of the picture
    var mirror: Boolean = true,     // flip every other copy so the joins do not show
    var zoom: Float = 1.1f,
    var smoothing: Int = 15,        // frames on each side that stabilize averages over
)

/** The tracking data: where the target is in every frame, and the movement since it was placed. */
class Track(val frames: Int, val width: Int, val height: Int, val centre: PointF, var radius: Float) {
    val moves = arrayOfNulls<Move>(frames)
    val tracked get() = moves.count { it != null }

    fun point(i: Int): PointF {
        val m = near(i)
        return PointF(m.x(centre.x.toDouble(), centre.y.toDouble()).toFloat(), m.y(centre.x.toDouble(), centre.y.toDouble()).toFloat())
    }

    /** The movement at frame i, or at the closest tracked frame. */
    fun near(i: Int): Move {
        moves[i]?.let { return it }
        for (step in 1 until frames) {
            moves.getOrNull(i - step)?.let { return it }
            moves.getOrNull(i + step)?.let { return it }
        }
        return Move.STILL
    }

    /** Put the target by hand at frame i. */
    fun place(i: Int, at: PointF) {
        val p = point(i)
        moves[i] = near(i).shifted((at.x - p.x).toDouble(), (at.y - p.y).toDouble())
    }

    private var smoothed: List<Move>? = null
    private var smoothedOver = 0

    fun changed() { smoothed = null }

    private fun smooth(reach: Int): List<Move> = smoothed?.takeIf { smoothedOver == reach } ?: run {
        val all = (0 until frames).map { near(it) }
        val angle = all.map { atan2(it.b, it.a) }
        val scale = all.map { ln(hypot(it.a, it.b)) }
        all.indices.map { i ->
            val range = maxOf(0, i - reach)..minOf(frames - 1, i + reach)
            val s = exp(range.map { scale[it] }.average())
            val t = range.map { angle[it] }.average()
            Move(s * cos(t), s * sin(t), range.map { all[it].tx }.average(), range.map { all[it].ty }.average())
        }.also { smoothed = it; smoothedOver = reach }
    }

    /** Picture correction for stabilize and lock, in tracking-size pixels. */
    fun correction(i: Int, mode: Int, camera: Camera): Move {
        val zoom = camera.zoom.toDouble()
        val c = if (mode == STABILIZE) smooth(camera.smoothing)[i] after near(i).inverse() else {
            val p = point(i)
            Move(1.0, 0.0, (centre.x - p.x).toDouble(), (centre.y - p.y).toDouble())
        }
        return Move(zoom, 0.0, width / 2.0 * (1 - zoom), height / 2.0 * (1 - zoom)) after c
    }

    /** Where the sticker goes on frame i of a picture k times the tracking size. */
    fun stickerMatrix(i: Int, sticker: Sticker, k: Float): Matrix {
        val side = minOf(width, height).toFloat()
        // images are sized by width, text by height
        val scale = if (sticker.image.height == 170) side * sticker.size / 170 else side * sticker.size / sticker.image.width
        return Matrix().apply {
            postTranslate(-sticker.image.width / 2f, -sticker.image.height / 2f)
            postScale(scale, scale)
            postTranslate(centre.x, centre.y - side * sticker.lift)
            postConcat(near(i).matrix())
            postScale(k, k)
        }
    }

    companion object {
        const val STICKER = 0
        const val STABILIZE = 1
        const val LOCK = 2
    }
}

/** Follows the corners inside the circle, one frame at a time, checking each forwards and backwards. */
class Tracker(private val track: Track, private val followShape: Boolean) {
    private var previous: Mat? = null
    private var points = MatOfPoint2f()

    /** The points being followed, for drawing. */
    var dots: List<PointF> = emptyList()
        private set

    fun begin(frame: Bitmap, at: Int) {
        track.moves[at] = track.near(at)
        previous = gray(frame)
        points = corners(previous!!, at)
    }

    /** Track from frame `from` to the next one. Returns false when the target is lost. */
    fun step(frame: Bitmap, from: Int, to: Int): Boolean {
        val prev = previous ?: return false
        val current = gray(frame)
        if (points.rows() < 10) {
            points.release()
            points = corners(prev, from)
        }
        var (move, kept) = measure(prev, current, points)
        points.release()
        points = kept
        // a fast jerk can lose every point: look for the whole patch before giving up
        if (move == null) move = find(prev, current, from)
        prev.release()
        previous = current
        if (move == null) return false
        val before = track.moves[from]!!
        track.moves[to] = if (followShape) move after before else {
            val p = track.point(from)
            before.shifted(move.x(p.x.toDouble(), p.y.toDouble()) - p.x, move.y(p.x.toDouble(), p.y.toDouble()) - p.y)
        }
        track.changed()
        dots = kept.toArray().map { PointF(it.x.toFloat(), it.y.toFloat()) }
        return true
    }

    /** Searches around the old position for the picture that was inside the circle. */
    private fun find(a: Mat, b: Mat, from: Int): Move? {
        val p = track.point(from)
        val m = track.near(from)
        val r = (track.radius * hypot(m.a, m.b)).toInt().coerceAtLeast(10)
        fun box(reach: Int): Rect {
            val x0 = (p.x.toInt() - reach).coerceIn(0, a.cols() - 1)
            val y0 = (p.y.toInt() - reach).coerceIn(0, a.rows() - 1)
            val x1 = (p.x.toInt() + reach).coerceIn(x0 + 1, a.cols())
            val y1 = (p.y.toInt() + reach).coerceIn(y0 + 1, a.rows())
            return Rect(x0, y0, x1 - x0, y1 - y0)
        }
        val small = box(r)
        val big = box(r * 4)
        if (small.width < 8 || small.height < 8) return null
        val patch = a.submat(small)
        val area = b.submat(big)
        val scores = Mat()
        Imgproc.matchTemplate(area, patch, scores, Imgproc.TM_CCOEFF_NORMED)
        val best = Core.minMaxLoc(scores)
        patch.release(); area.release(); scores.release()
        // only a clear match counts, so it never jumps to something that just looks similar
        if (best.maxVal < 0.75) return null
        return Move(1.0, 0.0, big.x + best.maxLoc.x - small.x, big.y + best.maxLoc.y - small.y)
    }

    fun end() {
        previous?.release()
        previous = null
        points.release()
    }

    private fun gray(b: Bitmap): Mat {
        val rgba = Mat()
        val out = Mat()
        Utils.bitmapToMat(b, rgba)
        Imgproc.cvtColor(rgba, out, Imgproc.COLOR_RGBA2GRAY)
        rgba.release()
        // lift local contrast so dark footage still has detail to follow
        val even = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
        even.apply(out, out)
        return out
    }

    private fun corners(image: Mat, i: Int): MatOfPoint2f {
        val p = track.point(i)
        val m = track.near(i)
        val mask = Mat.zeros(image.size(), CvType.CV_8UC1)
        Imgproc.circle(mask, Point(p.x.toDouble(), p.y.toDouble()), (track.radius * hypot(m.a, m.b)).toInt(), Scalar(255.0), -1)
        val found = MatOfPoint()
        Imgproc.goodFeaturesToTrack(image, found, 120, 0.005, 3.0, mask)
        val result = if (found.empty()) MatOfPoint2f() else MatOfPoint2f(*found.toArray())
        found.release(); mask.release()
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
        val move = if (m.empty()) null else Move(m.get(0, 0)[0], m.get(1, 0)[0], m.get(0, 2)[0], m.get(1, 2)[0])
        m.release()
        return move to dst
    }
}

/** Applies a track to the clip at export size. */
class TrackRenderer(private val context: Context, private val camera: Camera = Camera()) {
    @Volatile var cancelled = false

    fun render(
        uri: Uri, start: Double, end: Double, shortSide: Int, track: Track, mode: Int, sticker: Sticker?,
        out: File, sound: Boolean = false, progress: (Int) -> Unit,
    ) {
        val count = track.frames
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
                val result = if (mode == Track.STICKER) {
                    if (sticker != null && track.moves[n] != null) stamp(f, sticker, track.stickerMatrix(n, sticker, k.toFloat()))
                    f
                } else warp(f, track.correction(n, mode, camera).scaled(k))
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
        if (sound && !cancelled && i > 0) {
            // stretch the source time to the saved length, so sound and picture end together
            val length = i.toDouble() / Math.round(fps).toInt().coerceIn(15, 60)
            val map = DoubleArray((length * 1000).toInt() + 1) { it / 1000.0 / length * (end - start) }
            Sound.add(context, uri, start, end, map, out) { cancelled }
        }
    }

    /**
     * Draws the sticker over black and converts that to YUV. Because the conversion is linear,
     * result = sticker + (1 - alpha) * (frame - black).
     */
    private fun stamp(f: Frame, sticker: Sticker, place: Matrix) {
        val w = f.y.cols()
        val h = f.y.rows()
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawBitmap(sticker.image, place, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        val rgba = Mat()
        Utils.bitmapToMat(bitmap, rgba)
        bitmap.recycle()
        val alpha = Mat()
        Core.extractChannel(rgba, alpha, 3)
        val rgb = Mat()
        Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        val yuv = Mat()
        Imgproc.cvtColor(rgb, yuv, Imgproc.COLOR_RGB2YUV_I420)
        val data = ByteArray(w * h * 3 / 2)
        yuv.get(0, 0, data)
        val small = Mat()
        Imgproc.resize(alpha, small, f.u.size())
        over(f.y, data, 0, 16.0, alpha)
        over(f.u, data, w * h, 128.0, small)
        over(f.v, data, w * h + w * h / 4, 128.0, small)
        rgba.release(); alpha.release(); rgb.release(); yuv.release(); small.release()
    }

    private fun over(target: Mat, data: ByteArray, offset: Int, black: Double, alpha: Mat) {
        val top = Mat(target.rows(), target.cols(), CvType.CV_8UC1)
        top.put(0, 0, data.copyOfRange(offset, offset + target.rows() * target.cols()))
        val a = Mat()
        val t = Mat()
        val s = Mat()
        alpha.convertTo(a, CvType.CV_32F, -1.0 / 255, 1.0)   // 1 - alpha
        target.convertTo(t, CvType.CV_32F, 1.0, -black)
        top.convertTo(s, CvType.CV_32F)
        Core.multiply(t, a, t)
        Core.add(t, s, t)
        t.convertTo(target, CvType.CV_8U)
        top.release(); a.release(); t.release(); s.release()
    }

    private fun warp(f: Frame, move: Move): Frame {
        val r = Frame(Mat(), Mat(), Mat(), f.time)
        val full = move.mat()
        val half = Move(move.a, move.b, move.tx / 2, move.ty / 2).mat()
        val border = when {
            !camera.tiles -> Core.BORDER_CONSTANT
            camera.mirror -> Core.BORDER_REFLECT_101
            else -> Core.BORDER_WRAP
        }
        // black in video levels, for the edges when tiles are off
        val black = Scalar(16.0)
        val grey = Scalar(128.0)
        Imgproc.warpAffine(f.y, r.y, full, f.y.size(), Imgproc.INTER_LINEAR, border, black)
        Imgproc.warpAffine(f.u, r.u, half, f.u.size(), Imgproc.INTER_LINEAR, border, grey)
        Imgproc.warpAffine(f.v, r.v, half, f.v.size(), Imgproc.INTER_LINEAR, border, grey)
        full.release(); half.release()
        return r
    }
}
