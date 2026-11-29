package com.example.lanereader

import android.annotation.SuppressLint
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
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import org.opencv.android.OpenCVLoader
import org.opencv.core.Mat
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs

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

/** صدای هشدارها. */
class Beeper {
    private val tone: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_ALARM, 100)
    } catch (e: Exception) {
        null
    }
    private var lastLane = 0L
    private var lastCollision = 0L

    fun lane() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLane < 1200) return
        lastLane = now
        try {
            tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
        } catch (_: Exception) {
        }
    }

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
    private val beeper = Beeper()

    @Volatile var aiModel: AiLaneModel? = null
    @Volatile var useAi = false
    @Volatile var zeroOffset = 0.0
    @Volatile var lastOffset = Double.NaN
    @Volatile var speedMps = 0.0
    @Volatile var lastVehicle: VehicleDetector.Vehicle? = null
    @Volatile var onAiReady: (() -> Unit)? = null

    private val warnThreshold = 0.25

    init {
        val saved = appContext.getSharedPreferences("lane", Context.MODE_PRIVATE)
            .getFloat("focalRatio", 0f)
        if (saved > 0f) vehicleDetector.focalRatio = saved.toDouble()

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
    }

    /** آیا ماشین داخل لاین خودمونه؟ اگه لاین پیدا نشده، همه ماشین‌ها قبول می‌شن. */
    private fun inMyLane(v: VehicleDetector.Vehicle, lane: LaneDetector.Result): Boolean {
        val l = lane.leftLine
        val r = lane.rightLine
        if (l == null || r == null) return true
        val y = v.box.bottom.toDouble()
        val xl = (y - l[1]) / l[0]
        val xr = (y - r[1]) / r[0]
        val w = xr - xl
        if (w <= 0) return true
        val cx = v.box.centerX()
        return cx > xl - w * 0.1 && cx < xr + w * 0.1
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

        val vehicleAll = try {
            vehicleDetector.detect(bmp)
        } catch (e: Exception) {
            Log.e(TAG, "vehicle detect failed", e)
            null
        }
        val vehicle = vehicleAll?.takeIf { inMyLane(it, lane) }
        lastVehicle = vehicle

        val own = if (useGpsSpeed) speedMps else 0.0
        val state = warner.update(vehicle?.distanceM, timeMs, own)

        drawVehicle(lane.bitmap, vehicle, state)

        // ---- وضعیت لاین ----
        lastOffset = lane.offset
        val tag = if (aiUsed) " · AI" else ""
        val statusText: String
        val statusColor: Int
        when {
            !lane.hasAny -> {
                statusText = "خطی پیدا نشد$tag"
                statusColor = 0xCC000000.toInt()
            }
            lane.offset.isNaN() -> {
                statusText = "فقط یک خط پیدا شد$tag"
                statusColor = 0xCC000000.toInt()
            }
            else -> {
                val o = lane.offset - zeroOffset
                if (abs(o) > warnThreshold) {
                    statusText = "⚠ خروج از لاین به " + (if (o > 0) "راست" else "چپ") + tag
                    statusColor = 0xCCCC0000.toInt()
                    beeper.lane()
                } else {
                    statusText = "✓ داخل لاین$tag"
                    statusColor = 0xCC006600.toInt()
                }
            }
        }

        // ---- ماشین جلو و هشدار برخورد ----
        var distanceText = "ماشین جلو: —"
        var alertText: String? = null
        var alertColor = 0xEECC0000.toInt()
        if (!vehicleDetector.available) {
            distanceText = "تشخیص ماشین فعال نشد (مدل بارگذاری نشد)"
        } else {
            val d = state.distanceM
            if (d != null) {
                val ttc = state.ttcS
                val ttcText = if (ttc != null) {
                    " | برخورد تا " + String.format(Locale.US, "%.1f", ttc) + " ثانیه"
                } else ""
                distanceText = "ماشین جلو: " + String.format(Locale.US, "%.0f", d) + " متر" + ttcText
                when (state.level) {
                    CollisionWarner.Level.DANGER -> {
                        alertText = "⚠ خطر برخورد! ترمز کنید"
                        alertColor = 0xEECC0000.toInt()
                        beeper.collision(true)
                    }
                    CollisionWarner.Level.CAUTION -> {
                        alertText = "⚠ فاصله کم"
                        alertColor = 0xEEE08A00.toInt()
                        beeper.collision(false)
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

        @Volatile
        private var instance: LanePipeline? = null

        fun get(context: Context): LanePipeline =
            instance ?: synchronized(this) {
                instance ?: LanePipeline(context).also { instance = it }
            }
    }
}
