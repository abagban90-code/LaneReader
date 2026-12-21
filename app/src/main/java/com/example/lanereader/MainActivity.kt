package com.example.lanereader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.media.MediaMetadataRetriever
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
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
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
    private lateinit var road: RoadView
    private lateinit var aiButton: Button
    private lateinit var camButton: Button
    private lateinit var volButton: Button
    private lateinit var nav: NavBanner
    private lateinit var bar: LinearLayout
    private lateinit var roiPanel: LinearLayout
    private lateinit var roiTopLabel: TextView
    private lateinit var roiBottomLabel: TextView
    private lateinit var roiTopSeek: SeekBar
    private lateinit var roiBottomSeek: SeekBar
    private var roadMode = false
    private var roiChanged = false

    /** null = automatic. Otherwise a camera id such as "0", "1", "2" */
    private var camChoice: String? = null
    private var cameraProvider: ProcessCameraProvider? = null

    /** true when CameraX can not use this device's cameras: we open them directly with Camera2 */
    private var useCam2 = false
    private var cam2: Cam2Source? = null

    private var gps: GpsSpeed? = null
    private var speedEnabled = false
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var videoRunning = false

    // button bar: appears on touch, fades after 3 seconds
    private val uiHandler = Handler(Looper.getMainLooper())
    private var swallowTouch = false
    private val hideBarRunnable = Runnable {
        if (roiPanel.visibility != View.VISIBLE) {
            bar.animate().alpha(0f).setDuration(400).withEndAction {
                if (bar.alpha == 0f) bar.visibility = View.INVISIBLE
            }.start()
        }
    }

    // turn-by-turn info from the map app, refreshed every second
    private val navTick = object : Runnable {
        override fun run() {
            nav.refresh()
            uiHandler.postDelayed(this, 1000)
        }
    }

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.CAMERA] == true) {
                if (pipeline.opencvReady) startCamera()
            } else if (res.containsKey(Manifest.permission.CAMERA)) {
                statusView.text = "Camera permission denied. Try the Video button."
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
        showBar()
        uiHandler.post(navTick)

        pipeline = LanePipeline.get(this)
        pipeline.onAiReady = { runOnUiThread { updateAiButton() } }
        updateAiButton()
        updateVolButton()

        // restore the saved detection area (ROI) and camera choice
        val lp = getSharedPreferences("lane", MODE_PRIVATE)
        pipeline.laneDetector.setRoi(
            lp.getFloat("roiTop", 0.67f).toDouble(),
            lp.getFloat("roiBottom", 0.95f).toDouble()
        )
        syncRoiUi()
        camChoice = lp.getString("camId", null)
        updateCamButton()

        // saved view (lane or road)
        setRoadMode(lp.getBoolean("roadMode", false))

        if (!pipeline.vehicleDetector.available) {
            distanceView.text = "Car detection unavailable (model not loaded)"
        } else {
            distanceView.text = "Car ahead: —  [" + pipeline.vehicleDetector.backend + "]"
        }
        if (!pipeline.opencvReady) {
            statusView.text = "Error: OpenCV failed to load"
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

    // ---------------- UI ----------------

    private fun buildUi() {
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val density = resources.displayMetrics.density

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        imageView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(imageView, FrameLayout.LayoutParams(match, match))

        // road view (square, centered, above the button bar)
        road = RoadView(this)
        val dm = resources.displayMetrics
        val roadSize = minOf(dm.widthPixels, dm.heightPixels) - (64 * density).toInt()
        root.addView(
            road,
            FrameLayout.LayoutParams(roadSize, roadSize, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        )

        statusView = TextView(this).apply {
            textSize = 22f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(32, 16, 32, 16)
            text = "Starting..."
        }
        distanceView = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC000000.toInt())
            setPadding(32, 10, 32, 10)
            text = "Car ahead: —"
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

        // turn-by-turn banner (from the map app notification), top right
        nav = NavBanner(this)
        root.addView(
            nav,
            FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.END).apply {
                setMargins(0, (8 * density).toInt(), (8 * density).toInt(), 0)
            }
        )

        speedo = SpeedometerView(this)
        val size = (190 * density).toInt()
        root.addView(
            speedo,
            FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.START).apply {
                setMargins((8 * density).toInt(), 0, 0, (64 * density).toInt())
            }
        )

        // ---- ROI panel: adjust where lanes are searched (horizon and hood) ----
        roiPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xDD000000.toInt())
            setPadding((12 * density).toInt(), (8 * density).toInt(), (12 * density).toInt(), (8 * density).toInt())
            visibility = View.GONE
        }
        roiTopLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f }
        roiTopSeek = SeekBar(this).apply { max = 70 }      // 15% .. 85%
        roiBottomLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 14f }
        roiBottomSeek = SeekBar(this).apply { max = 45 }   // 55% .. 100%
        roiPanel.addView(roiTopLabel)
        roiPanel.addView(roiTopSeek)
        roiPanel.addView(roiBottomLabel)
        roiPanel.addView(roiBottomSeek)

        val roiButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        roiButtons.addView(makeButton("Reset") {
            pipeline.laneDetector.setRoi(0.67, 0.95)
            roiChanged = true
            syncRoiUi()
        })
        roiButtons.addView(makeButton("Done") {
            finishRoi()
        })
        roiPanel.addView(roiButtons)

        roiTopSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val d = pipeline.laneDetector
                d.setRoi((p + 15) / 100.0, d.roiBottomRatio)
                roiChanged = true
                syncRoiUi()
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        roiBottomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val d = pipeline.laneDetector
                d.setRoi(d.roiTopRatio, (p + 55) / 100.0)
                roiChanged = true
                syncRoiUi()
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(
            roiPanel,
            FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM).apply {
                bottomMargin = (70 * density).toInt()
            }
        )

        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((4 * density).toInt(), (6 * density).toInt(), (4 * density).toInt(), (6 * density).toInt())
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xCC2A2F3A.toInt(), 0xEE0B0D12.toInt())
            )
            elevation = 10 * density
        }
        bar.addView(makeButton("Camera") {
            videoRunning = false
            pipeline.resetTracking()
        })
        // Cam: tap = next camera. Long press = rotate the picture 90 degrees (Camera2 mode)
        camButton = makeButton("Cam: Auto") { cycleCamera() }
        camButton.setOnLongClickListener {
            rotateCamera()
            true
        }
        bar.addView(camButton)
        bar.addView(makeButton("Video") {
            pickVideo.launch("video/*")
        })
        bar.addView(makeButton("Calib Lane") {
            val o = pipeline.lastOffset
            if (o.isNaN()) {
                Toast.makeText(this, "Both lines not found yet", Toast.LENGTH_SHORT).show()
            } else {
                pipeline.zeroOffset = o
                Toast.makeText(this, "Lane center set", Toast.LENGTH_SHORT).show()
            }
        })
        bar.addView(makeButton("Calib Dist") {
            calibrateDistance()
        })
        bar.addView(makeButton("ROI") {
            toggleRoiPanel()
        })
        aiButton = makeButton("Lane: loading AI…") { toggleAi() }
        bar.addView(aiButton)

        // "Wrong": save the frame for learning. Long press: reset lane-width learning
        val wrongButton = makeButton("Wrong") { saveWrongFrame() }
        wrongButton.setOnLongClickListener {
            pipeline.resetLearning()
            Toast.makeText(this, "Lane learning reset", Toast.LENGTH_SHORT).show()
            true
        }
        bar.addView(wrongButton)

        volButton = makeButton("Vol") { cycleVolume() }
        bar.addView(volButton)

        bar.addView(makeButton("Nav") { navSetup() })

        bar.addView(makeButton("View") {
            setRoadMode(!roadMode)
        })
        bar.addView(makeButton("Float") { startOverlay() })

        root.addView(bar, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM))
        setContentView(root)
    }

    /** Industrial steel button: one color, turns amber while pressed. */
    private fun makeButton(label: String, onClick: () -> Unit): Button {
        val d = resources.displayMetrics.density
        fun layer(t: Int, b: Int) = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(t, b)
        ).apply {
            cornerRadius = 10 * d
            setStroke(maxOf(1, d.toInt()), 0x55FFFFFF)
        }
        val normal = layer(0xFF5A6572.toInt(), 0xFF2A3139.toInt())
        val pressed = layer(0xFFF4B042.toInt(), 0xFFB8700F.toInt())
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
        return Button(this).apply {
            text = label
            background = states
            stateListAnimator = null
            elevation = 6 * d
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.WHITE)
            setShadowLayer(2f, 0f, 2f, 0xFF000000.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply {
                setMargins((2 * d).toInt(), 0, (2 * d).toInt(), 0)
            }
        }
    }

    // ---------------- show / hide the button bar ----------------

    private fun showBar() {
        bar.animate().cancel()
        bar.visibility = View.VISIBLE
        bar.alpha = 1f
        uiHandler.removeCallbacks(hideBarRunnable)
        uiHandler.postDelayed(hideBarRunnable, 3000)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            // a touch that only wakes the bar must not press a button under the finger
            swallowTouch = bar.visibility != View.VISIBLE || bar.alpha < 0.5f
            showBar()
        } else if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
            uiHandler.removeCallbacks(hideBarRunnable)
            uiHandler.postDelayed(hideBarRunnable, 3000)
        }
        if (swallowTouch) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                swallowTouch = false
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    // ---------------- navigation info ----------------

    private fun navAccessGranted(): Boolean {
        val s = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        return s != null && s.contains(packageName)
    }

    private fun navSetup() {
        if (!navAccessGranted()) {
            Toast.makeText(
                this,
                "Allow \"Lane Reader\" in Notification access, then come back",
                Toast.LENGTH_LONG
            ).show()
            try {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, "Could not open the settings screen", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(
                this,
                "Navigation info is ON. Start a route in your map app; the next turn shows at the top right.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // ---------------- beep volume ----------------

    private fun updateVolButton() {
        val v = pipeline.beepVolume
        volButton.text = if (v <= 0) "Beep: Off" else "Beep: $v%"
    }

    /** Tap: 100 -> 75 -> 50 -> 25 -> Off -> 100 ... (plays a test beep) */
    private fun cycleVolume() {
        val levels = intArrayOf(100, 75, 50, 25, 0)
        val cur = pipeline.beepVolume
        val next = levels.firstOrNull { it < cur } ?: 100
        pipeline.setBeepVolume(next)
        updateVolButton()
    }

    // ---------------- camera choice ----------------

    private fun updateCamButton() {
        camButton.text = "Cam: " + (camChoice ?: "Auto")
    }

    private fun saveCamChoice() {
        getSharedPreferences("lane", MODE_PRIVATE).edit()
            .apply { if (camChoice == null) remove("camId") else putString("camId", camChoice) }
            .apply()
        updateCamButton()
    }

    /** Cycle: Auto -> each camera id -> Auto ... */
    private fun cycleCamera() {
        if (useCam2 || cameraProvider == null) {
            cycleCam2()
            return
        }
        val provider = cameraProvider ?: return
        val ids = ArrayList<String>()
        for (info in provider.availableCameraInfos) {
            try {
                ids.add(Camera2CameraInfo.from(info).cameraId)
            } catch (e: Exception) {
                Log.w(TAG, "camera id unreadable", e)
            }
        }
        val options = ArrayList<String?>()
        options.add(null)
        options.addAll(ids.sorted())
        val idx = options.indexOf(camChoice)
        camChoice = options[(idx + 1) % options.size]
        saveCamChoice()
        videoRunning = false
        pipeline.resetTracking()
        startCamera()
    }

    private fun cycleCam2() {
        val c = cam2 ?: Cam2Source(this).also { cam2 = it }
        val ids = c.ids()
        if (ids.isEmpty()) {
            Toast.makeText(this, "Android reports no cameras", Toast.LENGTH_LONG).show()
            return
        }
        val options = ArrayList<String?>()
        options.add(null)
        options.addAll(ids.sorted())
        val idx = options.indexOf(camChoice)
        camChoice = options[(idx + 1) % options.size]
        saveCamChoice()
        Toast.makeText(
            this,
            "Cameras: " + ids.sorted().joinToString("  ") { c.describe(it) },
            Toast.LENGTH_LONG
        ).show()
        useCam2 = true
        videoRunning = false
        pipeline.resetTracking()
        startCamera2()
    }

    /** Long press on Cam: rotate the picture by 90 degrees (Camera2 mode only) */
    private fun rotateCamera() {
        if (!useCam2) {
            Toast.makeText(this, "Rotation works in Camera2 mode only", Toast.LENGTH_SHORT).show()
            return
        }
        val prefs = getSharedPreferences("lane", MODE_PRIVATE)
        val r = (prefs.getInt("camRot", 0) + 90) % 360
        prefs.edit().putInt("camRot", r).apply()
        cam2?.extraRotation = r
        Toast.makeText(this, "Picture rotation: $r°", Toast.LENGTH_SHORT).show()
    }

    private fun buildSelector(): CameraSelector {
        val id = camChoice ?: return CameraSelector.DEFAULT_BACK_CAMERA
        return CameraSelector.Builder()
            .addCameraFilter { infos ->
                infos.filter { info ->
                    try {
                        Camera2CameraInfo.from(info).cameraId == id
                    } catch (e: Exception) {
                        false
                    }
                }
            }
            .build()
    }

    // ---------------- ROI (detection area) ----------------

    private fun syncRoiUi() {
        val d = pipeline.laneDetector
        val t = (d.roiTopRatio * 100).toInt()
        val b = (d.roiBottomRatio * 100).toInt()
        roiTopLabel.text = "Top / horizon: $t%   (drag down to search less far)"
        roiBottomLabel.text = "Bottom / hood: $b%   (drag up to hide the hood)"
        roiTopSeek.progress = (t - 15).coerceIn(0, 70)
        roiBottomSeek.progress = (b - 55).coerceIn(0, 45)
    }

    private fun toggleRoiPanel() {
        if (roiPanel.visibility == View.VISIBLE) {
            finishRoi()
        } else {
            if (roadMode) setRoadMode(false)
            syncRoiUi()
            roiPanel.visibility = View.VISIBLE
            Toast.makeText(
                this,
                "The yellow outline is the search area. Fit it between the horizon and the hood.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun finishRoi() {
        roiPanel.visibility = View.GONE
        showBar()
        val d = pipeline.laneDetector
        getSharedPreferences("lane", MODE_PRIVATE).edit()
            .putFloat("roiTop", d.roiTopRatio.toFloat())
            .putFloat("roiBottom", d.roiBottomRatio.toFloat())
            .apply()
        if (roiChanged) {
            // lane width is measured at the bottom of the area, so learn it again
            pipeline.resetLearning()
            pipeline.laneDetector.reset()
            roiChanged = false
            Toast.makeText(this, "Saved. Lane width will be learned again.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setRoadMode(on: Boolean) {
        roadMode = on
        getSharedPreferences("lane", MODE_PRIVATE).edit().putBoolean("roadMode", on).apply()
        road.visibility = if (on) View.VISIBLE else View.GONE
        imageView.visibility = if (on) View.GONE else View.VISIBLE
        statusView.visibility = if (on) View.GONE else View.VISIBLE
        speedo.visibility = if (on) View.GONE else View.VISIBLE
        if (on) roiPanel.visibility = View.GONE
    }

    private fun saveWrongFrame() {
        thread(name = "save-feedback") {
            val n = pipeline.saveFeedback()
            runOnUiThread {
                if (n == null) {
                    Toast.makeText(this, "Not saved (no frame yet or storage unavailable)", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(
                        this,
                        "Saved ($n) in Download/LaneReader",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun updateAiButton() {
        val m = pipeline.aiModel
        aiButton.text = when {
            m == null -> "Lane: loading AI…"
            !m.available -> "Lane: Classic"
            pipeline.useAi -> "Lane: AI " + (if (m.usingGpu) "(GPU)" else "(CPU)")
            else -> "Lane: Classic"
        }
    }

    private fun toggleAi() {
        val m = pipeline.aiModel
        if (m == null) {
            Toast.makeText(this, "Model not loaded yet", Toast.LENGTH_SHORT).show()
            return
        }
        if (!m.available) {
            Toast.makeText(this, "AI lane model not found or failed to load", Toast.LENGTH_LONG).show()
            return
        }
        pipeline.useAi = !pipeline.useAi
        pipeline.laneDetector.reset()
        updateAiButton()
        if (pipeline.useAi && !m.usingGpu) {
            Toast.makeText(this, "GPU not active; may be slow on CPU", Toast.LENGTH_LONG).show()
        }
    }

    private fun calibrateDistance() {
        if (pipeline.lastVehicle == null) {
            Toast.makeText(this, "No car detected ahead", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = arrayOf("5 m", "10 m", "15 m", "20 m")
        val meters = doubleArrayOf(5.0, 10.0, 15.0, 20.0)
        android.app.AlertDialog.Builder(this)
            .setTitle("Real distance to the car ahead?")
            .setItems(labels) { _, which ->
                if (pipeline.calibrateDistance(meters[which])) {
                    Toast.makeText(this, "Distance calibrated", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    // ---------------- floating window ----------------

    private fun startOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Enable \"Display over other apps\" for Lane Reader, then come back",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        if (!granted(Manifest.permission.CAMERA)) {
            Toast.makeText(this, "Camera permission required", Toast.LENGTH_SHORT).show()
            return
        }
        videoRunning = false
        ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
        moveTaskToBack(true)
    }

    // ---------------- speed ----------------

    private fun startSpeed() {
        gps?.stop()
        gps = GpsSpeed(this) { mps ->
            pipeline.speedMps = mps
            val k = (mps * 3.6).toFloat()
            speedo.setSpeed(k)
            road.setSpeed(k)
        }
        speedEnabled = gps?.start() == true
    }

    // ---------------- camera ----------------

    private fun startCamera() {
        if (useCam2) {
            startCamera2()
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { proxy -> handleCameraFrame(proxy) }
                provider.unbindAll()
                try {
                    provider.bindToLifecycle(this, buildSelector(), analysis)
                    statusView.text = "Camera started (" + (camChoice ?: "auto") + ")"
                } catch (e: Exception) {
                    Log.e(TAG, "selected camera failed: $camChoice", e)
                    val failed = camChoice
                    camChoice = null
                    saveCamChoice()
                    provider.unbindAll()
                    provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                    statusView.text = "Camera $failed failed, back to auto"
                }
            } catch (e: Exception) {
                // CameraX can not use this device (common on car head units): open with Camera2
                Log.e(TAG, "CameraX failed, switching to Camera2", e)
                useCam2 = true
                startCamera2()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun startCamera2() {
        if (!granted(Manifest.permission.CAMERA) || !pipeline.opencvReady) return
        val c = cam2 ?: Cam2Source(this).also { cam2 = it }
        c.extraRotation = getSharedPreferences("lane", MODE_PRIVATE).getInt("camRot", 0)
        c.start(
            camChoice,
            { bmp ->
                if (!videoRunning) {
                    show(pipeline.processFrame(bmp, SystemClock.elapsedRealtime(), true))
                }
            },
            { msg -> runOnUiThread { statusView.text = msg } }
        )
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

    // ---------------- recorded video ----------------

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
                runOnUiThread { statusView.text = "Video read error: ${e.message}" }
            } finally {
                retriever.release()
            }
        }
    }

    // ---------------- display ----------------

    private fun show(o: LanePipeline.Output) {
        runOnUiThread {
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
    }

    // ---------------- lifecycle ----------------

    override fun onResume() {
        super.onResume()
        // back in the main screen: close the floating window
        stopService(Intent(this, OverlayService::class.java))
        if (speedEnabled && pipeline.opencvReady) startSpeed()
        if (useCam2) startCamera2()
    }

    override fun onPause() {
        gps?.stop()
        cam2?.stop()
        pipeline.saveLearning()
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        videoRunning = false
        cam2?.stop()
        pipeline.onAiReady = null
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LaneReader"
    }
}
