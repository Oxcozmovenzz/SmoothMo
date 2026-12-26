package com.smoothmo.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.*
import org.opencv.android.OpenCVLoader
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.pow
import kotlin.math.roundToInt

private const val HOME = -1
private const val TWIXTOR = 0
private const val REMAP = 1
private const val TRACK = 2

class MainActivity : Activity() {
    private var tool = HOME
    private var source: Uri? = null
    private var duration = 0.0
    private var shortSide = 720
    private var outFps = 60

    // Twixtor settings
    private var speed = 50
    private var inputFps = 0.0
    private var vectors = 3
    private var interp = FlowInterpolator.MOTION
    private var sensitivity = 70
    private var imagePrep = false

    // Time remap settings
    private var frameBlend = false

    // Tracking settings
    private var trackMode = Track.TEXT
    private var words = "TEXT"
    private var wordSize = 0.1f
    private var wordColor = Color.WHITE

    private var processor: VideoProcessor? = null
    private var renderer: TrackRenderer? = null
    @Volatile private var loadCancelled = false
    private var proxy: Proxy? = null
    private var proxyOf = ""
    private var renderedOf = ""
    private var playing = false
    private var startedAt = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var home: View
    private lateinit var workspace: View
    private lateinit var heading: TextView
    private lateinit var quality: TextView
    private lateinit var preview: PreviewView
    private lateinit var video: VideoView
    private lateinit var overlay: LinearLayout
    private lateinit var percent: TextView
    private lateinit var playButton: IconView
    private lateinit var info: TextView
    private lateinit var trim: TrimView
    private lateinit var editor: RemapView
    private lateinit var frameField: DragField
    private lateinit var speedField: DragField
    private lateinit var twixSpeed: DragField
    private lateinit var scrub: SeekBar
    private lateinit var trackStatus: TextView
    private val panels = ArrayList<View>()
    private val d by lazy { resources.displayMetrics.density }
    private fun px(n: Int) = (n * d).toInt()

    private val prefs by lazy { getSharedPreferences("remaps", MODE_PRIVATE) }
    private fun allPresets() = LinkedHashMap(Remap.PRESETS).apply {
        // the plain speed presets belong to Twixtor now
        keys.removeAll { it.startsWith("Smooth ") }
        prefs.all.forEach { (k, v) -> put("★ $k", Remap.decode(v as String)) }
    }

    // ---------- layout helpers ----------
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun LinearLayout.put(v: View, w: Int = MATCH_PARENT, h: Int = WRAP_CONTENT, weight: Float = 0f, margin: Int = 0) =
        addView(v, LinearLayout.LayoutParams(w, h, weight).apply { setMargins(margin, margin, margin, margin) })

    private fun pill(text: String, onClick: (TextView) -> Unit) = Theme.text(this, text, 12f).apply {
        background = Theme.rounded(Theme.CARD, 10 * d)
        setPadding(px(12), px(9), px(12), px(9))
        setOnClickListener { onClick(this) }
    }

    private fun caption(p: LinearLayout, s: String) =
        Theme.text(this, s, 11f, Theme.DIM).also { it.gravity = Gravity.START; p.put(it, margin = px(3)) }

    private fun choices(p: LinearLayout, title: String, names: List<String>, selected: Int, pick: (Int) -> Unit) {
        caption(p, title)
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

    private fun slider(max: Int, at: Int, moved: (Int) -> Unit) = SeekBar(this).apply {
        this.max = max
        progress = at
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, v: Int, user: Boolean) { if (user) moved(v) }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = Theme.BG
        window.navigationBarColor = Theme.BG
        val root = FrameLayout(this).apply { setBackgroundColor(Theme.BG) }
        home = buildHome()
        workspace = buildWorkspace()
        root.addView(home)
        root.addView(workspace)
        setContentView(root)
        open(HOME)
        if (!OpenCVLoader.initLocal()) toast("OpenCV failed to load on this phone")
    }

