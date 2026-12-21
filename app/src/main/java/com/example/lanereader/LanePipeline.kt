package com.example.lanereader

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.camera.core.ImageProxy
import org.opencv.android.OpenCVLoader
import org.opencv.core.Mat
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

/** تصویر دوربین رو صاف (چرخیده‌شده) به Bitmap تبدیل می‌کنه. */
fun ImageProxy.toUprightBitmap(): Bitmap {
    var bmp = toBitmap()
    val rot = imageInfo.rotationDegrees
    if (rot != 0) {
        val m = Matrix().apply { postRotate(rot.toFloat()) }
        bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }
    return bmp
}

/** صدای هشدارها. حجم صدا (۰ تا ۱۰۰) قابل تنظیمه؛ ۰ = بی‌صدا. */
class Beeper(initialVolume: Int) {
    @Volatile var volume: Int = initialVolume
        private set
    private var tone: ToneGenerator? = make(initialVolume)
    private var lastLane = 0L
    private var lastCollision = 0L

    private fun make(v: Int): ToneGenerator? {
        if (v <= 0) return null
        return try {
            ToneGenerator(AudioManager.STREAM_ALARM, v.coerceIn(1, 100))
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    fun setVolume(v: Int) {
        volume = v.coerceIn(0, 100)
        try { tone?.release() } catch (_: Exception) {}
        tone = make(volume)
    }

    /** یک بوق کوتاه برای امتحان کردن صدا */
    @Synchronized
    fun test() {
        try {
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 250)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun lane() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLane < 1200) return
        lastLane = now
        try {
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun collision(danger: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val gap = if (danger) 500L else 1500L
        if (now - lastCollision < gap) return
        lastCollision = now
        try {
            tone?.startTone(
                if (danger) ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD
                else ToneGenerator.TONE_PROP_BEEP,
                400
            )
        } catch (_: Exception) {
        }
    }
}

/** سرعت از GPS (متر بر ثانیه). onSpeed روی thread اصلی صدا زده می‌شه. */
class GpsSpeed(private val context: Context, private val onSpeed: (Double) -> Unit) {

    private var lm: LocationManager? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            onSpeed(if (loc.hasSpeed()) loc.speed.toDouble() else 0.0)
        }

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        return try {
            val m = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener)
            lm = m
            true
        } catch (e: Exception) {
            Log.e("GpsSpeed", "start failed", e)
            false
        }
    }

    fun stop() {
        try {
            lm?.removeUpdates(listener)
        } catch (e: Exception) {
            Log.e("GpsSpeed", "stop failed", e)
        }
    }
}

/**
 * پردازش مشترک هر فریم: خط لاین + ماشین جلو + هشدارها.
 * یک نمونه برای کل برنامه (هم صفحه اصلی و هم پنجره شناور).
 */
class LanePipeline private constructor(context: Context) {

    class Output(
        val bitmap: Bitmap,
        val statusText: String,
        val statusColor: Int,
        val distanceText: String,
        val alertText: String?,
        val alertColor: Int
    )

    private val appContext = context.applicationContext

    val opencvReady: Boolean = OpenCVLoader.initLocal()
    val laneDetector = LaneDetector()
    val vehicleDetector = VehicleDetector(appContext)
    val warner = CollisionWarner()
    private val beeper = Beeper(
        appContext.getSharedPreferences("lane", Context.MODE_PRIVATE).getInt("beepVol", 100)
    )

    /** حجم بوق (۰ تا ۱۰۰) */
    val beepVolume: Int get() = beeper.volume

    fun setBeepVolume(v: Int) {
        beeper.setVolume(v)
        appContext.getSharedPreferences("lane", Context.MODE_PRIVATE).edit()
            .putInt("beepVol", beeper.volume).apply()
        beeper.test()
    }

    @Volatile var aiModel: AiLaneModel? = null
    @Volatile var useAi = false
    @Volatile var zeroOffset = 0.0
    @Volatile var lastOffset = Double.NaN
    @Volatile var speedMps = 0.0
    @Volatile var lastVehicle: VehicleDetector.Vehicle? = null
    @Volatile var onAiReady: (() -> Unit)? = null

    // برای دکمه «Wrong»
    @Volatile private var lastRaw: Bitmap? = null
    @Volatile private var lastInfo: String = ""
    private var frameCount = 0

