package com.example.lanereader

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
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
import android.view.MotionEvent
import android.view.ScaleGestureDetector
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
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.mylocation.GpsMyLocationProvider
import org.osmdroid.views.overlay.mylocation.MyLocationNewOverlay
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var mapView: MapView
    private lateinit var imageView: ImageView
    private lateinit var statusView: TextView
    private lateinit var speedView: TextView
    private var myLoc: MyLocationNewOverlay? = null
    private var locationManager: LocationManager? = null

    private val detector = LaneDetector()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private var tone: ToneGenerator? = null
    private var lastBeep = 0L

    private var screenW = 0
    private var smallW = 0
    private var curW = 0

    @Volatile private var videoRunning = false
    @Volatile private var zeroOffset = 0.0
    @Volatile private var lastOffset = Double.NaN
    @Volatile private var opencvReady = false

    private val warnThreshold = 0.25

    private val speedListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val kmh = if (loc.hasSpeed()) loc.speed * 3.6f else 0f
            speedView.text = "${kmh.roundToInt()} km/h"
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
                enableLocation()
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

        Configuration.getInstance().load(
            applicationContext,
            getSharedPreferences("osmdroid", MODE_PRIVATE)
        )
        Configuration.getInstance().userAgentValue =
            "LaneReaderApp/1.0 (personal Android app, github.com/abagban90-code/LaneReader)"

        buildUi()

        opencvReady = OpenCVLoader.initLocal()
        if (!opencvReady) {
            statusView.text = "خطا: OpenCV بارگذاری نشد"
        }

        val camOk = granted(Manifest.permission.CAMERA)
        val locOk = granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(Manifest.permission.ACCESS_COARSE_LOCATION)

        if (camOk && opencvReady) startCamera()
        if (locOk) enableLocation()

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

    private fun buildUi() {
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val dm = resources.displayMetrics
        screenW = maxOf(dm.widthPixels, dm.heightPixels)
        smallW = (screenW * 0.34).toInt()
        curW = smallW

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        // نقشه (لایه پایین)
        mapView = MapView(this).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            controller.setZoom(13.0)
            controller.setCenter(GeoPoint(35.6892, 51.3890))
        }
        root.addView(mapView, FrameLayout.LayoutParams(match, match))

        // پنجره خط‌خوان: دو انگشت = بزرگ و کوچیک، یه انگشت = جابه‌جایی
        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF333333.toInt())
            setPadding(4, 4, 4, 4)
        }
        val previewParams = FrameLayout.LayoutParams(
            smallW, smallW * 3 / 4 + 8, Gravity.TOP or Gravity.END
        ).apply { setMargins(0, 24, 24, 0) }
        root.addView(imageView, previewParams)
        setupPreviewGestures()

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

        // سرعت
        speedView = TextView(this).apply {
            textSize = 34f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(32, 12, 32, 12)
            text = "-- km/h"
        }
        root.addView(
            speedView,
            FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(24, 0, 0, (72 * dm.density).toInt())
            }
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
        bar.addView(makeButton("موقعیت من") {
            val l = myLoc
            if (l == null) {
                askPermissions.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            } else {
                l.enableFollowLocation()
                l.myLocation?.let { mapView.controller.animateTo(it) }
            }
        })
        bar.addView(makeButton("ریست پنجره") {
            curW = smallW
            val p = imageView.layoutParams as FrameLayout.LayoutParams
            p.width = smallW
            p.height = smallW * 3 / 4 + 8
            imageView.layoutParams = p
            imageView.translationX = 0f
            imageView.translationY = 0f
        })
        root.addView(bar, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))

        setContentView(root)
    }

    private fun setupPreviewGestures() {
        val minW = (screenW * 0.2).toInt()
        val maxW = (screenW * 0.9).toInt()

        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    curW = (curW * d.scaleFactor).toInt().coerceIn(minW, maxW)
                    val p = imageView.layoutParams as FrameLayout.LayoutParams
                    p.width = curW
                    p.height = curW * 3 / 4 + 8
                    imageView.layoutParams = p
                    return true
                }
            }
        )

        var lastX = 0f
        var lastY = 0f
        var dragging = false

        imageView.setOnTouchListener { v, ev ->
            scaleDetector.onTouchEvent(ev)
            if (!scaleDetector.isInProgress) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lastX = ev.rawX
                        lastY = ev.rawY
                        dragging = true
                    }
                    MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                        dragging = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (ev.pointerCount == 1) {
                            if (!dragging) {
                                lastX = ev.rawX
                                lastY = ev.rawY
                                dragging = true
                            } else {
                                v.translationX += ev.rawX - lastX
                                v.translationY += ev.rawY - lastY
                                lastX = ev.rawX
                                lastY = ev.rawY
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                    }
                }
            }
            true
        }
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

    // ---------------- موقعیت و سرعت ----------------

    private fun enableLocation() {
        if (myLoc != null) return
        val overlay = MyLocationNewOverlay(GpsMyLocationProvider(this), mapView)
        overlay.enableMyLocation()
        overlay.enableFollowLocation()
        overlay.runOnFirstFix {
            runOnUiThread {
                mapView.controller.setZoom(17.0)
                overlay.myLocation?.let { mapView.controller.animateTo(it) }
            }
        }
        mapView.overlays.add(overlay)
        myLoc = overlay
        startSpeed()
    }

    private fun startSpeed() {
        try {
            val lm = getSystemService(LOCATION_SERVICE) as LocationManager
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, speedListener)
            locationManager = lm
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
            show(analyze(bmp))
        } catch (e: Exception) {
            Log.e(TAG, "frame failed", e)
        } finally {
            proxy.close()
        }
    }

    // ---------------- ویدیوی ضبط‌شده ----------------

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

    // ---------------- پردازش و نمایش ----------------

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

    // ---------------- چرخه عمر ----------------

    override fun onResume() {
        super.onResume()
        mapView.onResume()
        myLoc?.enableMyLocation()
        if (myLoc != null) startSpeed()
    }

    override fun onPause() {
        stopSpeed()
        myLoc?.disableMyLocation()
        mapView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        videoRunning = false
        tone?.release()
        analysisExecutor.shutdown()
        mapView.onDetach()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LaneReader"
    }
}
