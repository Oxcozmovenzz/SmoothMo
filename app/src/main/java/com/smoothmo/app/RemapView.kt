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

/**
 * The After Effects value graph: the whole remap at once. Across = output time, up = source time.
 * Drag a keyframe to move it, drag its yellow handles to shape the curve, drag elsewhere to scrub.
 */
@SuppressLint("ViewConstructor")
class RemapView(context: Context, private val changed: () -> Unit) : View(context) {
    var remap = Remap.PRESETS.values.first()
        set(x) { field = x; selected = 1.coerceAtMost(x.keys.size - 1); playhead = x.keys[selected].t; invalidate() }
    var playhead = 0.5f
        private set
    var selected = 1
        private set
    var clipSeconds = 1.0
    private var copied: Float? = null

    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun gx(t: Float) = 34 * d + t * (width - 48 * d)
    private fun gy(v: Float) = height - 18 * d - v * (height - 40 * d)
    private fun toT(x: Float) = ((x - 34 * d) / (width - 48 * d)).coerceIn(0f, 1f)
    private fun toV(y: Float) = (height - 18 * d - y) / (height - 40 * d)

    private var mode = 0   // 1 scrub, 2 keyframe, 3 outgoing handle, 4 incoming handle
    private var downX = 0f
    private var downY = 0f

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

    fun copyValue() { copied = remap.keys[selected].v }

    /** Returns false when nothing has been copied. */
    fun pasteValue(): Boolean {
        setValue(copied ?: return false)
        return true
    }

    /** Select all, then F9. */
    fun easyEase() {
        set(remap.keys.map { it.copy(ease = Ease.SOFT) })
        changed()
    }

    fun linear() {
        set(remap.keys.map { it.copy(ease = Ease.LINEAR) })
        changed()
    }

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

    /** Screen position of a handle: end 0 leaves keyframe i, end 1 arrives at keyframe i + 1. */
    private fun handle(i: Int, end: Int): Pair<Float, Float> {
        val a = remap.keys[i]
        val b = remap.keys[i + 1]
        val x = if (end == 0) a.ease.x1 else a.ease.x2
        val y = if (end == 0) a.ease.y1 else a.ease.y2
        return gx(a.t + (b.t - a.t) * x) to gy(a.v + (b.v - a.v) * y)
    }

    /** The handles on either side of the selected keyframe, as (segment, end). */
    private fun handles() = listOf(selected to 0, selected - 1 to 1)
        .filter { it.first >= 0 && it.first < remap.keys.size - 1 }

    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, w: Float) {
        paint.style = Paint.Style.STROKE
        paint.color = color
        paint.strokeWidth = w * d
        c.drawLine(x1, y1, x2, y2, paint)
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(34, 34, 36))
        paint.textSize = 9 * d
        for (n in 0..4) {
            val v = n / 4f
            line(c, gx(0f), gy(v), gx(1f), gy(v), Color.rgb(58, 58, 62), 1f)
            paint.style = Paint.Style.FILL
            paint.color = Theme.DIM
            c.drawText("%.2f".format(v * clipSeconds), 4 * d, gy(v) + 3 * d, paint)
        }
        for (n in 0..8) line(c, gx(n / 8f), gy(0f), gx(n / 8f), gy(1f), Color.rgb(52, 52, 56), 1f)

        val path = Path()
        for (n in 0..300) {
            val t = n / 300f
            if (n == 0) path.moveTo(gx(t), gy(remap.valueAt(t))) else path.lineTo(gx(t), gy(remap.valueAt(t)))
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2 * d
        paint.color = Color.WHITE
        c.drawPath(path, paint)

        line(c, gx(playhead), 0f, gx(playhead), height.toFloat(), Color.rgb(74, 222, 128), 1.5f)

        val yellow = Color.rgb(255, 235, 59)
        for ((i, end) in handles()) {
            val (x, y) = handle(i, end)
            line(c, gx(remap.keys[selected].t), gy(remap.keys[selected].v), x, y, yellow, 1.5f)
            paint.style = Paint.Style.FILL
            paint.color = yellow
            c.drawCircle(x, y, 6 * d, paint)
        }
        remap.keys.forEachIndexed { i, k ->
            paint.style = Paint.Style.FILL
            paint.color = if (i == selected) yellow else Color.WHITE
            val r = 5 * d
            c.drawRect(gx(k.t) - r, gy(k.v) - r, gx(k.t) + r, gy(k.v) + r, paint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val x = ev.x
        val y = ev.y
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                downX = x
                downY = y
                val key = remap.keys.indices.minByOrNull { hypot(gx(remap.keys[it].t) - x, gy(remap.keys[it].v) - y) }!!
                val keyDistance = hypot(gx(remap.keys[key].t) - x, gy(remap.keys[key].v) - y)
                val near = handles().map { it to handle(it.first, it.second) }
                    .minByOrNull { hypot(it.second.first - x, it.second.second - y) }
                val handleDistance = near?.let { hypot(it.second.first - x, it.second.second - y) } ?: Float.MAX_VALUE
                if (handleDistance < 24 * d && handleDistance <= keyDistance) {
                    mode = if (near!!.first.second == 0) 3 else 4
                } else if (keyDistance < 22 * d) {
                    selected = key
                    playhead = remap.keys[key].t
                    mode = 2
                    changed()
                } else {
                    mode = 1
                    scrub(x)
                }
            }
            MotionEvent.ACTION_MOVE -> when (mode) {
                1 -> scrub(x)
                2 -> if (abs(x - downX) > 6 * d || abs(y - downY) > 6 * d) {
                    var t = remap.keys[selected].t
                    if (selected > 0 && selected < remap.keys.size - 1) {
                        val lo = remap.keys[selected - 1].t + 0.01f
                        val hi = remap.keys[selected + 1].t - 0.01f
                        if (lo < hi) t = toT(x).coerceIn(lo, hi)
                    }
                    playhead = t
                    replace(selected, remap.keys[selected].copy(t = t, v = toV(y).coerceIn(0f, 1f)))
                }
                3, 4 -> {
                    val i = if (mode == 3) selected else selected - 1
                    if (i >= 0 && i < remap.keys.size - 1) {
                        val a = remap.keys[i]
                        val b = remap.keys[i + 1]
                        val hx = ((toT(x) - a.t) / (b.t - a.t)).coerceIn(0f, 1f)
                        // a flat segment has no height to measure the handle against
                        val rise = b.v - a.v
                        val old = if (mode == 3) a.ease.y1 else a.ease.y2
                        val hy = if (abs(rise) < 0.01f) old else ((toV(y) - a.v) / rise).coerceIn(-0.2f, 1.2f)
                        replace(i, a.copy(ease = if (mode == 3) a.ease.copy(x1 = hx, y1 = hy) else a.ease.copy(x2 = hx, y2 = hy)))
                    }
                }
            }
        }
        invalidate()
        return true
    }

    private fun scrub(x: Float) {
        playhead = toT(x)
        changed()
    }
}
