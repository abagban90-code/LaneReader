package com.example.lanereader

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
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
import org.opencv.android.OpenCVLoader
import org.opencv.core.Mat
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.abs

class MainActivity : ComponentActivity() {

    private lateinit var imageView: ImageView
    private lateinit var statusView: TextView
    private lateinit var distanceView: TextView
    private lateinit var alertView: TextView
    private lateinit var speedo: SpeedometerView
    private lateinit var aiButton: Button

    private var locationManager: LocationManager? = null
    private var speedEnabled = false

    private val laneDetector = LaneDetector()
    private var vehicleDetector: VehicleDetector? = null
    private val warner = CollisionWarner()
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private var tone: ToneGenerator? = null
    private var lastBeep = 0L
    private var lastCollisionBeep = 0L

    @Volatile private var aiModel: AiLaneModel? = null
    @Volatile private var useAi = false
    @Volatile private var videoRunning = false
    @Volatile private var zeroOffset = 0.0
    @Volatile private var lastOffset = Double.NaN
    @Volatile private var opencvReady = false
    @Volatile private var speedMps = 0.0
    @Volatile private var lastVehicle: VehicleDetector.Vehicle? = null

    private val warnThreshold = 0.25

    private val speedListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val mps = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0
            speedMps = mps
            speedo.setSpeed((mps * 3.6).toFloat())
        }

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.CAMERA] == true) {
                if (opencvReady) startCamera()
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

        tone = try {
            ToneGenerator(AudioManager.STREAM_ALARM, 100)
        } catch (e: Exception) {
            null
        }

        buildUi()

        val vd = VehicleDetector(this)
        val savedFocal = getSharedPreferences("lane", MODE_PRIVATE).getFloat("focalRatio", 0f)
        if (savedFocal > 0f) vd.focalRatio = savedFocal.toDouble()
        vehicleDetector = vd
        if (!vd.available) {
            distanceView.text = "تشخیص ماشین فعال نشد (مدل بارگذاری نشد)"
        }

        opencvReady = OpenCVLoader.initLocal()
        if (!opencvReady) {
            statusView.text = "خطا: OpenCV بارگذاری نشد"
        }

        // مدل هوش مصنوعی خط (بارگذاری توی پس‌زمینه)
        thread(name = "ai-lane-init") {
            try {
                val m = AiLaneModel(this)
                aiModel = m
                if (m.available && m.usingGpu) useAi = true
            } catch (e: Throwable) {
                Log.e(TAG, "ai init failed", e)
            }
            runOnUiThread { updateAiButton() }
        }

        val camOk = granted(Manifest.permission.CAMERA)
        val locOk = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(Manifest.permission.ACCESS_COARSE_LOCATION)

        if (camOk && opencvReady) startCamera()
        if (locOk) startSpeed()

        val missing = mutableListOf<String>()
        if (!camOk) missing += Manifest.permission.CAMERA
        if (!locOk) {
            missing += Manifest.permission.ACCESS_FINE_LOCATION
            missing += Manifest.permission.ACCESS_COARSE_LOCATION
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

        // کیلومترشمار گرد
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
            stopVideo()
            laneDetector.reset()
            warner.reset()
        })
        bar.addView(makeButton("ویدیو") { pickVideo.launch("video/*") })
        bar.addView(makeButton("کالیبره لاین") {
            val o = lastOffset
            if (o.isNaN()) {
                Toast.makeText(this, "هنوز هر دو خط پیدا نشده", Toast.LENGTH_SHORT).show()
            } else {
                zeroOffset = o
                Toast.makeText(this, "وسط لاین تنظیم شد", Toast.LENGTH_SHORT).show()
            }
        })
        bar.addView(makeButton("کالیبره فاصله") { calibrateDistance() })

        aiButton = makeButton("خط: بارگذاری AI…") { toggleAi() }
        bar.addView(aiButton)

        root.addView(bar, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))

        setContentView(root)
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

    private fun updateAiButton() {
        val m = aiModel
        aiButton.text = when {
            m == null -> "خط: بارگذاری AI…"
            !m.available -> "خط: کلاسیک"
            useAi -> "خط: AI " + (if (m.usingGpu) "(GPU)" else "(CPU)")
            else -> "خط: کلاسیک"
        }
    }

    private fun toggleAi() {
        val m = aiModel
        if (m == null) {
            Toast.makeText(this, "مدل هنوز بارگذاری نشده", Toast.LENGTH_SHORT).show()
            return
        }
        if (!m.available) {
            Toast.makeText(this, "مدل هوش مصنوعی خط پیدا یا بارگذاری نشد", Toast.LENGTH_LONG).show()
            return
        }
        useAi = !useAi
        laneDetector.reset()
        updateAiButton()
        if (useAi && !m.usingGpu) {
            Toast.makeText(this, "GPU فعال نشد؛ روی CPU ممکنه کند باشه", Toast.LENGTH_LONG).show()
        }
    }

    private fun calibrateDistance() {
        val v = lastVehicle
        val vd = vehicleDetector
        if (v == null || vd == null) {
            Toast.makeText(this, "ماشینی جلو شناسایی نشده", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = arrayOf("۵ متر", "۱۰ متر", "۱۵ متر", "۲۰ متر")
        val meters = doubleArrayOf(5.0, 10.0, 15.0, 20.0)
        android.app.AlertDialog.Builder(this)
            .setTitle("فاصله واقعی ماشین جلویی چقدره؟")
            .setItems(labels) { _, which ->
                vd.calibrate(v, meters[which])
                getSharedPreferences("lane", MODE_PRIVATE).edit()
                    .putFloat("focalRatio", vd.focalRatio.toFloat()).apply()
                Toast.makeText(this, "فاصله کالیبره شد", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ---------------- سرعت (GPS) ----------------

    private fun startSpeed() {
        try {
            val lm = getSystemService(LOCATION_SERVICE) as LocationManager
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, speedListener)
            locationManager = lm
            speedEnabled = true
        } catch (e: Exception) {
            Log.e(TAG, "speed updates failed", e)
        }
    }

    private fun stopSpeed() {
        try {
            locationManager?.removeUpdates(speedListener)
        } catch (e: Exception) {
            Log.e(TAG, "stop speed failed", e)
        }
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
            var bmp = proxy.toBitmap()
            val rot = proxy.imageInfo.rotationDegrees
            if (rot != 0) {
                val m = Matrix().apply { postRotate(rot.toFloat()) }
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }
            processFrame(bmp, SystemClock.elapsedRealtime(), true)
        } catch (e: Exception) {
            Log.e(TAG, "frame failed", e)
        } finally {
            proxy.close()
        }
    }

    // ---------------- ویدیوی ضبط‌شده ----------------

    private fun startVideo(uri: Uri) {
        stopVideo()
        laneDetector.reset()
        warner.reset()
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
                        warner.reset()
                    }
                    val frame = retriever.getFrameAtTime(
                        t * 1000, MediaMetadataRetriever.OPTION_CLOSEST
                    )
                    if (frame != null) processFrame(frame, t, false)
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

    // ---------------- پردازش هر فریم ----------------

    private fun processFrame(src: Bitmap, timeMs: Long, useGpsSpeed: Boolean) {
        val maxW = 640
        val bmp = if (src.width > maxW) {
            Bitmap.createScaledBitmap(src, maxW, src.height * maxW / src.width, true)
        } else src

        // خط جاده: هوش مصنوعی (اگه روشن باشه) یا کلاسیک
        var aiMask: Mat? = null
        if (useAi) {
            try {
                aiMask = aiModel?.laneMask(bmp)
            } catch (e: Throwable) {
                Log.e(TAG, "ai lane failed", e)
            }
        }
        val aiUsed = aiMask != null
        val lane = try {
            laneDetector.process(bmp, aiMask)
        } finally {
            aiMask?.release()
        }

        val vehicle = try {
            vehicleDetector?.detect(bmp)
        } catch (e: Exception) {
            Log.e(TAG, "vehicle detect failed", e)
            null
        }
        lastVehicle = vehicle

        val own = if (useGpsSpeed) speedMps else 0.0
        val state = warner.update(vehicle?.distanceM, timeMs, own)

        drawVehicle(lane.bitmap, vehicle, state)

        runOnUiThread {
            imageView.setImageBitmap(lane.bitmap)
            updateLaneStatus(lane, aiUsed)
            updateCollisionUi(state)
        }
    }

    private fun drawVehicle(
        bmp: Bitmap,
        v: VehicleDetector.Vehicle?,
        st: CollisionWarner.State
    ) {
        if (v == null) return
        val col = when (st.level) {
            CollisionWarner.Level.DANGER -> Color.RED
            CollisionWarner.Level.CAUTION -> 0xFFFFA500.toInt()
            else -> Color.WHITE
        }
        val canvas = Canvas(bmp)
        val boxPaint = Paint().apply {
            color = col
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        canvas.drawRect(v.box, boxPaint)
        val textPaint = Paint().apply {
            color = col
            style = Paint.Style.FILL
            textSize = 26f
            isFakeBoldText = true
        }
        val d = st.distanceM ?: v.distanceM
        canvas.drawText(
            String.format(Locale.US, "%.1f m", d),
            v.box.left,
            maxOf(26f, v.box.top - 6f),
            textPaint
        )
    }

    // ---------------- نمایش وضعیت ----------------

    private fun updateLaneStatus(r: LaneDetector.Result, aiUsed: Boolean) {
        lastOffset = r.offset
        val normal = 0xCC000000.toInt()
        val warn = 0xCCCC0000.toInt()
        val ok = 0xCC006600.toInt()
        val tag = if (aiUsed) " · AI" else ""

        when {
            !r.hasAny -> {
                statusView.setBackgroundColor(normal)
                statusView.text = "خطی پیدا نشد$tag"
            }
            r.offset.isNaN() -> {
                statusView.setBackgroundColor(normal)
                statusView.text = "فقط یک خط پیدا شد$tag"
            }
            else -> {
                val o = r.offset - zeroOffset
                if (abs(o) > warnThreshold) {
                    statusView.setBackgroundColor(warn)
                    statusView.text = "⚠ خروج از لاین به " + (if (o > 0) "راست" else "چپ") + tag
                    laneBeep()
                } else {
                    statusView.setBackgroundColor(ok)
                    statusView.text = "✓ داخل لاین$tag"
                }
            }
        }
    }

    private fun updateCollisionUi(st: CollisionWarner.State) {
        if (vehicleDetector?.available != true) return

        val d = st.distanceM
        if (d == null) {
            distanceView.text = "ماشین جلو: —"
            alertView.visibility = View.GONE
            return
        }

        val ttc = st.ttcS
        val ttcText = if (ttc != null) {
            " | برخورد تا " + String.format(Locale.US, "%.1f", ttc) + " ثانیه"
        } else ""
        distanceView.text = "ماشین جلو: " + String.format(Locale.US, "%.0f", d) + " متر" + ttcText

        when (st.level) {
            CollisionWarner.Level.DANGER -> {
                alertView.visibility = View.VISIBLE
                alertView.setBackgroundColor(0xEECC0000.toInt())
                alertView.text = "⚠ خطر برخورد! ترمز کنید"
                collisionBeep(true)
            }
            CollisionWarner.Level.CAUTION -> {
                alertView.visibility = View.VISIBLE
                alertView.setBackgroundColor(0xEEE08A00.toInt())
                alertView.text = "⚠ فاصله کم"
                collisionBeep(false)
            }
            CollisionWarner.Level.NONE -> {
                alertView.visibility = View.GONE
            }
        }
    }

    private fun laneBeep() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBeep < 1200) return
        lastBeep = now
        try {
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
        } catch (_: Exception) {
        }
    }

    private fun collisionBeep(danger: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val gap = if (danger) 500L else 1500L
        if (now - lastCollisionBeep < gap) return
        lastCollisionBeep = now
        try {
            tone?.startTone(
                if (danger) ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD
                else ToneGenerator.TONE_PROP_BEEP,
                400
            )
        } catch (_: Exception) {
        }
    }

    // ---------------- چرخه عمر ----------------

    override fun onResume() {
        super.onResume()
        if (speedEnabled) startSpeed()
    }

    override fun onPause() {
        stopSpeed()
        super.onPause()
    }

    override fun onDestroy() {
        videoRunning = false
        tone?.release()
        analysisExecutor.shutdown()
        aiModel?.close()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LaneReader"
    }
}
