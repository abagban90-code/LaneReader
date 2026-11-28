package com.example.lanereader

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.hypot

/**
 * تشخیص خط لاین. دو روش:
 * ۱) کلاسیک: رنگ سفید/زرد + لبه‌یاب تطبیقی (Canny)
 * ۲) هوش مصنوعی: ماسک خط جاده از مدل TwinLiteNet (اگه aiMask داده بشه)
 * بعد از هر دو، ناحیه ذوزنقه‌ای جلوی ماشین + Hough، خط چپ و راست جدا و بین فریم‌ها نرم می‌شن.
 */
class LaneDetector {

    data class Result(
        val bitmap: Bitmap,
        val hasLeft: Boolean,
        val hasRight: Boolean,
        /** فاصله ماشین از وسط لاین بر حسب عرض لاین. مثبت = متمایل به راست. NaN = نامعتبر */
        val offset: Double
    ) {
        val hasAny: Boolean get() = hasLeft || hasRight
    }

    private class Track {
        var m = Double.NaN
        var b = 0.0
        var miss = 0
        fun valid() = !m.isNaN()
    }

    private val left = Track()
    private val right = Track()
    private val smooth = 0.3

    // ---- پارامترهایی که ممکنه لازم باشه تنظیم کنید ----
    private val roiTopRatio = 0.58        // بالای ناحیه جستجو (نسبت به ارتفاع تصویر)
    private val roiBottomRatio = 0.95     // پایین ناحیه جستجو (کاپوت بیرون می‌مونه)
    private val roiTopHalfWidth = 0.08    // نصف عرض بالای ناحیه (نسبت به عرض تصویر)
    private val houghThreshold = 20
    private val houghMinLength = 25.0
    private val houghMaxGap = 25.0
    private val aiHoughThreshold = 15
    private val aiHoughMinLength = 20.0
    private val minAbsSlope = 0.35
    private val maxAbsSlope = 3.0
    private val whiteMinLight = 170.0     // حداقل روشنایی برای خط سفید (۰ تا ۲۵۵)
    private val paintMinRatio = 0.003     // حداقل سهم پیکسل رنگی برای استفاده از فیلتر رنگ

    @Synchronized
    fun reset() {
        left.m = Double.NaN; left.miss = 0
        right.m = Double.NaN; right.miss = 0
    }

