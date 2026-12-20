package com.example.lanereader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.util.concurrent.Executors

/**
 * Floating window over other apps.
 * Touch the window: buttons appear for 3 seconds.
 *   ◐ opacity   ⇄ switch Lane view / Road view   ↩ back to app   ✕ close   ⤡ resize
 * Drag the window to move it.
 */
class OverlayService : LifecycleService() {

    private lateinit var wm: WindowManager
    private lateinit var pipeline: LanePipeline
    private lateinit var params: WindowManager.LayoutParams
    private var root: FrameLayout? = null
    private lateinit var imageView: ImageView
    private lateinit var road: RoadView
    private lateinit var statusView: TextView
    private lateinit var distanceView: TextView
    private lateinit var alertView: TextView
    private lateinit var speedo: SpeedometerView

    private var gps: GpsSpeed? = null
    private var analysisUse: ImageAnalysis? = null
    private var cam2: Cam2Source? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("overlay", MODE_PRIVATE) }
    private val lanePrefs by lazy { getSharedPreferences("lane", MODE_PRIVATE) }

    private val alphaLevels = floatArrayOf(1f, 0.75f, 0.5f, 0.3f)
    private var alphaIndex = 1
    private var roadMode = false

    private val controls = ArrayList<View>()
    private val hideRunnable = Runnable { setControlsVisible(false) }

    // چرخش گوشی: جهت تصویر دوربین باید با جهت واقعی صفحه بخونه
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            analysisUse?.targetRotation = currentRotation()
        }
    }

    private fun currentRotation(): Int {
        return try {
            val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
            dm.getDisplay(Display.DEFAULT_DISPLAY).rotation
        } catch (e: Exception) {
            Surface.ROTATION_0
        }
    }

    /** Industrial steel look, amber while pressed (same as the main screen) */
    private fun steelBackground(): StateListDrawable {
        fun layer(t: Int, b: Int) = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(t, b)
        ).apply {
            cornerRadius = dp(8).toFloat()
            setStroke(1, 0x55FFFFFF)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), layer(0xFFF4B042.toInt(), 0xFFB8700F.toInt()))
            addState(intArrayOf(), layer(0xFF5A6572.toInt(), 0xFF2A3139.toInt()))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun has(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    override fun onCreate() {
        super.onCreate()
        val fgOk = startAsForeground()
        if (!fgOk || !Settings.canDrawOverlays(this) ||
            !has(android.Manifest.permission.CAMERA)
        ) {
            stopSelf()
            return
        }
        pipeline = LanePipeline.get(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        buildWindow()
        startCamera()
        startGps()
        try {
            val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
            dm.registerDisplayListener(displayListener, main)
        } catch (e: Exception) {
            Log.e(TAG, "display listener failed", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    private fun startAsForeground(): Boolean {
        return try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Lane Reader", NotificationManager.IMPORTANCE_LOW)
            )
            val n = Notification.Builder(this, CHANNEL)
                .setContentTitle("Lane Reader is running")
                .setContentText("Open the app to go back")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 30) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                if (has(android.Manifest.permission.ACCESS_FINE_LOCATION) ||
                    has(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                ) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                }
                startForeground(1, n, type)
            } else {
                startForeground(1, n)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "foreground failed", e)
            false
        }
    }

    // ---------------- window ----------------

    private fun laneSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val w = prefs.getInt("w", maxOf(dp(260), (dm.widthPixels * 0.5).toInt()))
        val h = prefs.getInt("h", (w * 0.62).toInt())
        return Pair(w, h)
    }

    private fun roadSize(): Int {
        val dm = resources.displayMetrics
        return prefs.getInt("rs", dp(220)).coerceIn(dp(100), minOf(dm.widthPixels, dm.heightPixels))
    }

    private fun setControlsVisible(visible: Boolean) {
        for (c in controls) c.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun showControls() {
        setControlsVisible(true)
        main.removeCallbacks(hideRunnable)
        main.postDelayed(hideRunnable, 3000)
    }

    private fun applyMode() {
        road.visibility = if (roadMode) View.VISIBLE else View.GONE
        imageView.visibility = if (roadMode) View.GONE else View.VISIBLE
        statusView.visibility = if (roadMode) View.GONE else View.VISIBLE
        speedo.visibility = if (roadMode) View.GONE else View.VISIBLE
    }

    private fun switchMode() {
        saveGeometry()
        roadMode = !roadMode
        lanePrefs.edit().putBoolean("roadMode", roadMode).apply()
        if (roadMode) {
            val s = roadSize()
            params.width = s
            params.height = s
        } else {
            val (w, h) = laneSize()
            params.width = w
            params.height = h
        }
        applyMode()
        updateWindow()
    }

    private fun buildWindow() {
        val dm = resources.displayMetrics
        roadMode = lanePrefs.getBoolean("roadMode", false)
        alphaIndex = prefs.getInt("alphaIdx", 1).coerceIn(0, alphaLevels.size - 1)

        val (lw, lh) = laneSize()
        val startW = if (roadMode) roadSize() else lw
        val startH = if (roadMode) roadSize() else lh

        params = WindowManager.LayoutParams(
            startW, startH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", dp(8))
            y = prefs.getInt("y", dp(8))
        }

        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val r = FrameLayout(this)

        imageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            alpha = alphaLevels[alphaIndex]
        }
        r.addView(imageView, FrameLayout.LayoutParams(match, match))

        road = RoadView(this)
        road.alpha = alphaLevels[alphaIndex]
        r.addView(road, FrameLayout.LayoutParams(match, match))

        statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(8), dp(4), dp(8), dp(4))
            text = "Starting..."
        }
        distanceView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(8), dp(3), dp(8), dp(3))
            text = "Car ahead: —"
        }
        alertView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xEECC0000.toInt())
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = View.GONE
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusView)
            addView(distanceView)
            addView(alertView)
        }
        r.addView(top, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START))

        speedo = SpeedometerView(this)
        r.addView(
            speedo,
            FrameLayout.LayoutParams(dp(100), dp(100), Gravity.BOTTOM or Gravity.START).apply {
                setMargins(dp(4), 0, 0, dp(4))
            }
        )

        // ---- control buttons (hidden until touch) ----
        val cluster = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        fun addButton(text: String, onClick: () -> Unit) {
            val t = TextView(this).apply {
                this.text = text
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = steelBackground()
                setOnClickListener {
                    onClick()
                    showControls()
                }
            }
            cluster.addView(
                t,
                LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
            )
        }
        addButton("◐") {
            alphaIndex = (alphaIndex + 1) % alphaLevels.size
            imageView.alpha = alphaLevels[alphaIndex]
            road.alpha = alphaLevels[alphaIndex]
            prefs.edit().putInt("alphaIdx", alphaIndex).apply()
        }
        addButton("⇄") { switchMode() }
        addButton("↩") {
            val i = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            startActivity(i)
        }
        addButton("✕") { stopSelf() }
        r.addView(cluster, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.END))
        controls.add(cluster)

        val handle = TextView(this).apply {
            text = "⤡"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = steelBackground()
            visibility = View.GONE
        }
        r.addView(handle, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM or Gravity.END))
        controls.add(handle)

        // ---- drag the window ----
        var startRawX = 0f
        var startRawY = 0f
        var startX = 0
        var startY = 0
        val dragListener = View.OnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = e.rawX; startRawY = e.rawY
                    startX = params.x; startY = params.y
                    showControls()
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (e.rawX - startRawX).toInt()
                    params.y = startY + (e.rawY - startRawY).toInt()
                    updateWindow()
                }
                MotionEvent.ACTION_UP -> {
                    saveGeometry()
                    showControls()
                }
            }
            true
        }
        imageView.setOnTouchListener(dragListener)
        road.setOnTouchListener(dragListener)

        // ---- resize ----
        var sw = 0
        var sh = 0
        var hx = 0f
        var hy = 0f
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    hx = e.rawX; hy = e.rawY
                    sw = params.width; sh = params.height
                    showControls()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (roadMode) {
                        val d = maxOf(e.rawX - hx, e.rawY - hy).toInt()
                        val s = (sw + d).coerceIn(dp(100), minOf(dm.widthPixels, dm.heightPixels))
                        params.width = s
                        params.height = s
                    } else {
                        params.width = (sw + (e.rawX - hx)).toInt()
                            .coerceIn(dp(200), dm.widthPixels)
                        params.height = (sh + (e.rawY - hy)).toInt()
                            .coerceIn(dp(140), dm.heightPixels)
                    }
                    updateWindow()
                }
                MotionEvent.ACTION_UP -> {
                    saveGeometry()
                    showControls()
                }
            }
            true
        }

        root = r
        applyMode()
        wm.addView(r, params)
        updateWindow()
    }

    private fun updateWindow() {
        val r = root ?: return
        val size = (minOf(params.width, params.height) * 0.5).toInt().coerceAtLeast(dp(60))
        val lp = speedo.layoutParams as FrameLayout.LayoutParams
        lp.width = size
        lp.height = size
        speedo.layoutParams = lp
        try {
            wm.updateViewLayout(r, params)
        } catch (e: Exception) {
            Log.e(TAG, "update failed", e)
        }
    }

    private fun saveGeometry() {
        val e = prefs.edit().putInt("x", params.x).putInt("y", params.y)
        if (roadMode) {
            e.putInt("rs", params.width)
        } else {
            e.putInt("w", params.width).putInt("h", params.height)
        }
        e.apply()
    }

    // ---------------- camera and speed ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setTargetRotation(currentRotation())
                    .build()
                analysisUse = analysis
                analysis.setAnalyzer(executor) { proxy -> handleFrame(proxy) }
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                statusView.text = "Camera started"
            } catch (e: Exception) {
                // CameraX can not use this device (car head unit): open with Camera2
                Log.e(TAG, "CameraX failed, switching to Camera2", e)
                startCamera2()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startCamera2() {
        val c = cam2 ?: Cam2Source(this).also { cam2 = it }
        c.extraRotation = lanePrefs.getInt("camRot", 0)
        c.start(
            lanePrefs.getString("camId", null),
            { bmp ->
                val out = pipeline.processFrame(bmp, android.os.SystemClock.elapsedRealtime(), true)
                main.post { show(out) }
            },
            { msg -> main.post { if (root != null) statusView.text = msg } }
        )
    }

    private fun handleFrame(proxy: ImageProxy) {
        try {
            val bmp = proxy.toUprightBitmap()
            val out = pipeline.processFrame(bmp, android.os.SystemClock.elapsedRealtime(), true)
            main.post { show(out) }
        } catch (e: Exception) {
            Log.e(TAG, "frame failed", e)
        } finally {
            proxy.close()
        }
    }

    private fun show(o: LanePipeline.Output) {
        if (root == null) return
        imageView.setImageBitmap(o.bitmap)
        statusView.text = o.statusText
        statusView.setBackgroundColor(o.statusColor)
        distanceView.text = o.distanceText + "  [" + pipeline.vehicleDetector.backend + "]"
        if (o.alertText == null) {
            alertView.visibility = View.GONE
        } else {
            alertView.visibility = View.VISIBLE
            alertView.text = o.alertText
            alertView.setBackgroundColor(o.alertColor)
        }
    }

    private fun startGps() {
        if (!has(android.Manifest.permission.ACCESS_FINE_LOCATION) &&
            !has(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        ) return
        gps = GpsSpeed(this) { mps ->
            pipeline.speedMps = mps
            val k = (mps * 3.6).toFloat()
            speedo.setSpeed(k)
            road.setSpeed(k)
        }
        gps?.start()
    }

    override fun onDestroy() {
        main.removeCallbacks(hideRunnable)
        try {
            val dm = getSystemService(DISPLAY_SERVICE) as DisplayManager
            dm.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        gps?.stop()
        cam2?.stop()
        root?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        root = null
        executor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "OverlayService"
        private const val CHANNEL = "lane_overlay"
    }
}
