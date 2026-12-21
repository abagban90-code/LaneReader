package com.example.lanereader

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/** آخرین اطلاعات پیچ بعدی که از اعلان مسیریاب خونده شده. */
object NavState {
    @Volatile var active = false
    @Volatile var title = ""
    @Volatile var text = ""
    @Volatile var sub = ""
    @Volatile var icon: Bitmap? = null
    @Volatile var key: String? = null

    fun clear() {
        active = false
        title = ""
        text = ""
        sub = ""
        icon = null
        key = null
    }
}

/**
 * اعلان‌های مسیریاب (گوگل مپ، نشان، بلد، ویز و ...) رو می‌خونه.
 * نیاز به مجوز «Notification access» داره (دکمه Nav توی برنامه).
 */
class NavListener : NotificationListenerService() {

    override fun onListenerConnected() {
        try {
            activeNotifications?.forEach { handle(it) }
        } catch (e: Exception) {
            Log.e(TAG, "initial scan failed", e)
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        handle(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.key == NavState.key) NavState.clear()
    }

    private fun isNavigation(pkg: String, n: Notification): Boolean {
        if (n.category == Notification.CATEGORY_NAVIGATION) return true
        val p = pkg.lowercase()
        val known = KEYS.any { p.contains(it) }
        val ongoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0
        return known && ongoing
    }

    private fun handle(sbn: StatusBarNotification) {
        try {
            if (sbn.packageName == packageName) return
            val n = sbn.notification ?: return
            if (!isNavigation(sbn.packageName, n)) return
            val ex = n.extras
            val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val text = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
            val sub = ex.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
            if (title.isBlank() && text.isBlank()) return
            NavState.title = title
            NavState.text = text
            NavState.sub = sub
            NavState.icon = loadIcon(n)
            NavState.key = sbn.key
            NavState.active = true
        } catch (e: Exception) {
            Log.e(TAG, "notification read failed", e)
        }
    }

    private fun toBitmap(d: Drawable): Bitmap {
        val w = if (d.intrinsicWidth > 0) d.intrinsicWidth else 96
        val h = if (d.intrinsicHeight > 0) d.intrinsicHeight else 96
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        d.setBounds(0, 0, w, h)
        d.draw(c)
        return b
    }

    private fun loadIcon(n: Notification): Bitmap? {
        return try {
            val large = n.getLargeIcon()?.loadDrawable(this)
            if (large != null) {
                toBitmap(large)
            } else {
                val small = n.smallIcon?.loadDrawable(this)
                small?.let {
                    it.setTint(Color.WHITE)
                    toBitmap(it)
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "NavListener"
        private val KEYS = listOf(
            "neshan", "balad", "waze", "com.google.android.apps.maps",
            "navigator", "navigation"
        )
    }
}
