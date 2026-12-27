package com.smoothmo.app

import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.video.DISOpticalFlow

/** One video frame as separate Y, U, V planes. */
class Frame(val y: Mat, val u: Mat, val v: Mat, var time: Double = 0.0) {
    fun release() { y.release(); u.release(); v.release() }
}

/**
 * Twixtor-style settings.
 * vectors: 0 none, 1 sloppy, 2 medium, 3 best. interp: NEAREST, BLEND or MOTION.
 * sensitivity: how far pixels are allowed to move (100 = no limit).
 */
class FlowInterpolator(
    private val w: Int, private val h: Int, private val vectors: Int, private val interp: Int,
    private val sensitivity: Int, private val prep: Boolean,
) {
    private val dis = DISOpticalFlow.create(
        if (vectors <= 1) DISOpticalFlow.PRESET_FAST else DISOpticalFlow.PRESET_MEDIUM
    ).apply {
        if (vectors == 3) { setFinestScale(1); setVariationalRefinementIterations(10) }
    }
    private val flowSide = when (vectors) { 1 -> 270.0; 2 -> 405.0; else -> 540.0 }
    private val scale = minOf(1.0, flowSide / minOf(w, h))
    private val small = Size((w * scale).toInt().toDouble(), (h * scale).toInt().toDouble())
    private val s0 = Mat()
    private val s1 = Mat()
    private val f01 = Mat()
    private val f10 = Mat()
    private val full01 = Mat()
    private val full10 = Mat()
    private val half01 = Mat()
    private val half10 = Mat()
    private val gridY = grid(w, h)
    private val gridC = grid(w / 2, h / 2)
    private var cut = false

    private fun grid(gw: Int, gh: Int): Mat {
        val m = Mat(gh, gw, CvType.CV_32FC2)
        val row = FloatArray(gw * 2)
        for (y in 0 until gh) {
            for (x in 0 until gw) { row[x * 2] = x.toFloat(); row[x * 2 + 1] = y.toFloat() }
            m.put(y, 0, row)
        }
        return m
    }

    /** Call once for each new pair of source frames. */
    fun setPair(a: Frame, b: Frame) {
        Imgproc.resize(a.y, s0, small, 0.0, 0.0, Imgproc.INTER_AREA)
        Imgproc.resize(b.y, s1, small, 0.0, 0.0, Imgproc.INTER_AREA)
        val diff = Mat()
        Core.absdiff(s0, s1, diff)
        cut = Core.mean(diff).`val`[0] > 45.0   // scene cut: never warp across it
        diff.release()
        if (cut || vectors == 0) return
        if (prep) {
            // contrast and edge enhance, for tracking only
            val clahe = Imgproc.createCLAHE(3.0, Size(8.0, 8.0))
            clahe.apply(s0, s0)
            clahe.apply(s1, s1)
        }
        dis.calc(s0, s1, f01)
        dis.calc(s1, s0, f10)
        if (sensitivity < 100) {
            val max = sensitivity / 100.0 * minOf(small.width, small.height) / 4
            for (f in listOf(f01, f10)) {
                Core.min(f, Scalar(max, max), f)
                Core.max(f, Scalar(-max, -max), f)
            }
        }
        upscale(f01, full01, w, h)
        upscale(f10, full10, w, h)
        upscale(f01, half01, w / 2, h / 2)
        upscale(f10, half10, w / 2, h / 2)
        confidence(full01, full10, q0)
        confidence(full10, full01, q1)
    }

    /**
     * How far to trust each pixel's motion: follow it to the other frame and back again. Where that
     * does not return to the start (hidden or newly revealed areas) the value drops towards zero.
     */
    private fun confidence(there: Mat, back: Mat, out: Mat) {
        Core.add(gridY, there, map)
        Imgproc.remap(back, trip, map, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
        Core.add(there, trip, trip)
        val parts = ArrayList<Mat>()
        Core.split(trip, parts)
        Core.magnitude(parts[0], parts[1], out)
        parts.forEach { it.release() }
        Core.multiply(out, Scalar(-1.0 / (1.5 * maxOf(1.0, minOf(w, h) / 540.0))), out)
        Core.exp(out, out)
        Core.add(out, Scalar(1e-4), out)
    }

    private fun upscale(src: Mat, dst: Mat, tw: Int, th: Int) {
        Imgproc.resize(src, dst, Size(tw.toDouble(), th.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        Core.multiply(dst, Scalar(tw / small.width, th / small.height), dst)
    }

    fun render(a: Frame, b: Frame, t: Double, out: Frame) {
        val nearest = if (t < 0.5) a else b
        if (t < 0.02) return copy(a, out)
        if (t > 0.98 || cut) return copy(if (cut) nearest else b, out)
        if (vectors == 0) {
            if (interp == NEAREST) return copy(nearest, out)
            Core.addWeighted(a.y, 1 - t, b.y, t, 0.0, out.y)
            Core.addWeighted(a.u, 1 - t, b.u, t, 0.0, out.u)
            Core.addWeighted(a.v, 1 - t, b.v, t, 0.0, out.v)
            return
        }
        // the motion as seen from the in-between frame, estimated from both directions
        val k0 = -(1 - t) * t
        val k1 = (1 - t) * (1 - t)
        Core.addWeighted(full01, k0, full10, t * t, 0.0, motion)
        Core.add(gridY, motion, mapA)
        Core.addWeighted(full01, k1, full10, k0, 0.0, motion)
        Core.add(gridY, motion, mapB)
        if (interp == MOTION) {
            // each side counts by how near it is in time and how reliable its motion is there
            Imgproc.remap(q0, c0, mapA, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            Imgproc.remap(q1, c1, mapB, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            Core.multiply(c0, Scalar(1 - t), c0)
            Core.multiply(c1, Scalar(t), c1)
            Imgproc.resize(c0, c0Half, a.u.size(), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.resize(c1, c1Half, a.u.size(), 0.0, 0.0, Imgproc.INTER_AREA)
        }
        plane(a.y, b.y, mapA, mapB, c0, c1, t, out.y)
        Core.addWeighted(half01, k0, half10, t * t, 0.0, motion)
        Core.add(gridC, motion, mapA)
        Core.addWeighted(half01, k1, half10, k0, 0.0, motion)
        Core.add(gridC, motion, mapB)
        plane(a.u, b.u, mapA, mapB, c0Half, c1Half, t, out.u)
        plane(a.v, b.v, mapA, mapB, c0Half, c1Half, t, out.v)
    }

    fun copy(src: Frame, out: Frame) {
        src.y.copyTo(out.y); src.u.copyTo(out.u); src.v.copyTo(out.v)
    }

    private val map = Mat()
    private val mapA = Mat()
    private val mapB = Mat()
    private val motion = Mat()
    private val trip = Mat()
    private val w0 = Mat()
    private val w1 = Mat()
    private val q0 = Mat()
    private val q1 = Mat()
    private val c0 = Mat()
    private val c1 = Mat()
    private val c0Half = Mat()
    private val c1Half = Mat()
    private val top = Mat()
    private val bottom = Mat()
    private val part = Mat()

    private fun plane(a: Mat, b: Mat, ma: Mat, mb: Mat, ca: Mat, cb: Mat, t: Double, out: Mat) {
        Imgproc.remap(a, w0, ma, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
        Imgproc.remap(b, w1, mb, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
        when (interp) {
            NEAREST -> (if (t < 0.5) w0 else w1).copyTo(out)
            BLEND -> Core.addWeighted(w0, 1 - t, w1, t, 0.0, out)
            else -> {
                w0.convertTo(top, CvType.CV_32F)
                Core.multiply(top, ca, top)
                w1.convertTo(part, CvType.CV_32F)
                Core.multiply(part, cb, part)
                Core.add(top, part, top)
                Core.add(ca, cb, bottom)
                Core.divide(top, bottom, top)
                top.convertTo(out, CvType.CV_8U)
            }
        }
    }

    /**
     * Smears the frame along its motion. amount = how many source frames of movement the streak covers,
     * signed by playback direction. The streak trails behind the movement unless forward is true.
     */
    fun motionBlur(frame: Frame, amount: Double, forward: Boolean) {
        if (cut || vectors == 0 || amount == 0.0) return
        val a = amount.coerceIn(-2.5, 2.5) * if (forward) -1 else 1
        smear(frame.y, full01, gridY, a)
        smear(frame.u, half01, gridC, a)
        smear(frame.v, half01, gridC, a)
    }

    private fun smear(plane: Mat, flow: Mat, grid: Mat, amount: Double) {
        plane.convertTo(sum, CvType.CV_32F)
        for (k in 1 until BLUR_SAMPLES) {
            Core.addWeighted(grid, 1.0, flow, amount * k / (BLUR_SAMPLES - 1), 0.0, map)
            Imgproc.remap(plane, sample, map, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            Imgproc.accumulate(sample, sum)
        }
        sum.convertTo(plane, CvType.CV_8U, 1.0 / BLUR_SAMPLES)
    }

    private val sum = Mat()
    private val sample = Mat()

    fun release() { y.release(); u.release(); v.release() }
}

/**
 * Twixtor-style settings.
 * vectors: 0 none, 1 sloppy, 2 medium, 3 best. interp: NEAREST, BLEND or MOTION.
 * sensitivity: how far pixels are allowed to move (100 = no limit).
 */
class FlowInterpolator(
    private val w: Int, private val h: Int, private val vectors: Int, private val interp: Int,
    private val sensitivity: Int, private val prep: Boolean,
) {
    private val dis = DISOpticalFlow.create(
        if (vectors <= 1) DISOpticalFlow.PRESET_FAST else DISOpticalFlow.PRESET_MEDIUM
    ).apply {
        if (vectors == 3) { setFinestScale(1); setVariationalRefinementIterations(10) }
    }
    private val flowSide = when (vectors) { 1 -> 270.0; 2 -> 405.0; else -> 540.0 }
    private val scale = minOf(1.0, flowSide / minOf(w, h))
    private val small = Size((w * scale).toInt().toDouble(), (h * scale).toInt().toDouble())
    private val s0 = Mat()
    private val s1 = Mat()
    private val f01 = Mat()
    private val f10 = Mat()
    private val full01 = Mat()
    private val full10 = Mat()
    private val half01 = Mat()
    private val half10 = Mat()
    private val gridY = grid(w, h)
    private val gridC = grid(w / 2, h / 2)
    private var cut = false

    private fun grid(gw: Int, gh: Int): Mat {
        val m = Mat(gh, gw, CvType.CV_32FC2)
        val row = FloatArray(gw * 2)
        for (y in 0 until gh) {
            for (x in 0 until gw) { row[x * 2] = x.toFloat(); row[x * 2 + 1] = y.toFloat() }
            m.put(y, 0, row)
        }
        return m
    }

    /** Call once for each new pair of source frames. */
    fun setPair(a: Frame, b: Frame) {
        Imgproc.resize(a.y, s0, small, 0.0, 0.0, Imgproc.INTER_AREA)
        Imgproc.resize(b.y, s1, small, 0.0, 0.0, Imgproc.INTER_AREA)
        val diff = Mat()
        Core.absdiff(s0, s1, diff)
        cut = Core.mean(diff).`val`[0] > 45.0   // scene cut: never warp across it
        diff.release()
        if (cut || vectors == 0) return
        if (prep) {
            // contrast and edge enhance, for tracking only
            val clahe = Imgproc.createCLAHE(3.0, Size(8.0, 8.0))
            clahe.apply(s0, s0)
            clahe.apply(s1, s1)
        }
        dis.calc(s0, s1, f01)
        dis.calc(s1, s0, f10)
        if (sensitivity < 100) {
            val max = sensitivity / 100.0 * minOf(small.width, small.height) / 4
            for (f in listOf(f01, f10)) {
                Core.min(f, Scalar(max, max), f)
                Core.max(f, Scalar(-max, -max), f)
            }
        }
        upscale(f01, full01, w, h)
        upscale(f10, full10, w, h)
        upscale(f01, half01, w / 2, h / 2)
        upscale(f10, half10, w / 2, h / 2)
        confidence(full01, full10, q0)
        confidence(full10, full01, q1)
    }

    /**
     * How far to trust each pixel's motion: follow it to the other frame and back again. Where that
     * does not return to the start (hidden or newly revealed areas) the value drops towards zero.
     */
    private fun confidence(there: Mat, back: Mat, out: Mat) {
        Core.add(gridY, there, map)
        Imgproc.remap(back, trip, map, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
        Core.add(there, trip, trip)
        val parts = ArrayList<Mat>()
        Core.split(trip, parts)
        Core.magnitude(parts[0], parts[1], out)
        parts.forEach { it.release() }
        Core.multiply(out, Scalar(-1.0 / (1.5 * maxOf(1.0, minOf(w, h) / 540.0))), out)
        Core.exp(out, out)
        Core.add(out, Scalar(1e-4), out)
    }

    private fun upscale(src: Mat, dst: Mat, tw: Int, th: Int) {
        Imgproc.resize(src, dst, Size(tw.toDouble(), th.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        Core.multiply(dst, Scalar(tw / small.width, th / small.height), dst)
    }

    fun render(a: Frame, b: Frame, t: Double, out: Frame) {
        val nearest = if (t < 0.5) a else b
        if (t < 0.02) return copy(a, out)
        if (t > 0.98 || cut) return copy(if (cut) nearest else b, out)
        if (vectors == 0) {
            if (interp == NEAREST) return copy(nearest, out)
            Core.addWeighted(a.y, 1 - t, b.y, t, 0.0, out.y)
            Core.addWeighted(a.u, 1 - t, b.u, t, 0.0, out.u)
            Core.addWeighted(a.v, 1 - t, b.v, t, 0.0, out.v)
            return
        }
        // the motion as seen from the in-between frame, estimated from both directions
        val k0 = -(1 - t) * t
        val k1 = (1 - t) * (1 - t)
        Core.addWeighted(full01, k0, full10, t * t, 0.0, motion)
        Core.add(gridY, motion, mapA)
        Core.addWeighted(full01, k1, full10, k0, 0.0, motion)
        Core.add(gridY, motion, mapB)
        if (interp == MOTION) {
            // each side counts by how near it is in time and how reliable its motion is there
            Imgproc.remap(q0, c0, mapA, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            Imgproc.remap(q1, c1, mapB, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            Core.multiply(c0, Scalar(1 - t), c0)
            Core.multiply(c1, Scalar(t), c1)
            Imgproc.resize(c0, c0Half, a.u.size(), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.resize(c1, c1Half, a.u.size(), 0.0, 0.0, Imgproc.INTER_AREA)
        }
        plane(a.y, b.y, mapA, mapB, c0, c1, t, out.y)
        Core.addWeighted(half01, k0, half10, t * t, 0.0, motion)
        Core.add(gridC, motion, mapA)
        Core.addWeighted(half01, k1, half10, k0, 0.0, motion)
        Core.add(gridC, motion, mapB)
        plane(a.u, b.u, mapA, mapB, c0Half, c1Half, t, out.u)
        plane(a.v, b.v, mapA, mapB, c0Half, c1Half, t, out.v)
    }

    fun copy(src: Frame, out: Frame) {
        src.y.copyTo(out.y); src.u.copyTo(out.u); src.v.copyTo(out.v)
    }

    private val map = Mat()
    private val mapA = Mat()
    private val mapB = Mat()
    private val motion = Mat()
    private val trip = Mat()
    private val w0 = Mat()
    private val w1 = Mat()
    private val q0 = Mat()
    private val q1 = Mat()
    private val c0 = Mat()
    private val c1 = Mat()
    private val c0Half = Mat()
    private val c1Half = Mat()
    private val top = Mat()
    private val bottom = Mat()
    private val part = Mat()

    private fun plane(a: Mat, b: Mat, ma: Mat, mb: Mat, ca: Mat, cb: Mat, t: Double, out: Mat) {
        Imgproc.remap(a, w0, ma, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
        Imgproc.remap(b, w1, mb, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
        when (interp) {
            NEAREST -> (if (t < 0.5) w0 else w1).copyTo(out)
            BLEND -> Core.addWeighted(w0, 1 - t, w1, t, 0.0, out)
            else -> {
                w0.convertTo(top, CvType.CV_32F)
                Core.multiply(top, ca, top)
                w1.convertTo(part, CvType.CV_32F)
                Core.multiply(part, cb, part)
                Core.add(top, part, top)
                Core.add(ca, cb, bottom)
                Core.divide(top, bottom, top)
                top.convertTo(out, CvType.CV_8U)
            }
        }
    }

    /**
     * Smears the frame along its motion. amount = how many source frames of movement the streak covers,
     * signed by playback direction. The streak trails behind the movement unless forward is true.
     */
    fun motionBlur(frame: Frame, amount: Double, forward: Boolean) {
        if (cut || vectors == 0 || amount == 0.0) return
        val a = amount.coerceIn(-2.5, 2.5) * if (forward) -1 else 1
        smear(frame.y, full01, gridY, a)
        smear(frame.u, half01, gridC, a)
        smear(frame.v, half01, gridC, a)
    }

    private fun smear(plane: Mat, flow: Mat, grid: Mat, amount: Double) {
        plane.convertTo(sum, CvType.CV_32F)
        for (k in 1 until BLUR_SAMPLES) {
            Core.addWeighted(grid, 1.0, flow, amount * k / (BLUR_SAMPLES - 1), 0.0, map)
            Imgproc.remap(plane, sample, map, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            Imgproc.accumulate(sample, sum)
        }
        sum.convertTo(plane, CvType.CV_8U, 1.0 / BLUR_SAMPLES)
    }

    private val sum = Mat()
    private val sample = Mat()

    fun copy(src: Frame, out: Frame) {
        src.y.copyTo(out.y); src.u.copyTo(out.u); src.v.copyTo(out.v)
    }

    private val map = Mat()
    private val w0 = Mat()
    private val w1 = Mat()
    private val mask = Mat()

    private fun plane(a: Mat, b: Mat, ab: Mat, ba: Mat, grid: Mat, t: Double, out: Mat) {
        Core.addWeighted(grid, 1.0, ab, -t, 0.0, map)
        Imgproc.remap(a, w0, map, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
        Core.addWeighted(grid, 1.0, ba, -(1 - t), 0.0, map)
        Imgproc.remap(b, w1, map, Mat(), Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
        val near = if (t < 0.5) w0 else w1
        if (interp == NEAREST) { near.copyTo(out); return }
        Core.addWeighted(w0, 1 - t, w1, t, 0.0, out)
        if (interp == BLEND) return
        // motion weighted blend: where the warps disagree (hidden areas), fade to the nearer one; a soft edge avoids speckles
        Core.absdiff(w0, w1, mask)
        Imgproc.threshold(mask, mask, 36.0, 255.0, Imgproc.THRESH_BINARY)
        Imgproc.blur(mask, mask, Size(9.0, 9.0))
        mask.convertTo(alpha, CvType.CV_32F, 1.0 / 255)
        out.convertTo(base, CvType.CV_32F)
        near.convertTo(delta, CvType.CV_32F)
        Core.subtract(delta, base, delta)
        Core.multiply(delta, alpha, delta)
        Core.add(base, delta, base)
        base.convertTo(out, CvType.CV_8U)
    }

    fun release() {
        listOf(s0, s1, f01, f10, full01, full10, half01, half10, gridY, gridC, map, sum, sample,
            mapA, mapB, motion, trip, w0, w1, q0, q1, c0, c1, c0Half, c1Half, top, bottom, part)
            .forEach { it.release() }
    }

    companion object {
        const val NEAREST = 0
        const val BLEND = 1
        const val MOTION = 2
        private const val BLUR_SAMPLES = 12
    }
}
