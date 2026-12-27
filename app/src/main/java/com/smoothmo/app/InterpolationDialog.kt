package com.smoothmo.app

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import kotlin.math.roundToInt

/** Time interpolation for Time Remap. */
data class Interpolation(
    val on: Boolean = false,
    val motionBlur: Boolean = true,
    val blending: Boolean = true,
    val length: Float = 0.4f,
    val lengthMult: Float = 1f,
    val backward: Boolean = true,
    val hd: Boolean = true,
    val removeDuplicate: Boolean = true,
    val sensitivity: Float = 0.7f,
)

fun interpolationDialog(context: Context, start: Interpolation, done: (Interpolation) -> Unit) {
    var s = start
    val d = context.resources.displayMetrics.density
    fun px(n: Int) = (n * d).toInt()
    val box = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(16), px(8), px(16), 0)
    }

    fun row(name: String, into: LinearLayout = box) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(Theme.text(context, name, 12f).apply { gravity = Gravity.START }, LinearLayout.LayoutParams(px(92), WRAP_CONTENT))
        into.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, px(40)))
    }

    fun pick(name: String, a: String, b: String, second: Boolean, into: LinearLayout = box, set: (Boolean) -> Unit) {
        val group = RadioGroup(context).apply { orientation = RadioGroup.HORIZONTAL }
        val buttons = listOf(a, b).map {
            RadioButton(context).apply { text = it; textSize = 12f; setTextColor(Color.WHITE); id = View.generateViewId() }
        }
        buttons.forEach { group.addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
        group.check(buttons[if (second) 1 else 0].id)
        group.setOnCheckedChangeListener { _, id -> set(id == buttons[1].id) }
        row(name, into).addView(group, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    fun slide(name: String, value: Float, min: Float, max: Float, into: LinearLayout = box, set: (Float) -> Unit) {
        val line = row(name, into)
        val shown = Theme.text(context, "%.1f".format(value), 12f)
        val bar = SeekBar(context)
        val steps = ((max - min) * 10).roundToInt()
        bar.max = steps
        bar.progress = ((value - min) * 10).roundToInt()
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar?, v: Int, user: Boolean) {
                val x = min + v / 10f
                shown.text = "%.1f".format(x)
                set(x)
            }
            override fun onStartTrackingTouch(b: SeekBar?) {}
            override fun onStopTrackingTouch(b: SeekBar?) {}
        })
        line.addView(bar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        line.addView(shown, LinearLayout.LayoutParams(px(30), WRAP_CONTENT))
    }

    val mix = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val blur = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun sections() {
        mix.visibility = if (s.motionBlur) View.GONE else View.VISIBLE
        blur.visibility = if (s.motionBlur) View.VISIBLE else View.GONE
    }
    pick("Usage", "Frame Mix", "Motion Blur", s.motionBlur) { s = s.copy(motionBlur = it); sections() }
    box.addView(mix)
    box.addView(blur)
    pick("Frame Blending", "Blending", "Nearest", !s.blending, mix) { s = s.copy(blending = !it) }
    slide("Length", s.length, 0f, 1f, blur) { s = s.copy(length = it) }
    slide("Length Mult", s.lengthMult, 1f, 4f, blur) { s = s.copy(lengthMult = it) }
    pick("Direction", "Backward", "Forward", !s.backward, blur) { s = s.copy(backward = !it) }
    sections()
    pick("HD (slow)", "Off", "On", s.hd) { s = s.copy(hd = it) }
    pick("Remove Duplicate", "Off", "On", s.removeDuplicate) { s = s.copy(removeDuplicate = it) }
    slide("Motion Sensitivity", s.sensitivity, 0.1f, 1f) { s = s.copy(sensitivity = it) }
    box.addView(Theme.text(context, "Low = ghost        High = noisy", 10f, Theme.DIM))

    AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        .setTitle("Optical Flow")
        .setView(ScrollView(context).apply { addView(box) })
        .setPositiveButton("Enable") { _, _ -> done(s.copy(on = true)) }
        .setNegativeButton("Disable") { _, _ -> done(s.copy(on = false)) }
        .show()
}