    // فیلتر ماشین جلو: ماندگاری داخل لاین و حذف ماشین روبه‌رو
    private var inLaneFrames = 0
    private var gapFrames = 0
    private var prevDist = Double.NaN
    private var prevDistT = 0L
    private var closingEma = 0.0
    private var oncomingFrames = 0

    private val warnThreshold = 0.25

    init {
        val prefs = appContext.getSharedPreferences("lane", Context.MODE_PRIVATE)
        val saved = prefs.getFloat("focalRatio", 0f)
        if (saved > 0f) vehicleDetector.focalRatio = saved.toDouble()

        // بازیابی یادگیری عرض لاین
        val lw = prefs.getFloat("learnedW", 0f)
        val ln = prefs.getInt("learnedN", 0)
        if (lw > 0f && ln > 0) laneDetector.restoreLearning(lw.toDouble(), ln)

        thread(name = "ai-lane-init") {
            try {
                val m = AiLaneModel(appContext)
                aiModel = m
                if (m.available && m.usingGpu) useAi = true
            } catch (e: Throwable) {
                Log.e(TAG, "ai init failed", e)
            }
            onAiReady?.invoke()
        }
    }

    fun calibrateDistance(meters: Double): Boolean {
        val v = lastVehicle ?: return false
        vehicleDetector.calibrate(v, meters)
        appContext.getSharedPreferences("lane", Context.MODE_PRIVATE).edit()
            .putFloat("focalRatio", vehicleDetector.focalRatio.toFloat()).apply()
        return true
    }

    fun resetTracking() {
        laneDetector.reset()
        warner.reset()
        inLaneFrames = 0
        gapFrames = 0
        prevDist = Double.NaN
        closingEma = 0.0
        oncomingFrames = 0
    }

    // ---------------- یادگیری ----------------

    fun saveLearning() {
        val w = laneDetector.learnedWidthRatio
        val e = appContext.getSharedPreferences("lane", Context.MODE_PRIVATE).edit()
        if (w.isNaN()) {
            e.remove("learnedW").remove("learnedN")
        } else {
            e.putFloat("learnedW", w.toFloat()).putInt("learnedN", laneDetector.learnedSamples)
        }
        e.apply()
    }

    fun resetLearning() {
        laneDetector.restoreLearning(Double.NaN, 0)
        saveLearning()
    }