    @Synchronized
    fun process(src: Bitmap, aiMask: Mat? = null): Result {
        val w = src.width
        val h = src.height
        val useAi = aiMask != null && aiMask.rows() == h && aiMask.cols() == w

        val mats = ArrayList<Mat>()
        fun newMat(): Mat {
            val m = Mat()
            mats.add(m)
            return m
        }

        try {
            val rgba = newMat()
            Utils.bitmapToMat(src, rgba)

            // ناحیه جستجو
            val yBottom = h * roiBottomRatio
            val yTop = h * roiTopRatio
            val cx = w / 2.0
            val roi = MatOfPoint(
                Point(w * 0.02, yBottom),
                Point(cx - w * roiTopHalfWidth, yTop),
                Point(cx + w * roiTopHalfWidth, yTop),
                Point(w * 0.98, yBottom)
            )
            mats.add(roi)
            val mask = Mat.zeros(h, w, CvType.CV_8UC1)
            mats.add(mask)
            Imgproc.fillPoly(mask, listOf(roi), Scalar(255.0))

            val candidate = newMat()
            var thr = houghThreshold
            var minLen = houghMinLength

            if (useAi && aiMask != null) {
                // روش هوش مصنوعی: ماسک خط جاده داخل ناحیه جستجو
                Core.bitwise_and(aiMask, mask, candidate)
                thr = aiHoughThreshold
                minLen = aiHoughMinLength
            } else {
                // روش کلاسیک
                val rgb = newMat()
                Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
                val hls = newMat()
                Imgproc.cvtColor(rgb, hls, Imgproc.COLOR_RGB2HLS)

                val white = newMat()
                Core.inRange(
                    hls, Scalar(0.0, whiteMinLight, 0.0), Scalar(180.0, 255.0, 100.0), white
                )
                val yellow = newMat()
                Core.inRange(
                    hls, Scalar(15.0, 80.0, 80.0), Scalar(40.0, 255.0, 255.0), yellow
                )
                val paint = newMat()
                Core.bitwise_or(white, yellow, paint)

                val gray = newMat()
                Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
                Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
                val meanV = Core.mean(gray).`val`[0]
                val cannyLow = (0.66 * meanV).coerceIn(30.0, 100.0)
                val cannyHigh = (1.33 * meanV).coerceIn(90.0, 200.0)
                val edges = newMat()
                Imgproc.Canny(gray, edges, cannyLow, cannyHigh)

                val paintRoi = newMat()
                Core.bitwise_and(paint, mask, paintRoi)
                val paintCount = Core.countNonZero(paintRoi)
                if (paintCount > w * h * paintMinRatio) {
                    val kernel = Imgproc.getStructuringElement(
                        Imgproc.MORPH_RECT, Size(7.0, 7.0)
                    )
                    mats.add(kernel)
                    val dil = newMat()
                    Imgproc.dilate(paintRoi, dil, kernel)
                    val near = newMat()
                    Core.bitwise_and(edges, dil, near)
                    Core.bitwise_and(near, mask, candidate)
                } else {
                    Core.bitwise_and(edges, mask, candidate)
                }
            }

            val lines = newMat()
            Imgproc.HoughLinesP(
                candidate, lines, 1.0, Math.PI / 180.0,
                thr, minLen, houghMaxGap
            )

            var lM = 0.0; var lB = 0.0; var lW = 0.0
            var rM = 0.0; var rB = 0.0; var rW = 0.0

            for (i in 0 until lines.rows()) {
                val l = lines.get(i, 0) ?: continue
                val x1 = l[0]; val y1 = l[1]; val x2 = l[2]; val y2 = l[3]
                if (abs(x2 - x1) < 1e-6) continue
                val m = (y2 - y1) / (x2 - x1)
                val am = abs(m)
                if (am < minAbsSlope || am > maxAbsSlope) continue
                val b = y1 - m * x1
                val len = hypot(x2 - x1, y2 - y1)
                val sx = (x1 + x2) / 2.0
                val xBottom = (yBottom - b) / m
                // در تصویر محور y به سمت پایینه: خط چپ شیب منفی و خط راست شیب مثبت داره
                if (m < 0 && sx < cx && xBottom > -w * 0.3 && xBottom < w * 0.5) {
                    lM += m * len; lB += b * len; lW += len
                } else if (m > 0 && sx > cx && xBottom > w * 0.5 && xBottom < w * 1.3) {
                    rM += m * len; rB += b * len; rW += len
                }
            }

            update(left, lM, lB, lW)
            update(right, rM, rB, rW)

            val hasL = left.valid()
            val hasR = right.valid()

            var offset = Double.NaN
            if (hasL && hasR) {
                val xl = xAt(left, yBottom)
                val xr = xAt(right, yBottom)
                val laneW = xr - xl
                if (laneW > w * 0.2) {
                    offset = (cx - (xl + xr) / 2.0) / laneW
                }

                // رنگ سبز نیمه‌شفاف روی لاین
                val overlay = newMat()
                rgba.copyTo(overlay)
                val poly = MatOfPoint(
                    Point(xl, yBottom), Point(xAt(left, yTop), yTop),
                    Point(xAt(right, yTop), yTop), Point(xr, yBottom)
                )
                mats.add(poly)
                Imgproc.fillPoly(overlay, listOf(poly), Scalar(0.0, 255.0, 0.0, 255.0))
                Core.addWeighted(overlay, 0.35, rgba, 0.65, 0.0, rgba)
            }

            val lineColor = Scalar(255.0, 200.0, 0.0, 255.0)
            if (hasL) {
                Imgproc.line(
                    rgba, Point(xAt(left, yBottom), yBottom),
                    Point(xAt(left, yTop), yTop), lineColor, 6
                )
            }
            if (hasR) {
                Imgproc.line(
                    rgba, Point(xAt(right, yBottom), yBottom),
                    Point(xAt(right, yTop), yTop), lineColor, 6
                )
            }

            // مرز ناحیه‌ای که برنامه دنبال خط می‌گرده (برای تنظیم جای گوشی)
            Imgproc.polylines(rgba, listOf(roi), true, Scalar(255.0, 255.0, 0.0, 120.0), 1)

            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, out)
            return Result(out, hasL, hasR, offset)
        } finally {
            for (m in mats) m.release()
        }
    }

    private fun update(t: Track, sumM: Double, sumB: Double, weight: Double) {
        if (weight > 0) {
            val m = sumM / weight
            val b = sumB / weight
            if (!t.valid()) {
                t.m = m; t.b = b
            } else {
                t.m += (m - t.m) * smooth
                t.b += (b - t.b) * smooth
            }
            t.miss = 0
        } else if (t.valid()) {
            t.miss++
            if (t.miss > 8) t.m = Double.NaN
        }
    }

    private fun xAt(t: Track, y: Double): Double = (y - t.b) / t.m
}
