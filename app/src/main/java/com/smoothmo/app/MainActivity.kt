package com.smoothmo.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.widget.*
import org.opencv.android.OpenCVLoader
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private var source: Uri? = null
    private var duration = 0.0
    private var processor: VideoProcessor? = null

    private lateinit var video: VideoView
    private lateinit var curve: CurveView
    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    private lateinit var start: SeekBar
    private lateinit var end: SeekBar
    private lateinit var moment: SeekBar
    private lateinit var trimLabel: TextView
    private lateinit var presets: Spinner
    private lateinit var fps: Spinner
    private lateinit var direction: Spinner
    private lateinit var size: Spinner
    private lateinit var blur: CheckBox
    private val busyOff = ArrayList<Button>()
    private lateinit var cancel: Button
    private var baseCurve = SpeedCurve.PRESETS.values.first()

    private val prefs by lazy { getSharedPreferences("presets", MODE_PRIVATE) }
    private fun allPresets() = LinkedHashMap(SpeedCurve.PRESETS).apply {
        prefs.all.forEach { (k, v) -> put("★ $k", SpeedCurve.decode(v as String)) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        fun label(t: String) = TextView(this).also { it.text = t; root.addView(it) }
        fun button(t: String, f: () -> Unit) = Button(this).also { b -> b.text = t; b.setOnClickListener { f() }; root.addView(b) }
        fun slider(value: Int) = SeekBar(this).also { it.max = 1000; it.progress = value; root.addView(it) }
        fun spinner(items: List<String>) = Spinner(this).also { it.adapter = adapter(items); root.addView(it) }

        busyOff += button("Pick video") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 1)
        }
        video = VideoView(this)
        root.addView(video, LinearLayout.LayoutParams(MATCH_PARENT, pad * 14))
        video.setOnPreparedListener { it.isLooping = true; video.start() }

        trimLabel = label("Trim")
        start = slider(0)
        end = slider(1000)
        onChange(start) { showTrim(); video.seekTo((startSec() * 1000).toInt()) }
        onChange(end) { showTrim(); video.seekTo((endSec() * 1000).toInt()) }

        label("Preset")
        presets = spinner(allPresets().keys.toList())
        label("Quick smooth speed")
        val speeds = LinearLayout(this)
        for (percent in listOf(75, 50, 25, 10)) speeds.addView(
            Button(this).apply {
                text = "$percent%"
                setOnClickListener {
                    val i = allPresets().keys.indexOf("Smooth $percent%")
                    if (presets.selectedItemPosition != i) presets.setSelection(i) else {
                        // already selected: undo any edits to it
                        baseCurve = SpeedCurve.flat(percent / 100f)
                        curve.curve = baseCurve
                        moment.progress = 500
                        direction.setSelection(0)
                    }
                }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(speeds)
        label("Direction")
        direction = spinner(Motion.values().map { it.label })
        label("Effect moment (move the ramp earlier or later)")
        moment = slider(500)
        curve = CurveView(this)
        root.addView(curve, LinearLayout.LayoutParams(MATCH_PARENT, pad * 13))
        label("Drag dots. Tap to add. Hold a dot to delete.")
        presets.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) {
                baseCurve = allPresets().values.elementAt(pos)
                moment.progress = 500
                curve.curve = baseCurve
                direction.setSelection(baseCurve.motion.ordinal)
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        onChange(moment) { curve.curve = baseCurve.centeredAt(moment.progress / 1000f) }
        button("Save as my preset") { savePreset() }

        label("Output frame rate")
        fps = spinner(listOf("30 fps", "60 fps"))
        label("Export size")
        size = spinner(listOf("720p", "1080p"))
        blur = CheckBox(this).apply { text = "Motion blur (slower)" }
        root.addView(blur)

        busyOff += button("Quick preview (360p)") { run(360, false) }
        busyOff += button("Export to gallery") { run(if (size.selectedItemPosition == 0) 720 else 1080, true) }
        cancel = button("Cancel") { processor?.cancelled = true }
        cancel.isEnabled = false
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).also { root.addView(it) }
        status = label("Pick a video to begin. Output has no sound.")

        setContentView(ScrollView(this).apply { addView(root) })
        if (!OpenCVLoader.initLocal()) status.text = "OpenCV failed to load on this phone"
    }

    private fun adapter(items: List<String>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)

    private fun onChange(s: SeekBar, f: () -> Unit) = s.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, p: Int, user: Boolean) { if (user) f() }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    })

    private fun startSec() = duration * start.progress / 1000
    private fun endSec() = duration * end.progress / 1000
    private fun showTrim() { trimLabel.text = "Trim: %.1fs to %.1fs".format(startSec(), endSec()) }

    private fun selected() = curve.curve.with(Motion.values()[direction.selectedItemPosition])

    private fun savePreset() {
        val name = EditText(this).apply { hint = "Preset name" }
        AlertDialog.Builder(this).setTitle("Save preset").setView(name)
            .setPositiveButton("Save") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isNotEmpty()) {
                    prefs.edit().putString(n, selected().encode()).apply()
                    presets.adapter = adapter(allPresets().keys.toList())
                    presets.setSelection(allPresets().keys.indexOf("★ $n"))
                }
            }.setNegativeButton("Cancel", null).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (request != 1 || result != RESULT_OK) return
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(this, uri)
            duration = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0) / 1000.0
        } catch (e: Exception) {
            status.text = "Could not open that video"
            return
        } finally {
            r.release()
        }
        source = uri
        start.progress = 0
        // start with at most 5 seconds selected so the first render is manageable
        end.progress = if (duration > 5) (5000 / duration).toInt() else 1000
        showTrim()
        video.setVideoURI(uri)
        status.text = "Ready"
    }

    private fun run(shortSide: Int, save: Boolean) {
        val uri = source ?: run { status.text = "Pick a video first"; return }
        if (endSec() - startSec() < 0.3) { status.text = "Select at least 0.3 seconds"; return }
        val options = Options(
            selected(), startSec(), endSec(),
            if (fps.selectedItemPosition == 0) 30 else 60, shortSide, blur.isChecked
        )
        val p = VideoProcessor(this).also { processor = it }
        busy(true)
        video.stopPlayback()
        status.text = "Rendering… keep the app open"
        thread {
            val out = File(cacheDir, if (save) "export.mp4" else "preview.mp4")
            val message = try {
                var last = -1
                p.process(uri, options, out) { v -> if (v != last) { last = v; runOnUiThread { bar.progress = v } } }
                when {
                    p.cancelled -> "Cancelled"
                    save -> { saveToGallery(out); "Saved to Movies/SmoothMo" }
                    else -> "Preview ready"
                }
            } catch (e: Throwable) {
                "Failed: ${e.message ?: e.javaClass.simpleName}"
            }
            runOnUiThread {
                busy(false)
                status.text = message
                video.setVideoURI(if (message.startsWith("Saved") || message == "Preview ready") Uri.fromFile(out) else uri)
            }
        }
    }

    private fun busy(on: Boolean) {
        busyOff.forEach { it.isEnabled = !on }
        cancel.isEnabled = on
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun saveToGallery(file: File) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "SmoothMo_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SmoothMo")
        }
        val dest = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create the gallery file")
        contentResolver.openOutputStream(dest)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
    }

    override fun onDestroy() {
        processor?.cancelled = true
        super.onDestroy()
    }
}
