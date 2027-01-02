package com.smoothmo.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import kotlin.math.abs

object Theme {
    val ACCENT_NAMES = listOf("Blue", "Violet", "Teal", "Pink", "Orange")
    // the black theme needs brighter accents, with black text on them
    private val onLight = intArrayOf(0xFF1F45E0.toInt(), 0xFF6D34D6.toInt(), 0xFF00796B.toInt(), 0xFFC2185B.toInt(), 0xFFA84A00.toInt())
    private val onBlack = intArrayOf(0xFF7C97FF.toInt(), 0xFFB795FF.toInt(), 0xFF4DD0B5.toInt(), 0xFFFF79AB.toInt(), 0xFFFFB454.toInt())

    var BG = 0; private set
    var CARD = 0; private set
    var INK = 0; private set
    var DIM = 0; private set
    var LINE = 0; private set
    var FAINT = 0; private set
    var ACCENT = 0; private set
    var ON_ACCENT = 0; private set
    /** Behind the video, dark in both themes. */
    val SCREEN = Color.rgb(17, 21, 28)
    val PANEL get() = BG

    fun load(black: Boolean, accent: Int) {
        BG = if (black) Color.BLACK else Color.rgb(242, 244, 247)
        CARD = if (black) Color.rgb(22, 24, 29) else Color.WHITE
        INK = if (black) Color.rgb(240, 243, 248) else Color.rgb(17, 21, 28)
        DIM = if (black) Color.rgb(160, 168, 184) else Color.rgb(74, 82, 98)
        LINE = if (black) Color.rgb(52, 57, 68) else Color.rgb(203, 209, 219)
        FAINT = if (black) Color.rgb(36, 40, 48) else Color.rgb(226, 230, 237)
        val colors = if (black) onBlack else onLight
        ACCENT = colors[accent.coerceIn(0, colors.size - 1)]
        ON_ACCENT = if (black) Color.BLACK else Color.WHITE
    }

    fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = minOf(radius, 4 * android.content.res.Resources.getSystem().displayMetrics.density)
        if (stroke > 0) setStroke(stroke, strokeColor)
    }

    fun text(c: Context, s: String, size: Float = 13f, color: Int = INK) = TextView(c).apply {
        text = s
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    fun time(sec: Double): String {
        val frames = Math.round(sec * 60)
        return "%d:%02d:%02d:%02d".format(frames / 216000, frames / 3600 % 60, frames / 60 % 60, frames % 60)
    }
}

/** Simple line icons, drawn so no image files are needed. */
@SuppressLint("ViewConstructor")
class IconView(context: Context, private val kind: String) : View(context) {
    var tint = Theme.INK
        set(v) { field = v; invalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height) * 0.8f
        c.translate((width - s) / 2, (height - s) / 2)
        c.scale(s / 24, s / 24)
        paint.color = tint
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.8f
        paint.strokeCap = Paint.Cap.ROUND
        val p = Path()
        when (kind) {
            "close" -> { c.drawLine(5f, 5f, 19f, 19f, paint); c.drawLine(19f, 5f, 5f, 19f, paint) }
            "play" -> { p.moveTo(7f, 4f); p.lineTo(20f, 12f); p.lineTo(7f, 20f); p.close(); c.drawPath(p, paint) }
            "clip" -> {
                c.drawCircle(6f, 6f, 3f, paint); c.drawCircle(6f, 18f, 3f, paint)
                c.drawLine(8.5f, 8f, 20f, 18f, paint); c.drawLine(8.5f, 16f, 20f, 6f, paint)
            }
            "remap" -> { p.moveTo(3f, 20f); p.cubicTo(13f, 20f, 11f, 4f, 21f, 4f); c.drawPath(p, paint) }
            "presets" -> for (x in listOf(3f, 14f)) for (y in listOf(3f, 14f)) c.drawRoundRect(x, y, x + 7, y + 7, 2f, 2f, paint)
            "smooth" -> for (y in listOf(7f, 12f, 17f)) {
                p.reset(); p.moveTo(3f, y); p.cubicTo(8f, y - 4, 10f, y + 4, 15f, y); p.quadTo(18f, y - 2, 21f, y); c.drawPath(p, paint)
            }
            "track" -> {
                c.drawCircle(12f, 12f, 7f, paint); c.drawCircle(12f, 12f, 1.5f, paint)
                c.drawLine(12f, 1f, 12f, 5f, paint); c.drawLine(12f, 19f, 12f, 23f, paint)
                c.drawLine(1f, 12f, 5f, 12f, paint); c.drawLine(19f, 12f, 23f, 12f, paint)
            }
        }
    }
}

/** The Twixter mark: frame lines that spread apart where motion slows down. */
@SuppressLint("ViewConstructor")
class FrameStrip(context: Context, private val color: Int = Theme.INK, private val slowAt: Float = 0.5f) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        paint.color = color
        paint.strokeWidth = 2.5f * d
        var x = paint.strokeWidth
        while (x < width) {
            c.drawLine(x, 0f, x, height.toFloat(), paint)
            val away = abs(x / width - slowAt) * 2
            x += (4f + 20f * maxOf(0f, 1 - away)) * d
        }
    }
}

