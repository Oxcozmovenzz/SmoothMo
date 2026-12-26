package com.smoothmo.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

/** Keyframe strip on top, curve editor for the current segment below, easing shapes on the left. */
@SuppressLint("ViewConstructor")
class RemapView(context: Context, private val changed: () -> Unit) : View(context) {
    var remap = Remap.PRESETS.values.first()
        set(x) { field = x; selected = 1.coerceAtMost(x.keys.size - 1); playhead = x.keys[selected].t; invalidate() }
    var playhead = 0.5f
        private set
    var selected = 1
        private set
    var clipSeconds = 1.0

    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strip = 44 * d
    private val column = 48 * d
    private val left get() = column + 24 * d
    private val right get() = width - 24 * d
    private val top get() = strip + 30 * d
    private val bottom get() = height - 30 * d
    private fun keyX(t: Float) = 24 * d + t * (width - 48 * d)
    private fun gx(x: Float) = left + x * (right - left)
    private fun gy(y: Float) = bottom - y * (bottom - top)

    private var mode = 0   // 1 = playhead, 2 = keyframe, 3 = first handle, 4 = second handle
    private var downX = 0f

    /** Moves the playhead during playback. */
    fun follow(t: Float) {
        playhead = t
        invalidate()
    }

    fun setValue(v: Float) {
        replace(selected, remap.keys[selected].copy(v = v))
        playhead = remap.keys[selected].t
    }

    fun setSpeed(speed: Float) {
        val i = remap.segment(playhead)
        val a = remap.keys[i]
        val p = (playhead - a.t) / (remap.keys[i + 1].t - a.t)
        val s = selected
        remap = remap.withSpeed(i, speed)
        selected = s
        // stay at the same place inside the segment
        playhead = remap.keys[i].t + p * (remap.keys[i + 1].t - remap.keys[i].t)
        invalidate()
        changed()
    }

    fun addKey() {
        if (remap.keys.any { abs(it.t - playhead) < 0.02f }) return
        val i = remap.segment(playhead)
        val k = Key(playhead, remap.valueAt(playhead), remap.keys[i].ease)
        set(remap.keys.toMutableList().apply { add(i + 1, k) })
        selected = i + 1
        changed()
    }

    fun deleteKey() {
        if (selected <= 0 || selected >= remap.keys.size - 1) return
        set(remap.keys.filterIndexed { i, _ -> i != selected })
        selected -= 1
        changed()
    }

    // edits keep the playhead and selection, unlike loading a preset
    private fun set(keys: List<Key>) {
        val p = playhead
        val s = selected
        remap = remap.copy(keys = keys)
        playhead = p
        selected = s.coerceAtMost(keys.size - 1)
        invalidate()
    }

