package com.remople.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView

/** 화면 코드에서 같이 쓰는 색과 작은 도우미들. 레이아웃 XML 없이 코드로 화면을 만든다. */
object C {
    val bg = Color.parseColor("#16171B")
    val panel = Color.parseColor("#1E1F25")
    val line = Color.parseColor("#2C2E36")
    val text = Color.parseColor("#ECEDF2")
    val sub = Color.parseColor("#8E909C")
    val accent = Color.parseColor("#4F8CFF")
    val ok = Color.parseColor("#3DD68C")
    val off = Color.parseColor("#4A4C57")
    val danger = Color.parseColor("#FF6B6B")
}

fun Context.dp(v: Number): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun Context.rounded(color: Int, radiusDp: Number, stroke: Int? = null): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

fun Context.label(text: String, sizeSp: Float = 15f, color: Int = C.text, bold: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

/** 둥근 버튼. primary면 파란 바탕. */
fun Context.button(text: String, primary: Boolean = false, onClick: () -> Unit): TextView =
    label(text, 15f, if (primary) Color.WHITE else C.text, bold = primary).apply {
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = if (primary) rounded(C.accent, 10) else rounded(C.panel, 10, C.line)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }
