package com.example.lanereader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.media.MediaMetadataRetriever
import android.util.Log
import android.view.Gravity
import android.view.View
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
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {

    private lateinit var pipeline: LanePipeline
    private lateinit var imageView: ImageView
    private lateinit var statusView: TextView
    private lateinit var distanceView: TextView
    private lateinit var alertView: TextView
    private lateinit var speedo: SpeedometerView
    private lateinit var aiButton: Button

    private var gps: GpsSpeed? = null
    private var speedEnabled = false
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var videoRunning = false

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.CAMERA] == true) {
                if (pipeline.opencvReady) startCamera()
            } else if (res.containsKey(Manifest.permission.CAMERA)) {
                statusView.text = "اجازه دوربین داده نشد. می‌تونید دکمه «ویدیو» رو امتحان کنید."
            }
            if (res[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                res[Manifest.permission.ACCESS_COARSE_LOCATION] == true
            ) {
                startSpeed()
            }
        }

    private val pickVideo =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) startVideo(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        buildUi()

        pipeline = LanePipeline.get(this)
        pipeline.onAiReady = { runOnUiThread { updateAiButton() } }
        updateAiButton()

        if (!pipeline.vehicleDetector.available) {
            distanceView.text = "تشخیص ماشین فعال نشد (مدل بارگذاری نشد)"
        }
        if (!pipeline.opencvReady) {
            statusView.text = "خطا: OpenCV بارگذاری نشد"
        }

        val camOk = granted(Manifest.permission.CAMERA)
        val locOk = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(Manifest.permission.ACCESS_COARSE_LOCATION)

        if (camOk && pipeline.opencvReady) startCamera()
        if (locOk) startSpeed()

        val missing = mutableListOf<String>()
        if (!camOk) missing += Manifest.permission.CAMERA
        if (!locOk) {
            missing += Manifest.permission.ACCESS_FINE_LOCATION
            missing += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        if (missing.isNotEmpty()) askPermissions.launch(missing.toTypedArray())
    }

    private fun granted(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    // ---------------- رابط کاربری ----------------

    private fun buildUi() {
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val density = resources.displayMetrics.density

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
        distanceView = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(32, 10, 32, 10)
            text = "ماشین جلو: —"
        }
        alertView = TextView(this).apply {
            textSize = 26f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xEECC0000.toInt())
            setPadding(32, 16, 32, 16)
            visibility = View.GONE
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusView)
            addView(distanceView)
            addView(alertView)
        }
        root.addView(top, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START))

        speedo = SpeedometerView(this)
        val size = (190 * density).toInt()
        root.addView(
            speedo,
            FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.START).apply {
                setMargins((8 * density).toInt(), 0, 0, (64 * density).toInt())
            }
        )

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0x99000000.toInt())
        }
        bar.addView(makeButton("دوربین") {
            videoRunning = false
            pipeline.resetTracking()
        })
        bar.addView(makeButton("ویدیو") { pickVideo.launch("video/*") })
        bar.addView(makeButton("کالیبره لاین") {
            val o = pipeline.lastOffset
            if (o.isNaN()) {
                Toast.makeText(this, "هنوز هر دو خط پیدا نشده", Toast.LENGTH_SHORT).show()
            } else {
                pipeline.zeroOffset = o
                Toast.makeText(this, "وسط لاین تنظیم شد", Toast.LENGTH_SHORT).show()
            }
        })
        bar.addView(makeButton("کالیبره فاصله") { calibrateDistance() })
        aiButton = makeButton("خط: بارگذاری AI…") { toggleAi() }
        bar.addView(aiButton)

        // «اشتباه بود»: ذخیره فریم برای یادگیری. لمس طولانی: ریست یادگیری عرض لاین
        val wrongButton = makeButton("اشتباه بود") { saveWrongFrame() }
        wrongButton.setOnLongClickListener {
            pipeline.resetLearning()
            Toast.makeText(this, "یادگیری عرض لاین ریست شد", Toast.LENGTH_SHORT).show()
            true
        }
        bar.addView(wrongButton)

        bar.addView(makeButton("شناور") { startOverlay() })

        root.addView(bar, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

    private fun saveWrongFrame() {
        thread(name = "save-feedback") {
            val n = pipeline.saveFeedback()
            runOnUiThread {
                if (n == null) {
                    Toast.makeText(this, "ذخیره نشد (هنوز فریمی نیست یا حافظه در دسترس نیست)", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(
                        this,
                        "ذخیره شد ($n) در پوشه Download/LaneReader",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun updateAiButton() {
        val m = pipeline.aiModel
        aiButton.text = when {
            m == null -> "خط: بارگذاری AI…"
            !m.available -> "خط: کلاسیک"
            pipeline.useAi -> "خط: AI " + (if (m.usingGpu) "(GPU)" else "(CPU)")
            else -> "خط: کلاسیک"
        }
    }

    private fun toggleAi() {
        val m = pipeline.aiModel
        if (m == null) {
            Toast.makeText(this, "مدل هنوز بارگذاری نشده", Toast.LENGTH_SHORT).show()
            return
        }
        if (!m.available) {
            Toast.makeText(this, "مدل هوش مصنوعی خط پیدا یا بارگذاری نشد", Toast.LENGTH_LONG).show()
            return
        }
        pipeline.useAi = !pipeline.useAi
        pipeline.laneDetector.reset()
        updateAiButton()
        if (pipeline.useAi && !m.usingGpu) {
            Toast.makeText(this, "GPU فعال نشد؛ روی CPU ممکنه کند باشه", Toast.LENGTH_LONG).show()
        }
    }

    private fun calibrateDistance() {
        if (pipeline.lastVehicle == null) {
            Toast.makeText(this, "ماشینی جلو شناسایی نشده", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = arrayOf("۵ متر", "۱۰ متر", "۱۵ متر", "۲۰ متر")
        val meters = doubleArrayOf(5.0, 10.0, 15.0, 20.0)
        android.app.AlertDialog.Builder(this)
            .setTitle("فاصله واقعی ماشین جلویی چقدره؟")
            .setItems(labels) { _, which ->
                if (pipeline.calibrateDistance(meters[which])) {
                    Toast.makeText(this, "فاصله کالیبره شد", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    // ---------------- پنجره شناور ----------------

    private fun startOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "اجازه «نمایش روی برنامه‌های دیگر» رو برای خط‌خوان روشن کنید و برگردید",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        if (!granted(Manifest.permission.CAMERA)) {
            Toast.makeText(this, "اجازه دوربین لازمه", Toast.LENGTH_SHORT).show()
            return
        }
        videoRunning = false
        ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
        moveTaskToBack(true)
    }

    // ---------------- سرعت ----------------

    private fun startSpeed() {
        gps?.stop()
        gps = GpsSpeed(this) { mps ->
            pipeline.speedMps = mps
            speedo.setSpeed((mps * 3.6).toFloat())
        }
        speedEnabled = gps?.start() == true
    }

    // ---------------- دوربین ----------------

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
            val bmp = proxy.toUprightBitmap()
            show(pipeline.processFrame(bmp, SystemClock.elapsedRealtime(), true))
        } catch (e: Exception) {
            Log.e(TAG, "frame failed", e)
        } finally {
            proxy.close()
        }
    }

    // ---------------- ویدیوی ضبط‌شده ----------------

    private fun startVideo(uri: Uri) {
        videoRunning = false
        pipeline.resetTracking()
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
                    if (t > durationMs) {
                        t = 0L
                        pipeline.warner.reset()
                    }
                    val frame = retriever.getFrameAtTime(
                        t * 1000, MediaMetadataRetriever.OPTION_CLOSEST
                    )
                    if (frame != null) show(pipeline.processFrame(frame, t, false))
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

    // ---------------- نمایش ----------------

    private fun show(o: LanePipeline.Output) {
        runOnUiThread {
            imageView.setImageBitmap(o.bitmap)
            statusView.text = o.statusText
            statusView.setBackgroundColor(o.statusColor)
            distanceView.text = o.distanceText
            if (o.alertText == null) {
                alertView.visibility = View.GONE
            } else {
                alertView.visibility = View.VISIBLE
                alertView.text = o.alertText
                alertView.setBackgroundColor(o.alertColor)
            }
        }
    }

    // ---------------- چرخه عمر ----------------

    override fun onResume() {
        super.onResume()
        // برگشت به صفحه اصلی: پنجره شناور بسته می‌شه
        stopService(Intent(this, OverlayService::class.java))
        if (speedEnabled && pipeline.opencvReady) startSpeed()
    }

    override fun onPause() {
        gps?.stop()
        pipeline.saveLearning()
        super.onPause()
    }

    override fun onDestroy() {
        videoRunning = false
        pipeline.onAiReady = null
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LaneReader"
    }
}
