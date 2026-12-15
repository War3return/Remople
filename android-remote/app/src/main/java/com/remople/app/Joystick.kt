package com.remople.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 원격 화면 위에 띄우는 조이스틱. PC 프로그램 창은 이동을 키보드로 받으므로, 미는 방향을 방향키로 바꿔 알려 준다.
 * 가운데 손잡이를 밀면 그 방향의 키(대각선이면 두 개)가 눌리고, 손을 떼면 모두 떼진다.
 * 조절 모드([editing])에서는 키를 보내지 않는다: 끌면 자리가 옮겨지고, 오른쪽 아래 점을 끌면 크기가 바뀐다.
 *
 * @param onKey 키를 누르거나(true) 뗄 때(false). name은 Left, Right, Up, Down.
 * @param onDrag 자리를 옮기는 중: 손가락이 움직인 만큼(px). 손을 떼면 done=true로 한 번 더 온다.
 * @param onResize 크기를 바꾸는 중: 한 변이 늘어나야 할 만큼(px, 줄이면 음수). 손을 떼면 done=true로 한 번 더 온다.
 */
@SuppressLint("ViewConstructor")
class JoystickView(
    context: Context,
    private val onKey: (name: String, down: Boolean) -> Unit,
    private val onDrag: (dx: Float, dy: Float, done: Boolean) -> Unit,
    private val onResize: (delta: Float, done: Boolean) -> Unit,
) : View(context) {
    private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.argb(70, 16, 18, 24) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.argb(150, 255, 255, 255) }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.argb(150, 255, 255, 255) }
    private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    // 조절 모드의 테두리와 크기 점
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.argb(230, 255, 255, 255) }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
    private val handleLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = Color.rgb(22, 23, 28)
    }
    private var dashFor = 0   // 점선 간격을 맞춰 둔 뷰 너비
    private val path = Path()

    private val held = HashSet<String>()   // 지금 눌려 있는 방향
    private var pointer = -1               // 조이스틱을 잡은 손가락 (MotionEvent 포인터 id)
    private var kx = 0f                    // 손잡이가 가운데에서 벗어난 만큼
    private var ky = 0f
    private var moving = false             // 조절 모드: 자리 옮기는 중
    private var resizing = false           // 조절 모드: 크기 바꾸는 중
    private var lastRawX = 0f
    private var lastRawY = 0f

    /** 조절 모드. 켜면 눌려 있던 키를 뗀다. */
    var editing = false
        set(v) {
            if (field == v) return
            field = v
            moving = false; resizing = false
            if (v) letGo()
            invalidate()
        }

    // 크기: 뷰는 정사각형. 원은 뷰보다 조금 작게 그려서 오른쪽 아래 구석에 크기 점을 둘 자리를 남긴다
    private val cx get() = width / 2f
    private val cy get() = height / 2f
    private val radius get() = width * 0.44f
    private val handleR get() = width * 0.085f
    private val handleX get() = width - handleR - 1f
    private val handleY get() = height - handleR - 1f

    /** 손을 뗀 것처럼 눌린 키를 모두 뗀다 (조이스틱을 숨길 때). */
    fun releaseAll() {
        for (n in held.toList()) onKey(n, false)
        reset()
    }

    /** 연결이 끊겼을 때: PC가 키를 이미 뗐으니 알리지 않고 상태만 비운다. 손가락이 그대로면 다시 연결된 뒤 움직일 때 다시 눌린다. */
    fun reset() {
        held.clear()
        kx = 0f; ky = 0f
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = e.x; val y = e.y
                if (editing) {
                    // 크기 점은 작아서 넉넉하게 잡아 준다. 그 밖에는 어디를 잡아도 옮기기
                    resizing = hypot(x - handleX, y - handleY) <= handleR * 2.2f
                    moving = !resizing
                    lastRawX = e.rawX; lastRawY = e.rawY
                    return true
                }
                // 원 밖(네 구석)은 조이스틱이 아니다: 뒤의 게임 화면이 터치를 받게 넘긴다
                if (hypot(x - cx, y - cy) > radius) return false
                pointer = e.getPointerId(0)
                push(x, y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (moving || resizing) {
                    val dx = e.rawX - lastRawX; val dy = e.rawY - lastRawY
                    lastRawX = e.rawX; lastRawY = e.rawY
                    // 크기: 왼쪽 위는 그대로 두고 오른쪽 아래 점이 손가락을 따라가게
                    if (resizing) onResize((dx + dy) / 2f, false) else onDrag(dx, dy, false)
                    return true
                }
                val i = e.findPointerIndex(pointer)
                if (i >= 0) push(e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_POINTER_UP -> if (pointer != -1 && e.getPointerId(e.actionIndex) == pointer) letGo()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> when {
                resizing -> { resizing = false; onResize(0f, true) }
                moving -> { moving = false; onDrag(0f, 0f, true) }
                else -> letGo()
            }
        }
        return true
    }

    /** 손가락 자리에 맞춰 손잡이를 옮기고, 눌러야 할 방향키를 정한다. */
    private fun push(x: Float, y: Float) {
        val dx = x - cx; val dy = y - cy
        val dist = hypot(dx, dy)
        val travel = radius * 0.55f
        val k = if (dist > travel) travel / dist else 1f
        kx = dx * k; ky = dy * k

        val want = HashSet<String>(2)
        if (dist > radius * 0.26f) {
            // 여덟 방향: 축에서 67.5° 안이면 그 축의 키를 누른다 (대각선이면 둘 다)
            if (abs(dx) / dist > 0.383f) want += if (dx > 0) "Right" else "Left"
            if (abs(dy) / dist > 0.383f) want += if (dy > 0) "Down" else "Up"
        }
        for (n in held.toList()) if (n !in want) { held -= n; onKey(n, false) }
        for (n in want) if (held.add(n)) onKey(n, true)
        invalidate()
    }

    private fun letGo() {
        pointer = -1
        releaseAll()
    }

    override fun onDraw(c: Canvas) {
        val r = radius
        if (r <= 0) return
        ring.strokeWidth = width * 0.012f
        c.drawCircle(cx, cy, r, base)
        c.drawCircle(cx, cy, r, ring)

        // 방향 표시 (눌린 방향은 밝게)
        val a = r * 0.13f   // 세모 크기
        val d = r * 0.78f   // 가운데에서 떨어진 거리
        tri(c, cx - d, cy, -a, 0f, "Left")
        tri(c, cx + d, cy, a, 0f, "Right")
        tri(c, cx, cy - d, 0f, -a, "Up")
        tri(c, cx, cy + d, 0f, a, "Down")

        c.drawCircle(cx + kx, cy + ky, r * 0.36f, knob)

        if (!editing) return
        // 조절 모드: 점선 테두리와 오른쪽 아래의 크기 점(대각선 표시)
        if (dashFor != width) {
            dashFor = width
            frame.pathEffect = DashPathEffect(floatArrayOf(width * 0.06f, width * 0.04f), 0f)
        }
        frame.strokeWidth = width * 0.014f
        val inset = frame.strokeWidth
        c.drawRoundRect(inset, inset, width - inset, height - inset, width * 0.08f, width * 0.08f, frame)
        c.drawCircle(handleX, handleY, handleR, handleFill)
        handleLine.strokeWidth = width * 0.014f
        val g = handleR * 0.45f
        c.drawLine(handleX - g, handleY - g, handleX + g, handleY + g, handleLine)
    }

    /** (x, y)에 꼭짓점이 (ax, ay) 쪽을 향하는 세모. */
    private fun tri(c: Canvas, x: Float, y: Float, ax: Float, ay: Float, name: String) {
        arrow.color = if (name in held) Color.argb(240, 255, 255, 255) else Color.argb(110, 255, 255, 255)
        path.reset()
        path.moveTo(x + ax, y + ay)
        path.lineTo(x - ax * 0.4f - ay, y - ay * 0.4f - ax)
        path.lineTo(x - ax * 0.4f + ay, y - ay * 0.4f + ax)
        path.close()
        c.drawPath(path, arrow)
    }
}
