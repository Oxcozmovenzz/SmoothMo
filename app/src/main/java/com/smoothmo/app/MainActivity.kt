package com.smoothmo.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.widget.*
import org.opencv.android.OpenCVLoader
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private var source: Uri? = null
    private var duration = 0.0
    private var processor: VideoProcessor? = null
    private var tracker: CameraTracker? = null

    private lateinit var video: VideoView
    private lateinit var still: ImageView
    private lateinit var editor: RemapView
    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    private lateinit var start: SeekBar
    private lateinit var end: SeekBar
    private lateinit var value: SeekBar
    private lateinit var lengthBar: SeekBar
    private lateinit var trimLabel: TextView
    private lateinit var valueLabel: TextView
    private lateinit var lengthLabel: TextView
    private lateinit var presets: Spinner
    private lateinit var fps: Spinner
    private lateinit var size: Spinner
    private lateinit var interpolation: Spinner
    private lateinit var inputRate: Spinner
    private lateinit var sensitivity: SeekBar
    private lateinit var blur: CheckBox
    private lateinit var cancel: Button
    private val busyOff = ArrayList<Button>()

    // frame preview, decoded off the UI thread
    private val frames = Executors.newSingleThreadExecutor()
    private val latest = AtomicInteger()
    private var retriever: MediaMetadataRetriever? = null

    private val prefs by lazy { getSharedPreferences("remaps", MODE_PRIVATE) }
    private fun allPresets() = LinkedHashMap(Remap.PRESETS).apply {
        prefs.all.forEach { (k, v) -> put("★ $k", Remap.decode(v as String)) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val dp = resources.displayMetrics.density
        fun px(n: Int) = (n * dp).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(12), px(12), px(12), px(12)) }
        fun label(t: String, into: LinearLayout = root) = TextView(this).also { it.text = t; into.addView(it) }
        fun button(t: String, into: LinearLayout = root, f: () -> Unit) = Button(this).also { b ->
            b.text = t
            b.setOnClickListener { f() }
            if (into === root) into.addView(b)
            else into.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        fun slider(max: Int, at: Int, into: LinearLayout = root) = SeekBar(this).also { it.max = max; it.progress = at; into.addView(it) }
        fun spinner(items: List<String>, into: LinearLayout = root) = Spinner(this).also { it.adapter = adapter(items); into.addView(it) }
        fun row() = LinearLayout(this).also { root.addView(it) }

        busyOff += button("Pick video") {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 1)
        }
        val screen = FrameLayout(this)
        still = ImageView(this)
        video = VideoView(this)
        screen.addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        screen.addView(still, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(screen, LinearLayout.LayoutParams(MATCH_PARENT, px(260)))
        video.setOnPreparedListener { it.isLooping = true; video.start() }

        trimLabel = label("Clip to use")
        start = slider(1000, 0)
        end = slider(1000, 1000)
        onChange(start) { showTrim(); showFrame(startSec()) }
        onChange(end) { showTrim(); showFrame(endSec()) }

        presets = spinner(allPresets().keys.toList())
        label("Time Remap").apply { textSize = 18f }
        editor = RemapView(this) { refresh() }
        root.addView(editor, LinearLayout.LayoutParams(MATCH_PARENT, px(380)))
        val keys = row()
        button("+ Keyframe", keys) { editor.addKey() }
        button("Delete", keys) { editor.deleteKey() }
        button("Save preset", keys) { savePreset() }
        valueLabel = label("")
        value = slider(1000, 1000)
        onChange(value) { editor.setValue(value.progress / 1000f) }
        lengthLabel = label("")
        lengthBar = slider(600, 40)
        onChange(lengthBar) { refresh() }

        presets.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) = loadPreset()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        label("Time interpolation")
        interpolation = spinner(listOf("Optical flow (smooth)", "Optical flow (sharp)", "Frame blend"))
        val advanced = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        button("Advanced") { advanced.visibility = if (advanced.visibility == View.GONE) View.VISIBLE else View.GONE }
        root.addView(advanced)
        label("Input frame rate of your clip", advanced)
        inputRate = spinner(listOf("Auto", "23.976", "24", "25", "30", "60"), advanced)
        val senseLabel = label("Motion sensitivity 75", advanced)
        sensitivity = slider(100, 75, advanced)
        onChange(sensitivity) { senseLabel.text = "Motion sensitivity ${sensitivity.progress}" }
        blur = CheckBox(this).apply { text = "Motion blur (slower)" }
        advanced.addView(blur)
        label("Export")
        fps = spinner(listOf("30 fps", "60 fps"))
        fps.setSelection(1)
        size = spinner(listOf("720p", "1080p"))

        busyOff += button("Preview (360p)") { run(360, false) }
        busyOff += button("Export to gallery") { run(if (size.selectedItemPosition == 0) 720 else 1080, true) }
        busyOff += button("Camera tracking") { openTracking() }
        cancel = button("Cancel") { processor?.cancelled = true; tracker?.cancelled = true }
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
    private fun clip() = (endSec() - startSec()).coerceAtLeast(0.1)
    private fun outSeconds() = 0.1 * (lengthBar.progress + 2)

    private fun showTrim() {
        trimLabel.text = "Clip to use: %.2fs to %.2fs".format(startSec(), endSec())
        editor.clipSeconds = clip()
        loadLength(editor.remap)
        editor.invalidate()
    }

    private fun loadLength(r: Remap) {
        lengthBar.progress = (r.length * clip() * 10 - 2).roundToInt().coerceIn(0, lengthBar.max)
        refresh(false)
    }

    private fun loadPreset() {
        val r = allPresets().values.elementAt(presets.selectedItemPosition)
        editor.clipSeconds = clip()
        editor.remap = r
        loadLength(r)
    }

    /** Updates the labels, and the picture to the frame under the playhead. */
    private fun refresh(picture: Boolean = true) {
        val key = editor.remap.keys[editor.selected]
        value.progress = (key.v * 1000).roundToInt()
        valueLabel.text = "Selected keyframe shows source %.2fs".format(key.v * clip())
        lengthLabel.text = "Output length: %.1fs".format(outSeconds())
        if (picture) showFrame(startSec() + editor.remap.valueAt(editor.playhead) * clip())
    }

    private fun showFrame(sec: Double) {
        if (source == null) return
        val ticket = latest.incrementAndGet()
        video.stopPlayback()
        still.visibility = View.VISIBLE
        frames.execute {
            if (ticket != latest.get()) return@execute
            val b = runCatching {
                retriever?.getScaledFrameAtTime((sec * 1e6).toLong(), MediaMetadataRetriever.OPTION_CLOSEST, 640, 640)
            }.getOrNull() ?: return@execute
            runOnUiThread { if (ticket == latest.get()) still.setImageBitmap(b) }
        }
    }

    private fun play(uri: Uri) {
        latest.incrementAndGet()
        still.visibility = View.GONE
        video.setVideoURI(uri)
    }

    private fun savePreset() {
        val name = EditText(this).apply { hint = "Preset name" }
        AlertDialog.Builder(this).setTitle("Save preset").setView(name)
            .setPositiveButton("Save") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isNotEmpty()) {
                    val r = editor.remap.copy(length = (outSeconds() / clip()).toFloat())
                    prefs.edit().putString(n, r.encode()).apply()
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
            r.release()
            status.text = "Could not open that video"
            return
        }
        frames.execute { retriever?.release(); retriever = r }
        source = uri
        start.progress = 0
        // microwave works on one movement, so start with a short part
        end.progress = if (duration > 1) (1000 / duration).toInt() else 1000
        showTrim()
        showFrame(startSec())
        status.text = "Ready. Trim to one movement, then tap Preview."
    }

    private fun run(shortSide: Int, save: Boolean) {
        val uri = source ?: run { status.text = "Pick a video first"; return }
        if (endSec() - startSec() < 0.1) { status.text = "Select a longer part"; return }
        val options = Options(
            editor.remap, outSeconds(), startSec(), endSec(),
            if (fps.selectedItemPosition == 0) 30 else 60, shortSide, blur.isChecked,
            doubleArrayOf(0.0, 24000.0 / 1001, 24.0, 25.0, 30.0, 60.0)[inputRate.selectedItemPosition],
            sensitivity.progress, interpolation.selectedItemPosition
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
                play(if (message.startsWith("Saved") || message == "Preview ready") Uri.fromFile(out) else uri)
            }
        }
    }

    private fun openTracking() {
        val uri = source ?: run { status.text = "Pick a video first"; return }
        if (endSec() - startSec() < 0.3) { status.text = "Select at least 0.3 seconds"; return }
        val modes = arrayOf("Stick text to the scene", "Stabilize shaky camera", "Lock camera onto a point")
        AlertDialog.Builder(this).setTitle("Camera tracking").setItems(modes) { _, mode ->
            if (mode == CameraTracker.STABILIZE) track(uri, mode, 0.5f, 0.5f, "")
            else pickPoint(uri) { x, y ->
                if (mode == CameraTracker.LOCK) track(uri, mode, x, y, "")
                else {
                    val input = EditText(this).apply { hint = "Your text" }
                    AlertDialog.Builder(this).setTitle("Text to place").setView(input)
                        .setPositiveButton("Track") { _, _ ->
                            track(uri, mode, x, y, input.text.toString().ifBlank { "TEXT" })
                        }.setNegativeButton("Cancel", null).show()
                }
            }
        }.show()
    }

    /** Shows the first trimmed frame and returns where it was tapped, as 0..1. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun pickPoint(uri: Uri, done: (Float, Float) -> Unit) {
        val r = MediaMetadataRetriever()
        val bitmap = try {
            r.setDataSource(this, uri)
            r.getFrameAtTime((startSec() * 1e6).toLong(), MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (e: Exception) { null } finally { r.release() }
        if (bitmap == null) { status.text = "Could not read a frame"; return }
        val image = ImageView(this).apply { setImageBitmap(bitmap); adjustViewBounds = true }
        val dialog = AlertDialog.Builder(this).setTitle("Tap the spot to track").setView(image).show()
        image.setOnTouchListener { v, e ->
            if (e.action == android.view.MotionEvent.ACTION_UP) {
                val p = floatArrayOf(e.x, e.y)
                val inverse = android.graphics.Matrix()
                image.imageMatrix.invert(inverse)
                inverse.mapPoints(p)
                dialog.dismiss()
                done((p[0] / bitmap.width).coerceIn(0f, 1f), (p[1] / bitmap.height).coerceIn(0f, 1f))
                v.performClick()
            }
            true
        }
    }

    private fun track(uri: Uri, mode: Int, x: Float, y: Float, text: String) {
        val from = startSec()
        val to = endSec()
        val short = if (size.selectedItemPosition == 0) 720 else 1080
        val t = CameraTracker(this).also { tracker = it }
        busy(true)
        video.stopPlayback()
        status.text = "Tracking… keep the app open"
        thread {
            val out = File(cacheDir, "tracked.mp4")
            val message = try {
                var last = -1
                t.process(uri, from, to, short, mode, x, y, text, out) { v ->
                    if (v != last) { last = v; runOnUiThread { bar.progress = v } }
                }
                if (t.cancelled) "Cancelled" else { saveToGallery(out); "Saved to Movies/SmoothMo" }
            } catch (e: Throwable) {
                "Failed: ${e.message ?: e.javaClass.simpleName}"
            }
            runOnUiThread {
                busy(false)
                status.text = message
                play(if (message.startsWith("Saved")) Uri.fromFile(out) else uri)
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
        tracker?.cancelled = true
        frames.execute { retriever?.release(); retriever = null }
        frames.shutdown()
        super.onDestroy()
    }
}