    private fun replace(i: Int, k: Key) {
        set(remap.keys.toMutableList().apply { this[i] = k })
        changed()
    }

    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, w: Float) {
        paint.style = Paint.Style.STROKE
        paint.color = color
        paint.strokeWidth = w * d
        c.drawLine(x1, y1, x2, y2, paint)
    }

    private fun dot(c: Canvas, x: Float, y: Float, r: Float, color: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
        c.drawCircle(x, y, r * d, paint)
    }

    private fun curve(c: Canvas, e: Ease, x: Float, y: Float, w: Float, h: Float, color: Int, stroke: Float) {
        val path = Path()
        path.moveTo(x, y)
        path.cubicTo(x + e.x1 * w, y - e.y1 * h, x + e.x2 * w, y - e.y2 * h, x + w, y - h)
        paint.style = Paint.Style.STROKE
        paint.color = color
        paint.strokeWidth = stroke * d
        c.drawPath(path, paint)
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(38, 38, 38))
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(20, 20, 20)
        c.drawRect(0f, 0f, width.toFloat(), strip, paint)
        line(c, keyX(0f), strip / 2, keyX(1f), strip / 2, Color.GRAY, 1f)
        remap.keys.forEachIndexed { i, k ->
            c.save()
            c.rotate(45f, keyX(k.t), strip / 2)
            paint.style = Paint.Style.FILL
            paint.color = if (i == selected) Color.rgb(255, 193, 7) else Color.GRAY
            val r = 7 * d
            c.drawRect(keyX(k.t) - r, strip / 2 - r, keyX(k.t) + r, strip / 2 + r, paint)
            c.restore()
        }
        line(c, keyX(playhead), 0f, keyX(playhead), strip, Color.rgb(33, 150, 243), 2f)

        Ease.ALL.forEachIndexed { i, e ->
            val y = strip + (height - strip) * (i + 0.5f) / Ease.ALL.size
            val on = remap.keys[remap.segment(playhead)].ease == e
            curve(c, e, 16 * d, y + 9 * d, 20 * d, 18 * d, if (on) Color.rgb(33, 150, 243) else Color.WHITE, 2f)
        }

        val i = remap.segment(playhead)
        val a = remap.keys[i]
        val b = remap.keys[i + 1]
        for (n in 0..10) {
            line(c, gx(n / 10f), top, gx(n / 10f), bottom, Color.rgb(60, 60, 60), 1f)
            line(c, left, gy(n / 10f), right, gy(n / 10f), Color.rgb(60, 60, 60), 1f)
        }
        val p = ((playhead - a.t) / (b.t - a.t)).coerceIn(0f, 1f)
        line(c, gx(p), top, gx(p), bottom, Color.rgb(33, 150, 243), 2f)
        curve(c, a.ease, left, bottom, right - left, bottom - top, Color.WHITE, 3f)
        val yellow = Color.rgb(255, 235, 59)
        line(c, gx(0f), gy(0f), gx(a.ease.x1), gy(a.ease.y1), yellow, 2f)
        line(c, gx(1f), gy(1f), gx(a.ease.x2), gy(a.ease.y2), yellow, 2f)
        dot(c, gx(0f), gy(0f), 5f, Color.GRAY)
        dot(c, gx(1f), gy(1f), 5f, Color.GRAY)
        dot(c, gx(a.ease.x1), gy(a.ease.y1), 10f, Color.WHITE)
        dot(c, gx(a.ease.x2), gy(a.ease.y2), 10f, Color.WHITE)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.textSize = 12 * d
        c.drawText("(%.2f)".format(a.v * clipSeconds), left - 16 * d, gy(0f) + 20 * d, paint)
        c.drawText("(%.2f)".format(b.v * clipSeconds), right - 28 * d, gy(1f) - 12 * d, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val x = ev.x
        val y = ev.y
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                downX = x
                mode = 0
                if (y < strip) {
                    val near = remap.keys.indices.minByOrNull { abs(keyX(remap.keys[it].t) - x) }!!
                    if (abs(keyX(remap.keys[near].t) - x) < 20 * d) {
                        selected = near
                        playhead = remap.keys[near].t
                        mode = 2
                    } else mode = 1
                } else if (x < column) {
                    val n = ((y - strip) / (height - strip) * Ease.ALL.size).toInt().coerceIn(0, Ease.ALL.size - 1)
                    val i = remap.segment(playhead)
                    replace(i, remap.keys[i].copy(ease = Ease.ALL[n]))
                } else {
                    val e = remap.keys[remap.segment(playhead)].ease
                    val one = hypot(gx(e.x1) - x, gy(e.y1) - y)
                    val two = hypot(gx(e.x2) - x, gy(e.y2) - y)
                    if (minOf(one, two) < 32 * d) mode = if (one <= two) 3 else 4
                }
                if (mode == 1) scrub(x)
                if (mode == 2) changed()
            }
            MotionEvent.ACTION_MOVE -> when (mode) {
                1 -> scrub(x)
                2 -> if (selected > 0 && selected < remap.keys.size - 1 && abs(x - downX) > 6 * d) {
                    val lo = remap.keys[selected - 1].t + 0.01f
                    val hi = remap.keys[selected + 1].t - 0.01f
                    if (lo < hi) {
                        val t = ((x - 24 * d) / (width - 48 * d)).coerceIn(lo, hi)
                        playhead = t
                        replace(selected, remap.keys[selected].copy(t = t))
                    }
                }
                3, 4 -> {
                    val hx = ((x - left) / (right - left)).coerceIn(0f, 1f)
                    val hy = ((bottom - y) / (bottom - top)).coerceIn(-0.15f, 1.15f)
                    val i = remap.segment(playhead)
                    val e = remap.keys[i].ease
                    replace(i, remap.keys[i].copy(ease = if (mode == 3) e.copy(x1 = hx, y1 = hy) else e.copy(x2 = hx, y2 = hy)))
                }
            }
        }
        invalidate()
        return true
    }

    private fun scrub(x: Float) {
        playhead = ((x - 24 * d) / (width - 48 * d)).coerceIn(0f, 1f)
        changed()
    }
}
