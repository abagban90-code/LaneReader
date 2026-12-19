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
 * یادگیری: عرض معمول لاین از رانندگی یاد گرفته می‌شه و وقتی فقط یک خط پیدا بشه، موقعیت تخمین زده می‌شه.
 * ناحیه تشخیص (ROI) با setRoi قابل تنظیمه: بالا = افق، پایین = بالای کاپوت.
 */
class LaneDetector {

    data class Result(
        val bitmap: Bitmap,
        val hasLeft: Boolean,
        val hasRight: Boolean,
        /** فاصله ماشین از وسط لاین بر حسب عرض لاین. مثبت = متمایل به راست. NaN = نامعتبر */
        val offset: Double,
        /** خط چپ و راست به شکل [شیب, عرض از مبدأ] (y = m x + b) یا null */
        val leftLine: DoubleArray? = null,
        val rightLine: DoubleArray? = null,
        /** true یعنی offset از روی فقط یک خط و عرض یادگرفته‌شده تخمین زده شده */
        val estimated: Boolean = false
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

    /** عرض یادگرفته‌شده لاین نسبت به عرض تصویر (در ردیف پایین). NaN = هنوز یاد نگرفته */
    @Volatile var learnedWidthRatio = Double.NaN
    @Volatile var learnedSamples = 0

    fun restoreLearning(ratio: Double, samples: Int) {
        learnedWidthRatio = ratio
        learnedSamples = samples
    }

    // ---- ناحیه تشخیص (قابل تنظیم) ----
    /** بالای ناحیه (افق) به‌صورت نسبتی از ارتفاع تصویر: ۰ = بالا، ۱ = پایین */
    @Volatile var roiTopRatio = 0.67
    /** پایین ناحیه (بالای کاپوت) */
    @Volatile var roiBottomRatio = 0.95

    fun setRoi(top: Double, bottom: Double) {
        val b = bottom.coerceIn(0.55, 1.0)
        val t = top.coerceIn(0.15, b - 0.10)
        roiTopRatio = t
        roiBottomRatio = b
    }

    // ---- پارامترهایی که ممکنه لازم باشه تنظیم کنید ----
    private val roiTopHalfWidth = 0.08
    private val houghThreshold = 20
    private val houghMinLength = 25.0
    private val houghMaxGap = 25.0
    private val aiHoughThreshold = 15
    private val aiHoughMinLength = 20.0
    private val minAbsSlope = 0.35
    private val maxAbsSlope = 3.0
    private val whiteMinLight = 170.0
    private val paintMinRatio = 0.003
    private val overlayStrength = 0.15
    private val minLearnSamples = 30      // بعد از این تعداد نمونه، تخمین با یک خط فعال می‌شه

    @Synchronized
    fun reset() {
        left.m = Double.NaN; left.miss = 0
        right.m = Double.NaN; right.miss = 0
    }

    private fun learn(ratio: Double) {
        if (ratio < 0.2 || ratio > 0.95) return
        val cur = learnedWidthRatio
        if (cur.isNaN()) {
            learnedWidthRatio = ratio
            learnedSamples = 1
            return
        }
        if (learnedSamples < minLearnSamples) {
            learnedWidthRatio = cur + (ratio - cur) * 0.1
            learnedSamples++
            return
        }
        if (abs(ratio - cur) / cur > 0.35) return   // نمونه عجیب، نادیده گرفته می‌شه
        learnedWidthRatio = cur + (ratio - cur) * 0.02
        learnedSamples++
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
                Core.bitwise_and(aiMask, mask, candidate)
                thr = aiHoughThreshold
                minLen = aiHoughMinLength
            } else {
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
            var estimated = false
            if (hasL && hasR) {
                val xl = xAt(left, yBottom)
                val xr = xAt(right, yBottom)
                val laneW = xr - xl
                if (laneW > w * 0.2) {
                    offset = (cx - (xl + xr) / 2.0) / laneW
                    learn(laneW / w)
                }

                val overlay = newMat()
                rgba.copyTo(overlay)
                val poly = MatOfPoint(
                    Point(xl, yBottom), Point(xAt(left, yTop), yTop),
                    Point(xAt(right, yTop), yTop), Point(xr, yBottom)
                )
                mats.add(poly)
                Imgproc.fillPoly(overlay, listOf(poly), Scalar(0.0, 255.0, 0.0, 255.0))
                Core.addWeighted(
                    overlay, overlayStrength, rgba, 1.0 - overlayStrength, 0.0, rgba
                )
            } else if (learnedSamples >= minLearnSamples && !learnedWidthRatio.isNaN()) {
                // فقط یک خط: با عرض یادگرفته‌شده موقعیت رو تخمین بزن
                val lw = learnedWidthRatio * w
                if (hasL) {
                    val center = xAt(left, yBottom) + lw / 2.0
                    offset = (cx - center) / lw
                    estimated = true
                } else if (hasR) {
                    val center = xAt(right, yBottom) - lw / 2.0
                    offset = (cx - center) / lw
                    estimated = true
                }
            }

            val lineColor = Scalar(255.0, 200.0, 0.0, 255.0)
            if (hasL) {
                Imgproc.line(
                    rgba, Point(xAt(left, yBottom), yBottom),
                    Point(xAt(left, yTop), yTop), lineColor, 5
                )
            }
            if (hasR) {
                Imgproc.line(
                    rgba, Point(xAt(right, yBottom), yBottom),
                    Point(xAt(right, yTop), yTop), lineColor, 5
                )
            }

            Imgproc.polylines(rgba, listOf(roi), true, Scalar(255.0, 255.0, 0.0, 120.0), 1)

            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, out)
            return Result(
                out, hasL, hasR, offset,
                if (hasL) doubleArrayOf(left.m, left.b) else null,
                if (hasR) doubleArrayOf(right.m, right.b) else null,
                estimated
            )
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