    private fun buildHome(): View {
        val p = column().apply { setPadding(px(18), px(40), px(18), px(18)) }
        p.put(Theme.text(this, "SmoothMo", 30f).apply { gravity = Gravity.START })
        p.put(Theme.text(this, "Tools for editors", 13f, Theme.DIM).apply { gravity = Gravity.START })
        val tools = listOf(
            Triple("smooth", "Twixtor", "Smooth slow motion with optical flow"),
            Triple("remap", "Time Remap", "Keyframes and curves, plays instantly"),
            Triple("track", "Tracking", "Track a target, add text, stabilize"),
        )
        tools.forEachIndexed { i, (icon, name, about) ->
            val card = row().apply {
                background = Theme.rounded(Theme.PANEL, 16 * d)
                setPadding(px(18), px(22), px(18), px(22))
                setOnClickListener { open(i) }
            }
            card.put(IconView(this, icon).apply { tint = Theme.ACCENT }, px(40), px(40))
            val text = column().apply { setPadding(px(16), 0, 0, 0) }
            text.put(Theme.text(this, name, 18f).apply { gravity = Gravity.START })
            text.put(Theme.text(this, about, 12f, Theme.DIM).apply { gravity = Gravity.START })
            card.put(text, 0, weight = 1f)
            p.addView(card, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(16) })
        }
        return p
    }

    private fun buildWorkspace(): View {
        val root = column()
        val top = row().apply { setPadding(px(12), px(8), px(12), px(8)) }
        top.put(IconView(this, "close").apply { setOnClickListener { open(HOME) } }, px(32), px(32))
        heading = Theme.text(this, "", 16f).apply { gravity = Gravity.START; setPadding(px(10), 0, 0, 0) }
        top.put(heading, 0, weight = 1f)
        quality = pill("") { qualityMenu(it) }
        showQuality()
        top.put(quality, WRAP_CONTENT)
        val export = pill("Export") { export() }.apply {
            setTextColor(Color.BLACK)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(196, 214, 255), Color.rgb(170, 250, 244))).apply { cornerRadius = 10 * d }
        }
        top.addView(export, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = px(8) })
        root.put(top)

        val screen = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        video = VideoView(this)
        preview = PreviewView(this)
        overlay = column().apply {
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(210, 0, 0, 0))
            isClickable = true
            visibility = View.GONE
        }
        percent = Theme.text(this, "", 26f)
        overlay.put(percent)
        overlay.put(pill("Cancel") { cancelAll() }, WRAP_CONTENT, margin = px(14))
        screen.addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        screen.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        screen.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.put(screen, h = 0, weight = 1f)
        video.setOnPreparedListener { it.isLooping = true; video.start() }
        preview.setOnClickListener { if (source == null) pickVideo() }

        val controls = row().apply { setPadding(px(12), px(4), px(12), px(4)) }
        info = Theme.text(this, "", 11f, Theme.DIM).apply { gravity = Gravity.START }
        controls.put(info, 0, weight = 1f)
        playButton = IconView(this, "play").apply { setOnClickListener { play() } }
        controls.put(playButton, px(34), px(34))
        controls.put(pill("Change video") { pickVideo() }.apply { gravity = Gravity.END }, 0, weight = 1f)
        root.put(controls)

        trim = TrimView(this) { moved ->
            clipChanged()
            showSource(duration * moved)
        }
        root.put(trim, h = px(48), margin = px(6))

        val holder = FrameLayout(this).apply { setBackgroundColor(Theme.PANEL) }
        panels.addAll(listOf(twixtorPanel(), remapPanel(), trackPanel()))
        panels.forEach { holder.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
        root.put(holder, h = px(330))
        return root
    }

    private fun twixtorPanel(): View {
        val p = column().apply { setPadding(px(10), px(8), px(10), px(12)) }
        twixSpeed = DragField(this, "SPEED %", "drag ▲ slower ▼ faster") { up ->
            speed = (speed - (up / 3).roundToInt()).coerceIn(5, 100)
            twixChanged()
        }
        p.put(twixSpeed, h = px(66))
        val quick = row()
        for (v in listOf(75, 50, 25, 10)) {
            quick.put(pill("$v%") { speed = v; twixChanged() }, 0, weight = 1f, margin = px(2))
        }
        p.put(quick)
        choices(p, "Input: frame rate", listOf("Auto", "23.976", "24", "25", "30", "60"), 0) {
            inputFps = doubleArrayOf(0.0, 24000.0 / 1001, 24.0, 25.0, 30.0, 60.0)[it]
        }
        choices(p, "Motion vectors", listOf("None", "Sloppy", "Medium", "Best"), vectors) { vectors = it }
        choices(p, "Frame interp", listOf("Nearest", "Blend", "Motion weighted"), interp) { interp = it }
        choices(p, "Image prep", listOf("None", "Contrast / edge"), 0) { imagePrep = it == 1 }
        val label = caption(p, "Motion sensitivity 70")
        p.put(slider(100, 70) { sensitivity = it; label.text = "Motion sensitivity $it" })
        return ScrollView(this).apply { addView(p) }
    }

    private fun remapPanel(): View {
        val p = column()
        val top = row().apply { setPadding(px(6), px(5), px(6), 0) }
        top.put(pill("Presets") { presetDialog() }, 0, weight = 1f, margin = px(2))
        top.put(pill("Save") { savePreset() }, 0, weight = 1f, margin = px(2))
        top.put(pill("+ Key") { stop(); editor.addKey() }, 0, weight = 1f, margin = px(2))
        top.put(pill("Delete") { stop(); editor.deleteKey() }, 0, weight = 1f, margin = px(2))
        p.put(top)
        val fields = row().apply { setPadding(px(6), 0, px(6), 0) }
        frameField = DragField(this, "SOURCE TIME", "drag ▲ later ▼ earlier") { up ->
            stop()
            val v = editor.remap.keys[editor.selected].v
            editor.setValue((v + (up / 4 / 60 / clip()).toFloat()).coerceIn(0f, 1f))
        }
        speedField = DragField(this, "SPEED", "drag ▲ slower ▼ faster") { up ->
            stop()
            val now = editor.remap.speed(editor.remap.segment(editor.playhead))
            if (now > 0.001f) editor.setSpeed(now * 2f.pow(-up / 120))
        }
        val blend = pill("Frame blend\nOff") {
            frameBlend = !frameBlend
            it.text = "Frame blend\n" + if (frameBlend) "On" else "Off"
        }
        fields.put(frameField, 0, px(60), 1.4f, px(2))
        fields.put(speedField, 0, px(60), 1.4f, px(2))
        fields.put(blend, 0, px(60), 1f, px(2))
        p.put(fields)
        editor = RemapView(this) { remapEdited() }
        p.put(editor, h = 0, weight = 1f)
        return p
    }

    private fun trackPanel(): View {
        val p = column().apply { setPadding(px(10), px(6), px(10), px(12)) }
        choices(p, "What to do", listOf("Add text", "Stabilize", "Lock on target"), 0) {
            trackMode = it
            resetTrack()
        }
        val actions = row()
        actions.put(pill("Track") { analyse() }.apply { setTextColor(Theme.ACCENT) }, 0, weight = 1f, margin = px(2))
        actions.put(pill("Reset") { resetTrack() }, 0, weight = 1f, margin = px(2))
        p.put(actions)
        trackStatus = caption(p, "")
        scrub = slider(1000, 0) { showTracked(it) }
        p.put(scrub)
        caption(p, "Text")
        p.put(EditText(this).apply {
            setText(words)
            setTextColor(Color.WHITE)
            isSingleLine = true
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { words = s.toString(); titleChanged() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        })
        caption(p, "Text size")
        p.put(slider(100, 30) { wordSize = 0.04f + it / 500f; titleChanged() })
        val colors = listOf(Color.WHITE, Color.YELLOW, Theme.ACCENT, Color.RED, Color.GREEN)
        choices(p, "Colour", listOf("White", "Yellow", "Blue", "Red", "Green"), 0) { wordColor = colors[it]; titleChanged() }
        return ScrollView(this).apply { addView(p) }
    }

    // ---------- navigation and clip ----------
    private fun open(which: Int) {
        cancelAll()
        stop()
        tool = which
        home.visibility = if (which == HOME) View.VISIBLE else View.GONE
        workspace.visibility = if (which == HOME) View.GONE else View.VISIBLE
        if (which == HOME) return
        heading.text = listOf("Twixtor", "Time Remap", "Tracking")[which]
        panels.forEachIndexed { i, v -> v.visibility = if (i == which) View.VISIBLE else View.GONE }
        preview.track = null
        preview.box = null
        renderedOf = ""
        if (source == null) {
            info.text = "Tap Change video to add one"
            return
        }
        clipChanged()
        showSource(startSec())
    }

    private fun clip() = (duration * (trim.to - trim.from)).coerceAtLeast(0.1)
    private fun startSec() = duration * trim.from
    private fun endSec() = duration * trim.to
    private fun clipKey() = "$source ${startSec()} ${endSec()}"

    private fun clipChanged() {
        stop()
        preview.track = null
        preview.box = null
        when (tool) {
            TWIXTOR -> twixChanged()
            REMAP -> { editor.clipSeconds = clip(); editor.invalidate(); remapEdited(false) }
            TRACK -> trackStatus.text = "Tap Track, then drag the box over your target and tap Track again."
        }
    }

    private fun twixChanged() {
        twixSpeed.value.text = "$speed%"
        info.text = "%.2fs → %.2fs".format(clip(), clip() * 100 / speed)
    }

    private fun showSource(sec: Double) {
        val uri = source ?: return
        video.stopPlayback()
        preview.visibility = View.VISIBLE
        worker.execute {
            val r = MediaMetadataRetriever()
            val b = runCatching {
                r.setDataSource(this, uri)
                r.getScaledFrameAtTime((sec * 1e6).toLong(), MediaMetadataRetriever.OPTION_CLOSEST, 640, 640)
            }.getOrNull()
            r.release()
            runOnUiThread { if (b != null && !playing) preview.frame = b }
        }
    }

    private fun pickVideo() = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 1
    )

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (request == 1 && result == RESULT_OK) load(uri)
    }

    private fun load(uri: Uri) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(this, uri)
            duration = (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0) / 1000.0
        } catch (e: Exception) {
            return toast("Could not open that video")
        } finally {
            r.release()
        }
        source = uri
        proxy = null
        proxyOf = ""
        trim.from = 0f
        trim.to = if (duration > 2) (2 / duration).toFloat() else 1f
        trim.thumbs = emptyList()
        val length = duration
        worker.execute {
            val m = MediaMetadataRetriever()
            val thumbs = runCatching {
                m.setDataSource(this, uri)
                (0 until 8).mapNotNull {
                    m.getScaledFrameAtTime((length * (it + 0.5) / 8 * 1e6).toLong(),
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160)
                }
            }.getOrDefault(emptyList())
            m.release()
            runOnUiThread { trim.thumbs = thumbs }
        }
        open(tool)
        if (tool == REMAP) applyRemap(editor.remap)
    }

    // ---------- playback ----------
    private val tick = object : Runnable {
        override fun run() {
            val p = proxy ?: return
            if (!playing) return
            val elapsed = (SystemClock.uptimeMillis() - startedAt) / 1000.0
            if (tool == REMAP) {
                val total = editor.remap.length * clip()
                val t = (elapsed % total / total).toFloat()
                editor.follow(t)
                val i = p.index(editor.remap.valueAt(t) * p.length)
                preview.frame = p.frames[i]
                info.text = "%.2fs / %.2fs".format(t * total, total)
            } else {
                val i = p.index(elapsed % maxOf(0.1, p.length))
                preview.index = i
                preview.frame = p.frames[i]
            }
            handler.postDelayed(this, 16)
        }
    }

    private fun stop() {
        playing = false
        handler.removeCallbacks(tick)
        if (::video.isInitialized) video.stopPlayback()
        if (::preview.isInitialized) preview.visibility = View.VISIBLE
    }

    private fun play() {
        if (source == null) return pickVideo()
        if (playing || video.isPlaying) return stop()
        if (tool == TWIXTOR) {
            val file = File(cacheDir, "preview.mp4")
            if (renderedOf == twixSignature() && file.exists()) showVideo(file) else render(360, false)
        } else withProxy {
            playing = true
            startedAt = SystemClock.uptimeMillis()
            handler.post(tick)
        }
    }

    private fun showVideo(file: File) {
        preview.visibility = View.INVISIBLE
        video.setVideoURI(Uri.fromFile(file))
    }

    /** Loads the in-memory frames for the current trim, once. */
    private fun withProxy(then: (Proxy) -> Unit) {
        val uri = source ?: return pickVideo()
        val key = clipKey()
        proxy?.let { if (proxyOf == key) return then(it) }
        loadCancelled = false
        busy("Loading frames…")
        val from = startSec()
        val to = endSec()
        thread {
            val result = runCatching { Proxy.load(this, uri, from, to) { loadCancelled } }
            runOnUiThread {
                idle()
                if (loadCancelled) return@runOnUiThread
                result.onSuccess { proxy = it; proxyOf = key; then(it) }
                    .onFailure { toast(it.message ?: "Could not load the clip") }
            }
        }
    }

    // ---------- time remap ----------
    private fun applyRemap(r: Remap) {
        stop()
        editor.clipSeconds = clip()
        editor.remap = r
        remapEdited()
    }

    private fun remapEdited(picture: Boolean = true) {
        // touching the graph pauses playback
        if (playing) stop()
        val r = editor.remap
        frameField.value.text = Theme.time(r.keys[editor.selected].v * clip())
        val now = r.speed(r.segment(editor.playhead))
        speedField.value.text = if (now > 0.001f) "%.2fx".format(now) else "Freeze"
        info.text = "%.2fs / %.2fs".format(editor.playhead * r.length * clip(), r.length * clip())
        if (!picture || source == null) return
        val value = r.valueAt(editor.playhead)
        val p = proxy
        if (p != null && proxyOf == clipKey()) preview.frame = p.frames[p.index(value * p.length)]
        else withProxy { preview.frame = it.frames[it.index(value * it.length)] }
    }

    private fun presetDialog() {
        stop()
        val list = column()
        val dialog = AlertDialog.Builder(this).setTitle("Time remap presets")
            .setView(ScrollView(this).apply { addView(list) }).create()
        allPresets().forEach { (name, r) ->
            val item = row().apply {
                setPadding(px(16), px(6), px(16), px(6))
                setOnClickListener { applyRemap(r); dialog.dismiss() }
                setOnLongClickListener {
                    if (name.startsWith("★ ")) {
                        prefs.edit().remove(name.removePrefix("★ ")).apply()
                        dialog.dismiss()
                    }
                    true
                }
            }
            item.put(CurveThumb(this, r), px(70), px(50))
            item.put(Theme.text(this, name, 14f).apply { gravity = Gravity.START; setPadding(px(14), 0, 0, 0) }, 0, weight = 1f)
            list.put(item)
        }
        dialog.show()
    }

    private fun savePreset() {
        val name = EditText(this).apply { hint = "Preset name" }
        AlertDialog.Builder(this).setTitle("Save preset").setView(name)
            .setPositiveButton("Save") { _, _ ->
                val n = name.text.toString().trim()
                if (n.isNotEmpty()) prefs.edit().putString(n, editor.remap.encode()).apply()
            }.setNegativeButton("Cancel", null).show()
    }

    // ---------- tracking ----------
    private fun title() = Title(words.ifBlank { " " }, wordSize, wordColor)

    private fun titleChanged() {
        preview.title = title()
        preview.invalidate()
    }

    private fun resetTrack() {
        stop()
        preview.track = null
        preview.box = null
        scrub.progress = 0
        trackStatus.text = "Tap Track, then drag the box over your target and tap Track again."
        proxy?.let { if (proxyOf == clipKey()) preview.frame = it.frames[0] }
        preview.invalidate()
    }

    private fun analyse() {
        stop()
        withProxy { p ->
            val first = p.frames[0]
            if (preview.box == null && trackMode != Track.STABILIZE) {
                // first tap: show the box to place over the target
                val side = minOf(first.width, first.height) / 4f
                preview.box = RectF(first.width / 2f - side / 2, first.height / 2f - side / 2,
                    first.width / 2f + side / 2, first.height / 2f + side / 2)
                preview.boxEditable = true
                preview.track = null
                preview.frame = first
                trackStatus.text = "Drag the box onto your target (corner circle resizes), then tap Track."
                return@withProxy
            }
            val box = preview.box ?: RectF(0f, 0f, first.width.toFloat(), first.height.toFloat())
            val mode = trackMode
            val key = proxyOf
            busy("Tracking…")
            thread {
                val result = runCatching {
                    Track.analyse(p.frames, RectF(box), mode) { v -> runOnUiThread { percent.text = "$v%" } }
                }
                runOnUiThread {
                    idle()
                    if (tool != TRACK || key != clipKey() || mode != trackMode) return@runOnUiThread
                    result.onSuccess {
                        preview.box = box
                        preview.boxEditable = false
                        preview.track = it
                        preview.title = title()
                        scrub.progress = 0
                        showTracked(0)
                        trackStatus.text = if (it.lostFrames == 0) "Tracked ${it.moves.size} frames. Scrub to check, then Export."
                        else "Lost the target in ${it.lostFrames} frames. Reset and box a sharper detail."
                    }.onFailure { toast("Tracking failed: ${it.message}") }
                }
            }
        }
    }

    private fun showTracked(position: Int) {
        val p = proxy ?: return
        if (proxyOf != clipKey()) return
        stop()
        val i = position * (p.frames.size - 1) / 1000
        preview.index = i
        preview.frame = p.frames[i]
    }

    // ---------- rendering ----------
    private fun busy(message: String) {
        percent.text = message
        overlay.visibility = View.VISIBLE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun idle() {
        overlay.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun cancelAll() {
        loadCancelled = true
        processor?.cancelled = true
        renderer?.cancelled = true
    }

    private fun options(short: Int): Options {
        val twixtor = tool == TWIXTOR
        val remap = if (twixtor) Remap(listOf(Key(0f, 0f, Ease.LINEAR), Key(1f, 1f, Ease.LINEAR)), 100f / speed)
        else editor.remap
        return Options(
            remap, remap.length * clip(), startSec(), endSec(), outFps, short,
            if (twixtor) inputFps else 0.0,
            if (twixtor) vectors else 0,
            if (twixtor) interp else if (frameBlend) FlowInterpolator.BLEND else FlowInterpolator.NEAREST,
            sensitivity, twixtor && imagePrep
        )
    }

    private fun twixSignature() = listOf(clipKey(), speed, outFps, inputFps, vectors, interp, sensitivity, imagePrep).joinToString()

    private fun export() {
        if (source == null) return pickVideo()
        stop()
        if (tool == TRACK) exportTrack() else render(shortSide, true)
    }

    private fun render(short: Int, save: Boolean) {
        val uri = source ?: return pickVideo()
        val options = options(short)
        if (options.outSeconds > 120) return toast("Keep the output under 2 minutes")
        val made = twixSignature()
        val p = VideoProcessor(this).also { processor = it }
        val out = File(cacheDir, if (save) "export.mp4" else "preview.mp4")
        job(out, { report -> p.process(uri, options, out, report) }, { p.cancelled }, save) {
            if (!save) renderedOf = made
        }
    }

    private fun exportTrack() {
        val uri = source ?: return
        val track = preview.track ?: return toast("Track the clip first")
        val from = startSec()
        val to = endSec()
        val text = title()
        val short = shortSide
        val r = TrackRenderer(this).also { renderer = it }
        val out = File(cacheDir, "export.mp4")
        job(out, { report -> r.render(uri, from, to, short, track, text, out, report) }, { r.cancelled }, true) {}
    }

    private fun job(out: File, work: ((Int) -> Unit) -> Unit, cancelled: () -> Boolean, save: Boolean, done: () -> Unit) {
        stop()
        busy("0%")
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
                idle()
                if (error != null) toast("Failed: $error")
                else if (!cancelled()) {
                    done()
                    showVideo(out)
                    if (save) offerNext(out)
                }
            }
        }
    }

    /** After exporting, the result can go straight into another tool. */
    private fun offerNext(out: File) {
        val next = if (tool == REMAP) TWIXTOR else REMAP
        val name = if (next == REMAP) "Time Remap" else "Twixtor"
        AlertDialog.Builder(this).setTitle("Saved to Movies/SmoothMo")
            .setMessage("Open this result in $name?")
            .setPositiveButton("Open") { _, _ ->
                val copy = File(cacheDir, "next.mp4")
                out.copyTo(copy, overwrite = true)
                tool = next
                load(Uri.fromFile(copy))
            }.setNegativeButton("Done", null).show()
    }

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

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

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

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (tool != HOME) open(HOME) else super.onBackPressed()
    }

    override fun onPause() {
        stop()
        super.onPause()
    }

    override fun onDestroy() {
        cancelAll()
        worker.shutdown()
        super.onDestroy()
    }
}
