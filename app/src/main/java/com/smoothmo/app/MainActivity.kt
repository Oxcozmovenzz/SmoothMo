package com.smoothmo.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.*
import org.opencv.android.OpenCVLoader
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.pow

class MainActivity : Activity() {
    private var source: Uri? = null
    private var duration = 0.0
    private var processor: VideoProcessor? = null
    private var tracker: CameraTracker? = null

    private lateinit var video: VideoView
    private lateinit var still: ImageView
    private lateinit var empty: TextView
    private lateinit var editor: RemapView
    private lateinit var trim: TrimView
    private lateinit var trimLabel: TextView
    private lateinit var timeLabel: TextView
    private lateinit var lengthLabel: TextView
    private lateinit var frameField: DragField
    private lateinit var speedField: DragField
    private lateinit var quality: TextView
    private lateinit var overlay: LinearLayout
    private lateinit var percent: TextView
    private lateinit var presetRow: LinearLayout
    private val panels = ArrayList<View>()
    private val tabs = ArrayList<Pair<IconView, TextView>>()

    private var shortSide = 720
    private var outFps = 60
    private var blendMode = 0
    private var inputFps = 0.0
    private var sensitivity = 75
    private var motionBlur = false
    private var presetName = "Microwave"
    private var previewOf = ""   // settings the current preview was rendered with

    // frame preview, decoded off the UI thread
    private val frames = Executors.newSingleThreadExecutor()
    private val latest = AtomicInteger()
    private var retriever: MediaMetadataRetriever? = null

    private val d by lazy { resources.displayMetrics.density }
    private fun px(n: Int) = (n * d).toInt()

