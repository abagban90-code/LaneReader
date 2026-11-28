package com.example.lanereader

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import org.opencv.android.OpenCVLoader
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.abs

class MainActivity : ComponentActivity() {

    private lateinit var imageView: ImageView
    private lateinit var statusView: TextView

    private val detector = LaneDetector()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var tone: ToneGenerator? = null
    private var lastBeep = 0L

    @Volatile private var videoRunning = false
    @Volatile private var zeroOffset = 0.0
    @Volatile private var lastOffset = Double.NaN
    @Volatile private var opencvReady = false

    private val warnThreshold = 0.25

    private val askCamera =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
            if (ok) startCamera()
            else statusView.text = "اجازه دوربین داده نشد. می‌تونید دکمه «ویدیو» رو امتحان کنید."
        }

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) startVideo(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        tone = try {
            ToneGenerator(AudioManager.STREAM_ALARM, 100)
        } catch (e: Exception) {
            null
        }

        buildUi()

        opencvReady = OpenCVLoader.initLocal()
        if (!opencvReady) {
            statusView.text = "خطا: OpenCV بارگذاری نشد"
            return
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    private fun buildUi() {
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        imageView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(imageView, FrameLayout.LayoutParams(match, match))

        statusView = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(32, 16, 32, 16)
            text = "در حال شروع..."
        }
        root.addView(
            statusView,
            FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START)
        )

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0x99000000.toInt())
        }
        bar.addView(makeButton("دوربین") {
            stopVideo()
            detector.reset()
        })
        bar.addView(makeButton("ویدیو") { pickVideo.launch("video/*") })
        bar.addView(makeButton("کالیبره") {
            val o = lastOffset
            if (o.isNaN()) {
                Toast.makeText(this, "هنوز هر دو خط پیدا نشده", Toast.LENGTH_SHORT).show()
            } else {
                zeroOffset = o
                Toast.makeText(this, "وسط لاین تنظیم شد", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(bar, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))

        setContentView(root)
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { proxy -> handleCameraFrame(proxy) }
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                statusView.text = "دوربین روشن شد"
            } catch (e: Exception) {
                Log.e(TAG, "camera start failed", e)
                statusView.text = "خطا در راه‌اندازی دوربین: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun handleCameraFrame(proxy: ImageProxy) {
        try {
            if (videoRunning) return
            var bmp = proxy.toBitmap()
            val rot = proxy.imageInfo.rotationDegrees
            if (rot != 0) {
                val m = Matrix().apply { postRotate(rot.toFloat()) }
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }
            show(analyze(bmp))
        } catch (e: Exception) {
            Log.e(TAG, "frame failed", e)
        } finally {
            proxy.close()
        }
    }

    private fun startVideo(uri: Uri) {
        stopVideo()
        detector.reset()
        videoRunning = true
        thread(name = "video-frames") {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(this, uri)
                val durationMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                if (durationMs <= 0) return@thread
                var t = 0L
                while (videoRunning) {
                    if (t > durationMs) t = 0L
                    val frame = retriever.getFrameAtTime(
                        t * 1000, MediaMetadataRetriever.OPTION_CLOSEST
                    )
                    if (frame != null) show(analyze(frame))
                    t += 80
                }
            } catch (e: Exception) {
                Log.e(TAG, "video failed", e)
                runOnUiThread { statusView.text = "خطا در خوندن ویدیو: ${e.message}" }
            } finally {
                retriever.release()
            }
        }
    }

    private fun stopVideo() {
        videoRunning = false
    }

    private fun analyze(src: Bitmap): LaneDetector.Result {
        val maxW = 640
        val bmp = if (src.width > maxW) {
            Bitmap.createScaledBitmap(src, maxW, src.height * maxW / src.width, true)
        } else src
        return detector.process(bmp)
    }

    private fun show(r: LaneDetector.Result) {
        runOnUiThread {
            imageView.setImageBitmap(r.bitmap)
            updateStatus(r)
        }
    }

    private fun updateStatus(r: LaneDetector.Result) {
        lastOffset = r.offset
        val normal = 0xCC000000.toInt()
        val warn = 0xCCCC0000.toInt()
        val ok = 0xCC006600.toInt()

        when {
            !r.hasAny -> {
                statusView.setBackgroundColor(normal)
                statusView.text = "خطی پیدا نشد"
            }
            r.offset.isNaN() -> {
                statusView.setBackgroundColor(normal)
                statusView.text = "فقط یک خط پیدا شد"
            }
            else -> {
                val o = r.offset - zeroOffset
                if (abs(o) > warnThreshold) {
                    statusView.setBackgroundColor(warn)
                    statusView.text = "⚠ خروج از لاین به " + (if (o > 0) "راست" else "چپ")
                    beep()
                } else {
                    statusView.setBackgroundColor(ok)
                    statusView.text = "✓ داخل لاین"
                }
            }
        }
    }

    private fun beep() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBeep < 1200) return
        lastBeep = now
        try {
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        videoRunning = false
        tone?.release()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LaneReader"
    }
}
