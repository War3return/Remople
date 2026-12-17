package com.remople.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.hypot

/**
 * 폰 화면에 올릴 수 있는 PC 키보드 키들.
 * name은 PC에 보내는 이름(PC의 WindowTarget.HoldKeys와 같아야 한다), label은 버튼에 적는 글자.
 */
object PcKeys {
    class Key(val name: String, val label: String)
    class Group(val title: String, val keys: List<Key>)

    private fun same(names: String) = names.map { Key(it.toString(), it.toString()) }

    val groups: List<Group> = listOf(
        Group("자주 쓰는 키", listOf(
            Key("Alt", "Alt"), Key("Ctrl", "Ctrl"), Key("Shift", "Shift"), Key("Space", "Space"),
            Key("Enter", "Enter"), Key("Esc", "Esc"), Key("Tab", "Tab"), Key("Backspace", "⌫"),
        )),
        Group("숫자", same("1234567890")),
        Group("기능 키", (1..12).map { Key("F$it", "F$it") }),
        Group("글자", same("ABCDEFGHIJKLMNOPQRSTUVWXYZ")),
        Group("그 밖의 키", listOf(
            Key("Insert", "Ins"), Key("Delete", "Del"), Key("Home", "Home"), Key("End", "End"),
            Key("PageUp", "PgUp"), Key("PageDown", "PgDn"),
            Key("Left", "←"), Key("Up", "↑"), Key("Down", "↓"), Key("Right", "→"),
            Key("Backquote", "`"), Key("Minus", "-"), Key("Equal", "="), Key("BracketLeft", "["), Key("BracketRight", "]"),
            Key("Backslash", "\\"), Key("Semicolon", ";"), Key("Quote", "'"), Key("Comma", ","), Key("Period", "."), Key("Slash", "/"),
        )),
    )

    private val labels = groups.flatMap { it.keys }.associate { it.name to it.label }

    fun known(name: String) = name in labels
    fun label(name: String) = labels[name] ?: name
}

/**
 * 원격 화면 위에 띄우는 키 버튼 하나. 누르고 있는 동안 그 키가 PC에서 눌려 있고, 손을 떼면 떼진다.
 * 조절 모드([editing])에서는 키를 보내지 않는다: 끌면 자리가 옮겨지고, 그냥 누르면 바꾸거나 지울지 묻는다.
 *
 * @param onKey 키를 누르거나(true) 뗄 때(false).
 * @param onDrag 자리를 옮기는 중: 손가락이 움직인 만큼(px). 손을 떼면 done=true로 한 번 더 온다.
 * @param onPick 조절 모드에서 끌지 않고 눌렀다 뗐을 때.
 */
@SuppressLint("ViewConstructor")
class KeyButtonView(
    context: Context,
    name: String,
    private val onKey: (name: String, down: Boolean) -> Unit,
    private val onDrag: (view: KeyButtonView, dx: Float, dy: Float, done: Boolean) -> Unit,
    private val onPick: (view: KeyButtonView) -> Unit,
) : View(context) {
    private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(4f, 0f, 1f, Color.argb(160, 0, 0, 0))
    }
    private var dashFor = 0
    private var dash: DashPathEffect? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    /** PC에 보내는 키 이름 (PcKeys). 누르고 있는 중에 바꾸지 않는다. */
    var name = name
        set(v) {
            release()
            field = v
            label = PcKeys.label(v)
            contentDescription = "키 버튼 $label"
            invalidate()
        }
    private var label = PcKeys.label(name)

    /** 버튼 가운데의 자리: 보이는 화면의 가로·세로를 0~1로 본 값. */
    var posX = 0.5f
    var posY = 0.5f

    private var held = false       // 지금 이 키를 누르고 있는지
    private var pointer = -1       // 버튼을 잡은 손가락 (MotionEvent 포인터 id)
    private var moved = false      // 조절 모드: 끌기 시작했는지
    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f

    /** 조절 모드. 켜면 눌려 있던 키를 뗀다. */
    var editing = false
        set(v) {
            if (field == v) return
            field = v
            moved = false
            if (v) release()
            invalidate()
        }

    init { contentDescription = "키 버튼 $label" }

    private val cx get() = width / 2f
    private val cy get() = height / 2f
    private val radius get() = width * 0.46f

    /** 손을 뗀 것처럼 키를 뗀다 (버튼을 숨기거나 지울 때). */
    fun release() {
        if (held) onKey(name, false)
        reset()
    }

    /** 연결이 끊겼을 때: PC가 키를 이미 뗐으니 알리지 않고 상태만 비운다. */
    fun reset() {
        held = false
        pointer = -1
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (editing) {
                    moved = false
                    downRawX = e.rawX; downRawY = e.rawY
                    lastRawX = e.rawX; lastRawY = e.rawY
                    return true
                }
                // 원 밖(네 구석)은 버튼이 아니다: 뒤의 게임 화면이 터치를 받게 넘긴다
                if (hypot(e.x - cx, e.y - cy) > radius) return false
                pointer = e.getPointerId(0)
                held = true
                onKey(name, true)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (editing) {
                if (!moved && hypot(e.rawX - downRawX, e.rawY - downRawY) > slop) moved = true
                if (moved) onDrag(this, e.rawX - lastRawX, e.rawY - lastRawY, false)
                lastRawX = e.rawX; lastRawY = e.rawY
            }
            MotionEvent.ACTION_POINTER_UP -> if (!editing && e.getPointerId(e.actionIndex) == pointer) release()
            MotionEvent.ACTION_UP -> when {
                !editing -> release()
                moved -> { moved = false; onDrag(this, 0f, 0f, true) }
                else -> onPick(this)
            }
            MotionEvent.ACTION_CANCEL -> when {
                !editing -> release()
                moved -> { moved = false; onDrag(this, 0f, 0f, true) }
            }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        val r = radius
        if (r <= 0) return
        base.color = if (held) Color.argb(150, 59, 224, 166) else Color.argb(80, 16, 18, 24)
        ring.color = if (editing) Color.argb(230, 255, 255, 255) else Color.argb(150, 255, 255, 255)
        ring.strokeWidth = width * 0.03f
        if (editing) {
            if (dashFor != width) {
                dashFor = width
                dash = DashPathEffect(floatArrayOf(width * 0.12f, width * 0.08f), 0f)
            }
            ring.pathEffect = dash
        } else ring.pathEffect = null
        c.drawCircle(cx, cy, r, base)
        c.drawCircle(cx, cy, r - ring.strokeWidth / 2f, ring)

        // 글자가 길수록 작게 써서 원 안에 들어가게 한다
        text.textSize = width * when (label.length) { 1 -> 0.42f; 2 -> 0.34f; 3 -> 0.29f; 4 -> 0.24f; else -> 0.2f }
        c.drawText(label, cx, cy - (text.ascent() + text.descent()) / 2f, text)
    }
}