/** A value you hold and drag up or down. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class DragField(context: Context, caption: String, hint: String, onDrag: (up: Float) -> Unit) :
    android.widget.LinearLayout(context) {
    private val d = resources.displayMetrics.density
    val value = Theme.text(context, "", 17f, Theme.ACCENT)

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        background = Theme.rounded(Theme.CARD, 10 * d)
        addView(Theme.text(context, caption, 10f, Theme.DIM))
        addView(value)
        addView(Theme.text(context, hint, 9f, Theme.DIM))
        var last = 0f
        setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    parent.requestDisallowInterceptTouchEvent(true)
                    last = e.rawY
                    background = Theme.rounded(Theme.CARD, 10 * d, d.toInt() * 2, Theme.ACCENT)
                }
                MotionEvent.ACTION_MOVE -> {
                    val up = (last - e.rawY) / d
                    if (abs(up) >= 1) { last = e.rawY; onDrag(up) }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> background = Theme.rounded(Theme.CARD, 10 * d)
            }
            true
        }
    }
}

/** Filmstrip with a start and end handle. */
@SuppressLint("ViewConstructor")
class TrimView(context: Context, private val changed: (moved: Float) -> Unit) : View(context) {
    var from = 0f
    var to = 1f
    var thumbs: List<Bitmap> = emptyList()
        set(v) { field = v; invalidate() }
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val side = 18 * d
    private var dragEnd = false
    private fun px(f: Float) = side + f * (width - 2 * side)

    override fun onDraw(c: Canvas) {
        paint.style = Paint.Style.FILL
        paint.color = Theme.CARD
        c.drawRect(side, 0f, width - side, height.toFloat(), paint)
        val w = (width - 2 * side) / maxOf(1, thumbs.size)
        thumbs.forEachIndexed { i, b ->
            // centre crop each thumbnail into its slot
            val cropW = minOf(b.width, (b.height * w / height).toInt())
            val x = (b.width - cropW) / 2
            c.drawBitmap(b, Rect(x, 0, x + cropW, b.height), RectF(side + i * w, 0f, side + (i + 1) * w, height.toFloat()), paint)
        }
        paint.color = Theme.BG and 0xFFFFFF or (190 shl 24)
        c.drawRect(side, 0f, px(from), height.toFloat(), paint)
        c.drawRect(px(to), 0f, width - side, height.toFloat(), paint)
        paint.color = Theme.ACCENT
        c.drawRect(px(from), 0f, px(to), 3 * d, paint)
        c.drawRect(px(from), height - 3 * d, px(to), height.toFloat(), paint)
        c.drawRoundRect(px(from) - 14 * d, 0f, px(from), height.toFloat(), 5 * d, 5 * d, paint)
        c.drawRoundRect(px(to), 0f, px(to) + 14 * d, height.toFloat(), 5 * d, 5 * d, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val f = ((e.x - side) / (width - 2 * side)).coerceIn(0f, 1f)
        if (e.action == MotionEvent.ACTION_DOWN) dragEnd = abs(f - to) < abs(f - from)
        if (e.action == MotionEvent.ACTION_DOWN || e.action == MotionEvent.ACTION_MOVE) {
            if (dragEnd) to = f.coerceAtLeast(minOf(1f, from + 0.01f)) else from = f.coerceAtMost(maxOf(0f, to - 0.01f))
            invalidate()
            changed(if (dragEnd) to else from)
        }
        return true
    }
}

/** Preset card: its value graph and its name. */
@SuppressLint("ViewConstructor")
class CurveThumb(context: Context, private val remap: Remap) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val pad = 8 * resources.displayMetrics.density
        val p = Path()
        for (i in 0..80) {
            val t = i / 80f
            val x = pad + t * (width - 2 * pad)
            val y = height - pad - remap.valueAt(t) * (height - 2 * pad)
            if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = pad / 4
        paint.color = Theme.ACCENT
        c.drawPath(p, paint)
    }
}

/** Tracker timeline: thumbnails, a green bar over tracked frames, and a playhead. Drag to scrub. */
@SuppressLint("ViewConstructor")
class TimelineView(context: Context, private val scrubbed: (Int) -> Unit) : View(context) {
    var frames: List<Bitmap> = emptyList()
        set(v) { field = v; index = 0; invalidate() }
    var index = 0
        set(v) { field = v; invalidate() }
    var tracked: (Int) -> Boolean = { false }
    private val d = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        if (frames.isEmpty()) return
        val bar = 14 * d
        val slots = 8
        val w = width.toFloat() / slots
        for (n in 0 until slots) {
            val b = frames[n * (frames.size - 1) / (slots - 1)]
            c.drawBitmap(b, null, RectF(n * w, bar, (n + 1) * w, height.toFloat()), paint)
        }
        paint.color = Theme.LINE
        c.drawRect(0f, 0f, width.toFloat(), bar, paint)
        paint.color = Theme.ACCENT
        val step = width.toFloat() / frames.size
        for (n in frames.indices) if (tracked(n)) c.drawRect(n * step, 0f, (n + 1) * step + 1, bar, paint)
        paint.color = Theme.INK
        val x = (index + 0.5f) * step
        c.drawRect(x - d, 0f, x + d, height.toFloat(), paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (frames.isEmpty()) return false
        if (e.action == MotionEvent.ACTION_DOWN) parent.requestDisallowInterceptTouchEvent(true)
        if (e.action == MotionEvent.ACTION_DOWN || e.action == MotionEvent.ACTION_MOVE) {
            index = (e.x / width * frames.size).toInt().coerceIn(0, frames.size - 1)
            scrubbed(index)
        }
        return true
    }
}
