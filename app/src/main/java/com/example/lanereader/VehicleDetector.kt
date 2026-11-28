package com.example.lanereader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import kotlin.math.abs
import kotlin.math.tan

/**
 * تشخیص ماشین جلویی با مدل EfficientDet-Lite0 (MediaPipe) و تخمین فاصله با عرض واقعی خودرو.
 * فاصله = عرض واقعی × فاصله کانونی / عرض کادر در تصویر
 */
class VehicleDetector(context: Context) {

    data class Vehicle(
        val box: RectF,
        val label: String,
        val score: Float,
        val realWidthM: Double,
        val frameW: Int,
        val distanceM: Double
    )

    private val detector: ObjectDetector? = try {
        val base = BaseOptions.builder().setModelAssetPath(MODEL_FILE).build()
        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.IMAGE)
            .setScoreThreshold(0.35f)
            .setMaxResults(10)
            .build()
        ObjectDetector.createFromOptions(context, options)
    } catch (e: Throwable) {
        Log.e(TAG, "model load failed", e)
        null
    }

    val available: Boolean get() = detector != null

    /** فاصله کانونی تقسیم بر عرض تصویر. پیش‌فرض: میدان دید افقی حدود ۶۵ درجه */
    @Volatile
    var focalRatio: Double = 0.5 / tan(Math.toRadians(65.0) / 2.0)

    private val widths = mapOf(
        "car" to 1.8,
        "truck" to 2.5,
        "bus" to 2.5,
        "motorcycle" to 0.8
    )

    /** نزدیک‌ترین وسیله نقلیه در مسیر جلو (وسط تصویر) یا null */
    @Synchronized
    fun detect(bmp: Bitmap): Vehicle? {
        val d = detector ?: return null
        val w = bmp.width
        val result = d.detect(BitmapImageBuilder(bmp).build())

        var best: Vehicle? = null
        for (det in result.detections()) {
            val cat = det.categories().firstOrNull() ?: continue
            val name = cat.categoryName().lowercase()
            val realW = widths[name] ?: continue
            val box = det.boundingBox()
            val cx = box.centerX()
            if (cx < w * 0.28f || cx > w * 0.72f) continue
            if (box.width() < w * 0.04f) continue
            val dist = realW * focalRatio * w / box.width()
            val v = Vehicle(RectF(box), name, cat.score(), realW, w, dist)
            if (best == null || v.box.bottom > best.box.bottom) best = v
        }
        return best
    }

    /** کالیبره: وقتی ماشین جلویی دقیقاً knownMeters متر جلوتره */
    fun calibrate(v: Vehicle, knownMeters: Double) {
        focalRatio = knownMeters * (v.box.width().toDouble() / v.frameW) / v.realWidthM
    }

    companion object {
        private const val TAG = "VehicleDetector"
        private const val MODEL_FILE = "efficientdet_lite0.tflite"
    }
}

/**
 * هشدار برخورد:
 * ۱) زمان تا برخورد (TTC) از تغییر فاصله
 * ۲) فاصله زمانی تا ماشین جلو (headway) از سرعت GPS خودتون، وقتی در حرکت هستید
 */
class CollisionWarner {

    enum class Level { NONE, CAUTION, DANGER }

    data class State(val level: Level, val distanceM: Double?, val ttcS: Double?)

    private var smoothD = Double.NaN
    private var lastT = 0L
    private var lastSeenT = 0L
    private var closing = 0.0

    @Synchronized
    fun reset() {
        smoothD = Double.NaN
        closing = 0.0
        lastT = 0L
        lastSeenT = 0L
    }

    @Synchronized
    fun update(distance: Double?, timeMs: Long, ownSpeedMps: Double): State {
        if (distance == null) {
            if (lastSeenT != 0L && abs(timeMs - lastSeenT) > 1500) reset()
            return State(Level.NONE, null, null)
        }

        val dt = (timeMs - lastT) / 1000.0
        if (smoothD.isNaN() || dt <= 0.0 || dt > 1.5) {
            smoothD = distance
            closing = 0.0
        } else {
            val prev = smoothD
            smoothD = prev * 0.5 + distance * 0.5
            val raw = (prev - smoothD) / dt
            closing = closing * 0.7 + raw * 0.3
        }
        lastT = timeMs
        lastSeenT = timeMs

        val ttc: Double? = if (closing > 0.5) smoothD / closing else null
        val headway: Double? =
            if (ownSpeedMps >= MOVING_MPS) smoothD / ownSpeedMps else null

        val danger = (ttc != null && ttc < TTC_DANGER) ||
            (headway != null && headway < HEADWAY_DANGER)
        val caution = (ttc != null && ttc < TTC_CAUTION) ||
            (headway != null && headway < HEADWAY_CAUTION)

        val level = when {
            danger -> Level.DANGER
            caution -> Level.CAUTION
            else -> Level.NONE
        }
        return State(level, smoothD, ttc)
    }

    companion object {
        // اگه هشدارها زیاد یا کم بود، این عددها رو تغییر بدید
        private const val MOVING_MPS = 4.0        // حدود ۱۴ km/h
        private const val HEADWAY_DANGER = 0.7    // ثانیه
        private const val HEADWAY_CAUTION = 1.2   // ثانیه
        private const val TTC_DANGER = 2.0        // ثانیه
        private const val TTC_CAUTION = 3.5       // ثانیه
    }
}
