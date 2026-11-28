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

class LaneDetector {

    data class Result(
        val bitmap: Bitmap,
        val hasLeft: Boolean,
        val hasRight: Boolean,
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

    private val roiTopRatio = 0.60
    private val cannyLow = 50.0
    private val cannyHigh = 150.0
    private val houghThreshold = 25
    private val houghMinLength = 30.0
    private val houghMaxGap = 20.0
    private val minAbsSlope = 0.4
    private val maxAbsSlope = 3.0

    @Synchronized
    fun reset() {
        left.m = Double.NaN; left.miss = 0
        right.m = Double.NaN; right.miss = 0
    }

    @Synchronized
    fun process(src: Bitmap): Result {
        val w = src.width
        val h = src.height

        val rgba = Mat()
        val gray = Mat()
        val edges = Mat()
        val mask = Mat.zeros(h, w, CvType.CV_8UC1)
        val masked = Mat()
        val lines = Mat()
        val overlay = Mat()

        try {
            Utils.bitmapToMat(src, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
            Imgproc.Canny(gray, edges, cannyLow, cannyHigh)

            val yBottom = h.toDouble()
            val yTop = h * roiTopRatio
            val roi = MatOfPoint(
                Point(w * 0.02, yBottom),
                Point(w * 0.42, yTop),
                Point(w * 0.58, yTop),
                Point(w * 0.98, yBottom)
            )
            Imgproc.fillPoly(mask, listOf(roi), Scalar(255.0))
            Core.bitwise_and(edges, mask, masked)

            Imgproc.HoughLinesP(
                masked, lines, 1.0, Math.PI / 180.0,
                houghThreshold, houghMinLength, houghMaxGap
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
                val cx = (x1 + x2) / 2.0
                if (m < 0 && cx < w / 2.0) {
                    lM += m * len; lB += b * len; lW += len
                } else if (m > 0 && cx > w / 2.0) {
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
                    offset = (w / 2.0 - (xl + xr) / 2.0) / laneW
                }

                rgba.copyTo(overlay)
                val poly = MatOfPoint(
                    Point(xl, yBottom), Point(xAt(left, yTop), yTop),
                    Point(xAt(right, yTop), yTop), Point(xr, yBottom)
                )
                Imgproc.fillPoly(overlay, listOf(poly), Scalar(0.0, 255.0, 0.0, 255.0))
                Core.addWeighted(overlay, 0.35, rgba, 0.65, 0.0, rgba)
                poly.release()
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

            Imgproc.polylines(rgba, listOf(roi), true, Scalar(255.0, 255.0, 0.0, 120.0), 1)
            roi.release()

            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, out)
            return Result(out, hasL, hasR, offset)
        } finally {
            rgba.release(); gray.release(); edges.release(); mask.release()
            masked.release(); lines.release(); overlay.release()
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
