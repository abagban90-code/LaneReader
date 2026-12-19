package com.example.lanereader

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/**
 * بررسی اینکه ضبط چه چیزهایی از ورودی تصویر (AUX/AV/USB) به برنامه‌ها نشون می‌ده.
 * فقط می‌خونه و هیچ چیزی رو تغییر نمی‌ده.
 */
class ProbeActivity : Activity() {

    private lateinit var reportView: TextView
    private var report = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        val pad = (12 * d).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(pad, pad, pad, pad)
        }
        root.addView(TextView(this).apply {
            text = "AUX Probe"
            textSize = 20f
            setTextColor(Color.WHITE)
        })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "Run again"
            isAllCaps = false
            setOnClickListener { run() }
        })
        row.addView(Button(this).apply {
            text = "Copy report"
            isAllCaps = false
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("report", report))
                Toast.makeText(this@ProbeActivity, "Copied", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(row)

        reportView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFB0FFB0.toInt())
            setTextIsSelectable(true)
            text = "Working..."
        }
        val scroll = ScrollView(this)
        scroll.addView(reportView)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)
        run()
    }

    private fun run() {
        reportView.text = "Working..."
        thread(name = "probe") {
            val r = try {
                buildReport()
            } catch (e: Throwable) {
                "Report failed: ${e.message}"
            }
            report = r
            runOnUiThread { reportView.text = r }
        }
    }

    private fun buildReport(): String {
        val sb = StringBuilder()
        fun h(t: String) {
            sb.append("\n== ").append(t).append(" ==\n")
        }

        h("DEVICE")
        sb.append("manufacturer=${Build.MANUFACTURER}\n")
        sb.append("brand=${Build.BRAND}\n")
        sb.append("model=${Build.MODEL}\n")
        sb.append("device=${Build.DEVICE}\n")
        sb.append("product=${Build.PRODUCT}\n")
        sb.append("board=${Build.BOARD}\n")
        sb.append("hardware=${Build.HARDWARE}\n")
        sb.append("android=${Build.VERSION.RELEASE} (sdk ${Build.VERSION.SDK_INT})\n")
        sb.append("display=${Build.DISPLAY}\n")

        h("CAMERA2 (Android cameras)")
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = cm.cameraIdList
            sb.append("count=${ids.size}\n")
            for (id in ids) {
                val c = cm.getCameraCharacteristics(id)
                sb.append("id=$id facing=${c.get(CameraCharacteristics.LENS_FACING)}\n")
            }
        } catch (e: Exception) {
            sb.append("error: ${e.message}\n")
        }

        h("FEATURES")
        val pm = packageManager
        val wanted = listOf(
            PackageManager.FEATURE_CAMERA,
            PackageManager.FEATURE_CAMERA_ANY,
            PackageManager.FEATURE_CAMERA_EXTERNAL,
            PackageManager.FEATURE_USB_HOST,
            PackageManager.FEATURE_USB_ACCESSORY,
            PackageManager.FEATURE_LIVE_TV
        )
        for (f in wanted) sb.append("$f = ${pm.hasSystemFeature(f)}\n")
        val extra = pm.systemAvailableFeatures.mapNotNull { it.name }
            .filter { n ->
                val l = n.lowercase()
                l.contains("camera") || l.contains("usb") || l.contains("tv") || l.contains("video")
            }.sorted()
        for (n in extra) sb.append("feature: $n\n")

        h("USB DEVICES (plug a USB camera / capture card first)")
        try {
            val um = getSystemService(Context.USB_SERVICE) as UsbManager
            sb.append("count=${um.deviceList.size}\n")
            for (dev in um.deviceList.values) {
                sb.append(
                    "${dev.deviceName} vid=%04x pid=%04x class=${dev.deviceClass}\n"
                        .format(dev.vendorId, dev.productId)
                )
                for (i in 0 until dev.interfaceCount) {
                    sb.append("   interface $i class=${dev.getInterface(i).interfaceClass}\n")
                }
            }
            sb.append("(class 14 = video device / UVC)\n")
        } catch (e: Exception) {
            sb.append("error: ${e.message}\n")
        }

        h("/dev video-related nodes")
        val names = File("/dev").list()
        if (names == null) {
            sb.append("cannot list /dev (blocked)\n")
        } else {
            val keys = listOf("video", "media", "v4l", "cvbs", "avin", "tvin", "vbi", "cam")
            val found = names.filter { n -> keys.any { n.lowercase().contains(it) } }.sorted()
            if (found.isEmpty()) sb.append("none found\n")
            for (n in found) {
                val f = File("/dev/$n")
                sb.append("$n read=${f.canRead()} write=${f.canWrite()}\n")
            }
        }

        h("SYSTEM PROPERTIES (filtered)")
        try {
            val p = Runtime.getRuntime().exec("getprop")
            val lines = p.inputStream.bufferedReader().readLines()
            val keys = listOf(
                "ro.product.", "ro.board", "ro.hardware", "ro.build.display",
                "camera", "avin", "cvbs", "tvin", "ahd", "aux", "mcu", "platform"
            )
            val skip = listOf("serial", "imei", "iccid", "mac", "address", "wifi", "phone")
            var n = 0
            for (line in lines) {
                val l = line.lowercase()
                if (keys.any { l.contains(it) } && skip.none { l.contains(it) }) {
                    sb.append(line).append('\n')
                    if (++n >= 80) break
                }
            }
        } catch (e: Exception) {
            sb.append("error: ${e.message}\n")
        }

        h("INSTALLED APPS that look video/AV related")
        try {
            val kws = listOf(
                "avin", "aux", "tv", "cvbs", "camera", "video", "ahd", "dvr",
                "record", "mcu", "factory", "backcar", "reverse", "canbus", "cam"
            )
            val pkgs = pm.getInstalledApplications(0).map { it.packageName }
                .filter { p -> kws.any { p.lowercase().contains(it) } }
                .sorted()
            for (p in pkgs.take(120)) sb.append(p).append('\n')
            if (pkgs.isEmpty()) sb.append("none\n")
        } catch (e: Exception) {
            sb.append("error: ${e.message}\n")
        }

        return sb.toString()
    }
}