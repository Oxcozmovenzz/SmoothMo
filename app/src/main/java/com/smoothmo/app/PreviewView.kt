package com.smoothmo.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/** Shows one frame, with the tracking box, path and title drawn over it. */
@SuppressLint("ViewConstructor")
class PreviewView(context: Context) : View(context) {
    var frame: Bitmap? = null
        set(v) { field = v; invalidate() }
    var box: RectF? = null          // in frame pixels; only set while the tracker is open
    var boxEditable = false
    var track: Track? = null
    var index = 0
    var title: Title? = null
    var boxMoved: () -> Unit = {}

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fit = Matrix()
    private val d = resources.displayMetrics.density
    private var resizing = false
    private var last = PointF()

    override fun onDraw(c: Canvas) {
        val b = frame ?: return
        fit.setRectToRect(RectF(0f, 0f, b.width.toFloat(), b.height.toFloat()),
            RectF(0f, 0f, width.toFloat(), height.toFloat()), Matrix.ScaleToFit.CENTER)
        val scale = FloatArray(9).also { fit.getValues(it) }[Matrix.MSCALE_X]
        c.save()
        c.concat(fit)
        c.clipRect(0, 0, b.width, b.height)
        val t = track
        val i = if (t == null) 0 else index.coerceIn(0, t.moves.size - 1)
        if (t != null && t.mode != Track.TEXT) {
            c.save()
            c.concat(t.correction(i).matrix())
            c.drawBitmap(b, 0f, 0f, paint)
            c.restore()
        } else {
            c.drawBitmap(b, 0f, 0f, paint)
            val words = title
            if (t != null && words != null) {
                Track.drawTitle(c, words, t.centre, minOf(b.width, b.height), t.moves[i], true, true)
            }
        }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * d / scale }
        if (t != null && t.mode == Track.TEXT) {
            line.color = Color.argb(180, 255, 235, 59)
            var p = t.point(0)
            for (n in 1..i) {
                val q = t.point(n)
                c.drawLine(p.x, p.y, q.x, q.y, line)
                p = q
            }
        }
        box?.let { r ->
            line.color = Theme.ACCENT
            if (t == null) {
                c.drawRect(r, line)
                c.drawCircle(r.centerX(), r.centerY(), 3 * d / scale, line)
                c.drawCircle(r.right, r.bottom, 9 * d / scale, line)
            } else if (t.mode != Track.STABILIZE && t.mode == Track.TEXT) {
                val p = t.point(i)
                c.drawLine(p.x - 8 * d / scale, p.y, p.x + 8 * d / scale, p.y, line)
                c.drawLine(p.x, p.y - 8 * d / scale, p.x, p.y + 8 * d / scale, line)
            }
        }
        c.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val r = box ?: return false
        val b = frame ?: return false
        if (!boxEditable) return false
        val inverse = Matrix().also { fit.invert(it) }
        val p = floatArrayOf(e.x, e.y).also { inverse.mapPoints(it) }
        val scale = FloatArray(9).also { fit.getValues(it) }[Matrix.MSCALE_X]
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                resizing = Math.hypot((p[0] - r.right).toDouble(), (p[1] - r.bottom).toDouble()) < 28 * d / scale
                if (!resizing) r.offsetTo(p[0] - r.width() / 2, p[1] - r.height() / 2)
                last = PointF(p[0], p[1])
            }
            MotionEvent.ACTION_MOVE -> {
                if (resizing) {
                    r.right = (r.right + p[0] - last.x).coerceIn(r.left + 24, b.width.toFloat())
                    r.bottom = (r.bottom + p[1] - last.y).coerceIn(r.top + 24, b.height.toFloat())
                } else r.offset(p[0] - last.x, p[1] - last.y)
                last = PointF(p[0], p[1])
            }
        }
        r.offset(-minOf(0f, r.left) - maxOf(0f, r.right - b.width), -minOf(0f, r.top) - maxOf(0f, r.bottom - b.height))
        invalidate()
        boxMoved()
        return true
    }
}
