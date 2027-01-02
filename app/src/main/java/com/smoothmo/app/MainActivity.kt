package com.smoothmo.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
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
private const val FPS = 3
private val RATES = listOf(720 to 30, 720 to 60, 1080 to 30, 1080 to 60)

private val LIGHT_ACCENTS = intArrayOf(R.style.Light0, R.style.Light1, R.style.Light2, R.style.Light3, R.style.Light4)
private val BLACK_ACCENTS = intArrayOf(R.style.Black0, R.style.Black1, R.style.Black2, R.style.Black3, R.style.Black4)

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

    // Frame rate converter
    private var targetFps = 60
    private var bestFps = true
    private var sourceFps = 0.0

    // Time remap settings
    private var interpolation = Interpolation()

    // Tracking
    private var track: Track? = null
    private var backwards = false
    private var followShape = true
    private val camera = Camera()
    @Volatile private var stopTracking = false
    private var tracking = false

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
    private lateinit var settings: View
    private val saved by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private var fpsSound
        get() = saved.getBoolean("fpsSound", true)
        set(v) = saved.edit().putBoolean("fpsSound", v).apply()
    private var trackSound
        get() = saved.getBoolean("trackSound", true)
        set(v) = saved.edit().putBoolean("trackSound", v).apply()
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
    private lateinit var editor: RemapEditor
    private lateinit var holder: FrameLayout
    private lateinit var controls: LinearLayout
    private lateinit var twixSpeed: DragField
    private lateinit var timeline: TimelineView
    private lateinit var trackStatus: TextView
    private lateinit var trackButton: TextView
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

    private fun pill(text: String, onClick: (TextView) -> Unit) = Theme.text(this, text, 13f).apply {
        background = Theme.rounded(Theme.CARD, 4 * d, px(1), Theme.LINE)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        setPadding(px(12), px(11), px(12), px(11))
        setOnClickListener { onClick(this) }
    }

    private fun caption(p: LinearLayout, s: String) =
        Theme.text(this, s, 11f, Theme.DIM).also { it.gravity = Gravity.START; p.put(it, margin = px(3)) }

    private fun choices(p: LinearLayout, title: String, names: List<String>, selected: Int, pick: (Int) -> Unit) {
        caption(p, title)
        val line = row()
        val views = ArrayList<TextView>()
        fun mark(n: Int) = views.forEachIndexed { i, v ->
            v.background = Theme.rounded(if (i == n) Theme.ACCENT else Theme.CARD, 4 * d, px(1), if (i == n) Theme.ACCENT else Theme.LINE)
            v.setTextColor(if (i == n) Theme.ON_ACCENT else Theme.INK)
        }
        names.forEachIndexed { i, name ->
            val v = pill(name) { mark(i); pick(i) }.apply { textSize = 11f; setPadding(0, px(11), 0, px(11)) }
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
        val black = saved.getBoolean("black", false)
        val accent = saved.getInt("accent", 0)
        Theme.load(black, accent)
        setTheme(if (black) R.style.Twixter_Black else R.style.Twixter)
        getTheme().applyStyle((if (black) BLACK_ACCENTS else LIGHT_ACCENTS)[accent.coerceIn(0, 4)], true)
        RATES[saved.getInt("quality", 1)].let { shortSide = it.first; outFps = it.second }
        super.onCreate(state)
        window.statusBarColor = Theme.BG
        window.navigationBarColor = Theme.BG
        val root = FrameLayout(this).apply { setBackgroundColor(Theme.BG) }
        home = buildHome()
        workspace = buildWorkspace()
        root.addView(home)
        root.addView(workspace)
        settings = buildSettings()
        root.addView(settings)
        setContentView(root)
        open(HOME)
        if (!OpenCVLoader.initLocal()) toast("OpenCV failed to load on this phone")
        // a theme change rebuilds the screen: keep the video and stay in Settings
        state?.getString("source")?.let { load(Uri.parse(it)) }
        if (state?.getBoolean("settings") == true) openSettings()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        source?.let { out.putString("source", it.toString()) }
        out.putBoolean("settings", settings.visibility == View.VISIBLE)
    }

    private fun buildSettings(): View {
        val p = column().apply { setPadding(px(14), px(14), px(14), px(24)) }
        val top = row()
        top.put(IconView(this, "close").apply { setOnClickListener { open(HOME) } }, px(32), px(32))
        top.put(bold(Theme.text(this, "Settings", 22f)).apply { setPadding(px(10), 0, 0, 0) }, 0, weight = 1f)
        p.put(top)
        fun store(name: String, value: Int) = saved.edit().putInt(name, value).apply()
        fun onOff(title: String, on: Boolean, set: (Boolean) -> Unit) =
            choices(p, title, listOf("On", "Off"), if (on) 0 else 1) { set(it == 0) }

        choices(p, "Theme", listOf("Light", "Black"), if (saved.getBoolean("black", false)) 1 else 0) {
            saved.edit().putBoolean("black", it == 1).apply()
            recreate()
        }
        choices(p, "Colour", Theme.ACCENT_NAMES, saved.getInt("accent", 0)) { store("accent", it); recreate() }
        choices(p, "Export quality to start with", RATES.map { "${it.first}p ${it.second}" }, saved.getInt("quality", 1)) {
            store("quality", it)
            shortSide = RATES[it].first
            outFps = RATES[it].second
        }
        onOff("Sound in Frame Rate", fpsSound) { fpsSound = it; renderedOf = "" }
        onOff("Sound in Tracking", trackSound) { trackSound = it }
        onOff("After export, offer to open the result in another tool", saved.getBoolean("offerNext", true)) {
            saved.edit().putBoolean("offerNext", it).apply()
        }
        return ScrollView(this).apply {
            setBackgroundColor(Theme.BG)
            isClickable = true
            visibility = View.GONE
            addView(p)
        }
    }

    internal fun openSettings() {
        open(HOME)
        // the panel shows the saved choices, which the tools may have changed since it was built
        val root = settings.parent as FrameLayout
        root.removeView(settings)
        settings = buildSettings()
        root.addView(settings)
        home.visibility = View.GONE
        settings.visibility = View.VISIBLE
    }

    private fun bold(t: TextView) = t.apply { typeface = android.graphics.Typeface.DEFAULT_BOLD; gravity = Gravity.START }

    private fun buildHome(): View {
        val p = column().apply { setPadding(px(16), px(32), px(16), px(16)) }
        val top = row()
        top.put(ImageView(this).apply {
            setImageResource(R.drawable.ic_logo)
            background = Theme.rounded(Color.BLACK, 4 * d)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }, px(52), px(52))
        top.put(bold(Theme.text(this, "Twixter", 38f)).apply { setPadding(px(12), 0, 0, 0) }, 0, weight = 1f)
        top.put(pill("Settings") { openSettings() }, WRAP_CONTENT)
        p.put(top)
        p.put(Theme.text(this, "Tools for editors", 14f, Theme.DIM).apply { gravity = Gravity.START })
        p.addView(FrameStrip(this), LinearLayout.LayoutParams(MATCH_PARENT, px(56)).apply { topMargin = px(20); bottomMargin = px(20) })
        val tools = listOf(
            "Twixtor" to "Smooth slow motion with optical flow",
            "Time Remap" to "Keyframes, curves, time interpolation",
            "Tracking" to "Track a target, add text, stabilize",
            "Frame Rate" to "Turn 24 fps into smooth 30, 60, 90 or 120",
        )
        var line = row()
        tools.forEachIndexed { i, (name, about) ->
            if (i % 2 == 0) {
                line = row()
                p.put(line, h = 0, weight = 1f)
            }
            val card = column().apply {
                background = Theme.rounded(if (i == 0) Theme.ACCENT else Theme.CARD, 4 * d)
                setPadding(px(14), px(14), px(14), px(14))
                setOnClickListener { open(i) }
            }
            val ink = if (i == 0) Theme.ON_ACCENT else Theme.INK
            card.put(FrameStrip(this, ink, floatArrayOf(0.5f, 0.85f, 0.15f, 2f)[i]), h = px(22))
            card.put(View(this), h = 0, weight = 1f)
            card.put(bold(Theme.text(this, name, 19f, ink)))
            card.put(Theme.text(this, about, 12f, if (i == 0) Theme.ON_ACCENT else Theme.DIM).apply { gravity = Gravity.START })
            line.put(card, 0, MATCH_PARENT, 1f, px(4))
        }
        return p
    }

    private fun buildWorkspace(): View {
        val root = column()
        val top = row().apply { setPadding(px(12), px(8), px(12), px(8)) }
        top.put(IconView(this, "close").apply { setOnClickListener { open(HOME) } }, px(32), px(32))
        heading = bold(Theme.text(this, "", 20f)).apply { setPadding(px(10), 0, 0, 0) }
        top.put(heading, 0, weight = 1f)
        quality = pill("") { qualityMenu(it) }
        showQuality()
        top.put(quality, WRAP_CONTENT)
        val export = pill("Export") { export() }.apply {
            setTextColor(Theme.ON_ACCENT)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = Theme.rounded(Theme.ACCENT, 4 * d)
        }
        top.addView(export, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = px(8) })
        root.put(top)

        val screen = FrameLayout(this).apply {
            background = Theme.rounded(Theme.SCREEN, 4 * d)
            clipToOutline = true
        }
        video = VideoView(this)
        preview = PreviewView(this).also { it.camera = camera }
        overlay = column().apply {
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(210, 0, 0, 0))
            isClickable = true
            visibility = View.GONE
        }
        percent = Theme.text(this, "", 26f, Color.WHITE)
        overlay.put(percent)
        overlay.put(pill("Cancel") { cancelAll() }, WRAP_CONTENT, margin = px(14))
        screen.addView(video, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        screen.addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        screen.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        screen.setPadding(px(4), px(4), px(4), px(4))
        root.addView(screen, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f).apply { setMargins(px(12), 0, px(12), 0) })
        video.setOnPreparedListener { it.isLooping = true; video.start() }
        preview.setOnClickListener { if (source == null) pickVideo() }

        controls = row().apply { setPadding(px(12), px(4), px(12), px(4)) }
        info = Theme.text(this, "", 11f, Theme.DIM).apply { gravity = Gravity.START }
        controls.put(info, 0, weight = 1f)
        playButton = IconView(this, "play").apply { setOnClickListener { play() } }
        controls.put(playButton, px(34), px(34))
        controls.put(pill("Change video") { pickVideo() }, WRAP_CONTENT, margin = px(4))
        root.put(controls)

        trim = TrimView(this) { moved ->
            clipChanged()
            showSource(duration * moved)
        }
        root.put(trim, h = px(48), margin = px(6))

        holder = FrameLayout(this).apply { setBackgroundColor(Theme.PANEL) }
        panels.addAll(listOf(twixtorPanel(), remapPanel(), trackPanel(), fpsPanel()))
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

    private fun fpsPanel(): View {
        val p = column().apply { setPadding(px(10), px(8), px(10), px(12)) }
        choices(p, "Make it", listOf("30 fps", "60 fps", "90 fps", "120 fps"), 1) {
            targetFps = intArrayOf(30, 60, 90, 120)[it]
            renderedOf = ""
            stop()
            fpsChanged()
        }
        choices(p, "Quality", listOf("Fast", "Best (slower)"), 1) { bestFps = it == 1; stop() }
        soundChoice(p, { fpsSound }) { fpsSound = it; renderedOf = ""; stop() }
        caption(p, "Same length and speed, with new in-between frames made by optical flow.")
        caption(p, "Your screen may not show 90 or 120 fps in full, but the saved file has it.")
        return ScrollView(this).apply { addView(p) }
    }

    private val soundMarks = ArrayList<() -> Unit>()

    /** A Sound On / Off row that stays in step with Settings. */
    private fun soundChoice(p: LinearLayout, now: () -> Boolean, set: (Boolean) -> Unit) {
        caption(p, "Sound")
        val line = row()
        val views = listOf("On", "Off").mapIndexed { i, name -> pill(name) { set(i == 0); soundMarks.forEach { it() } } }
        val mark = {
            views.forEachIndexed { i, v ->
                val picked = (i == 0) == now()
                v.background = Theme.rounded(if (picked) Theme.ACCENT else Theme.CARD, 4 * d, px(1), if (picked) Theme.ACCENT else Theme.LINE)
                v.setTextColor(if (picked) Theme.ON_ACCENT else Theme.INK)
            }
        }
        soundMarks.add(mark)
        mark()
        views.forEach { line.put(it, 0, weight = 1f, margin = px(2)) }
        p.put(line)
    }

    private fun fpsChanged() {
        val from = if (sourceFps > 0) "${sourceFps.roundToInt()} fps" else "Video"
        info.text = "$from → $targetFps fps"
        showQuality()
    }

    private fun remapPanel(): View {
        editor = RemapEditor(this, { remapEdited() }, { curveLayout(it) }, { remapMenu(it) }) { openInterpolation() }
        return editor
    }

    /** The curve editor takes over the trim strip's space. */
    private fun curveLayout(curve: Boolean) {
        if (!::holder.isInitialized) return
        trim.visibility = if (curve) View.GONE else View.VISIBLE
        controls.visibility = if (curve) View.GONE else View.VISIBLE
        // no layout params yet while the screen is still being built
        val size = holder.layoutParams ?: return
        size.height = px(if (curve) 450 else 330)
        holder.layoutParams = size
    }

    private fun remapMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 0, 0, "Presets")
        menu.menu.add(0, 1, 1, "Save preset")
        menu.setOnMenuItemClickListener {
            if (it.itemId == 0) presetDialog() else savePreset()
            true
        }
        menu.show()
    }

    private fun trackPanel(): View {
        val p = column().apply { setPadding(px(10), px(8), px(10), px(8)) }
        trackStatus = caption(p, "")
        val transport = row()
        timeline = TimelineView(this) { seek(it) }
        p.put(timeline, h = px(70), margin = px(4))
        transport.put(pill("|◀") { seek(0) }, 0, weight = 1f, margin = px(2))
        transport.put(pill("◀ 1") { seek(timeline.index - 1) }, 0, weight = 1f, margin = px(2))
        transport.put(pill("1 ▶") { seek(timeline.index + 1) }, 0, weight = 1f, margin = px(2))
        transport.put(pill("▶|") { seek(Int.MAX_VALUE) }, 0, weight = 1f, margin = px(2))
        p.put(transport)
        val actions = row()
        actions.put(pill("⚙") { trackSettings() }, 0, weight = 1f, margin = px(2))
        actions.put(pill("→") {
            backwards = !backwards
            it.text = if (backwards) "←" else "→"
        }, 0, weight = 1f, margin = px(2))
        trackButton = pill("Track") { toggleTracking() }.apply {
            setTextColor(Theme.ON_ACCENT)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            background = Theme.rounded(Theme.ACCENT, 4 * d)
        }
        actions.put(trackButton, 0, weight = 2f, margin = px(2))
        p.put(actions)
        val tools = row()
        for ((name, action) in listOf<Pair<String, () -> Unit>>(
            "Connect" to { connect() }, "Adjust" to { adjust() }, "Tiles" to { openTiles() },
            "Delete" to { preview.sticker = null; preview.mode = Track.STICKER; preview.invalidate() },
            "Clear" to { clearTrack() },
        )) tools.put(pill(name) { action() }.apply { textSize = 11f; setPadding(0, px(11), 0, px(11)) }, 0, weight = 1f, margin = px(2))
        p.put(tools, margin = px(4))
        soundChoice(p, { trackSound }) { trackSound = it }
        caption(p, "Drag the circle onto a clear detail. The bar under it resizes. Dragging on a tracked frame corrects it.")
        return ScrollView(this).apply { addView(p) }
    }

    // ---------- navigation and clip ----------
    internal fun open(which: Int) {
        cancelAll()
        stop()
        tool = which
        if (::settings.isInitialized) settings.visibility = View.GONE
        soundMarks.forEach { it() }
        if (::editor.isInitialized && editor.inCurve) editor.showCurve(false)
        home.visibility = if (which == HOME) View.VISIBLE else View.GONE
        workspace.visibility = if (which == HOME) View.GONE else View.VISIBLE
        if (which == HOME) return
        heading.text = listOf("Twixtor", "Time Remap", "Tracking", "Frame Rate")[which]
        showQuality()
        panels.forEachIndexed { i, v -> v.visibility = if (i == which) View.VISIBLE else View.GONE }
        resetPreview()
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
    private fun proxyKey() = "${clipKey()} ${tool == TRACK}"

    private fun clipChanged() {
        stop()
        resetPreview()
        when (tool) {
            TWIXTOR -> twixChanged()
            REMAP -> { editor.clipSeconds = clip(); remapEdited(false) }
            TRACK -> startTracker()
            FPS -> fpsChanged()
        }
    }

    private fun twixChanged() {
        twixSpeed.value.text = "$speed%"
        info.text = "%.2fs → %.2fs".format(clip(), clip() * 100 / speed)
    }

    private fun showSource(sec: Double) {
        val uri = source ?: return
        if (tool == TRACK) return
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
        if (request == 2 && result == RESULT_OK) {
            val image = runCatching {
                val source = android.graphics.ImageDecoder.createSource(contentResolver, uri)
                android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    val big = maxOf(info.size.width, info.size.height)
                    if (big > 1024) decoder.setTargetSampleSize(big / 1024 + 1)
                }
            }.getOrNull()
            if (image == null) toast("Could not open that image") else attach(Sticker(image))
        }
    }

    internal fun load(uri: Uri) {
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
        // the whole video; drag the handles to use only a part
        trim.to = 1f
        sourceFps = frameRate(uri)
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

    private fun frameRate(uri: Uri): Double {
        val r = MediaMetadataRetriever()
        return runCatching {
            r.setDataSource(this, uri)
            val count = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)!!.toDouble()
            if (duration > 0) count / duration else 0.0
        }.getOrDefault(0.0).also { r.release() }
    }

    internal fun openCurveEditor() = editor.showCurve(true)

    internal fun openInterpolation() {
        stop()
        interpolationDialog(this, interpolation) { useInterpolation(it) }
    }

    internal fun useInterpolation(i: Interpolation) {
        interpolation = i
        editor.interpolationOn = i.on
    }

    internal fun playForTest() {
        editor.showCurve(false)
        play()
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
                timeline.index = i
            }
            handler.postDelayed(this, 16)
        }
    }

    private fun stop() {
        playing = false
        handler.removeCallbacks(tick)
        handler.removeCallbacks(followVideo)
        if (::video.isInitialized) video.stopPlayback()
        if (::preview.isInitialized) preview.visibility = View.VISIBLE
    }

    private fun play() {
        if (source == null) return pickVideo()
        if (tracking) return
        if (playing || video.isPlaying) return stop()
        if (tool == TWIXTOR || tool == FPS || tool == REMAP && interpolation.on) {
            // interpolated frames have to be rendered before they can be watched
            val file = File(cacheDir, "preview.mp4")
            if (renderedOf == signature() && file.exists()) showVideo(file) else render(360, false)
        } else withProxy {
            playing = true
            startedAt = SystemClock.uptimeMillis()
            handler.post(tick)
        }
    }

    private fun showVideo(file: File) {
        preview.visibility = View.INVISIBLE
        video.setVideoURI(Uri.fromFile(file))
        if (tool == REMAP) handler.postDelayed(followVideo, 100)
    }

    private val followVideo: Runnable = object : Runnable {
        override fun run() {
            if (tool != REMAP || preview.visibility != View.INVISIBLE) return
            if (video.duration > 0) editor.follow(video.currentPosition.toFloat() / video.duration)
            handler.postDelayed(this, 30)
        }
    }

    /** Loads the in-memory frames for the current trim, once. */
    private fun withProxy(then: (Proxy) -> Unit) {
        val uri = source ?: return pickVideo()
        val everyFrame = tool == TRACK
        val key = proxyKey()
        proxy?.let { if (proxyOf == key) return then(it) }
        loadCancelled = false
        busy("Loading frames…")
        val from = startSec()
        val to = endSec()
        thread {
            val result = runCatching { Proxy.load(this, uri, from, to, everyFrame) { loadCancelled } }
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
        // touching the editor pauses playback
        if (playing || preview.visibility == View.INVISIBLE) stop()
        val r = editor.remap
        info.text = "%.2fs / %.2fs".format(editor.playhead * r.length * clip(), r.length * clip())
        if (!picture || source == null) return
        val value = r.valueAt(editor.playhead)
        val p = proxy
        if (p != null && proxyOf == proxyKey()) preview.frame = p.frames[p.index(value * p.length)]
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
    private fun resetPreview() {
        stopTracking = true
        track = null
        preview.track = null
        preview.target = false
        preview.sticker = null
        preview.mode = Track.STICKER
        preview.dots = emptyList()
        preview.following = null
        preview.index = 0
        timeline.frames = emptyList()
    }

    private fun startTracker() {
        trackStatus.text = "Loading…"
        withProxy { p ->
            val first = p.frames[0]
            timeline.frames = p.frames
            timeline.tracked = { track?.moves?.getOrNull(it) != null }
            preview.circle = PointF(first.width / 2f, first.height / 2f)
            preview.radius = minOf(first.width, first.height) / 10f
            preview.target = true
            preview.moved = { timeline.invalidate() }
            preview.frame = first
            trackStatus.text = "Place the circle on your target, then tap Track."
        }
    }

    private fun seek(to: Int) {
        val p = proxy ?: return
        if (tracking || timeline.frames.isEmpty()) return
        stop()
        val i = to.coerceIn(0, p.frames.size - 1)
        timeline.index = i
        preview.index = i
        preview.frame = p.frames[i]
    }

    private fun toggleTracking() {
        if (tracking) { stopTracking = true; return }
        val p = proxy ?: return startTracker()
        if (timeline.frames.isEmpty()) return startTracker()
        stop()
        val from = timeline.index
        val direction = if (backwards) -1 else 1
        if (from + direction !in p.frames.indices) {
            return toast("No frames that way. Move the playhead or flip the arrow.")
        }
        val data = track ?: Track(
            p.frames.size, p.frames[0].width, p.frames[0].height, PointF(preview.circle.x, preview.circle.y), preview.radius
        ).also {
            // the circle was placed on the current frame
            it.moves[from] = Move.STILL
            track = it
        }
        preview.track = data
        preview.mode = Track.STICKER
        preview.circle = data.point(from)
        tracking = true
        stopTracking = false
        trackButton.text = "Stop"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            val tracker = Tracker(data, followShape)
            var i = from
            var lost = false
            var error: String? = null
            try {
                tracker.begin(p.frames[i], i)
                while (!stopTracking && i + direction in p.frames.indices) {
                    val next = i + direction
                    if (!tracker.step(p.frames[next], i, next)) { lost = true; break }
                    i = next
                    val shown = i
                    val dots = tracker.dots
                    val at = data.point(shown)
                    val done = ((shown - from) * direction * 100) / maxOf(1, if (direction > 0) p.frames.size - 1 - from else from)
                    runOnUiThread {
                        if (track !== data) return@runOnUiThread
                        preview.index = shown
                        preview.dots = dots
                        preview.following = at
                        preview.frame = p.frames[shown]
                        timeline.index = shown
                        trackStatus.text = "Tracking $done%"
                    }
                    // slow enough to watch
                    Thread.sleep(25)
                }
            } catch (e: Throwable) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                tracker.end()
            }
            runOnUiThread {
                tracking = false
                trackButton.text = "Track"
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                preview.following = null
                preview.dots = emptyList()
                preview.invalidate()
                timeline.invalidate()
                if (track !== data) return@runOnUiThread
                trackStatus.text = when {
                    error != null -> "Tracking failed: $error"
                    lost -> "Lost the target here. Drag the circle back onto it and tap Track."
                    else -> "Tracked ${data.tracked} of ${data.frames} frames. Tap Connect."
                }
            }
        }
    }

    private fun trackSettings() {
        AlertDialog.Builder(this).setTitle("Tracking settings")
            .setMultiChoiceItems(arrayOf("Follow size and rotation"), booleanArrayOf(followShape)) { _, _, on -> followShape = on }
            .setPositiveButton("Done", null).show()
    }

    internal fun openTiles() {
        val box = column().apply { setPadding(px(20), px(12), px(20), px(8)) }
        caption(box, "Used by Stabilize and Lock camera (set one with Connect).")
        fun toggle(name: String, on: Boolean, set: (Boolean) -> Unit) = Switch(this).apply {
            text = name
            isChecked = on
            setPadding(0, px(10), 0, px(10))
            setOnCheckedChangeListener { _, v -> set(v); preview.invalidate() }
            box.put(this)
        }
        lateinit var mirrored: Switch
        toggle("Tiles", camera.tiles) { camera.tiles = it; mirrored.isEnabled = it }
        mirrored = toggle("Mirrored", camera.mirror) { camera.mirror = it }
        mirrored.isEnabled = camera.tiles
        val zoomName = caption(box, "")
        fun zoomText() { zoomName.text = "Zoom ${(camera.zoom * 100).roundToInt()}%" }
        zoomText()
        box.put(slider(50, ((camera.zoom - 1) * 100).roundToInt()) { camera.zoom = 1 + it / 100f; zoomText(); preview.invalidate() })
        val smoothName = caption(box, "")
        fun smoothText() { smoothName.text = "Stabilize smoothness ${camera.smoothing}" }
        smoothText()
        box.put(slider(57, camera.smoothing - 3) { camera.smoothing = it + 3; smoothText(); preview.invalidate() })
        AlertDialog.Builder(this).setTitle("Tiles and camera").setView(box).setPositiveButton("Done", null).show()
    }

    private fun connect() {
        if (track == null || tracking) return toast("Track the target first")
        val items = arrayOf("Text", "Image from gallery", "Stabilize the video", "Lock camera on target")
        AlertDialog.Builder(this).setTitle("Connect to track").setItems(items) { _, which ->
            when (which) {
                0 -> textDialog()
                1 -> startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), 2)
                else -> {
                    preview.sticker = null
                    preview.mode = if (which == 2) Track.STABILIZE else Track.LOCK
                    preview.invalidate()
                    trackStatus.text = "Press play to check, then Export."
                }
            }
        }.show()
    }

    private fun textDialog() {
        val box = column().apply { setPadding(px(20), px(8), px(20), 0) }
        val input = EditText(this).apply { hint = "Your text"; isSingleLine = true }
        box.put(input)
        var color = Color.WHITE
        val colors = listOf(Color.WHITE, Color.YELLOW, Color.rgb(56, 189, 248), Color.RED, Color.GREEN)
        choices(box, "Colour", listOf("White", "Yellow", "Blue", "Red", "Green"), 0) { color = colors[it] }
        AlertDialog.Builder(this).setTitle("Text").setView(box)
            .setPositiveButton("Connect") { _, _ -> attach(Sticker.text(input.text.toString().ifBlank { "TEXT" }, color)) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun attach(sticker: Sticker) {
        preview.sticker = sticker
        preview.mode = Track.STICKER
        preview.invalidate()
        trackStatus.text = "Connected. Press play to check, Adjust to size it, then Export."
    }

    private fun adjust() {
        val item = preview.sticker ?: return toast("Connect text or an image first")
        val box = column().apply { setPadding(px(20), px(12), px(20), px(8)) }
        caption(box, "Size")
        val isText = item.image.height == 170
        val max = if (isText) 0.5f else 1f
        box.put(slider(100, (item.size / max * 100).toInt()) { item.size = maxOf(0.02f, it / 100f * max); preview.invalidate() })
        caption(box, "Height above target")
        box.put(slider(100, (item.lift * 100).toInt() + 50) { item.lift = (it - 50) / 100f; preview.invalidate() })
        AlertDialog.Builder(this).setTitle("Adjust").setView(box).setPositiveButton("Done", null).show()
    }

    private fun clearTrack() {
        if (tracking) return
        stop()
        resetPreview()
        startTracker()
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
        if (tool == TWIXTOR) {
            val line = Remap(listOf(Key(0f, 0f, Ease.LINEAR), Key(1f, 1f, Ease.LINEAR)), 100f / speed)
            return Options(line, line.length * clip(), startSec(), endSec(), outFps, short,
                inputFps, vectors, interp, sensitivity, imagePrep)
        }
        if (tool == FPS) {
            val line = Remap(listOf(Key(0f, 0f, Ease.LINEAR), Key(1f, 1f, Ease.LINEAR)), 1f)
            return Options(line, clip(), startSec(), endSec(), targetFps, short, 0.0,
                if (bestFps) 3 else 2, FlowInterpolator.MOTION, 70, false, sound = fpsSound)
        }
        val i = interpolation
        val remap = editor.remap
        return Options(
            remap, remap.length * clip(), startSec(), endSec(), outFps, short, 0.0,
            vectors = if (!i.on) 0 else if (i.hd) 3 else 2,
            interp = if (i.on && (i.motionBlur || i.blending)) FlowInterpolator.MOTION else FlowInterpolator.NEAREST,
            sensitivity = (i.sensitivity * 100).roundToInt(),
            imagePrep = false,
            dedupe = i.on && i.removeDuplicate,
            // a length of 0.5 is a shutter that stays open for the whole output frame
            blur = if (i.on && i.motionBlur) i.length * i.lengthMult * 2 * (if (i.backward) 1 else -1) else 0f,
        )
    }

    private fun signature(): String = when (tool) {
        REMAP -> listOf("remap", clipKey(), editor.remap.encode(), outFps, interpolation)
        FPS -> listOf("fps", clipKey(), targetFps, bestFps, fpsSound)
        else -> listOf("twixtor", clipKey(), speed, outFps, inputFps, vectors, interp, sensitivity, imagePrep)
    }.joinToString()

    private fun export() {
        if (source == null) return pickVideo()
        stop()
        if (tool == TRACK) exportTrack() else render(shortSide, true)
    }

    private fun render(short: Int, save: Boolean) {
        val uri = source ?: return pickVideo()
        val options = options(short)
        if (options.outSeconds > 600) return toast("Keep the output under 10 minutes")
        val made = signature()
        val p = VideoProcessor(this).also { processor = it }
        val out = File(cacheDir, if (save) "export.mp4" else "preview.mp4")
        job(out, { report -> p.process(uri, options, out, report) }, { p.cancelled }, save) {
            if (!save) renderedOf = made
        }
    }

    private fun exportTrack() {
        val uri = source ?: return
        val data = track ?: return toast("Track the clip first")
        if (tracking) return toast("Wait for tracking to finish")
        val mode = preview.mode
        val item = preview.sticker
        if (mode == Track.STICKER && item == null) return toast("Tap Connect first")
        val from = startSec()
        val to = endSec()
        val short = shortSide
        val r = TrackRenderer(this, camera).also { renderer = it }
        val out = File(cacheDir, "export.mp4")
        val sound = trackSound
        job(out, { report -> r.render(uri, from, to, short, data, mode, item, out, sound, report) }, { r.cancelled }, true) {}
    }

    private fun job(out: File, work: ((Int) -> Unit) -> Unit, cancelled: () -> Boolean, save: Boolean, done: () -> Unit) {
        stop()
        busy("0%")
        thread {
            var error: String? = null
            try {
                var last = -1
                val began = SystemClock.uptimeMillis()
                work { v ->
                    if (v != last) {
                        last = v
                        val left = if (v < 5) 0 else ((SystemClock.uptimeMillis() - began) / 1000 * (100 - v) / v).toInt()
                        val note = if (left < 1) "" else if (left < 60) "\n${left}s left" else "\n${left / 60}m ${left % 60}s left"
                        runOnUiThread { percent.text = "$v%$note" }
                    }
                }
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
        if (!saved.getBoolean("offerNext", true)) return toast("Saved to Movies/Twixter")
        val next = if (tool == REMAP) TWIXTOR else REMAP
        val name = if (next == REMAP) "Time Remap" else "Twixtor"
        AlertDialog.Builder(this).setTitle("Saved to Movies/Twixter")
            .setMessage("Open this result in $name?")
            .setPositiveButton("Open") { _, _ ->
                val copy = File(cacheDir, "next.mp4")
                out.copyTo(copy, overwrite = true)
                tool = next
                load(Uri.fromFile(copy))
            }.setNegativeButton("Done", null).show()
    }

    private fun showQuality() {
        quality.text = if (tool == FPS) "${shortSide}p ▾" else "${shortSide}p · $outFps ▾"
    }

    private fun qualityMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        // the frame rate tool picks its rate in its own panel
        val rates = tool != FPS
        val options = if (rates) RATES else listOf(720 to outFps, 1080 to outFps)
        options.forEachIndexed { i, (s, f) -> menu.menu.add(0, i, i, if (rates) "${s}p · $f fps" else "${s}p") }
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
            put(MediaStore.Video.Media.DISPLAY_NAME, "Twixter_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Twixter")
        }
        val dest = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create the gallery file")
        contentResolver.openOutputStream(dest)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (settings.visibility == View.VISIBLE) open(HOME)
        else if (tool == REMAP && editor.inCurve) editor.showCurve(false)
        else if (tool != HOME) open(HOME) else super.onBackPressed()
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
