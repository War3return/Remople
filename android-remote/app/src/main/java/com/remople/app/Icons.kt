package com.remople.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/** 원격 화면 옆 버튼 줄과 툴 패널에 쓰는 선 아이콘. 24×24 칸 기준 좌표로 그린다. */
enum class Icon {
    GRID, BACK, HOME, RECENT, KEYBOARD_DOWN, WIFI,
    CAMERA, UPLOAD, VOL_UP, VOL_DOWN, KEYBOARD, SWAP, PIP,
    SOUND_ON, SOUND_OFF, QUALITY, BATTERY, STATS, HIDE, EXIT, JOYSTICK, ADJUST, KEYCAP,
    /** 첫 화면 아래 탭 줄: 화면 목록 / 설정 */
    SCREENS, SETTINGS,
}

class IconView(context: Context, icon: Icon, color: Int) : View(context) {
    var icon: Icon = icon
        set(v) { field = v; invalidate() }
    var color: Int = color
        set(v) { field = v; invalidate() }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.8f
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        textSize = 6.6f
    }
    private val path = Path()
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val w = width - paddingLeft - paddingRight
        val h = height - paddingTop - paddingBottom
        val s = minOf(w, h) / 24f
        if (s <= 0) return
        stroke.color = color; fill.color = color; text.color = color
        c.save()
        c.translate(paddingLeft + (w - 24 * s) / 2, paddingTop + (h - 24 * s) / 2)
        c.scale(s, s)
        drawIcon(c)
        c.restore()
    }

    private fun line(c: Canvas, vararg p: Float) {
        path.reset()
        path.moveTo(p[0], p[1])
        var i = 2
        while (i < p.size) { path.lineTo(p[i], p[i + 1]); i += 2 }
        c.drawPath(path, stroke)
    }

    private fun rect(c: Canvas, l: Float, t: Float, rt: Float, b: Float, radius: Float, paint: Paint = stroke) {
        r.set(l, t, rt, b); c.drawRoundRect(r, radius, radius, paint)
    }

    private fun arc(c: Canvas, cx: Float, cy: Float, radius: Float, start: Float, sweep: Float) {
        r.set(cx - radius, cy - radius, cx + radius, cy + radius); c.drawArc(r, start, sweep, false, stroke)
    }

    private fun speaker(c: Canvas) {
        path.reset()
        path.moveTo(3.5f, 9.5f); path.lineTo(7f, 9.5f); path.lineTo(11.5f, 5.5f)
        path.lineTo(11.5f, 18.5f); path.lineTo(7f, 14.5f); path.lineTo(3.5f, 14.5f); path.close()
        c.drawPath(path, stroke)
    }

    private fun drawIcon(c: Canvas) {
        when (icon) {
            Icon.GRID -> {
                rect(c, 4f, 4f, 10.5f, 10.5f, 1.6f); rect(c, 13.5f, 4f, 20f, 10.5f, 1.6f)
                rect(c, 4f, 13.5f, 10.5f, 20f, 1.6f); rect(c, 13.5f, 13.5f, 20f, 20f, 1.6f)
            }
            Icon.BACK -> { path.reset(); path.moveTo(16.5f, 5f); path.lineTo(7f, 12f); path.lineTo(16.5f, 19f); path.close(); c.drawPath(path, stroke) }
            Icon.HOME -> c.drawCircle(12f, 12f, 7f, stroke)
            Icon.RECENT -> rect(c, 5.5f, 5.5f, 18.5f, 18.5f, 1.8f)
            Icon.KEYBOARD_DOWN -> line(c, 6f, 9f, 12f, 15f, 18f, 9f)
            Icon.WIFI -> {
                arc(c, 12f, 19f, 4f, 225f, 90f); arc(c, 12f, 19f, 8.5f, 225f, 90f); arc(c, 12f, 19f, 13f, 225f, 90f)
                c.drawCircle(12f, 19f, 1.3f, fill)
            }
            Icon.CAMERA -> {
                rect(c, 3f, 7f, 21f, 19f, 2.2f)
                line(c, 8f, 7f, 9.5f, 4.5f, 14.5f, 4.5f, 16f, 7f)
                c.drawCircle(12f, 13f, 3.4f, stroke)
            }
            Icon.UPLOAD -> {
                line(c, 12f, 15f, 12f, 4f); line(c, 7.5f, 8.5f, 12f, 4f, 16.5f, 8.5f)
                line(c, 4f, 14f, 4f, 19.5f, 20f, 19.5f, 20f, 14f)
            }
            Icon.VOL_UP -> { speaker(c); line(c, 15f, 12f, 20.5f, 12f); line(c, 17.75f, 9.25f, 17.75f, 14.75f) }
            Icon.VOL_DOWN -> { speaker(c); line(c, 15f, 12f, 20.5f, 12f) }
            Icon.SOUND_ON -> { speaker(c); arc(c, 11.5f, 12f, 4f, -45f, 90f); arc(c, 11.5f, 12f, 8f, -50f, 100f) }
            Icon.SOUND_OFF -> { speaker(c); line(c, 15.5f, 9.5f, 20.5f, 14.5f); line(c, 20.5f, 9.5f, 15.5f, 14.5f) }
            Icon.KEYBOARD -> {
                rect(c, 2.5f, 6f, 21.5f, 18f, 2f)
                for (x in floatArrayOf(6.5f, 10f, 13.5f, 17f)) { c.drawCircle(x, 9.6f, 0.9f, fill); c.drawCircle(x, 12.4f, 0.9f, fill) }
                line(c, 8.5f, 15.2f, 15.5f, 15.2f)
            }
            Icon.SWAP -> {
                line(c, 5f, 8.5f, 18.5f, 8.5f); line(c, 15f, 5f, 18.5f, 8.5f, 15f, 12f)
                line(c, 19f, 15.5f, 5.5f, 15.5f); line(c, 9f, 12f, 5.5f, 15.5f, 9f, 19f)
            }
            Icon.PIP -> {
                rect(c, 3f, 5f, 21f, 19f, 2f)
                fill.alpha = 110; rect(c, 12f, 11.5f, 18.5f, 16.5f, 1f, fill); fill.alpha = 255
                rect(c, 12f, 11.5f, 18.5f, 16.5f, 1f)
            }
            Icon.QUALITY -> { rect(c, 3f, 6f, 21f, 18f, 2.2f); c.drawText("HD", 12f, 14.4f, text) }
            Icon.BATTERY -> {
                rect(c, 3f, 8f, 18.5f, 16f, 1.8f)
                rect(c, 19.3f, 10.5f, 21f, 13.5f, 0.6f, fill)
                rect(c, 5.2f, 10.2f, 10.5f, 13.8f, 0.6f, fill)
            }
            Icon.STATS -> {
                stroke.strokeWidth = 2.4f
                line(c, 5.5f, 19f, 5.5f, 15f); line(c, 10f, 19f, 10f, 11.5f); line(c, 14.5f, 19f, 14.5f, 8f); line(c, 19f, 19f, 19f, 4.5f)
                stroke.strokeWidth = 1.8f
            }
            Icon.HIDE -> {
                rect(c, 3f, 5f, 21f, 19f, 2f)
                line(c, 15.5f, 5f, 15.5f, 19f)
                line(c, 8.5f, 9.5f, 11f, 12f, 8.5f, 14.5f)
            }
            Icon.EXIT -> {
                line(c, 10.5f, 4f, 5f, 4f, 5f, 20f, 10.5f, 20f)
                line(c, 10f, 12f, 20.5f, 12f); line(c, 17f, 8.5f, 20.5f, 12f, 17f, 15.5f)
            }
            Icon.JOYSTICK -> {
                c.drawCircle(12f, 12f, 8.8f, stroke)
                c.drawCircle(12f, 12f, 3.2f, fill)
            }
            Icon.KEYCAP -> {
                // 키보드 키 하나: 키 모양 안에 글자 A
                rect(c, 3.5f, 3.5f, 20.5f, 20.5f, 4f)
                line(c, 8.5f, 16.5f, 12f, 7.5f, 15.5f, 16.5f); line(c, 9.9f, 13.3f, 14.1f, 13.3f)
            }
            Icon.ADJUST -> {
                // 네 방향 화살표: 옮기기·크기 조절
                line(c, 12f, 3.5f, 12f, 20.5f); line(c, 3.5f, 12f, 20.5f, 12f)
                line(c, 9.5f, 6f, 12f, 3.5f, 14.5f, 6f); line(c, 9.5f, 18f, 12f, 20.5f, 14.5f, 18f)
                line(c, 6f, 9.5f, 3.5f, 12f, 6f, 14.5f); line(c, 18f, 9.5f, 20.5f, 12f, 18f, 14.5f)
            }
            Icon.SCREENS -> {
                // 받침대 달린 화면
                rect(c, 3f, 4.5f, 21f, 16.5f, 2.2f)
                line(c, 12f, 16.5f, 12f, 20f); line(c, 8.5f, 20f, 15.5f, 20f)
            }
            Icon.SETTINGS -> {
                // 조절 막대 세 줄
                line(c, 4f, 7f, 20f, 7f); line(c, 4f, 12f, 20f, 12f); line(c, 4f, 17f, 20f, 17f)
                c.drawCircle(15.5f, 7f, 2.3f, fill); c.drawCircle(8.5f, 12f, 2.3f, fill); c.drawCircle(14f, 17f, 2.3f, fill)
            }
        }
    }
}
