package com.example.lanereader

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.tan

/**
 * تشخیص ماشین و تخمین فاصله با عرض واقعی خودرو.
 * مدل اصلی: YOLOX (فایل assets/yolox.onnx با ONNX Runtime).
 * اگه اون فایل نبود یا بارگذاری نشد، مدل قبلی EfficientDet-Lite0 (MediaPipe) استفاده می‌شه.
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

    private val yolo: YoloX? = try {
        YoloX(context)
    } catch (e: Throwable) {
        Log.w(TAG, "YOLOX not available, using fallback", e)
        null
    }

    private val mp: ObjectDetector? = if (yolo != null) null else try {
        val base = BaseOptions.builder().setModelAssetPath(FALLBACK_MODEL).build()
        val options = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.IMAGE)
            .setScoreThreshold(0.35f)
            .setMaxResults(10)
            .build()
        ObjectDetector.createFromOptions(context, options)
    } catch (e: Throwable) {
        Log.e(TAG, "fallback model load failed", e)
        null
    }

    val available: Boolean get() = yolo != null || mp != null

    /** اسم مدلی که الان فعاله */
    val backend: String
        get() = when {
            yolo != null -> "YOLOX"
            mp != null -> "EfficientDet"
            else -> "none"
        }

    /** فاصله کانونی تقسیم بر عرض تصویر. پیش‌فرض: میدان دید افقی حدود ۶۵ درجه */
    @Volatile
    var focalRatio: Double = 0.5 / tan(Math.toRadians(65.0) / 2.0)

    private val widths = mapOf(
        "car" to 1.8,
        "truck" to 2.5,
        "bus" to 2.5,
        "motorcycle" to 0.8
    )

    /** همه وسایل نقلیه تقریباً داخل تصویر (فیلتر لاین بعداً توی LanePipeline انجام می‌شه) */
    @Synchronized
    fun detectAll(bmp: Bitmap): List<Vehicle> = collect(bmp, 0.05f, 0.95f)

    /** نزدیک‌ترین وسیله نقلیه در وسط تصویر یا null (روش قدیمی) */
    @Synchronized
    fun detect(bmp: Bitmap): Vehicle? =
        collect(bmp, 0.28f, 0.72f).maxByOrNull { it.box.bottom }

    private fun collect(bmp: Bitmap, lo: Float, hi: Float): List<Vehicle> {
        val w = bmp.width
        val out = ArrayList<Vehicle>()

        fun consider(box: RectF, name: String, score: Float) {
            val realW = widths[name] ?: return
            val cx = box.centerX()
            if (cx < w * lo || cx > w * hi) return
            if (box.width() < w * 0.04f) return
            val dist = realW * focalRatio * w / box.width()
            out.add(Vehicle(RectF(box), name, score, realW, w, dist))
        }

        val y = yolo
        if (y != null) {
            for (d in y.detect(bmp)) consider(d.box, d.name, d.score)
        } else {
            val m = mp ?: return out
            val result = m.detect(BitmapImageBuilder(bmp).build())
            for (det in result.detections()) {
                val cat = det.categories().firstOrNull() ?: continue
                consider(RectF(det.boundingBox()), cat.categoryName().lowercase(), cat.score())
            }
        }
        return out
    }

    /** کالیبره: وقتی ماشین جلویی دقیقاً knownMeters متر جلوتره */
    fun calibrate(v: Vehicle, knownMeters: Double) {
        focalRatio = knownMeters * (v.box.width().toDouble() / v.frameW) / v.realWidthM
    }

    // ------------------------------------------------------------
    //  YOLOX (ONNX Runtime)
    // ------------------------------------------------------------

    private class YoloX(context: Context) {

        class Det(val box: RectF, val name: String, val score: Float)

        private val env = OrtEnvironment.getEnvironment()
        private val session: OrtSession
        private val inputName: String
        private val inH: Int
        private val inW: Int
        private val buf: FloatBuffer
        private val pixels: IntArray
        private var lastNw = -1
        private var lastNh = -1
        private var outputDecoded: Boolean? = null

        init {
            val bytes = context.assets.open(ASSET).use { it.readBytes() }
            val opts = OrtSession.SessionOptions()
            opts.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 4))
            session = env.createSession(bytes, opts)
            inputName = session.inputNames.iterator().next()
            val shape = (session.inputInfo[inputName]!!.info as TensorInfo).shape
            inH = if (shape.size >= 4 && shape[2] > 0) shape[2].toInt() else 640
            inW = if (shape.size >= 4 && shape[3] > 0) shape[3].toInt() else 640
            buf = ByteBuffer.allocateDirect(4 * 3 * inH * inW)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            pixels = IntArray(inH * inW)
            Log.i(TAG, "YOLOX loaded, input ${inW}x$inH")
        }

        /** عکس رو با حاشیه خاکستری (letterbox) به اندازه ورودی مدل می‌رسونه. نسبت کوچک‌شدن رو برمی‌گردونه. */
        private fun preprocess(bmp: Bitmap): Float {
            val ratio = min(inH.toFloat() / bmp.height, inW.toFloat() / bmp.width)
            val nw = (bmp.width * ratio).toInt().coerceIn(1, inW)
            val nh = (bmp.height * ratio).toInt().coerceIn(1, inH)
            val scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true)

            if (nw != lastNw || nh != lastNh) {
                val total = 3 * inH * inW
                for (i in 0 until total) buf.put(i, 114f)
                lastNw = nw
                lastNh = nh
            }

            scaled.getPixels(pixels, 0, nw, 0, 0, nw, nh)
            val plane = inH * inW
            for (y in 0 until nh) {
                for (x in 0 until nw) {
                    val p = pixels[y * nw + x]
                    val rr = ((p shr 16) and 0xFF).toFloat()
                    val gg = ((p shr 8) and 0xFF).toFloat()
                    val bb = (p and 0xFF).toFloat()
                    val idx = y * inW + x
                    if (BGR) {
                        buf.put(idx, bb)
                        buf.put(plane + idx, gg)
                        buf.put(2 * plane + idx, rr)
                    } else {
                        buf.put(idx, rr)
                        buf.put(plane + idx, gg)
                        buf.put(2 * plane + idx, bb)
                    }
                }
            }
            if (scaled !== bmp) scaled.recycle()
            buf.rewind()
            return ratio
        }

        fun detect(bmp: Bitmap): List<Det> {
            val ratio = preprocess(bmp)
            val tensor = OnnxTensor.createTensor(
                env, buf, longArrayOf(1, 3, inH.toLong(), inW.toLong())
            )
            try {
                session.run(mapOf(inputName to tensor)).use { res ->
                    val out = res.get(0) as OnnxTensor
                    return decode(out.floatBuffer, ratio, bmp.width, bmp.height)
                }
            } finally {
                tensor.close()
            }
        }

        private fun decode(fb: FloatBuffer, ratio: Float, imgW: Int, imgH: Int): List<Det> {
            val strides = intArrayOf(8, 16, 32)
            var anchors = 0
            for (s in strides) anchors += (inH / s) * (inW / s)
            val cols = if (anchors > 0) fb.capacity() / anchors else 0
            if (cols < 6 || cols * anchors != fb.capacity()) {
                Log.e(TAG, "unexpected output size ${fb.capacity()} for $anchors anchors")
                return emptyList()
            }

            // خروجی خام (نیاز به grid) یا از قبل دیکد شده؟
            var decoded = outputDecoded
            if (decoded == null) {
                var mx = 0f
                for (k in 0 until anchors) mx = max(mx, fb.get(k * cols + 2))
                decoded = mx > 12f
                outputDecoded = decoded
                Log.i(TAG, "YOLOX output decoded=$decoded (max w=$mx)")
            }

            val cands = ArrayList<Cand>()
            var i = 0
            for (s in strides) {
                val gh = inH / s
                val gw = inW / s
                for (gy in 0 until gh) {
                    for (gx in 0 until gw) {
                        val base = i * cols
                        i++
                        val obj = fb.get(base + 4)
                        if (obj < 0.1f) continue
                        var bestP = 0f
                        var bestC = -1
                        for (c in CLASS_IDS.indices) {
                            val p = fb.get(base + 5 + CLASS_IDS[c])
                            if (p > bestP) {
                                bestP = p
                                bestC = c
                            }
                        }
                        val score = obj * bestP
                        if (bestC < 0 || score < SCORE_TH) continue

                        val cx: Float
                        val cy: Float
                        val bw: Float
                        val bh: Float
                        if (decoded) {
                            cx = fb.get(base)
                            cy = fb.get(base + 1)
                            bw = fb.get(base + 2)
                            bh = fb.get(base + 3)
                        } else {
                            cx = (fb.get(base) + gx) * s
                            cy = (fb.get(base + 1) + gy) * s
                            bw = exp(fb.get(base + 2)) * s
                            bh = exp(fb.get(base + 3)) * s
                        }
                        val x1 = ((cx - bw / 2f) / ratio).coerceIn(0f, imgW.toFloat())
                        val y1 = ((cy - bh / 2f) / ratio).coerceIn(0f, imgH.toFloat())
                        val x2 = ((cx + bw / 2f) / ratio).coerceIn(0f, imgW.toFloat())
                        val y2 = ((cy + bh / 2f) / ratio).coerceIn(0f, imgH.toFloat())
                        if (x2 - x1 < 2f || y2 - y1 < 2f) continue
                        cands.add(Cand(RectF(x1, y1, x2, y2), bestC, score))
                    }
                }
            }

            // حذف کادرهای تکراری (NMS)
            cands.sortByDescending { it.score }
            val kept = ArrayList<Cand>()
            for (c in cands) {
                var ok = true
                for (k in kept) {
                    if (iou(c.box, k.box) > NMS_IOU) {
                        ok = false
                        break
                    }
                }
                if (ok) kept.add(c)
                if (kept.size >= 20) break
            }
            return kept.map { Det(it.box, CLASS_NAMES[it.cls], it.score) }
        }

        private class Cand(val box: RectF, val cls: Int, val score: Float)

        private fun iou(a: RectF, b: RectF): Float {
            val l = max(a.left, b.left)
            val t = max(a.top, b.top)
            val r = min(a.right, b.right)
            val bt = min(a.bottom, b.bottom)
            val inter = max(0f, r - l) * max(0f, bt - t)
            val ua = a.width() * a.height() + b.width() * b.height() - inter
            return if (ua <= 0f) 0f else inter / ua
        }

        companion object {
            private const val ASSET = "yolox.onnx"
            // اگه تشخیص ضعیف بود، این رو false کنید (ترتیب رنگ ورودی)
            private const val BGR = true
            private const val SCORE_TH = 0.35f
            private const val NMS_IOU = 0.5f
            // شماره کلاس‌ها در COCO: car=2, motorcycle=3, bus=5, truck=7
            private val CLASS_IDS = intArrayOf(2, 3, 5, 7)
            private val CLASS_NAMES = arrayOf("car", "motorcycle", "bus", "truck")
        }
    }

    companion object {
        private const val TAG = "VehicleDetector"
        private const val FALLBACK_MODEL = "efficientdet_lite0.tflite"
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