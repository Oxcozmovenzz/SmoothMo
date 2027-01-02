package com.smoothmo.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.hypot

private val BLUE get() = Theme.ACCENT
private val INK get() = Theme.INK
private val FAINT get() = Theme.FAINT

/**
 * The mobile time remap workflow: a Time Remap panel (value, keyframe strip, time interpolation),
 * and a curve editor that shapes one segment between two keyframes at a time.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class RemapEditor(
    context: Context,
    private val changed: () -> Unit,
    private val curveMode: (Boolean) -> Unit,
    private val menu: (View) -> Unit,
    private val interpolation: () -> Unit,
) : FrameLayout(context) {
    var remap = Remap.PRESETS.values.first()
        set(x) { field = x; playhead = 0f; refresh() }
    var playhead = 0f
        private set
    var clipSeconds = 1.0
        set(x) { field = x; refresh() }
    var interpolationOn = false
        set(x) { field = x; interpValue.text = if (x) "On" else "Off" }

    private var copied: Float? = null
    private var copiedGraph: Ease? = null
    private var curve = false
    private val d = resources.displayMetrics.density
    private fun px(n: Int) = (n * d).toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Index of the keyframe under the playhead, or -1. */
    private fun keyAt() = remap.keys.indices.filter { abs(remap.keys[it].t - playhead) < 0.012f }
        .minByOrNull { abs(remap.keys[it].t - playhead) } ?: -1

    /** A labelled outline button. */
    private fun button(s: String, tap: () -> Unit) = Theme.text(context, s, 13f).apply {
        background = Theme.rounded(Theme.CARD, 4 * d, px(1), Theme.LINE)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setPadding(px(6), 0, px(6), 0)
        setOnClickListener { tap() }
    }

    private fun line() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun label(s: String, size: Float = 13f) = Theme.text(context, s, size).apply {
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setPadding(px(4), 0, 0, 0)
    }

    private val title = label("Keyframes", 16f)
    private val back = button("Done") { showCurve(false) }
    private val more = button("Options") {}
    private val head = line()
    private val rowName = label("")
    private val curveButton = button("Curves") { showCurve(true) }
    private val copyButton = button("Copy") { copy() }
    private val pasteButton = button("Paste") { paste() }
    private val deleteButton = button("Delete") { delete() }
    private val value = Theme.text(context, "", 16f, BLUE).apply {
        typeface = android.graphics.Typeface.MONOSPACE
        setPadding(px(12), 0, px(4), 0)
    }
    private val strip = Strip(context)
    private val interpRow = line()
    private val interpValue = Theme.text(context, "Off", 14f, BLUE)
    private val graph = Graph(context)
    private val shapes = LinearLayout(context)
    private val graphTools = line()
    private val pasteGraph = button("Paste curve") { copiedGraph?.let { setEase(it) } }
    private val keyTools = line()
    private val ruler = Ruler(context)
    private val bubble = Theme.text(context, "", 14f, Theme.ON_ACCENT).apply {
        background = Theme.rounded(BLUE, 4 * d)
        setPadding(px(22), px(12), px(22), px(12))
        visibility = View.GONE
    }

    private fun LinearLayout.add(v: View, w: Int, h: Int, weight: Float = 0f) =
        addView(v, LinearLayout.LayoutParams(w, h, weight))

    init {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(4), px(12), px(6))
        }
        fun LinearLayout.spaced(v: View, w: Int, weight: Float = 0f) =
            addView(v, LinearLayout.LayoutParams(w, px(40), weight).apply { setMargins(px(3), 0, px(3), 0) })

        head.add(title, 0, MATCH_PARENT, 1f)
        head.spaced(back, px(84))
        head.spaced(more, px(84))
        more.setOnClickListener { menu(it) }
        column.add(head, MATCH_PARENT, px(44))

        val row = line()
        row.add(rowName, 0, MATCH_PARENT, 1f)
        row.add(value, WRAP_CONTENT, MATCH_PARENT)
        column.add(row, MATCH_PARENT, px(32))
        column.add(strip, MATCH_PARENT, px(40))

        column.add(graph, MATCH_PARENT, 0, 1f)
        for ((_, ease) in SHAPES) shapes.add(Shape(context, ease), 0, MATCH_PARENT, 1f)
        column.add(shapes, MATCH_PARENT, px(52))

        val copyGraph = button("Copy curve") {
            copiedGraph = remap.keys[remap.segment(playhead)].ease
            refresh()
        }
        val flipGraph = button("Flip curve") { setEase(remap.keys[remap.segment(playhead)].ease.flipped()) }
        for (b in listOf(copyGraph, pasteGraph, flipGraph)) graphTools.spaced(b, 0, 1f)
        column.add(graphTools, MATCH_PARENT, px(48))

        for (b in listOf(curveButton, copyButton, pasteButton, deleteButton)) keyTools.spaced(b, 0, 1f)
        column.add(keyTools, MATCH_PARENT, px(48))

        interpRow.background = Theme.rounded(Theme.CARD, 4 * d)
        interpRow.setPadding(px(8), 0, 0, 0)
        interpRow.add(label("Time Interpolation"), 0, MATCH_PARENT, 1f)
        interpValue.setPadding(px(12), 0, px(16), 0)
        interpRow.add(interpValue, WRAP_CONTENT, MATCH_PARENT)
        interpRow.setOnClickListener { interpolation() }
        column.add(interpRow, MATCH_PARENT, px(44))

        column.add(ruler, MATCH_PARENT, px(70))
        addView(column, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(bubble, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        var last = 0f
        var pending = 0f
        value.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    parent.requestDisallowInterceptTouchEvent(true)
                    last = e.rawY
                    pending = remap.valueAt(playhead)
                    showBubble()
                }
                MotionEvent.ACTION_MOVE -> {
                    val up = (last - e.rawY) / d
                    if (abs(up) >= 1) {
                        last = e.rawY
                        // about one 60 fps frame for every 3 dp of finger travel
                        pending = (pending + (up / 3 / 60 / clipSeconds).toFloat()).coerceIn(0f, 1f)
                        setValue(pending)
                        showBubble()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> bubble.visibility = View.GONE
            }
            true
        }
        showCurve(false)
    }

    private fun showBubble() {
        bubble.text = "Time Remap: " + Theme.time(remap.valueAt(playhead) * clipSeconds)
        bubble.visibility = View.VISIBLE
    }

    fun showCurve(on: Boolean) {
        curve = on
        title.text = if (on) "Curves" else "Keyframes"
        back.visibility = if (on) View.VISIBLE else View.GONE
        more.visibility = if (on) View.GONE else View.VISIBLE
        interpRow.visibility = if (on) View.GONE else View.VISIBLE
        keyTools.visibility = if (on) View.GONE else View.VISIBLE
        graph.visibility = if (on) View.VISIBLE else View.GONE
        shapes.visibility = if (on) View.VISIBLE else View.GONE
        graphTools.visibility = if (on) View.VISIBLE else View.GONE
        curveMode(on)
        refresh()
    }

    val inCurve get() = curve

    /** How fast the source plays at the playhead, in percent. Negative means backwards. */
    private fun speedAt(): Int {
        val a = (playhead - 0.005f).coerceIn(0f, 0.99f)
        return Math.round((remap.valueAt(a + 0.01f) - remap.valueAt(a)) / 0.01f / remap.length * 100)
    }

    private fun refresh() {
        val on = keyAt()
        fun show(v: View, yes: Boolean) { v.isEnabled = yes; v.alpha = if (yes) 1f else 0.35f }
        show(curveButton, on >= 0)
        show(copyButton, on >= 0)
        show(pasteButton, copied != null)
        show(deleteButton, on > 0 && on < remap.keys.size - 1)
        show(pasteGraph, copiedGraph != null)
        rowName.text = "Speed here: ${speedAt()}%"
        value.text = Theme.time(remap.valueAt(playhead) * clipSeconds)
        strip.invalidate()
        graph.invalidate()
        ruler.invalidate()
        for (i in 0 until shapes.childCount) shapes.getChildAt(i).invalidate()
    }

    /** Moves the playhead during playback. */
    fun follow(t: Float) {
        playhead = t
        refresh()
    }

    fun seek(t: Float) {
        playhead = t.coerceIn(0f, 1f)
        remap.keys.firstOrNull { abs(it.t - playhead) < 0.012f }?.let { playhead = it.t }
        refresh()
        changed()
    }

    private fun edit(keys: List<Key>) {
        val t = playhead
        remap = remap.copy(keys = keys)
        playhead = t
        refresh()
        changed()
    }

    /** Sets the source time at the playhead, adding a keyframe there if needed. */
    fun setValue(v: Float) {
        if (keyAt() < 0) addKey()
        val i = keyAt()
        if (i < 0) return
        edit(remap.keys.toMutableList().apply { this[i] = this[i].copy(v = v) })
    }

    fun addKey() {
        if (keyAt() >= 0) return
        val i = remap.segment(playhead)
        val key = Key(playhead, remap.valueAt(playhead), remap.keys[i].ease)
        edit(remap.keys.toMutableList().apply { add(i + 1, key) })
    }

    private fun delete() {
        val i = keyAt()
        if (i > 0 && i < remap.keys.size - 1) edit(remap.keys.filterIndexed { n, _ -> n != i })
    }

    private fun copy() {
        val i = keyAt()
        if (i < 0) return
        copied = remap.keys[i].v
        refresh()
        android.widget.Toast.makeText(context, "Keyframe copied", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun paste() {
        copied?.let { setValue(it) }
    }

    private fun setEase(ease: Ease) {
        val i = remap.segment(playhead)
        edit(remap.keys.toMutableList().apply { this[i] = this[i].copy(ease = ease) })
    }

    private fun Canvas.stroke(x1: Float, y1: Float, x2: Float, y2: Float, color: Int, w: Float = 1f) {
        paint.style = Paint.Style.STROKE
        paint.color = color
        paint.strokeWidth = w * d
        drawLine(x1, y1, x2, y2, paint)
    }

    private fun Canvas.dot(x: Float, y: Float, r: Float, color: Int) {
        paint.style = Paint.Style.FILL
        paint.color = color
        drawCircle(x, y, r, paint)
    }

    /** The "+" button and every keyframe as a dot. Tap one to jump to it, drag it to retime it. */
    private inner class Strip(c: Context) : View(c) {
        private var dragged = -1
        private var downX = 0f
        private var moved = false
        private fun left() = 52 * d
        private fun x(t: Float) = left() + t * (width - left() - 14 * d)
        private fun t(x: Float) = ((x - left()) / (width - left() - 14 * d)).coerceIn(0f, 1f)

        override fun onDraw(c: Canvas) {
            val mid = height / 2f
            paint.style = Paint.Style.FILL
            paint.color = BLUE
            c.drawRoundRect(0f, 4 * d, 32 * d, height - 4 * d, 4 * d, 4 * d, paint)
            c.stroke(10 * d, mid, 22 * d, mid, Theme.ON_ACCENT, 2f)
            c.stroke(16 * d, mid - 6 * d, 16 * d, mid + 6 * d, Theme.ON_ACCENT, 2f)
            c.stroke(left(), mid, width - 14 * d, mid, Theme.LINE, 2f)
            if (curve) {
                val i = remap.segment(playhead)
                c.stroke(x(remap.keys[i].t), mid, x(remap.keys[i + 1].t), mid, BLUE, 4f)
            }
            c.stroke(x(playhead), 0f, x(playhead), height.toFloat(), BLUE, 1.5f)
            val on = keyAt()
            remap.keys.forEachIndexed { i, k -> c.dot(x(k.t), mid, 8 * d, if (i == on) BLUE else INK) }
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    parent.requestDisallowInterceptTouchEvent(true)
                    downX = e.x
                    moved = false
                    dragged = -1
                    if (e.x < 34 * d) { addKey(); return true }
                    val i = remap.keys.indices.minByOrNull { abs(x(remap.keys[it].t) - e.x) }!!
                    if (abs(x(remap.keys[i].t) - e.x) < 18 * d) { dragged = i; seek(remap.keys[i].t) }
                    else seek(t(e.x))
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.x - downX) > 8 * d) moved = true
                    if (!moved || e.x < 34 * d && dragged < 0) return true
                    val i = dragged
                    if (i > 0 && i < remap.keys.size - 1) {
                        val lo = remap.keys[i - 1].t + 0.02f
                        val hi = remap.keys[i + 1].t - 0.02f
                        if (lo < hi) {
                            val at = t(e.x).coerceIn(lo, hi)
                            playhead = at
                            edit(remap.keys.toMutableList().apply { this[i] = this[i].copy(t = at) })
                        }
                    } else if (i < 0 && downX >= 34 * d) seek(t(e.x))
                }
            }
            return true
        }
    }

    /** One segment: from the keyframe's value (bottom) to the next one's (top), with two handles. */
    private inner class Graph(c: Context) : View(c) {
        private var handle = 0
        private fun left() = 22 * d
        private fun top() = 24 * d
        private fun w() = width - left() - 24 * d
        private fun h() = height - top() - 24 * d
        private fun gx(x: Float) = left() + x * w()
        private fun gy(y: Float) = top() + (1 - y) * h()

        override fun onDraw(c: Canvas) {
            paint.style = Paint.Style.FILL
            paint.color = Theme.CARD
            c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 4 * d, 4 * d, paint)
            val i = remap.segment(playhead)
            val a = remap.keys[i]
            val b = remap.keys[i + 1]
            val e = a.ease
            for (n in 0..10) {
                val color = if (n == 0 || n == 10) Theme.LINE else FAINT
                c.stroke(gx(n / 10f), gy(0f), gx(n / 10f), gy(1f), color)
                c.stroke(gx(0f), gy(n / 10f), gx(1f), gy(n / 10f), color)
            }
            val at = ((playhead - a.t) / (b.t - a.t)).coerceIn(0f, 1f)
            c.stroke(gx(at), gy(0f), gx(at), gy(1f), INK, 1.5f)
            val path = Path()
            for (n in 0..100) {
                val p = n / 100f
                if (n == 0) path.moveTo(gx(p), gy(e.at(p))) else path.lineTo(gx(p), gy(e.at(p)))
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 4 * d
            paint.color = BLUE
            c.drawPath(path, paint)
            c.stroke(gx(0f), gy(0f), gx(e.x1), gy(e.y1), INK, 1.5f)
            c.stroke(gx(1f), gy(1f), gx(e.x2), gy(e.y2), INK, 1.5f)
            paint.style = Paint.Style.FILL
            paint.color = Theme.DIM
            c.drawCircle(gx(0f), gy(0f), 4 * d, paint)
            c.drawCircle(gx(1f), gy(1f), 4 * d, paint)
            paint.color = INK
            c.drawCircle(gx(e.x1), gy(e.y1), 7 * d, paint)
            c.drawCircle(gx(e.x2), gy(e.y2), 7 * d, paint)
            paint.textSize = 10 * d
            c.drawText("(%.2f)".format(a.v), 4 * d, gy(0f) + 15 * d, paint)
            c.drawText("(%.2f)".format(b.v), gx(1f) - 24 * d, gy(1f) - 9 * d, paint)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val i = remap.segment(playhead)
            val ease = remap.keys[i].ease
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    parent.requestDisallowInterceptTouchEvent(true)
                    // grab whichever handle is closer, a finger does not need to hit it exactly
                    val first = hypot(e.x - gx(ease.x1), e.y - gy(ease.y1))
                    val second = hypot(e.x - gx(ease.x2), e.y - gy(ease.y2))
                    handle = if (minOf(first, second) > 56 * d) 0 else if (first <= second) 1 else 2
                }
                MotionEvent.ACTION_MOVE -> if (handle != 0) {
                    val x = ((e.x - left()) / w()).coerceIn(0f, 1f)
                    val y = (1 - (e.y - top()) / h()).coerceIn(-0.1f, 1.1f)
                    setEase(if (handle == 1) ease.copy(x1 = x, y1 = y) else ease.copy(x2 = x, y2 = y))
                }
            }
            return true
        }
    }

    /** A curve shape button down the side of the graph. */
    private inner class Shape(c: Context, private val ease: Ease) : View(c) {
        init { setOnClickListener { setEase(ease) } }

        override fun onDraw(c: Canvas) {
                        val s = minOf(width, height) - 16 * d
            val x = (width - s) / 2
            val y = (height - s) / 2
            val picked = remap.keys[remap.segment(playhead)].ease == ease
            if (picked) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2 * d
                paint.color = BLUE
                c.drawRoundRect(x - 6 * d, y - 6 * d, x + s + 6 * d, y + s + 6 * d, 4 * d, 4 * d, paint)
            }
            val path = Path()
            for (n in 0..24) {
                val p = n / 24f
                val px = x + p * s
                val py = y + s - ease.at(p) * s
                if (n == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f * d
            paint.color = if (picked) BLUE else INK
            c.drawPath(path, paint)
        }
    }

    /** The output timeline: start, middle and end timecodes and the playhead. Drag to scrub. */
    private inner class Ruler(c: Context) : View(c) {
        private fun x(t: Float) = 14 * d + t * (width - 28 * d)
        private var lines = FloatArray(0)
        private var linesFor: Remap? = null

        private fun frameLines(): FloatArray {
            if (linesFor === remap) return lines
            val found = ArrayList<Float>().apply { add(0f) }
            var passed = 0f
            var before = remap.valueAt(0f)
            for (n in 1..600) {
                val v = remap.valueAt(n / 600f)
                passed += abs(v - before)
                before = v
                if (passed >= 1f / 40) {
                    passed %= 1f / 40
                    found.add(n / 600f)
                }
            }
            linesFor = remap
            lines = found.toFloatArray()
            return lines
        }

        override fun onDraw(c: Canvas) {
            paint.style = Paint.Style.FILL
            paint.color = Theme.CARD
            c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 4 * d, 4 * d, paint)
            // one line for each equal step of source video: close lines are fast, wide gaps are slow
            for (t in frameLines()) c.stroke(x(t), 24 * d, x(t), height - 14 * d, INK, 2f)
            paint.style = Paint.Style.FILL
            paint.color = Theme.DIM
            paint.textSize = 11 * d
            val total = remap.length * clipSeconds
            for ((t, align) in listOf(0f to Paint.Align.LEFT, 0.5f to Paint.Align.CENTER, 1f to Paint.Align.RIGHT)) {
                paint.textAlign = align
                c.drawText(Theme.time(t * total), x(t), 16 * d, paint)
            }
            paint.textAlign = Paint.Align.LEFT
            for (k in remap.keys) c.dot(x(k.t), height - 7 * d, 4 * d, BLUE)
            c.stroke(x(playhead), 20 * d, x(playhead), height - 10 * d, BLUE, 3f)
            c.dot(x(playhead), 22 * d, 5 * d, BLUE)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.action == MotionEvent.ACTION_DOWN) parent.requestDisallowInterceptTouchEvent(true)
            if (e.action == MotionEvent.ACTION_DOWN || e.action == MotionEvent.ACTION_MOVE) {
                seek((e.x - 14 * d) / (width - 28 * d))
            }
            return true
        }
    }

    companion object {
        val SHAPES = listOf(
            "Linear" to Ease.LINEAR, "Smooth" to Ease.SMOOTH, "Fast start" to Ease.OUT,
            "Fast end" to Ease.IN, "Sharp" to Ease.SHARP, "Overshoot" to Ease.OVERSHOOT,
        )
    }
}
