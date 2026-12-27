package com.smoothmo.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Shader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/** Shows one frame. In the tracker it also draws the target circle, loupe, points and sticker. */
@SuppressLint("ViewConstructor")
class PreviewView(context: Context) : View(context) {
    var frame: Bitmap? = null
        set(v) { field = v; invalidate() }
    var target = false              // draw and allow dragging the circle
    var circle = PointF()           // where the circle is, in frame pixels
    var radius = 40f
    var track: Track? = null
    var index = 0
    var mode = Track.STICKER
    var sticker: Sticker? = null
    var camera = Camera()
    var dots: List<PointF> = emptyList()
    var following: PointF? = null   // while tracking, keeps this frame point at the same spot on screen
    var moved: () -> Unit = {}

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fit = Matrix()
    private val d = resources.displayMetrics.density
    private var dragging = 0        // 1 circle, 2 size handle
    private var grab = PointF()

    private fun scale() = FloatArray(9).also { fit.getValues(it) }[Matrix.MSCALE_X]

    override fun onDraw(c: Canvas) {
        val b = frame ?: return
        fit.setRectToRect(RectF(0f, 0f, b.width.toFloat(), b.height.toFloat()),
            RectF(0f, 0f, width.toFloat(), height.toFloat()), Matrix.ScaleToFit.CENTER)
        following?.let { f ->
            val now = floatArrayOf(f.x, f.y).also { fit.mapPoints(it) }
            val home = floatArrayOf(circle.x, circle.y).also { fit.mapPoints(it) }
            fit.postTranslate(home[0] - now[0], home[1] - now[1])
        }
        val s = scale()
        val t = track
        val i = if (t == null) 0 else index.coerceIn(0, t.frames - 1)
        c.save()
        c.concat(fit)
        if (following == null) c.clipRect(0, 0, b.width, b.height)
        if (t != null && mode != Track.STICKER && following == null) {
            val move = t.correction(i, mode, camera).matrix()
            if (camera.tiles) {
                val repeat = if (camera.mirror) Shader.TileMode.MIRROR else Shader.TileMode.REPEAT
                val tiled = BitmapShader(b, repeat, repeat).apply { setLocalMatrix(move) }
                val fill = Paint(Paint.FILTER_BITMAP_FLAG).apply { shader = tiled }
                c.drawRect(0f, 0f, b.width.toFloat(), b.height.toFloat(), fill)
            } else {
                c.drawColor(Color.BLACK)
                c.drawBitmap(b, move, paint)
            }
        } else c.drawBitmap(b, 0f, 0f, paint)

        val item = sticker
        if (t != null && item != null && mode == Track.STICKER && following == null && t.moves[i] != null) {
            c.drawBitmap(item.image, t.stickerMatrix(i, item, 1f), paint)
        }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val at = if (t == null) circle else t.point(i)
        if (target && mode == Track.STICKER || target && t == null) {
            line.color = Color.WHITE
            line.strokeWidth = 1.5f * d / s
            line.pathEffect = DashPathEffect(floatArrayOf(6 * d / s, 4 * d / s), 0f)
            c.drawCircle(at.x, at.y, radius, line)
            line.pathEffect = null
            line.strokeWidth = 4 * d / s
            line.strokeCap = Paint.Cap.ROUND
            c.drawLine(at.x - 9 * d / s, at.y + radius + 8 * d / s, at.x + 9 * d / s, at.y + radius + 8 * d / s, line)
            paint.color = Color.rgb(74, 222, 128)
            dots.forEach { c.drawCircle(it.x, it.y, 2 * d / s, paint) }
            if (t != null && following == null) {
                // green crosshair on a tracked frame
                line.color = Color.rgb(74, 222, 128)
                line.strokeWidth = 3 * d / s
                val a = 4 * d / s
                val e = 12 * d / s
                c.drawLine(at.x - e, at.y, at.x - a, at.y, line); c.drawLine(at.x + a, at.y, at.x + e, at.y, line)
                c.drawLine(at.x, at.y - e, at.x, at.y - a, line); c.drawLine(at.x, at.y + a, at.x, at.y + e, line)
            }
        }
        c.restore()
        if (dragging == 1) loupe(c, b, at)
    }

    /** Magnified view of what is under your finger. */
    private fun loupe(c: Canvas, b: Bitmap, at: PointF) {
        val r = 46 * d
        val cx = width - r - 8 * d
        val cy = r + 8 * d
        c.save()
        c.clipPath(Path().apply { addCircle(cx, cy, r, Path.Direction.CW) })
        c.drawColor(Color.BLACK)
        val zoom = scale() * 3
        c.translate(cx - at.x * zoom, cy - at.y * zoom)
        c.scale(zoom, zoom)
        c.drawBitmap(b, 0f, 0f, paint)
        c.restore()
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE; strokeWidth = 2 * d }
        c.drawCircle(cx, cy, r, ring)
        c.drawCircle(cx, cy, 1.5f * d, ring)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val b = frame
        if (!target || b == null || following != null) return super.onTouchEvent(e)
        val inverse = Matrix().also { fit.invert(it) }
        val p = floatArrayOf(e.x, e.y).also { inverse.mapPoints(it) }
        val s = scale()
        val t = track
        val at = t?.point(index.coerceIn(0, t.frames - 1)) ?: circle
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                val onHandle = hypot(p[0] - at.x, p[1] - (at.y + radius + 8 * d / s)) < 18 * d / s
                dragging = if (onHandle) 2 else 1
                // grab the circle where you touch it, or jump to the finger
                grab = if (hypot(p[0] - at.x, p[1] - at.y) < radius) PointF(at.x - p[0], at.y - p[1]) else PointF()
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging == 2) {
                    radius = (p[1] - at.y - 8 * d / s).coerceIn(10f, minOf(b.width, b.height) / 2f)
                    t?.radius = radius
                } else if (dragging == 1) {
                    val to = PointF((p[0] + grab.x).coerceIn(0f, b.width.toFloat()), (p[1] + grab.y).coerceIn(0f, b.height.toFloat()))
                    if (t == null) circle = to else {
                        t.place(index.coerceIn(0, t.frames - 1), to)
                        t.changed()
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = 0
                moved()
            }
        }
        invalidate()
        return true
    }
}
