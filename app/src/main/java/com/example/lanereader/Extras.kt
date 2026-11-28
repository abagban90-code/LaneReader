package com.example.lanereader

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.Log
import android.view.View
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import org.opencv.core.CvType
import org.opencv.core.Mat
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * تشخیص خط جاده با مدل TwinLiteNet (LiteRT). ورودی ۶۴۰×۳۶۰ و خروجی ماسک خط‌ها.
 * اول روی GPU اجرا می‌شه و اگه نشد، روی CPU.
 */
class AiLaneModel(private val context: Context) {

    private var model: CompiledModel? = null
    private var inBufs: List<TensorBuffer>? = null
    private var outBufs: List<TensorBuffer>? = null

    @Volatile
    var usingGpu = false
        private set

    val available: Boolean get() = model != null

    private val n = W * H
    private val pixels = IntArray(n)
    private val input = FloatArray(3 * n)
    private val b0 = ByteArray(n)
    private val b1 = ByteArray(n)

    init {
        if (!open(Accelerator.GPU)) open(Accelerator.CPU)
    }

    private fun open(acc: Accelerator): Boolean {
        close()
        return try {
            val m = CompiledModel.create(
                context.assets, MODEL_FILE, CompiledModel.Options(acc), null
            )
            inBufs = m.createInputBuffers()
            outBufs = m.createOutputBuffers()
            model = m
            usingGpu = acc == Accelerator.GPU
            true
        } catch (e: Throwable) {
            Log.e(TAG, "open failed", e)
            model = null
            false
        }
    }

    fun close() {
        try {
            inBufs?.forEach { it.close() }
            outBufs?.forEach { it.close() }
            model?.close()
        } catch (e: Throwable) {
            Log.e(TAG, "close failed", e)
        }
        inBufs = null
        outBufs = null
        model = null
    }

    /**
     * ماسک خط‌های جاده (۰ یا ۲۵۵) هم‌اندازه تصویر ورودی، یا null اگه نشد.
     * عرض تصویر باید ۶۴۰ و ارتفاعش حداقل ۳۶۰ باشه (وسط تصویر برش داده می‌شه).
     */
    @Synchronized
    fun laneMask(bmp: Bitmap): Mat? {
        if (model == null) return null
        if (bmp.width != W || bmp.height < H) return null
        val offsetY = (bmp.height - H) / 2
        return try {
            infer(bmp, offsetY)
        } catch (e: Throwable) {
            Log.e(TAG, "inference failed", e)
            if (usingGpu && open(Accelerator.CPU)) {
                try {
                    infer(bmp, offsetY)
                } catch (e2: Throwable) {
                    Log.e(TAG, "cpu inference failed", e2)
                    null
                }
            } else {
                null
            }
        }
    }

    private fun infer(bmp: Bitmap, offsetY: Int): Mat? {
        val m = model ?: return null
        val ins = inBufs ?: return null
        val outs = outBufs ?: return null
        if (outs.size < 2) return null

        bmp.getPixels(pixels, 0, W, 0, offsetY, W, H)
        for (i in 0 until n) {
            val p = pixels[i]
            input[i] = ((p shr 16) and 0xFF) / 255f
            input[n + i] = ((p shr 8) and 0xFF) / 255f
            input[2 * n + i] = (p and 0xFF) / 255f
        }

        ins[0].writeFloat(input)
        m.run(ins, outs)
        val o0 = outs[0].readFloat()
        val o1 = outs[1].readFloat()
        if (o0.size < 2 * n || o1.size < 2 * n) return null

        // هر خروجی دو کلاسه: ناحیه قابل رانندگی و خط جاده. اونی که پیکسل کمتری داره خط جاده‌ست.
        var c0 = 0
        var c1 = 0
        for (i in 0 until n) {
            if (o0[n + i] > o0[i]) {
                b0[i] = -1
                c0++
            } else {
                b0[i] = 0
            }
            if (o1[n + i] > o1[i]) {
                b1[i] = -1
                c1++
            } else {
                b1[i] = 0
            }
        }
        val lane = if (c0 <= c1) b0 else b1

        val mask = Mat.zeros(bmp.height, bmp.width, CvType.CV_8UC1)
        mask.put(offsetY, 0, lane)
        return mask
    }

