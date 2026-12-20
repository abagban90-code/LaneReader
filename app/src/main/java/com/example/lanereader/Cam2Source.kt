package com.example.lanereader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Display
import java.io.ByteArrayOutputStream

/**
 * باز کردن مستقیم دوربین با Camera2 (وقتی CameraX دوربین‌ها رو قبول نمی‌کنه،
 * مثل بعضی هد یونیت‌های ماشین).
 */
class Cam2Source(private val ctx: Context) {

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    /** چرخش دستی اضافه (۰، ۹۰، ۱۸۰، ۲۷۰) */
    @Volatile var extraRotation = 0

    private fun manager() = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    fun ids(): List<String> = try {
        manager().cameraIdList.toList()
    } catch (e: Exception) {
        emptyList()
    }

    /** توضیح کوتاه هر دوربین برای نمایش، مثلاً "0:ext" */
    fun describe(id: String): String {
        return try {
            val f = manager().getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            val n = when (f) {
                CameraCharacteristics.LENS_FACING_FRONT -> "front"
                CameraCharacteristics.LENS_FACING_BACK -> "back"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                else -> "other"
            }
            "$id:$n"
        } catch (e: Exception) {
            "$id:?"
        }
    }

    private fun pickAuto(cm: CameraManager): String? {
        val all = try { cm.cameraIdList.toList() } catch (e: Exception) { emptyList() }
        for (id in all) {
            try {
                val f = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                if (f == CameraCharacteristics.LENS_FACING_BACK) return id
            } catch (_: Exception) {
            }
        }
        return all.firstOrNull()
    }

    private fun displayDegrees(): Int {
        return try {
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val d = dm.getDisplay(Display.DEFAULT_DISPLAY)
            when (d.rotation) {
                android.view.Surface.ROTATION_90 -> 90
                android.view.Surface.ROTATION_180 -> 180
                android.view.Surface.ROTATION_270 -> 270
                else -> 0
            }
        } catch (e: Exception) {
            0
        }
    }

    @SuppressLint("MissingPermission")
    fun start(id: String?, onFrame: (Bitmap) -> Unit, onStatus: (String) -> Unit) {
        stop()
        val cm = manager()
        val camId = id ?: pickAuto(cm)
        if (camId == null) {
            onStatus("Camera2: no cameras found")
            return
        }
        try {
            val chars = cm.getCameraCharacteristics(camId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            if (sizes == null || sizes.isEmpty()) {
                onStatus("Camera2 id $camId: no YUV output")
                return
            }
            val size = sizes.filter { it.width <= 1280 && it.height <= 720 }
                .maxByOrNull { it.width * it.height }
                ?: sizes.minByOrNull { it.width * it.height }!!
            val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            val front = facing == CameraCharacteristics.LENS_FACING_FRONT

            val ht = HandlerThread("cam2")
            ht.start()
            thread = ht
            val hd = Handler(ht.looper)
            handler = hd

            val rd = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            reader = rd
            rd.setOnImageAvailableListener({ r ->
                val img = try { r.acquireLatestImage() } catch (e: Exception) { null }
                if (img != null) {
                    try {
                        var bmp = yuvToBitmap(img)
                        val disp = displayDegrees()
                        val base = if (front) (sensor + disp) % 360 else (sensor - disp + 360) % 360
                        val rot = (base + extraRotation) % 360
                        if (rot != 0) {
                            val m = Matrix()
                            m.postRotate(rot.toFloat())
                            val rb = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                            bmp.recycle()
                            bmp = rb
                        }
                        onFrame(bmp)
                    } catch (e: Exception) {
                        Log.e(TAG, "frame failed", e)
                    } finally {
                        img.close()
                    }
                }
            }, hd)

            onStatus("Camera2 opening id $camId (${size.width}x${size.height})")
            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    try {
                        val surface = rd.surface
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    session = s
                                    try {
                                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                        req.addTarget(surface)
                                        s.setRepeatingRequest(req.build(), null, hd)
                                        onStatus("Camera2 running: id $camId (${size.width}x${size.height})")
                                    } catch (e: Exception) {
                                        onStatus("Camera2 id $camId request failed: ${e.message}")
                                    }
                                }

                                override fun onConfigureFailed(s: CameraCaptureSession) {
                                    onStatus("Camera2 id $camId: session config failed")
                                }
                            },
                            hd
                        )
                    } catch (e: Exception) {
                        onStatus("Camera2 id $camId session error: ${e.message}")
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    onStatus("Camera2 id $camId disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    onStatus("Camera2 id $camId error code $error")
                }
            }, hd)
        } catch (e: CameraAccessException) {
            onStatus("Camera2 id $camId access error: ${e.message}")
        } catch (e: Exception) {
            onStatus("Camera2 id $camId failed: ${e.message}")
        }
    }

    fun stop() {
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { thread?.quitSafely() } catch (_: Exception) {}
        session = null
        device = null
        reader = null
        thread = null
        handler = null
    }

    private fun yuvToBitmap(img: Image): Bitmap {
        val w = img.width
        val h = img.height
        val yP = img.planes[0]
        val uP = img.planes[1]
        val vP = img.planes[2]
        val nv = ByteArray(w * h * 3 / 2)
        val yBuf = yP.buffer
        var pos = 0
        for (row in 0 until h) {
            yBuf.position(row * yP.rowStride)
            yBuf.get(nv, pos, w)
            pos += w
        }
        val uBuf = uP.buffer
        val vBuf = vP.buffer
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                val vi = row * vP.rowStride + col * vP.pixelStride
                val ui = row * uP.rowStride + col * uP.pixelStride
                nv[pos++] = vBuf.get(vi)
                nv[pos++] = uBuf.get(ui)
            }
        }
        val yuv = YuvImage(nv, ImageFormat.NV21, w, h, null)
        val out = ByteArrayOutputStream()
        yuv.compressToJpeg(Rect(0, 0, w, h), 85, out)
        val b = out.toByteArray()
        return BitmapFactory.decodeByteArray(b, 0, b.size)
    }

    companion object {
        private const val TAG = "Cam2Source"
    }
}
