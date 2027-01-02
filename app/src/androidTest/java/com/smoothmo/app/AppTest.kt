package com.smoothmo.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import java.io.File
import java.util.Random

@RunWith(AndroidJUnit4::class)
class AppTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Before fun openCv() { assertTrue(OpenCVLoader.initLocal()) }

    /** A textured square moving 4 px right per frame over a plain background. */
    private fun picture(i: Int, w: Int = 640, h: Int = 360): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.rgb(40, 40, 60))
        val r = Random(7)
        val p = Paint()
        repeat(120) {
            p.color = Color.rgb(r.nextInt(256), r.nextInt(256), r.nextInt(256))
            val x = 200f + i * 4 + r.nextInt(90)
            val y = 130f + r.nextInt(90)
            c.drawRect(x, y, x + 10, y + 10, p)
        }
        return b
    }

    private fun video(): File {
        val file = File(context.cacheDir, "test.mp4")
        val writer = Writer(file, 640, 360, 30, 0)
        for (i in 0 until 30) {
            val y = Mat(360, 640, CvType.CV_8UC1, Scalar(50.0))
            y.submat(100, 260, 100 + i * 6, 220 + i * 6).setTo(Scalar(220.0))
            val grey = Mat(180, 320, CvType.CV_8UC1, Scalar(128.0))
            writer.write(Frame(y, grey, grey.clone()), i)
        }
        writer.finish()
        writer.release()
        return file
    }

    private fun duration(f: File): Double {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.path)
        val ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
        r.release()
        return ms / 1000.0
    }

    private fun render(remap: Remap, vectors: Int, interp: Int, name: String): File {
        val out = File(context.cacheDir, name)
        val options = Options(remap, remap.length * 1.0, 0.0, 1.0, 30, 360, 0.0, vectors, interp, 70, false)
        VideoProcessor(context).process(Uri.fromFile(video()), options, out) {}
        return out
    }

    @Test fun trackerFollowsAMovingTarget() {
        val frames = (0 until 20).map { picture(it) }
        val track = Track(20, 640, 360, PointF(250f, 180f), 50f)
        track.moves[0] = Move.STILL
        val tracker = Tracker(track, true)
        tracker.begin(frames[0], 0)
        for (i in 1 until 20) assertTrue("lost at $i", tracker.step(frames[i], i - 1, i))
        tracker.end()
        assertEquals(250f + 19 * 4, track.point(19).x, 4f)
        assertEquals(180f, track.point(19).y, 4f)
    }

    @Test fun twixtorMakesLongerVideo() {
        val line = Remap(listOf(Key(0f, 0f, Ease.LINEAR), Key(1f, 1f, Ease.LINEAR)), 4f)
        assertEquals(4.0, duration(render(line, 3, FlowInterpolator.MOTION, "twix.mp4")), 0.2)
    }

    @Test fun timeRemapRenders() {
        val out = render(Remap.PRESETS["Microwave"]!!, 0, FlowInterpolator.NEAREST, "remap.mp4")
        assertEquals(1.0, duration(out), 0.2)
    }

    @Test fun remapRendersWithMotionBlur() {
        val out = File(context.cacheDir, "blur.mp4")
        val remap = Remap.PRESETS["Microwave"]!!
        val options = Options(remap, 1.0, 0.0, 1.0, 30, 360, 0.0, 3, FlowInterpolator.MOTION, 70, false, true, 0.8f)
        VideoProcessor(context).process(Uri.fromFile(video()), options, out) {}
        assertEquals(1.0, duration(out), 0.2)
    }

    @Test fun motionBlurSmearsAMovingPicture() {
        fun frame(shift: Int): Frame {
            val y = Mat(360, 640, CvType.CV_8UC1)
            val r = Random(3)
            val data = ByteArray(640 * 360)
            val blocks = ByteArray(100 * 50) { r.nextInt(256).toByte() }
            for (row in 0 until 360) for (col in 0 until 640) data[row * 640 + col] = blocks[row / 8 * 100 + (col - shift + 80) / 8]
            y.put(0, 0, data)
            val c = Mat(180, 320, CvType.CV_8UC1, Scalar(128.0))
            return Frame(y, c, c.clone())
        }
        fun detail(m: Mat): Double {
            val edges = Mat()
            org.opencv.imgproc.Imgproc.Laplacian(m, edges, CvType.CV_16S)
            org.opencv.core.Core.convertScaleAbs(edges, edges)
            return org.opencv.core.Core.mean(edges).`val`[0]
        }
        val flow = FlowInterpolator(640, 360, 3, FlowInterpolator.MOTION, 100, false)
        // a small move: a big jump counts as a scene cut and is deliberately left sharp
        flow.setPair(frame(0), frame(3))
        val out = frame(0)
        val sharp = detail(out.y)
        flow.motionBlur(out, 1.0, false)
        assertTrue("$sharp ${detail(out.y)}", detail(out.y) < sharp * 0.85)
        flow.release()
    }

    @Test fun textExportsOnTheTrack() {
        val source = video()
        var count = 0
        readUpright(context, Uri.fromFile(source), 0.0, 2.0, 360, { false }) { count++; it.release(); true }
        val track = Track(count, 640, 360, PointF(160f, 180f), 40f)
        for (i in 0 until count) track.moves[i] = Move(1.0, 0.0, i * 6.0, 0.0)
        val out = File(context.cacheDir, "text.mp4")
        TrackRenderer(context).render(Uri.fromFile(source), 0.0, 2.0, 360, track, Track.STICKER,
            Sticker.text("HELLO", Color.YELLOW), out) {}
        assertTrue(duration(out) > 0.7)
    }

    @Test fun cameraTilesExport() {
        val source = video()
        var count = 0
        readUpright(context, Uri.fromFile(source), 0.0, 2.0, 360, { false }) { count++; it.release(); true }
        val track = Track(count, 640, 360, PointF(160f, 180f), 40f)
        for (i in 0 until count) track.moves[i] = Move(1.0, 0.0, i * 6.0, 0.0)
        for ((n, camera) in listOf(Camera(tiles = false), Camera(mirror = true), Camera(mirror = false)).withIndex()) {
            val out = File(context.cacheDir, "tiles$n.mp4")
            TrackRenderer(context, camera).render(Uri.fromFile(source), 0.0, 2.0, 360, track, Track.LOCK, null, out) {}
            assertTrue(duration(out) > 0.7)
        }
    }

    private fun read(f: File, key: Int): String? {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.path)
        return r.extractMetadata(key).also { r.release() }
    }

    @Test fun frameRateGoesUpAndKeepsSound() {
        val source = video()
        Sound.write(source, Pcm(ShortArray(44100) { (8000 * kotlin.math.sin(it * 0.06)).toInt().toShort() }, 44100, 1))
        val line = Remap(listOf(Key(0f, 0f, Ease.LINEAR), Key(1f, 1f, Ease.LINEAR)), 1f)
        for ((n, options) in listOf(
            Options(line, 1.0, 0.0, 1.0, 120, 360, 0.0, 3, FlowInterpolator.MOTION, 70, false, sound = true),
            // backwards goes through the other path, and its sound plays backwards
            Options(Remap.PRESETS["Reverse"]!!, 1.0, 0.0, 1.0, 60, 360, 0.0, 0, FlowInterpolator.NEAREST, 70, false, sound = true),
        ).withIndex()) {
            val out = File(context.cacheDir, "sound$n.mp4")
            VideoProcessor(context).process(Uri.fromFile(source), options, out) {}
            assertEquals(1.0, duration(out), 0.15)
            assertEquals("yes", read(out, MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
            val frames = read(out, MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)!!.toInt()
            assertEquals(options.fps.toDouble(), frames.toDouble(), 2.0)
        }
    }

    /** Times the two heavy steps on a 720p picture, so a change can be compared with the last one. */
    @Test fun benchmark() {
        fun frame(i: Int): Frame {
            val y = Mat()
            org.opencv.android.Utils.bitmapToMat(picture(i, 1280, 720), y)
            org.opencv.imgproc.Imgproc.cvtColor(y, y, org.opencv.imgproc.Imgproc.COLOR_RGBA2GRAY)
            val c = Mat(360, 640, CvType.CV_8UC1, Scalar(128.0))
            return Frame(y, c, c.clone())
        }
        val frames = (0..6).map { frame(it) }
        val out = frame(0)
        val flow = FlowInterpolator(1280, 720, 3, FlowInterpolator.MOTION, 70, false)
        val writer = Writer(File(context.cacheDir, "bench.mp4"), 1280, 720, 30, 0)
        var pair = 0L
        var render = 0L
        var write = 0L
        var n = 0
        repeat(3) {
            for (i in 0 until 6) {
                var t = System.nanoTime()
                flow.setPair(frames[i], frames[i + 1])
                pair += System.nanoTime() - t
                t = System.nanoTime()
                flow.render(frames[i], frames[i + 1], 0.5, out)
                render += System.nanoTime() - t
                t = System.nanoTime()
                writer.write(out, n++)
                write += System.nanoTime() - t
            }
        }
        writer.finish()
        writer.release()
        flow.release()
        android.util.Log.i("BENCH", "per frame ms: flow ${pair / n / 1000000} render ${render / n / 1000000} write ${write / n / 1000000}")
    }

    @Test fun trackingExportHasSoundOnlyWhenOn() {
        val source = video()
        Sound.write(source, Pcm(ShortArray(44100) { (8000 * kotlin.math.sin(it * 0.06)).toInt().toShort() }, 44100, 1))
        var count = 0
        readUpright(context, Uri.fromFile(source), 0.0, 2.0, 360, { false }) { count++; it.release(); true }
        val track = Track(count, 640, 360, PointF(160f, 180f), 40f)
        for (i in 0 until count) track.moves[i] = Move.STILL
        for (on in listOf(true, false)) {
            val out = File(context.cacheDir, "track-sound-$on.mp4")
            TrackRenderer(context).render(Uri.fromFile(source), 0.0, 1.0, 360, track, Track.LOCK, null, out, on) {}
            assertEquals(1.0, duration(out), 0.15)
            assertEquals(if (on) "yes" else null, read(out, MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
        }
    }

    @Test fun blackThemeOpens() {
        val prefs = context.getSharedPreferences("settings", 0)
        prefs.edit().putBoolean("black", true).putInt("accent", 1).commit()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { s ->
                shot("8_black_home")
                s.onActivity { it.open(1); it.load(Uri.fromFile(video())) }
                shot("9_black_remap")
                s.onActivity { it.openCurveEditor() }
                shot("9b_black_curve")
            }
        } finally {
            prefs.edit().clear().commit()
        }
    }

    private fun shot(name: String) {
        Thread.sleep(2500)
        instrumentation.uiAutomation.executeShellCommand("screencap -p /data/local/tmp/$name.png").close()
        Thread.sleep(1000)
    }

    @Test fun everyScreenOpens() {
        val file = video()
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            shot("1_home")
            s.onActivity { it.open(1); it.load(Uri.fromFile(file)) }
            shot("2_remap")
            s.onActivity { it.openCurveEditor() }
            shot("2b_curve")
            s.onActivity { it.openInterpolation() }
            shot("2c_interpolation")
            instrumentation.uiAutomation.executeShellCommand("input keyevent 4").close()
            Thread.sleep(1000)
            s.onActivity { it.useInterpolation(Interpolation(on = true)); it.playForTest() }
            Thread.sleep(6000)
            shot("2d_playing")
            s.onActivity { it.open(0) }
            shot("3_twixtor")
            s.onActivity { it.open(2) }
            shot("4_tracking")
            s.onActivity { it.openTiles() }
            shot("5_tiles")
            instrumentation.uiAutomation.executeShellCommand("input keyevent 4").close()
            Thread.sleep(1000)
            s.onActivity { it.open(3) }
            shot("6_framerate")
            s.onActivity { it.openSettings() }
            shot("7_settings")
        }
    }
}