    private val prefs by lazy { getSharedPreferences("remaps", MODE_PRIVATE) }
    private fun allPresets() = LinkedHashMap(Remap.PRESETS).apply {
        prefs.all.forEach { (k, v) -> put("★ $k", Remap.decode(v as String)) }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun LinearLayout.put(v: View, w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, weight: Float = 0f, margin: Int = 0) =
        addView(v, LinearLayout.LayoutParams(w, h, weight).apply { setMargins(margin, margin, margin, margin) })

    private fun pill(text: String, color: Int = Theme.CARD, onClick: (TextView) -> Unit) = Theme.text(this, text).apply {
        background = Theme.rounded(color, 10 * d)
        setPadding(px(14), px(9), px(14), px(9))
        setOnClickListener { onClick(this) }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = Theme.BG
        window.navigationBarColor = Theme.BG
        val root = column().apply { setBackgroundColor(Theme.BG) }

        // top bar
        val top = row().apply { setPadding(px(12), px(8), px(12), px(8)) }
        top.put(IconView(this, "close").apply { setOnClickListener { pickVideo() } }, px(34), px(34))
        top.put(View(this), 0, 1, 1f)
        quality = pill("") { qualityMenu(it) }
        showQuality()
        top.put(quality, WRAP_CONTENT)
        val export = pill("Export") { render(shortSide, true) }.apply {
            setTextColor(Color.BLACK)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(196, 214, 255), Color.rgb(170, 250, 244))).apply { cornerRadius = 10 * d }
        }
        top.addView(export, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = px(10) })
        root.put(top)

        // preview
        val screen = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        video = VideoView(this)
        still = ImageView(this)
        empty = Theme.text(this, "Tap to add a video", 15f, Theme.DIM).apply { setOnClickListener { pickVideo() } }
        overlay = column().apply {
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(210, 0, 0, 0))
            isClickable = true
            visibility = View.GONE
        }
        percent = Theme.text(this, "0%", 28f)
        overlay.put(percent)
        overlay.put(Theme.text(this, "Keep the app open", 12f, Theme.DIM))
        overlay.put(pill("Cancel") { processor?.cancelled = true; tracker?.cancelled = true }, WRAP_CONTENT, margin = px(14))
        screen.addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        for (v in listOf(still, empty, overlay)) screen.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.put(screen, h = 0, weight = 1f)
        video.setOnPreparedListener { it.isLooping = true; video.start() }

        // play row
        val controls = row().apply { setPadding(px(14), px(4), px(14), px(4)) }
        timeLabel = Theme.text(this, "", 11f, Theme.DIM).apply { gravity = Gravity.START }
        lengthLabel = Theme.text(this, "", 11f, Theme.DIM).apply { gravity = Gravity.END }
        controls.put(timeLabel, 0, weight = 1f)
        controls.put(IconView(this, "play").apply { setOnClickListener { preview() } }, px(36), px(36))
        controls.put(lengthLabel, 0, weight = 1f)
        root.put(controls)

        // panels, one per tab
        val holder = FrameLayout(this).apply { setBackgroundColor(Theme.PANEL) }
        panels.addAll(listOf(clipPanel(), remapPanel(), presetPanel(), smoothPanel(), trackingPanel()))
        panels.forEach { holder.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
        root.put(holder, h = px(336))

        // bottom toolbar
        val bar = row()
        listOf("clip" to "Clip", "remap" to "Time Remap", "presets" to "Presets", "smooth" to "Smooth", "track" to "Tracking")
            .forEachIndexed { i, (icon, name) ->
                val tab = column().apply { gravity = Gravity.CENTER; setOnClickListener { showTab(i) } }
                val image = IconView(this, icon)
                val label = Theme.text(this, name, 10f)
                tab.put(image, px(26), px(26))
                tab.put(label)
                tabs.add(image to label)
                bar.put(tab, 0, px(60), 1f)
            }
        root.put(bar)
        setContentView(root)
        showTab(1)
        applyPreset("Microwave")
        if (!OpenCVLoader.initLocal()) toast("OpenCV failed to load on this phone")
    }

    private fun clipPanel(): View {
        val p = column().apply { setPadding(px(8), px(24), px(8), px(8)) }
        trimLabel = Theme.text(this, "Add a video first", 13f)
        p.put(trimLabel)
        trim = TrimView(this) { moved ->
            editor.clipSeconds = clip()
            editor.invalidate()
            update(false)
            showFrame(duration * moved)
        }
        p.put(trim, h = px(64), margin = px(8))
        p.put(Theme.text(this, "Drag the white handles. Microwave works best on one movement.", 11f, Theme.DIM))
        return p
    }

    private fun remapPanel(): View {
        val p = column()
        val fields = row().apply { setPadding(px(6), px(6), px(6), px(2)) }
        frameField = DragField(this, "KEYFRAME", "drag ▲ later ▼ earlier") { up ->
            val v = editor.remap.keys[editor.selected].v
            // one source frame (at 60 fps) for every 4 dp
            editor.setValue((v + (up / 4 / 60 / clip()).toFloat()).coerceIn(0f, 1f))
        }
        speedField = DragField(this, "SPEED", "drag ▲ slower ▼ faster") { up ->
            val now = editor.remap.speed(editor.remap.segment(editor.playhead))
            if (now > 0.001f) editor.setSpeed(now * 2f.pow(-up / 120))
        }
        fields.put(frameField, 0, px(64), 1.3f, px(3))
        fields.put(speedField, 0, px(64), 1.3f, px(3))
        val buttons = column()
        buttons.put(pill("+ Key") { editor.addKey() }.apply { setPadding(0, px(5), 0, px(5)) }, margin = px(2))
        buttons.put(pill("Delete") { editor.deleteKey() }.apply { setPadding(0, px(5), 0, px(5)) }, margin = px(2))
        fields.put(buttons, 0, weight = 0.8f)
        p.put(fields)
        editor = RemapView(this) { update(true) }
        p.put(editor, h = 0, weight = 1f)
        return p
    }

    private fun presetPanel(): View {
        val p = column().apply { gravity = Gravity.CENTER_VERTICAL }
        presetRow = row()
        p.put(HorizontalScrollView(this).apply { addView(presetRow); isHorizontalScrollBarEnabled = false })
        p.put(Theme.text(this, "Tap to apply. Hold a ★ preset to delete it.", 11f, Theme.DIM), margin = px(12))
        p.put(pill("Save current curve as preset") { savePreset() }, WRAP_CONTENT)
        p.gravity = Gravity.CENTER
        return p
    }

    private fun fillPresets() {
        presetRow.removeAllViews()
        allPresets().forEach { (name, r) ->
            val card = column().apply {
                gravity = Gravity.CENTER
                background = Theme.rounded(Theme.CARD, 12 * d, if (name == presetName) px(2) else 0, Theme.ACCENT)
                setOnClickListener { applyPreset(name); showTab(1) }
                setOnLongClickListener {
                    if (!name.startsWith("★ ")) return@setOnLongClickListener false
                    prefs.edit().remove(name.removePrefix("★ ")).apply()
                    fillPresets()
                    true
                }
            }
            card.put(CurveThumb(this, r), px(84), px(70))
            card.put(Theme.text(this, name, 11f).apply { maxLines = 1 }, px(84))
            card.setPadding(px(4), px(4), px(4), px(8))
            presetRow.put(card, WRAP_CONTENT, margin = px(5))
        }
    }

    /** A row of options where one is selected. */
    private fun choices(p: LinearLayout, title: String, names: List<String>, selected: Int, pick: (Int) -> Unit) {
        p.put(Theme.text(this, title, 11f, Theme.DIM).apply { gravity = Gravity.START }, margin = px(4))
        val line = row()
        val views = ArrayList<TextView>()
        fun mark(n: Int) = views.forEachIndexed { i, v ->
            v.background = Theme.rounded(Theme.CARD, 10 * d, if (i == n) px(2) else 0, Theme.ACCENT)
        }
        names.forEachIndexed { i, name ->
            val v = pill(name) { mark(i); pick(i) }.apply { textSize = 11f; setPadding(0, px(9), 0, px(9)) }
            views.add(v)
            line.put(v, 0, weight = 1f, margin = px(2))
        }
        mark(selected)
        p.put(line)
    }

    private fun smoothPanel(): View {
        val p = column().apply { setPadding(px(10), px(8), px(10), px(8)) }
        choices(p, "Time interpolation", listOf("Flow smooth", "Flow sharp", "Frame blend"), 0) { blendMode = it }
        choices(p, "Input frame rate of your clip", listOf("Auto", "23.976", "24", "25", "30", "60"), 0) {
            inputFps = doubleArrayOf(0.0, 24000.0 / 1001, 24.0, 25.0, 30.0, 60.0)[it]
        }
        val label = Theme.text(this, "Warp tolerance 75", 11f, Theme.DIM).apply { gravity = Gravity.START }
        p.put(label, margin = px(4))
        p.put(SeekBar(this).apply {
            max = 100
            progress = 75
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, user: Boolean) {
                    sensitivity = v
                    label.text = "Warp tolerance $v"
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        choices(p, "Motion blur", listOf("Off", "On"), 0) { motionBlur = it == 1 }
        return ScrollView(this).apply { addView(p) }
    }

    private fun trackingPanel(): View {
        val p = column().apply { setPadding(px(12), px(12), px(12), px(12)); gravity = Gravity.CENTER }
        val items = listOf(
            "Stick text\nTap a spot and the text stays on it" to CameraTracker.TEXT,
            "Stabilize\nSmooths out camera shake" to CameraTracker.STABILIZE,
            "Lock on point\nKeeps a spot in the same place" to CameraTracker.LOCK,
        )
        for ((name, mode) in items) p.put(pill(name) { openTracking(mode) }, margin = px(5))
        p.put(Theme.text(this, "2D tracking on the trimmed clip, saved to your gallery.", 11f, Theme.DIM))
        return p
    }

    private fun showTab(n: Int) {
        panels.forEachIndexed { i, v -> v.visibility = if (i == n) View.VISIBLE else View.GONE }
        tabs.forEachIndexed { i, (icon, label) ->
            val c = if (i == n) Theme.ACCENT else Color.WHITE
            icon.tint = c
            label.setTextColor(c)
        }
        if (n == 2) fillPresets()
    }

    private fun applyPreset(name: String) {
        presetName = name
        editor.clipSeconds = clip()
        editor.remap = allPresets().getValue(name)
        update(true)
    }

    private fun clip() = (duration * (trim.to - trim.from)).coerceAtLeast(0.1)
    private fun startSec() = duration * trim.from
    private fun endSec() = duration * trim.to
    private fun outSeconds() = editor.remap.length * clip()

    /** Refreshes every label, and optionally shows the source frame under the playhead. */
    private fun update(picture: Boolean) {
        val r = editor.remap
        frameField.value.text = Theme.time(r.keys[editor.selected].v * clip())
        val speed = r.speed(r.segment(editor.playhead))
        speedField.value.text = if (speed > 0.001f) "%.2fx".format(speed) else "Freeze"
        timeLabel.text = "${Theme.time(editor.playhead * outSeconds())}"
        lengthLabel.text = "Output %.1fs".format(outSeconds())
        trimLabel.text = if (source == null) "Add a video first"
        else "%.2fs to %.2fs  (%.2fs)".format(startSec(), endSec(), clip())
        if (picture) showFrame(startSec() + r.valueAt(editor.playhead) * clip())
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

    private fun play(file: File) {
        latest.incrementAndGet()
        still.visibility = View.GONE
        video.setVideoURI(Uri.fromFile(file))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun showQuality() { quality.text = "${shortSide}p · $outFps ▾" }

    private fun qualityMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        val options = listOf(720 to 30, 720 to 60, 1080 to 30, 1080 to 60)
        options.forEachIndexed { i, (s, f) -> menu.menu.add(0, i, i, "${s}p · $f fps") }
        menu.setOnMenuItemClickListener {
            shortSide = options[it.itemId].first
            outFps = options[it.itemId].second
            showQuality()
            true
        }
        menu.show()
    }

    private fun pickVideo() = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 1
    )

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
            toast("Could not open that video")
            return
        }
        source = uri
        previewOf = ""
        empty.visibility = View.GONE
        trim.from = 0f
        // microwave works on one movement, so start with a short part
        trim.to = if (duration > 1) (1 / duration).toFloat() else 1f
        trim.thumbs = emptyList()
        val length = duration
        frames.execute {
            retriever?.release()
            retriever = r
            val thumbs = (0 until 8).mapNotNull {
                runCatching {
                    r.getScaledFrameAtTime((length * (it + 0.5) / 8 * 1e6).toLong(),
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160)
                }.getOrNull()
            }
            runOnUiThread { trim.thumbs = thumbs }
        }
        applyPreset(presetName)
        showTab(0)
    }

    private fun options(short: Int) = Options(
        editor.remap, outSeconds(), startSec(), endSec(), outFps, short,
        motionBlur, inputFps, sensitivity, blendMode
    )

    private fun signature() = listOf(
        source, editor.remap.encode(), startSec(), endSec(), outFps, motionBlur, inputFps, sensitivity, blendMode
    ).joinToString()

    private fun preview() {
        val file = File(cacheDir, "preview.mp4")
        if (source != null && previewOf == signature() && file.exists()) play(file) else render(360, false)
    }

    private fun render(short: Int, save: Boolean) {
        val uri = source ?: return pickVideo()
        if (clip() < 0.1 || outSeconds() > 120) return toast("Keep the output under 2 minutes")
        val options = options(short)
        val made = signature()
        val p = VideoProcessor(this).also { processor = it }
        val out = File(cacheDir, if (save) "export.mp4" else "preview.mp4")
        job(out, { report -> p.process(uri, options, out, report) }, { p.cancelled }, save) {
            if (!save) previewOf = made
        }
    }

    /** Runs a long task with the progress overlay, then plays the result. */
    private fun job(out: File, work: ((Int) -> Unit) -> Unit, cancelled: () -> Boolean, save: Boolean, done: () -> Unit) {
        latest.incrementAndGet()
        video.stopPlayback()
        percent.text = "0%"
        overlay.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            var error: String? = null
            try {
                var last = -1
                work { v -> if (v != last) { last = v; runOnUiThread { percent.text = "$v%" } } }
                if (!cancelled() && save) saveToGallery(out)
            } catch (e: Throwable) {
                error = e.message ?: e.javaClass.simpleName
            }
            runOnUiThread {
                overlay.visibility = View.GONE
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                when {
                    error != null -> { toast("Failed: $error"); update(true) }
                    cancelled() -> update(true)
                    else -> {
                        done()
                        play(out)
                        if (save) toast("Saved to Movies/SmoothMo")
                    }
                }
            }
        }
    }

    private fun openTracking(mode: Int) {
        val uri = source ?: return pickVideo()
        if (clip() < 0.3) return toast("Select at least 0.3 seconds")
        if (mode == CameraTracker.STABILIZE) return track(uri, mode, 0.5f, 0.5f, "")
        pickPoint(uri) { x, y ->
            if (mode == CameraTracker.LOCK) track(uri, mode, x, y, "")
            else {
                val input = EditText(this).apply { hint = "Your text" }
                AlertDialog.Builder(this).setTitle("Text to place").setView(input)
                    .setPositiveButton("Track") { _, _ ->
                        track(uri, mode, x, y, input.text.toString().ifBlank { "TEXT" })
                    }.setNegativeButton("Cancel", null).show()
            }
        }
    }

    /** Shows the first trimmed frame and returns where it was tapped, as 0..1. */
    @SuppressLint("ClickableViewAccessibility")
    private fun pickPoint(uri: Uri, done: (Float, Float) -> Unit) {
        val r = MediaMetadataRetriever()
        val bitmap = try {
            r.setDataSource(this, uri)
            r.getFrameAtTime((startSec() * 1e6).toLong(), MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (e: Exception) { null } finally { r.release() }
        if (bitmap == null) return toast("Could not read a frame")
        val image = ImageView(this).apply { setImageBitmap(bitmap); adjustViewBounds = true }
        val dialog = AlertDialog.Builder(this).setTitle("Tap the spot to track").setView(image).show()
        image.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_UP) {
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
        val short = shortSide
        val t = CameraTracker(this).also { tracker = it }
        val out = File(cacheDir, "tracked.mp4")
        job(out, { report -> t.process(uri, from, to, short, mode, x, y, text, out, report) }, { t.cancelled }, true) {}
    }

    private fun savePreset() {
        val name = EditText(this).apply { hint = "Preset name" }
        AlertDialog.Builder(this).setTitle("Save preset").setView(name)
            .setPositiveButton("Save") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isNotEmpty()) {
                    prefs.edit().putString(n, editor.remap.encode()).apply()
                    presetName = "★ $n"
                    fillPresets()
                }
            }.setNegativeButton("Cancel", null).show()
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
