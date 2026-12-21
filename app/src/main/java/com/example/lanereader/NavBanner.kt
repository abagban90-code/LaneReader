package com.example.lanereader

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** کادر پیچ بعدی: فلش + فاصله + متن. از NavState می‌خونه. */
class NavBanner(context: Context, private val s: Float = 1f) : LinearLayout(context) {

    private val iconView = ImageView(context)
    private val titleView = TextView(context)
    private val textView = TextView(context)

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density * s).toInt()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8f), dp(6f), dp(14f), dp(6f))
        background = GradientDrawable().apply {
            setColor(0xE6101418.toInt())
            cornerRadius = dp(12f).toFloat()
            setStroke(2, 0x88F4B042.toInt())
        }

        iconView.scaleType = ImageView.ScaleType.FIT_CENTER
        addView(iconView, LayoutParams(dp(56f), dp(56f)))

        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(8f), 0, 0, 0)
        }
        titleView.textSize = 24f * s
        titleView.setTextColor(0xFFF4B042.toInt())
        titleView.typeface = Typeface.DEFAULT_BOLD
        titleView.maxLines = 1
        textView.textSize = 14f * s
        textView.setTextColor(Color.WHITE)
        textView.maxLines = 2
        textView.ellipsize = TextUtils.TruncateAt.END
        col.addView(titleView)
        col.addView(textView)
        addView(col, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        visibility = View.GONE
    }

    /** هر ثانیه صدا زده می‌شه. */
    fun refresh() {
        if (!NavState.active) {
            if (visibility != View.GONE) visibility = View.GONE
            return
        }
        val ic = NavState.icon
        if (ic != null) {
            iconView.setImageBitmap(ic)
            iconView.visibility = View.VISIBLE
        } else {
            iconView.visibility = View.GONE
        }
        val t = NavState.title
        val x = NavState.text
        titleView.text = if (t.isNotBlank()) t else x
        textView.text = if (t.isNotBlank()) x else ""
        textView.visibility = if (textView.text.isBlank()) View.GONE else View.VISIBLE
        visibility = View.VISIBLE
    }
}
