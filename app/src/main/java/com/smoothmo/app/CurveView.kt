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
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln

/** Speed graph. Drag a dot, tap empty space to add one, hold a dot to delete it. */
@SuppressLint("ViewConstructor")
class CurveView(context: Context) : View(context) {
    var curve = SpeedCurve.PRESETS.values.first()
        set(v) { field = v; invalidate() }

    private fun edited(keys: List<Key>) = SpeedCurve(keys, curve.motion)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val d = resources.displayMetrics.density
    private val pad = 14 * d
    private var drag = -1
    private var downX = 0f
    private var downY = 0f

    private val delete = Runnable {
        val i = drag
        if (i > 0 && i < curve.keys.size - 1) {
            curve = edited(curve.keys.filterIndexed { n, _ -> n != i })
            drag = -1
        }
    }

    private val lo = ln(SpeedCurve.MIN)
    private val hi = ln(SpeedCurve.MAX)
    private fun px(x: Float) = pad + x * (width - 2 * pad)
    private fun py(v: Float) = pad + (hi - ln(v)) / (hi - lo) * (height - 2 * pad)
    private fun toX(px: Float) = ((px - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
    private fun toV(py: Float) = exp(hi - (py - pad) / (height - 2 * pad) * (hi - lo))
        .coerceIn(SpeedCurve.MIN, SpeedCurve.MAX)

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.rgb(24, 24, 32))
        paint.style = Paint.Style.FILL
        paint.textSize = 11 * d
        for (v in floatArrayOf(0.1f, 0.25f, 0.5f, 1f, 2f, 4f)) {
            paint.color = if (v == 1f) Color.GRAY else Color.DKGRAY
            canvas.drawRect(pad, py(v), width - pad, py(v) + d, paint)
            canvas.drawText("${v}x", pad, py(v) - 2 * d, paint)
        }
        val path = Path()
        for (i in 0..200) {
            val x = i / 200f
            if (i == 0) path.moveTo(px(x), py(curve.speedAt(x))) else path.lineTo(px(x), py(curve.speedAt(x)))
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3 * d
        paint.color = Color.rgb(124, 92, 255)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        curve.keys.forEach { canvas.drawCircle(px(it.x), py(it.speed), 7 * d, paint) }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                downX = e.x
                downY = e.y
                drag = curve.keys.indexOfFirst { hypot(px(it.x) - e.x, py(it.speed) - e.y) < 24 * d }
                if (drag < 0) {
                    val k = Key(toX(e.x), toV(e.y))
                    curve = edited(curve.keys + k)
                    drag = curve.keys.indexOf(k)
                } else postDelayed(delete, 600)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(e.x - downX) > 8 * d || abs(e.y - downY) > 8 * d) removeCallbacks(delete)
                else return true
                val i = drag
                if (i >= 0) {
                    val keys = curve.keys.toMutableList()
                    val x = when (i) {
                        0 -> keys[0].x
                        keys.size - 1 -> keys[i].x
                        else -> toX(e.x).coerceIn(keys[i - 1].x + 0.01f, maxOf(keys[i - 1].x + 0.01f, keys[i + 1].x - 0.01f))
                    }
                    keys[i] = Key(x, toV(e.y))
                    curve = edited(keys)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(delete)
                drag = -1
            }
        }
        return true
    }
}