    companion object {
        private const val TAG = "AiLaneModel"
        private const val MODEL_FILE = "twinlite.tflite"
        const val W = 640
        const val H = 360
    }
}

/**
 * کیلومترشمار گرد با عقربه، درجه‌بندی، قوس رنگی و عدد بزرگ سرعت.
 */
class SpeedometerView(context: Context) : View(context) {

    private val maxSpeed = 240f
    private val startAngle = 135f
    private val sweepAngle = 270f

    private var shown = 0f
    private var target = 0f
    private var animator: ValueAnimator? = null

    private val rect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF4A505A.toInt()
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF2B3038.toInt()
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB8BEC8.toInt()
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFDDE1E7.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF5A36.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF5A36.toInt()
    }
    private val speedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9AA2AE.toInt()
        textAlign = Paint.Align.CENTER
    }

    /** سرعت به km/h. باید روی thread اصلی صدا زده بشه. */
    fun setSpeed(kmh: Float) {
        val t = kmh.coerceIn(0f, maxSpeed)
        if (abs(t - target) < 0.5f) return
        target = t
        animator?.cancel()
        animator = ValueAnimator.ofFloat(shown, t).apply {
            duration = 350
            addUpdateListener {
                shown = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun colorFor(v: Float): Int = when {
        v < 90f -> 0xFF2ECC71.toInt()
        v < 130f -> 0xFFF1C40F.toInt()
        v < 160f -> 0xFFE67E22.toInt()
        else -> 0xFFE74C3C.toInt()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = min(w, h) / 2f - 4f
        if (r <= 0f) return

        // صفحه گرد
        bgPaint.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(0xEE232830.toInt(), 0xEE0A0C0F.toInt()),
            floatArrayOf(0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, bgPaint)
        ringPaint.strokeWidth = r * 0.03f
        canvas.drawCircle(cx, cy, r - ringPaint.strokeWidth / 2f, ringPaint)

        // قوس زمینه و قوس رنگی سرعت
        val arcR = r * 0.86f
        rect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)
        val arcW = r * 0.07f
        trackPaint.strokeWidth = arcW
        canvas.drawArc(rect, startAngle, sweepAngle, false, trackPaint)

        val frac = shown / maxSpeed
        if (frac > 0.003f) {
            arcPaint.strokeWidth = arcW
            arcPaint.color = colorFor(shown)
            canvas.drawArc(rect, startAngle, sweepAngle * frac, false, arcPaint)
        }

        // درجه‌بندی و اعداد
        labelPaint.textSize = r * 0.12f
        var v = 0
        while (v <= maxSpeed.toInt()) {
            val a = Math.toRadians((startAngle + sweepAngle * v / maxSpeed).toDouble())
            val major = v % 20 == 0
            val inner = r * (if (major) 0.70f else 0.76f)
            val outer = r * 0.80f
            tickPaint.strokeWidth = r * (if (major) 0.022f else 0.01f)
            canvas.drawLine(
                cx + (cos(a) * inner).toFloat(), cy + (sin(a) * inner).toFloat(),
                cx + (cos(a) * outer).toFloat(), cy + (sin(a) * outer).toFloat(),
                tickPaint
            )
            if (v % 40 == 0) {
                val lr = r * 0.58f
                canvas.drawText(
                    v.toString(),
                    cx + (cos(a) * lr).toFloat(),
                    cy + (sin(a) * lr).toFloat() + labelPaint.textSize / 3f,
                    labelPaint
                )
            }
            v += 10
        }

        // عقربه
        val na = Math.toRadians((startAngle + sweepAngle * frac).toDouble())
        needlePaint.strokeWidth = r * 0.035f
        canvas.drawLine(
            cx, cy,
            cx + (cos(na) * r * 0.74f).toFloat(),
            cy + (sin(na) * r * 0.74f).toFloat(),
            needlePaint
        )
        canvas.drawCircle(cx, cy, r * 0.07f, capPaint)

        // عدد سرعت و واحد
        speedPaint.textSize = r * 0.40f
        canvas.drawText(Math.round(target).toString(), cx, cy + r * 0.58f, speedPaint)
        unitPaint.textSize = r * 0.13f
        canvas.drawText("km/h", cx, cy + r * 0.76f, unitPaint)
    }
}
