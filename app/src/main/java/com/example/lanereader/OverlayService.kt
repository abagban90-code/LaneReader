package com.example.lanereader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import java.util.concurrent.Executors

/**
 * پنجره شناور خط‌خوان روی بقیه برنامه‌ها.
 * جابه‌جایی: کشیدن روی تصویر. تغییر اندازه: گوشه پایین‌راست. شفافیت: نوار پایین.
 */
class OverlayService : LifecycleService() {

    private lateinit var wm: WindowManager
    private lateinit var pipeline: LanePipeline
    private lateinit var params: WindowManager.LayoutParams
    private var root: FrameLayout? = null
    private lateinit var imageView: ImageView
    private lateinit var statusView: TextView
    private lateinit var distanceView: TextView
    private lateinit var alertView: TextView
    private lateinit var speedo: SpeedometerView

    private var gps: GpsSpeed? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("overlay", MODE_PRIVATE) }
    private var opacity = 0.6f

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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY
    }

    private fun startAsForeground(): Boolean {
        return try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "خط‌خوان", NotificationManager.IMPORTANCE_LOW)
            )
            val n = Notification.Builder(this, CHANNEL)
                .setContentTitle("خط‌خوان در حال اجراست")
                .setContentText("برای برگشت، برنامه را باز کنید")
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

    // ---------------- پنجره ----------------

    private fun buildWindow() {
        val dm = resources.displayMetrics
        val w = prefs.getInt("w", maxOf(dp(260), (dm.widthPixels * 0.5).toInt()))
        val h = prefs.getInt("h", (w * 0.62).toInt())
        opacity = prefs.getFloat("opacity", 0.6f)

        params = WindowManager.LayoutParams(
            w, h,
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
            alpha = opacity
        }
        r.addView(imageView, FrameLayout.LayoutParams(match, match))

        statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(8), dp(4), dp(8), dp(4))
            text = "در حال شروع..."
        }
        distanceView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(dp(8), dp(3), dp(8), dp(3))
            text = "ماشین جلو: —"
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
                setMargins(dp(4), 0, 0, dp(40))
            }
        )

        // نوار پایین: شفافیت + برگشت + بستن
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(6), 0, dp(6), 0)
        }
        bar.addView(TextView(this).apply {
            text = "شفافیت"
            textSize = 11f
            setTextColor(Color.WHITE)
        })
        val seek = SeekBar(this).apply {
            max = 85
            progress = (opacity * 100).toInt() - 15
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    opacity = (p + 15) / 100f
                    imageView.alpha = opacity
                }

                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {
                    prefs.edit().putFloat("opacity", opacity).apply()
                }
            })
        }
        bar.addView(seek, LinearLayout.LayoutParams(0, wrap, 1f))
        bar.addView(smallButton("↩") {
            val i = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            startActivity(i)
        })
        bar.addView(smallButton("✕") { stopSelf() })
        r.addView(
            bar,
            FrameLayout.LayoutParams(match, dp(36), Gravity.BOTTOM).apply {
                marginEnd = dp(40)
            }
        )

        // دستگیره تغییر اندازه (پایین راست)
        val handle = TextView(this).apply {
            text = "⤡"
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(0xBB000000.toInt())
        }
        r.addView(handle, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.BOTTOM or Gravity.END))

        // کشیدن پنجره
        var startRawX = 0f
        var startRawY = 0f
        var startX = 0
        var startY = 0
        imageView.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = e.rawX; startRawY = e.rawY
                    startX = params.x; startY = params.y
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (e.rawX - startRawX).toInt()
                    params.y = startY + (e.rawY - startRawY).toInt()
                    updateWindow()
                }
                MotionEvent.ACTION_UP -> saveGeometry()
            }
            true
        }

        // تغییر اندازه
        var startW = 0
        var startH = 0
        var hx = 0f
        var hy = 0f
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    hx = e.rawX; hy = e.rawY
                    startW = params.width; startH = params.height
                }
                MotionEvent.ACTION_MOVE -> {
                    params.width = (startW + (e.rawX - hx)).toInt()
                        .coerceIn(dp(200), dm.widthPixels)
                    params.height = (startH + (e.rawY - hy)).toInt()
                        .coerceIn(dp(140), dm.heightPixels)
                    updateWindow()
                }
                MotionEvent.ACTION_UP -> saveGeometry()
            }
            true
        }

        root = r
        wm.addView(r, params)
        updateWindow()
    }

    private fun smallButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 14f
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = dp(44)
            setOnClickListener { onClick() }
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
        prefs.edit()
            .putInt("x", params.x).putInt("y", params.y)
            .putInt("w", params.width).putInt("h", params.height)
            .apply()
    }

    // ---------------- دوربین و سرعت ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(executor) { proxy -> handleFrame(proxy) }
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                statusView.text = "دوربین روشن شد"
            } catch (e: Exception) {
                Log.e(TAG, "camera start failed", e)
                statusView.text = "خطا در دوربین: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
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
        distanceView.text = o.distanceText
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
            speedo.setSpeed((mps * 3.6).toFloat())
        }
        gps?.start()
    }

    override fun onDestroy() {
        try {
            prefs.edit().putFloat("opacity", opacity).apply()
        } catch (_: Exception) {
        }
        gps?.stop()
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
