package com.remople.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView

/**
 * 화면 코드에서 같이 쓰는 색과 작은 도우미들. 레이아웃 XML 없이 코드로 화면을 만든다.
 * 색은 로고에서 가져왔다: 검푸른 바탕 위의 민트~청록. (res/values/themes.xml의 색과 같아야 한다)
 */
object C {
    /** 로고의 바탕색. 앱 아이콘 바탕과 같아서 머리의 심볼이 바탕에 그대로 녹는다. */
    val bg = Color.parseColor("#050A12")
    val panel = Color.parseColor("#0D1520")
    val line = Color.parseColor("#1C2836")
    val text = Color.parseColor("#EAF2F0")
    val sub = Color.parseColor("#8493A0")
    /** 로고의 민트. 고른 것·켜진 것·누를 수 있는 글자에 쓴다. */
    val accent = Color.parseColor("#3BE0A6")
    /** 로고의 접힌 안쪽 청록. 주 버튼 그라데이션의 어두운 끝. */
    val accentDeep = Color.parseColor("#10A68F")
    /** 민트를 바탕에 옅게 깐 색 (고른 칩의 바탕). */
    val accentSoft = Color.parseColor("#0C2A27")
    /** 민트 위에 올리는 글자색. 민트가 밝아서 흰 글자는 잘 안 읽힌다. */
    val onAccent = Color.parseColor("#03231C")
    val ok = accent
    /** 켜지는 중·연결이 조금 느림. */
    val warn = Color.parseColor("#FFC43D")
    val off = Color.parseColor("#3A4654")
    val danger = Color.parseColor("#FF6B6B")
    /** 화면 그림 위에 얹는 이름표의 반투명 바탕. */
    val shade = Color.argb(200, 5, 10, 18)
}

fun Context.dp(v: Number): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun Context.rounded(color: Int, radiusDp: Number, stroke: Int? = null): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

/** 로고의 민트→청록 그라데이션. 주 버튼에만 쓴다 (여기저기 쓰면 버튼이 눈에 안 띈다). */
fun Context.brand(radiusDp: Number): GradientDrawable =
    GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.parseColor("#5CF0B4"), C.accentDeep)).apply {
        cornerRadius = dp(radiusDp).toFloat()
    }

/** 누르면 물결이 번지는 바탕. shape는 평소 모양, 물결도 같은 둥글기 안에서만 번진다. */
fun Context.pressable(shape: Drawable, radiusDp: Number, onDark: Boolean = true): RippleDrawable =
    RippleDrawable(
        ColorStateList.valueOf(if (onDark) Color.argb(46, 255, 255, 255) else Color.argb(50, 0, 0, 0)),
        shape, rounded(Color.WHITE, radiusDp),
    )

fun Context.label(text: String, sizeSp: Float = 15f, color: Int = C.text, bold: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

/** 둥근 버튼. primary면 로고 그라데이션 바탕에 어두운 글자. */
fun Context.button(text: String, primary: Boolean = false, onClick: () -> Unit): TextView =
    label(text, 15f, if (primary) C.onAccent else C.text, bold = primary).apply {
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(11), dp(18), dp(11))
        background = if (primary) pressable(brand(12), 12, onDark = false) else pressable(rounded(C.panel, 12, C.line), 12)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }
