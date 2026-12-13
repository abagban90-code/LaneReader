package com.example.lanereader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * نمای جاده: جاده شبانه + عکس واقعی ماشین (car_rear.png) + سرعت دیجیتال.
 * اگه عکس نباشه، ماشین نقاشی‌شده نشون داده می‌شه.
 */
class RoadView(context: Context) : View(context) {

    private var kmh = 0f
    private var shown = 0f
    private var phase = 0f
    private var lastT = 0L
    private var running = false

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val src = android.graphics.Rect()

    private val carBmp: Bitmap? = try {
        val id = context.resources.getIdentifier("car_rear", "drawable", context.packageName)
        if (id != 0) {
            val o = BitmapFactory.Options()
            o.inScaled = false
            BitmapFactory.decodeResource(context.resources, id, o)
        } else null
    } catch (e: Throwable) {
        null
    }

    fun setSpeed(v: Float) {
        kmh = max(0f, v)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true
        lastT = 0L
        invalidate()
    }

    override fun onDetachedFromWindow() {
        running = false
        super.onDetachedFromWindow()
    }

    // ---------- کمک‌ها ----------

    private fun fill(c: Int) {
        p.shader = null
        p.style = Paint.Style.FILL
        p.color = c
        p.clearShadowLayer()
    }

    private fun stroke(c: Int, w: Float) {
        p.shader = null
        p.style = Paint.Style.STROKE
        p.color = c
        p.strokeWidth = w
        p.clearShadowLayer()
    }

    private fun shade(s: Shader) {
        p.style = Paint.Style.FILL
        p.color = 0xFFFFFFFF.toInt()
        p.shader = s
        p.clearShadowLayer()
    }

    private fun vGrad(y0: Float, y1: Float, c0: Int, c1: Int) =
        LinearGradient(0f, y0, 0f, y1, c0, c1, Shader.TileMode.CLAMP)

    private fun hGrad(x0: Float, x1: Float, c0: Int, c1: Int) =
        LinearGradient(x0, 0f, x1, 0f, c0, c1, Shader.TileMode.CLAMP)

    private fun rr(c: Canvas, l: Float, t: Float, r: Float, b: Float, rad: Float) {
        rect.set(l, t, r, b)
        c.drawRoundRect(rect, rad, rad, p)
    }

    /** عدد شبه‌تصادفی ثابت بین ۰ و ۱ برای هر شماره */
    private fun rnd(i: Int, salt: Int): Float {
        var x = i * 374761393 + salt * 668265263
        x = (x xor (x ushr 13)) * 1274126177
        x = x xor (x ushr 16)
        return (x and 0xFFFF) / 65535f
    }

    // ---------- رسم اصلی ----------

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 10f || h < 10f) return

        val now = SystemClock.uptimeMillis()
        val dt = if (lastT == 0L) 0f else min(0.1f, (now - lastT) / 1000f)
        lastT = now
        val prev = shown
        shown += (kmh - shown) * min(1f, dt * 5f)
        if (shown < 0.3f && kmh < 0.3f) shown = 0f
        val braking = shown > 3f && kmh < prev - 0.15f
        phase = (phase + dt * shown * 0.05f) % 1f
        val t = now / 1000f
        val speedF = min(1f, shown / 120f)

        path.reset()
        rect.set(0f, 0f, w, h)
        path.addRoundRect(rect, w * 0.06f, w * 0.06f, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)

        val horizon = h * 0.14f
        val cx = w / 2f
        val bottomHalf = w * 0.47f
        val topHalf = w * 0.06f

        fun hw(y: Float): Float =
            topHalf + (bottomHalf - topHalf) * ((y - horizon) / (h - horizon))

        val c = 0.9f
        fun yOf(z: Float): Float = horizon + (h - horizon) * c / (c + z)

        // آسمان شب
        shade(vGrad(0f, horizon, 0xFF050810.toInt(), 0xFF2A3A58.toInt()))
        canvas.drawRect(0f, 0f, w, horizon + 1f, p)

        // ستاره‌ها
        fill(0xAAFFFFFF.toInt())
        for (i in 0 until 18) {
            val sx = rnd(i, 1) * w
            val sy = rnd(i, 2) * horizon * 0.8f
            canvas.drawCircle(sx, sy, max(0.7f, w * 0.0025f * (0.5f + rnd(i, 3))), p)
        }

        // تپه‌های دور
        fill(0xFF0A111A.toInt())
        path.reset()
        path.moveTo(0f, horizon)
        path.lineTo(0f, horizon - h * 0.025f)
        path.lineTo(w * 0.12f, horizon - h * 0.05f)
        path.lineTo(w * 0.25f, horizon - h * 0.02f)
        path.lineTo(w * 0.38f, horizon - h * 0.045f)
        path.lineTo(w * 0.62f, horizon - h * 0.03f)
        path.lineTo(w * 0.78f, horizon - h * 0.055f)
        path.lineTo(w * 0.9f, horizon - h * 0.02f)
        path.lineTo(w, horizon - h * 0.04f)
        path.lineTo(w, horizon)
        path.close()
        canvas.drawPath(path, p)

        // زمین دو طرف
        shade(vGrad(horizon, h, 0xFF0C150F.toInt(), 0xFF142419.toInt()))
        canvas.drawRect(0f, horizon, w, h, p)

        // آسفالت
        shade(vGrad(horizon, h, 0xFF16181D.toInt(), 0xFF2E3138.toInt()))
        path.reset()
        path.moveTo(cx - topHalf, horizon)
        path.lineTo(cx + topHalf, horizon)
        path.lineTo(cx + bottomHalf, h)
        path.lineTo(cx - bottomHalf, h)
        path.close()
        canvas.drawPath(path, p)

        // بافت آسفالت: دانه‌های ریز متحرک
        canvas.save()
        canvas.clipPath(path)
        for (k in 0 until 70) {
            val z = ((rnd(k, 4) * 6f) - phase * 1f * 1f + 60f) % 6f
            val y = yOf(z)
            val f = (y - horizon) / (h - horizon)
            val fx = rnd(k, 5) * 2f - 1f
            val x = cx + fx * hw(y)
            val rad = max(0.6f, w * 0.006f * f)
            fill(if (rnd(k, 6) > 0.5f) 0x22FFFFFF else 0x33000000)
            canvas.drawCircle(x, y, rad, p)
        }
        canvas.restore()

        // خط‌های سرعت (موشن‌بلور) وقتی سریع‌تر می‌ری
        if (speedF > 0.2f) {
            val a = ((speedF - 0.2f) * 150f).toInt().coerceIn(0, 110)
            for (k in 0 until 16) {
                val fx = (k + 0.5f) / 16f * 2.2f - 1.1f
                val s0 = ((rnd(k, 7) * 4f) - phase * 3f + 60f) % 4f
                val z0 = s0
                val z1 = s0 + 0.5f + speedF
                val y0 = yOf(z0)
                val y1 = yOf(z1)
                val x0 = cx + fx * hw(y0)
                val x1 = cx + fx * hw(y1)
                stroke((a shl 24) or 0xB0C4DE, max(1f, w * 0.003f))
                canvas.drawLine(x0, y0, x1, y1, p)
            }
        }

        // لبه‌های جاده
        stroke(0xFFDADDE2.toInt(), w * 0.011f)
        canvas.drawLine(cx - bottomHalf * 0.95f, h, cx - topHalf * 0.95f, horizon, p)
        canvas.drawLine(cx + bottomHalf * 0.95f, h, cx + topHalf * 0.95f, horizon, p)

        // تیرک‌های کنار جاده
        for (side in intArrayOf(-1, 1)) {
            for (i in -1..10) {
                val z = i - phase
                if (z < 0f) continue
                val y = yOf(z)
                val f = (y - horizon) / (h - horizon)
                val x = cx + side * hw(y) * 1.13f
                val ph = h * 0.075f * f
                val pw = max(1f, w * 0.012f * f)
                fill(0xFFB8BEC6.toInt())
                canvas.drawRect(x - pw / 2, y - ph, x + pw / 2, y, p)
                fill(0xFFFF5252.toInt())
                canvas.drawRect(x - pw / 2, y - ph, x + pw / 2, y - ph * 0.8f, p)
            }
        }

        // خط‌چین‌های متحرک
        fill(0xFFF0CE3C.toInt())
        for (side in intArrayOf(-1, 1)) {
            for (i in -1..14) {
                val a = i - phase
                var z0 = a
                val z1 = a + 0.45f
                if (z1 <= 0f) continue
                if (z0 < 0f) z0 = 0f
                val y0 = yOf(z0)
                val y1 = yOf(z1)
                val f0 = (y0 - horizon) / (h - horizon)
                val f1 = (y1 - horizon) / (h - horizon)
                val x0 = cx + side * 0.55f * hw(y0)
                val x1 = cx + side * 0.55f * hw(y1)
                val d0 = w * 0.008f + w * 0.022f * f0
                val d1 = w * 0.008f + w * 0.022f * f1
                path.reset()
                path.moveTo(x0 - d0 / 2, y0)
                path.lineTo(x0 + d0 / 2, y0)
                path.lineTo(x1 + d1 / 2, y1)
                path.lineTo(x1 - d1 / 2, y1)
                path.close()
                canvas.drawPath(path, p)
            }
        }

        // مه ملایم نزدیک افق
        shade(vGrad(horizon, horizon + h * 0.22f, 0xCC2A3A58.toInt(), 0x002A3A58))
        canvas.drawRect(0f, horizon, w, horizon + h * 0.22f, p)

        // ماشین
        val carBase = h * 0.80f
        var cw = hw(carBase) * 0.86f
        cw = min(cw, h * 0.40f)
        val sp = min(1f, shown / 60f)
        val bob = (sin(t * 11f) * cw * 0.005f * sp)
        val sway = (sin(t * 2.1f) * cw * 0.008f * sp)
        val bmp = carBmp
        if (bmp != null) {
            drawPhotoCar(canvas, bmp, cx + sway, carBase + bob, cw, braking)
        } else {
            drawCar(canvas, cx + sway, carBase + bob, cw, cw * 0.92f, braking)
        }

        // وینیت (تاریکی گوشه‌ها)
        shade(
            RadialGradient(
                cx, h * 0.5f, max(w, h) * 0.75f,
                0x00000000, 0x99000000.toInt(), Shader.TileMode.CLAMP
            )
        )
        canvas.drawRect(0f, 0f, w, h, p)

        // پنل سرعت دیجیتال
        val numSize = h * 0.12f
        p.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        p.textSize = numSize
        val numW = p.measureText("888")
        val labelSize = numSize * 0.38f
        p.textSize = labelSize
        val labelW = p.measureText("km/h")
        val gap = numSize * 0.2f
        val total = numW + gap + labelW
        val panelW = total + numSize * 0.7f
        rect.set(cx - panelW / 2, h * 0.835f, cx + panelW / 2, h * 0.975f)
        fill(0xB0000000.toInt())
        canvas.drawRoundRect(rect, numSize * 0.3f, numSize * 0.3f, p)
        stroke(0x5500E5FF, max(1f, w * 0.004f))
        canvas.drawRoundRect(rect, numSize * 0.3f, numSize * 0.3f, p)

        val left = cx - total / 2
        val base = h * 0.945f
        p.textSize = numSize
        p.textAlign = Paint.Align.LEFT
        fill(0x2200E5FF)
        canvas.drawText("888", left, base, p)
        val txt = String.format(Locale.US, "%3d", shown.roundToInt().coerceIn(0, 999))
        fill(0xFF00E5FF.toInt())
        p.setShadowLayer(numSize * 0.25f, 0f, 0f, 0xFF00E5FF.toInt())
        canvas.drawText(txt, left, base, p)
        p.clearShadowLayer()
        p.textSize = labelSize
        fill(0xFFB0BEC5.toInt())
        canvas.drawText("km/h", left + numW + gap, base, p)
        p.typeface = Typeface.DEFAULT

        canvas.restore()

        if (running) {
            if (shown > 0f || kmh > 0f) postInvalidateOnAnimation()
            else postInvalidateDelayed(120)
        }
    }

    // ---------- ماشین از روی عکس ----------

    private fun drawPhotoCar(c: Canvas, bmp: Bitmap, cx: Float, yb: Float, cw: Float, braking: Boolean) {
        val ch = cw * bmp.height / bmp.width
        val l = cx - cw / 2f
        val top = yb - ch

        // سایه زیر ماشین
        c.save()
        c.scale(1f, 0.16f, cx, yb)
        shade(RadialGradient(cx, yb, cw * 0.62f, 0xCC000000.toInt(), 0x00000000, Shader.TileMode.CLAMP))
        c.drawCircle(cx, yb, cw * 0.62f, p)
        c.restore()

        // نور ترمز روی جاده
        if (braking) {
            for (s in intArrayOf(-1, 1)) {
                val gx = cx + s * cw * 0.40f
                val gy = yb - ch * 0.02f
                shade(RadialGradient(gx, gy, cw * 0.34f, 0x77FF1744, 0x00FF1744, Shader.TileMode.CLAMP))
                c.drawCircle(gx, gy, cw * 0.34f, p)
            }
        }

        // خود عکس
        p.shader = null
        p.clearShadowLayer()
        p.style = Paint.Style.FILL
        p.color = 0xFFFFFFFF.toInt()
        p.isFilterBitmap = true
        src.set(0, 0, bmp.width, bmp.height)
        rect.set(l, top, l + cw, yb)
        c.drawBitmap(bmp, src, rect, p)

        // چراغ‌های ترمز روشن
        if (braking) {
            val ly0 = top + ch * 0.35f
            val ly1 = top + ch * 0.56f
            for (s in intArrayOf(-1, 1)) {
                val lx0 = if (s < 0) l + cw * 0.045f else l + cw * 0.87f
                val lx1 = if (s < 0) l + cw * 0.13f else l + cw * 0.955f
                fill(0x99FF1E1E.toInt())
                rr(c, lx0, ly0, lx1, ly1, cw * 0.015f)
                val gx = (lx0 + lx1) / 2f
                val gy = (ly0 + ly1) / 2f
                shade(RadialGradient(gx, gy, cw * 0.10f, 0x88FF3030.toInt(), 0x00FF3030, Shader.TileMode.CLAMP))
                c.drawCircle(gx, gy, cw * 0.10f, p)
            }
            fill(0xFFFF3B3B.toInt())
            rr(c, l + cw * 0.40f, top + ch * 0.11f, l + cw * 0.60f, top + ch * 0.133f, cw * 0.01f)
        }
        p.shader = null
    }

    // ---------- ماشین نقاشی‌شده (اگه عکس نباشه) ----------

    private fun drawCar(c: Canvas, cx: Float, yb: Float, cw: Float, ch: Float, braking: Boolean) {
        val white = 0xFFF7F8FA.toInt()
        val whiteLow = 0xFFC9CFD6.toInt()
        val edge = 0x66404852
        val sw = max(1.2f, cw * 0.010f)

        c.save()
        c.scale(1f, 0.2f, cx, yb)
        shade(RadialGradient(cx, yb, cw * 0.66f, 0xAA000000.toInt(), 0x00000000, Shader.TileMode.CLAMP))
        c.drawCircle(cx, yb, cw * 0.66f, p)
        c.restore()

        for (s in intArrayOf(-1, 1)) {
            val l = if (s < 0) cx - cw * 0.47f else cx + cw * 0.31f
            shade(hGrad(l, l + cw * 0.16f, 0xFF0A0B0D.toInt(), 0xFF2A2D33.toInt()))
            rr(c, l, yb - ch * 0.26f, l + cw * 0.16f, yb, cw * 0.035f)
        }

        shade(vGrad(yb - ch * 0.26f, yb - ch * 0.06f, 0xFF3C4047.toInt(), 0xFF15171A.toInt()))
        rr(c, cx - cw * 0.495f, yb - ch * 0.26f, cx + cw * 0.495f, yb - ch * 0.06f, cw * 0.04f)

        val bl = cx - cw * 0.5f
        val br = cx + cw * 0.5f
        val bt = yb - ch * 0.68f
        val bb = yb - ch * 0.25f
        shade(vGrad(bt, bb, white, whiteLow))
        rr(c, bl, bt, br, bb, cw * 0.06f)
        stroke(edge, sw)
        rr(c, bl, bt, br, bb, cw * 0.06f)

        path.reset()
        path.moveTo(cx - cw * 0.41f, bt + ch * 0.02f)
        path.lineTo(cx - cw * 0.35f, yb - ch * 0.99f)
        path.quadTo(cx, yb - ch * 1.03f, cx + cw * 0.35f, yb - ch * 0.99f)
        path.lineTo(cx + cw * 0.41f, bt + ch * 0.02f)
        path.close()
        shade(vGrad(yb - ch * 1.03f, bt, white, whiteLow))
        c.drawPath(path, p)

        path.reset()
        path.moveTo(cx - cw * 0.32f, bt - ch * 0.005f)
        path.lineTo(cx - cw * 0.285f, yb - ch * 0.93f)
        path.lineTo(cx + cw * 0.285f, yb - ch * 0.93f)
        path.lineTo(cx + cw * 0.32f, bt - ch * 0.005f)
        path.close()
        shade(vGrad(yb - ch * 0.93f, bt, 0xFF22303F.toInt(), 0xFF0B121A.toInt()))
        c.drawPath(path, p)

        for (s in intArrayOf(-1, 1)) {
            val l = if (s < 0) cx - cw * 0.495f else cx + cw * 0.375f
            val hi = if (braking) 0xFFFF6E6E.toInt() else 0xFFE53935.toInt()
            val lo = if (braking) 0xFFE00000.toInt() else 0xFF7A0A0A.toInt()
            shade(vGrad(yb - ch * 0.66f, yb - ch * 0.34f, hi, lo))
            rr(c, l, yb - ch * 0.66f, l + cw * 0.12f, yb - ch * 0.34f, cw * 0.022f)
        }

        val scy = yb - ch * 0.465f
        val sr = ch * 0.185f
        shade(RadialGradient(cx, scy, sr, 0xFF2B2F35.toInt(), 0xFF0B0C0E.toInt(), Shader.TileMode.CLAMP))
        c.drawCircle(cx, scy, sr, p)
        shade(RadialGradient(cx - sr * 0.2f, scy - sr * 0.2f, sr, white, whiteLow, Shader.TileMode.CLAMP))
        c.drawCircle(cx, scy, sr * 0.72f, p)

        fill(0xFFF5F5F0.toInt())
        rr(c, cx - cw * 0.13f, yb - ch * 0.235f, cx + cw * 0.13f, yb - ch * 0.14f, cw * 0.012f)
        p.shader = null
    }
}