    private fun writeFile(name: String, mime: String, bytes: ByteArray): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/LaneReader")
                }
                val uri = appContext.contentResolver
                    .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return false
                appContext.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: return false
                true
            } else {
                val dir = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, "feedback")
                dir.mkdirs()
                File(dir, name).writeBytes(bytes)
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "write failed", e)
            false
        }
    }

    /** فریم آخر و اطلاعات تشخیصش رو ذخیره می‌کنه. تعداد کل ذخیره‌شده‌ها، یا null اگه نشد. */
    fun saveFeedback(): Int? {
        val bmp = lastRaw ?: return null
        val stamp = System.currentTimeMillis()
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, bos)
        val okImg = writeFile("frame_$stamp.jpg", "image/jpeg", bos.toByteArray())
        if (!okImg) return null
        writeFile("frame_$stamp.txt", "text/plain", lastInfo.toByteArray(Charsets.UTF_8))
        val prefs = appContext.getSharedPreferences("lane", Context.MODE_PRIVATE)
        val n = prefs.getInt("feedbackCount", 0) + 1
        prefs.edit().putInt("feedbackCount", n).apply()
        return n
    }

    // ---------------- پردازش ----------------

    /**
     * آیا ماشین دقیقاً داخل لاین خودمونه؟ (فقط ۷۶٪ وسط لاین حساب می‌شه)
     * - دو خط پیدا شده: مرز واقعی لاین
     * - یک خط پیدا شده: با عرض یادگرفته‌شده لاین، مرز دیگه تخمین زده می‌شه
     * - هیچ خطی نیست: فقط باریکه وسط تصویر
     */
    private fun inMyLane(
        v: VehicleDetector.Vehicle,
        lane: LaneDetector.Result,
        w: Int,
        h: Int
    ): Boolean {
        val l = lane.leftLine
        val r = lane.rightLine
        val y = v.box.bottom.toDouble()
        val cx = v.box.centerX().toDouble()

        if (l != null && r != null) {
            val xl = (y - l[1]) / l[0]
            val xr = (y - r[1]) / r[0]
            val lw = xr - xl
            if (lw > 0) return cx > xl + lw * 0.12 && cx < xr - lw * 0.12
        }

        // عرض لاین در ارتفاع y (تقریبی): در پایین تصویر بزرگ‌تر، دورتر کوچک‌تر
        val ratio = laneDetector.learnedWidthRatio
        val learned = laneDetector.learnedSamples >= 30 && !ratio.isNaN()
        val scale = ((y - h * 0.45) / (h * 0.95 - h * 0.45)).coerceIn(0.15, 1.3)
        val lwAt = if (learned) ratio * w * scale else w * 0.35 * scale

        if (l != null) {
            val xl = (y - l[1]) / l[0]
            return cx > xl + lwAt * 0.12 && cx < xl + lwAt * 0.88
        }
        if (r != null) {
            val xr = (y - r[1]) / r[0]
            return cx < xr - lwAt * 0.12 && cx > xr - lwAt * 0.88
        }
        return cx > w * 0.40 && cx < w * 0.60
    }

    /**
     * کاپوت یا شیشه خود ماشین ما گاهی به‌عنوان «ماشین» تشخیص داده می‌شه.
     * هر جعبه‌ای که بالاش توی ناحیه کاپوت (زیر خط پایین ROI) باشه، نادیده گرفته می‌شه.
     */
    private fun isOwnHood(v: VehicleDetector.Vehicle, h: Int, hoodY: Double): Boolean {
        val top = v.box.top.toDouble()
        val bottom = v.box.bottom.toDouble()
        if (top >= hoodY - h * 0.03) return true
        if (bottom >= h * 0.98 && top >= hoodY - h * 0.12) return true
        return false
    }

    fun processFrame(src: Bitmap, timeMs: Long, useGpsSpeed: Boolean): Output {
        val maxW = 640
        val bmp = if (src.width > maxW) {
            Bitmap.createScaledBitmap(src, maxW, src.height * maxW / src.width, true)
        } else src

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

        val vehicleAll: List<VehicleDetector.Vehicle> = try {
            vehicleDetector.detectAll(bmp)
        } catch (e: Exception) {
            Log.e(TAG, "vehicle detect failed", e)
            emptyList()
        }

        // ۱) فقط وقتی خط خوان حداقل یک خط پیدا کرده؛ کاپوت خودمون حساب نمی‌شه؛
        //    فقط ماشین‌های داخل لاین خودمون، نزدیک‌ترین‌شون
        val hoodY = laneDetector.roiBottomRatio * bmp.height
        val candidate = if (!lane.hasAny) null else vehicleAll
            .filter { !isOwnHood(it, bmp.height, hoodY) }
            .filter { inMyLane(it, lane, bmp.width, bmp.height) }
            .maxByOrNull { it.box.bottom }

        // ۲) باید چند فریم پشت‌سرهم داخل لاین باشه (ماشینی که فقط از کنار رد می‌شه حساب نمی‌شه)
        if (candidate != null) {
            inLaneFrames++
            gapFrames = 0
        } else {
            gapFrames++
            if (gapFrames > 2) inLaneFrames = 0
        }
        var vehicle: VehicleDetector.Vehicle? = null
        if (candidate != null && inLaneFrames >= MIN_LANE_FRAMES) vehicle = candidate

        // ۳) ماشین روبه‌رو: سرعت نزدیک شدنش از سرعت خودمون (GPS) بیشتره
        val own = if (useGpsSpeed) speedMps else 0.0
        if (vehicle != null) {
            val d = vehicle.distanceM
            val dt = (timeMs - prevDistT) / 1000.0
            if (!prevDist.isNaN() && dt > 0.01 && dt < 1.5) {
                val raw = (prevDist - d) / dt
                closingEma = closingEma * 0.7 + raw * 0.3
            } else {
                closingEma = 0.0
            }
            prevDist = d
            prevDistT = timeMs
            if (own >= ONCOMING_MIN_OWN_MPS && closingEma > own * 1.35 + 2.0) {
                oncomingFrames++
            } else {
                oncomingFrames = max(0, oncomingFrames - 1)
            }
            if (oncomingFrames >= 3) vehicle = null
        } else {
            prevDist = Double.NaN
            closingEma = 0.0
            oncomingFrames = 0
        }

        lastVehicle = vehicle
        val state = warner.update(vehicle?.distanceM, timeMs, own)

        drawVehicle(lane.bitmap, vehicle, state)

        // برای دکمه «Wrong»
        lastRaw = bmp
        lastInfo = "left=${lane.hasLeft} right=${lane.hasRight} offset=${lane.offset} " +
            "estimated=${lane.estimated} ai=$aiUsed speedMps=$speedMps " +
            "leftLine=${lane.leftLine?.toList()} rightLine=${lane.rightLine?.toList()} " +
            "learnedWidthRatio=${laneDetector.learnedWidthRatio} " +
            "learnedSamples=${laneDetector.learnedSamples} zeroOffset=$zeroOffset " +
            "vehicleDistance=${vehicle?.distanceM} vehiclesSeen=${vehicleAll.size} " +
            "inLaneFrames=$inLaneFrames closing=$closingEma oncoming=$oncomingFrames"

        frameCount++
        if (frameCount % 100 == 0) saveLearning()

        // ---- وضعیت لاین ----
        lastOffset = lane.offset
        val tag = (if (aiUsed) " · AI" else "") + (if (lane.estimated) " (estimated)" else "")
        val statusText: String
        val statusColor: Int
        when {
            !lane.hasAny -> {
                statusText = "No lines found$tag"
                statusColor = 0xCC000000.toInt()
            }
            lane.offset.isNaN() -> {
                statusText = "Only one line found$tag"
                statusColor = 0xCC000000.toInt()
            }
            else -> {
                val o = lane.offset - zeroOffset
                if (abs(o) > warnThreshold) {
                    statusText = "⚠ Leaving lane to the " + (if (o > 0) "RIGHT" else "LEFT") + tag
                    statusColor = 0xCCCC0000.toInt()
                    beeper.lane()
                } else {
                    statusText = "✓ In lane$tag"
                    statusColor = 0xCC006600.toInt()
                }
            }
        }

        // ---- ماشین جلو و هشدار برخورد (فقط وقتی حداقل یک خط پیدا شده) ----
        var distanceText = "Car ahead: —"
        var alertText: String? = null
        var alertColor = 0xEECC0000.toInt()
        if (!vehicleDetector.available) {
            distanceText = "Car detection unavailable (model not loaded)"
        } else if (!lane.hasAny) {
            distanceText = "Car ahead: — (waiting for a lane line)"
        } else {
            val d = state.distanceM
            if (d != null) {
                val ttc = state.ttcS
                val ttcText = if (ttc != null) {
                    " | collision in " + String.format(Locale.US, "%.1f", ttc) + " s"
                } else ""
                distanceText = "Car ahead: " + String.format(Locale.US, "%.0f", d) + " m" + ttcText
                when (state.level) {
                    CollisionWarner.Level.DANGER -> {
                        alertText = "⚠ COLLISION RISK! BRAKE"
                        alertColor = 0xEECC0000.toInt()
                        // بوق فقط وقتی فاصله داره کم می‌شه (ttc فقط وقتی هست که نزدیک می‌شیم)
                        if (ttc != null) beeper.collision(true)
                    }
                    CollisionWarner.Level.CAUTION -> {
                        alertText = "⚠ Too close"
                        alertColor = 0xEEE08A00.toInt()
                        if (ttc != null) beeper.collision(false)
                    }
                    CollisionWarner.Level.NONE -> {}
                }
            }
        }

        return Output(lane.bitmap, statusText, statusColor, distanceText, alertText, alertColor)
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

    companion object {
        private const val TAG = "LanePipeline"

        // چند فریم پشت‌سرهم داخل لاین بودن تا ماشین جلو حساب بشه
        private const val MIN_LANE_FRAMES = 3
        // حداقل سرعت خودمون (m/s، حدود ۱۴ km/h) برای تشخیص ماشین روبه‌رو
        private const val ONCOMING_MIN_OWN_MPS = 4.0

        @Volatile
        private var instance: LanePipeline? = null

        fun get(context: Context): LanePipeline =
            instance ?: synchronized(this) {
                instance ?: LanePipeline(context).also { instance = it }
            }
    }
}
