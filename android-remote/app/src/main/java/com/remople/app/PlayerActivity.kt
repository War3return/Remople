package com.remople.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.util.Rational
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

import kotlin.math.min

/**
 * 인스턴스 하나를 전체 화면으로 보여 주고 터치·키를 보낸다.
 *
 * 서버 → 폰 바이너리: [1]=JPEG, [2][플래그][회전]=H.264 프레임, [3]=소리 PCM, [4]=H.264 설정(avcC)
 * 서버 → 폰 JSON: codec(pad=true면 조이스틱을, keys=true면 키 버튼도 쓸 수 있는 대상) / ime(안드로이드 글자 칸이 열림·닫힘 → 폰 키보드 입력 줄을 띄우고 닫는다) / pong
 * 폰 → 서버 JSON: ack / t(터치) / key / hold(조이스틱 방향키·키 버튼의 누름·뗌) /text / audio / fps(초당 최대 화면 수) / ping(지연 측정)
 * 화면 캡처·파일 보내기는 웹소켓이 아니라 HTTP(/api/instances/{avd}/screenshot, /upload)로 한다.
 * H.264 화면은 안드로이드 프레임버퍼 방향 그대로 오고, 회전값만큼 반시계로 돌려서 보여 준다.
 */
class PlayerActivity : Activity(), TextureView.SurfaceTextureListener {
    companion object {
        const val EXTRA_AVD = "avd"
        const val EXTRA_NAME = "name"
        const val EXTRA_W = "w"
        const val EXTRA_H = "h"
        private const val ACK = "{\"k\":\"ack\"}"
        private const val MIN_TOUCH_MS = 40L
        private const val REQ_FILES = 1
        private const val SAVE_FPS = 15   // 절전 모드·작은 창일 때 초당 화면 수
        private const val NAV_KEY_DELAY_MS = 150L   // 뒤로·홈·최근 앱을 보내기 전에 기다리는 시간 (sendNavKey)
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()   // 디코더·Surface·소리를 여러 스레드에서 만질 때

    private lateinit var avd: String
    private var devW = 1600
    private var devH = 900

    private lateinit var tv: TextureView
    private lateinit var status: TextView
    private lateinit var textBar: View
    private lateinit var textIn: EditText
    private lateinit var stats: TextView
    private lateinit var pad: JoystickView      // 화면 위 조이스틱 (PC 프로그램 창에서 방향키로 들어간다)
    private var padAvailable = false            // 지금 보는 대상이 방향키를 받는지 (PC가 연결할 때 알려 준다)
    private lateinit var editBar: LinearLayout  // 조절 중 위쪽에 뜨는 줄: 키 추가 · 크기 · 완료
    private lateinit var addKeyBtn: View
    private lateinit var keySizeBtns: View
    private lateinit var editHint: TextView
    private var padEditing = false              // 조이스틱·키 버튼의 자리와 크기 조절 중
    private var padSizePx = 0f                  // 조절 중인 크기 (px, 소수점까지)

    // 키 버튼: PC 프로그램 창에서 화면에 올려 두는 키보드 키 (점프·공격·스킬). 게임마다 따로 기억한다
    private val keyViews = mutableListOf<KeyButtonView>()
    private var keysAvailable = false           // PC가 방향키 말고 다른 키도 받는지 (1.0.5부터 연결할 때 알려 준다)
    private var keysFor = ""                    // keyViews가 어느 대상의 것인지

    // 화면 배치: body = [stage(안드로이드 화면)][bar(버튼 줄)]. 가로 화면은 버튼 줄이 오른쪽, 세로 화면은 아래.
    private lateinit var body: LinearLayout
    private lateinit var stage: FrameLayout
    private lateinit var bar: LinearLayout
    private val barButtons = mutableListOf<View>()
    private val barSpacers = mutableListOf<View>()
    private var barDownX = 0f
    private var barDownY = 0f
    private var barSwiped = false
    /** 폰의 내비게이션 바가 나와서 버튼 줄을 덮고 있는 동안 true. */
    private var sysNavShown = false
    private var sysNavHiddenAt = 0L
    private val rehideBars = Runnable { hideSystemBars() }
    private var pendingNavKey: Runnable? = null
    private var imeShown = false
    private lateinit var toolsBtn: IconView
    private lateinit var kbBtn: IconView        // 폰 키보드 닫기 (글자 입력 중에만 보인다)
    private lateinit var netIcon: IconView      // 연결 상태 (지연에 따라 색이 바뀐다)
    private var barHidden = false               // '메뉴 숨기기'로 버튼 줄을 숨겼는지
    private lateinit var handle: FrameLayout    // 버튼 줄을 숨겼을 때 다시 꺼내는 손잡이
    private lateinit var handlePill: View

    // 툴 패널 (버튼 줄의 툴 버튼으로 연다)
    private class Tile(val icon: IconView, val label: TextView)
    private lateinit var tools: LinearLayout
    private lateinit var toolsTitle: TextView
    private lateinit var toolsSub: TextView
    private lateinit var grid: GridLayout
    private lateinit var audioTile: Tile
    private lateinit var qualityTile: Tile
    private lateinit var powerTile: Tile
    private lateinit var statsTile: Tile
    private lateinit var padTile: Tile
    private var instName = ""

    private val io = Executors.newCachedThreadPool()
    private val frames = AtomicInteger()       // 지난 1초 동안 받은 화면 수
    @Volatile private var rttMs = -1L          // 마지막 지연 측정값
    private var codecName = ""
    private var inPip = false
    private var started = false
    private var busy = false                   // 캡처·파일 보내기·인스턴스 바꾸기 중
    private var surface: Surface? = null
    private var ws: WebSocket? = null
    @Volatile private var session = 0
    private var decoder: VideoDecoder? = null
    private var audio: AudioPlayer? = null
    private var forceJpeg = false
    private var resumedNow = false

    // 지금 보이는 그림: 버퍼 크기, 회전, JPEG인지
    private var bufW = 0
    private var bufH = 0
    private var rot = 0
    private var jpegMode = false
    private val drawRect = RectF()

    private val slots = IntArray(10) { -1 }   // 손가락 번호(0~9) → MotionEvent 포인터 id (-1 빈칸, -2 떼는 중)
    private val downTimes = LongArray(10)
    private var statusFlashing = false
    private val clearStatus = Runnable { statusFlashing = false; status.visibility = View.GONE }

    // ---------- 화면 만들기 ----------

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Server.init(this)
        avd = intent.getStringExtra(EXTRA_AVD) ?: run { finish(); return }
        devW = intent.getIntExtra(EXTRA_W, 1600)
        devH = intent.getIntExtra(EXTRA_H, 900)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 처음엔 인스턴스 해상도로 방향을 짐작하고, 첫 화면이 오면 맞춘다
        requestedOrientation = if (devW >= devH) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT

        instName = intent.getStringExtra(EXTRA_NAME) ?: avd

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        stage = FrameLayout(this)
        tv = TextureView(this).apply {
            surfaceTextureListener = this@PlayerActivity
            setOnTouchListener { _, e -> onScreenTouch(e); true }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyLayout() }
        }
        stage.addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 조이스틱: 화면 위에 겹쳐 놓는다. 크기와 자리는 그림이 놓이는 곳에 맞춰 placePad()가 정한다
        pad = JoystickView(this,
            onKey = { name, down -> sendHold(name, down) },
            onDrag = { dx, dy, done -> movePad(dx, dy, done) },
            onResize = { delta, done -> resizePad(delta, done) })
        pad.visibility = View.GONE
        stage.addView(pad, FrameLayout.LayoutParams(dp(130), dp(130)))

        editBar = buildEditBar()
        editBar.visibility = View.GONE
        stage.addView(editBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(dp(12), dp(10), dp(12), 0)
        })

        status = label("연결하는 중…", 14f).apply {
            background = rounded(Color.argb(200, 9, 15, 24), 18)
            setPadding(dp(16), dp(9), dp(16), dp(9))
            gravity = Gravity.CENTER
        }
        stage.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            marginStart = dp(24); marginEnd = dp(24)
        })

        // 연결 상태 (지연·초당 화면 수). 툴 패널이나 버튼 줄의 연결 아이콘으로 켜고 끈다
        stats = label("", 11f, Color.WHITE).apply {
            background = rounded(Color.argb(140, 0, 0, 0), 6)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            visibility = View.GONE
        }
        stage.addView(stats, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.TOP).apply {
            setMargins(dp(8), dp(8), 0, 0)
        })

        textBar = buildTextBar()
        textBar.visibility = View.GONE
        stage.addView(textBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            setMargins(dp(10), 0, dp(10), dp(10))
        })

        bar = buildBar()
        body = LinearLayout(this).apply { addView(stage); addView(bar) }
        root.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        tools = buildTools()
        tools.visibility = View.GONE
        root.addView(tools)

        handle = buildHandle()
        handle.visibility = View.GONE
        root.addView(handle)
        arrange()

        // 전체 화면이라 창이 줄어들지 않으므로, 폰 키보드 높이만큼 입력 줄을 올린다
        // (세로 화면에서는 입력 줄 아래에 버튼 줄이 있으니 그만큼 덜 올린다)
        root.setOnApplyWindowInsetsListener { _, insets ->
            val kb = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.ime()).bottom
            else @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            val below = if (!isLandscape() && bar.visibility == View.VISIBLE) bar.height else 0
            textBar.translationY = -(kb - below).coerceAtLeast(0).toFloat()
            if (Build.VERSION.SDK_INT >= 30) {
                val imeNow = insets.isVisible(WindowInsets.Type.ime())
                // 폰의 내비게이션 바가 나와 있는 동안은 버튼 줄을 잠근다 (키보드가 떠서 같이 나온 것은 뺀다)
                onSysNav(insets.isVisible(WindowInsets.Type.navigationBars()) && !imeNow)
                // 닫기 버튼이 따로 없으므로, 키보드를 내리면 입력 칸도 같이 닫는다
                if (imeShown && !imeNow && textBar.visibility == View.VISIBLE) hideTextBar()
                imeShown = imeNow
            }
            insets
        }

        setContentView(root)

        // 폰의 뒤로 가기 = 안드로이드 뒤로 가기. 앱을 나갈 때는 메뉴의 '나가기'.
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { onPhoneBack() }
        }
    }

    @Deprecated("API 33 미만용")
    @Suppress("DEPRECATION")
    override fun onBackPressed() = onPhoneBack()

    private fun onPhoneBack() {
        if (tools.visibility == View.VISIBLE) { closeTools(); return }
        if (padEditing) { endPadEdit(); return }
        if (textBar.visibility == View.VISIBLE) { hideTextBar(); return }
        sendKey("GoBack")
    }

    // ---------- 버튼 줄 · 툴 패널 ----------

    private fun isLandscape() = resources.configuration.orientation != Configuration.ORIENTATION_PORTRAIT

    private fun ripple(mask: android.graphics.drawable.Drawable? = null) =
        RippleDrawable(ColorStateList.valueOf(Color.argb(70, 255, 255, 255)), null, mask)

    /**
     * 버튼 줄: [툴][빈 칸] … [뒤로][홈][최근 앱] … [키보드 닫기][연결 상태]. 가로 화면은 세로로, 세로 화면은 가로로 놓인다.
     * 양쪽 끝이 두 칸씩으로 같아서 가운데 세 버튼이 화면 정중앙에 온다 (홈이 폰의 진짜 홈 버튼 자리와 겹친다).
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun buildBar(): LinearLayout {
        val b = LinearLayout(this).apply {
            setBackgroundColor(Color.rgb(13, 21, 32))
            gravity = Gravity.CENTER
        }
        fun btn(icon: Icon, desc: String, onClick: () -> Unit): IconView =
            IconView(this, icon, Color.argb(225, 255, 255, 255)).apply {
                contentDescription = desc
                setPadding(dp(13), dp(13), dp(13), dp(13))
                background = ripple()
                isClickable = true
                // 폰의 진짜 버튼을 꺼내려고 쓸어 올린 것이면 누른 것으로 치지 않는다
                setOnTouchListener { _, e -> trackBarTouch(e); false }
                setOnClickListener { if (barClickAllowed()) onClick() }
                b.addView(this); barButtons += this
            }
        fun spacer() { val v = View(this); b.addView(v); barSpacers += v }
        toolsBtn = btn(Icon.GRID, "툴") { toggleTools() }
        View(this).also { b.addView(it); barButtons += it }   // 오른쪽 끝의 두 칸과 폭을 맞추는 빈 칸
        spacer()
        btn(Icon.BACK, "뒤로") { sendNavKey("GoBack") }
        btn(Icon.HOME, "홈") { sendNavKey("GoHome") }
        btn(Icon.RECENT, "최근 앱") { sendNavKey("AppSwitch") }
        spacer()
        kbBtn = btn(Icon.KEYBOARD_DOWN, "키보드 닫기") { hideTextBar() }.apply { visibility = View.INVISIBLE }
        netIcon = btn(Icon.WIFI, "연결 상태") { toggleStats() }.apply { color = C.off }
        return b
    }

    /** 버튼 줄을 누른 손가락이 얼마나 움직였는지 본다. 많이 움직였으면 쓸어 넘긴 것이다. */
    private fun trackBarTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { barDownX = e.rawX; barDownY = e.rawY; barSwiped = false }
            MotionEvent.ACTION_MOVE ->
                if (Math.hypot((e.rawX - barDownX).toDouble(), (e.rawY - barDownY).toDouble()) > dp(10)) barSwiped = true
        }
    }

    /**
     * 버튼 줄의 버튼이 지금 눌려도 되는지.
     * 폰의 내비게이션 바(뒤로·홈·최근)는 우리 버튼 줄 바로 위에 겹쳐 나오므로, 그것을 꺼내는 쓸어 올리기와
     * 그것이 나와 있는 동안(그리고 들어간 직후 잠깐)의 누름은 폰 버튼을 누르려던 것으로 보고 버린다.
     */
    private fun barClickAllowed(): Boolean =
        !barSwiped && !sysNavShown && SystemClock.uptimeMillis() - sysNavHiddenAt > 300

    /**
     * 뒤로·홈·최근 앱은 폰의 진짜 버튼과 같은 자리에 있어서, 아주 잠깐 기다렸다가 보낸다.
     * 그 사이에 이 앱이 뒤로 밀려나면(폰의 홈·최근 앱을 누른 것) 보내지 않는다 — cancelNavKey().
     */
    private fun sendNavKey(name: String) {
        cancelNavKey()
        pendingNavKey = Runnable { pendingNavKey = null; sendKey(name) }.also { main.postDelayed(it, NAV_KEY_DELAY_MS) }
    }

    private fun cancelNavKey() {
        pendingNavKey?.let { main.removeCallbacks(it) }
        pendingNavKey = null
    }

    /** 폰의 내비게이션 바가 나왔는지에 맞춰 버튼 줄을 잠그고(흐리게), 잠시 뒤 폰 바를 다시 숨긴다. */
    private fun onSysNav(shown: Boolean) {
        if (shown == sysNavShown) return
        sysNavShown = shown
        if (shown) cancelNavKey()
        main.removeCallbacks(rehideBars)
        if (shown) main.postDelayed(rehideBars, 3500) else sysNavHiddenAt = SystemClock.uptimeMillis()
        bar.alpha = if (shown) 0.35f else 1f
    }

    /** 툴 패널: 위에 인스턴스 이름·연결 상태와 나가기, 아래에 기능 타일 격자(15개). */
    private fun buildTools(): LinearLayout {
        toolsTitle = label(instName, 16f, Color.WHITE, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        toolsSub = label("연결하는 중", 12f, C.sub)
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(toolsTitle)
            addView(toolsSub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })
        }
        val exit = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(12), dp(6))
            background = ripple(rounded(Color.WHITE, 16)).apply { addLayer(rounded(Color.argb(28, 255, 255, 255), 16)) }
            isClickable = true
            contentDescription = "나가기"
            setOnClickListener { finish() }
            addView(IconView(this@PlayerActivity, Icon.EXIT, Color.argb(225, 255, 255, 255)), LinearLayout.LayoutParams(dp(18), dp(18)))
            addView(label("나가기", 13f, Color.argb(225, 255, 255, 255)), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(5) })
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(12), dp(8))
            addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(exit)
        }
        grid = GridLayout(this).apply { setPadding(dp(8), 0, dp(8), dp(10)) }
        fun tile(icon: Icon, text: String, onClick: () -> Unit): Tile {
            val iv = IconView(this, icon, Color.WHITE)
            val tx = label(text, 11.5f, Color.argb(215, 255, 255, 255)).apply {
                gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }
            val v = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(10), dp(2), dp(9))
                background = ripple(rounded(Color.WHITE, 12))
                isClickable = true
                setOnClickListener { onClick() }
                addView(iv, LinearLayout.LayoutParams(dp(26), dp(26)))
                addView(tx, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
            }
            grid.addView(v, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                width = 0
                setMargins(dp(2), dp(2), dp(2), dp(2))
            })
            return Tile(iv, tx)
        }
        tile(Icon.CAMERA, "화면 캡처") { closeTools(); takeScreenshot() }
        tile(Icon.UPLOAD, "파일 보내기") { closeTools(); pickFiles() }
        tile(Icon.KEYBOARD, "글자 입력") { closeTools(); showTextBar() }
        tile(Icon.VOL_UP, "볼륨 업") { sendKey("AudioVolumeUp") }
        tile(Icon.VOL_DOWN, "볼륨 다운") { sendKey("AudioVolumeDown") }
        audioTile = tile(Icon.SOUND_ON, "") { toggleAudio() }
        tile(Icon.SWAP, "인스턴스 바꾸기") { closeTools(); chooseInstance() }
        tile(Icon.PIP, "작은 창") { closeTools(); enterPip() }
        qualityTile = tile(Icon.QUALITY, "") { cycleQuality() }
        powerTile = tile(Icon.BATTERY, "") { togglePowerSave() }
        statsTile = tile(Icon.STATS, "") { toggleStats() }
        tile(Icon.HIDE, "메뉴 숨기기") { closeTools(); setBarHidden(true) }
        padTile = tile(Icon.JOYSTICK, "") { togglePad() }
        tile(Icon.ADJUST, "조이스틱 조절") { startPadEdit() }
        tile(Icon.KEYCAP, "키 버튼") { startKeyEdit() }
        updateTiles()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(252, 13, 21, 32))
            isClickable = true // 패널의 빈 곳을 눌러도 뒤의 안드로이드 화면으로 터치가 가지 않게
            elevation = dp(8).toFloat()
            addView(head)
            addView(ScrollView(this@PlayerActivity).apply {
                isVerticalScrollBarEnabled = false
                addView(grid)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    /** 버튼 줄을 숨겼을 때 화면 끝에 남는 작은 손잡이. 누르면 버튼 줄이 다시 나온다. */
    private fun buildHandle(): FrameLayout {
        // 밝은 화면·어두운 화면 어디서나 보이게 어두운 바탕에 흰 테두리
        handlePill = View(this).apply { background = rounded(Color.argb(200, 40, 42, 50), 4, Color.argb(220, 255, 255, 255)) }
        return FrameLayout(this).apply {
            alpha = 0.8f
            isClickable = true
            contentDescription = "메뉴 보이기"
            setOnClickListener { setBarHidden(false) }
            addView(handlePill)
        }
    }

    private fun updateTiles() {
        audioTile.icon.icon = if (Server.audioOn) Icon.SOUND_ON else Icon.SOUND_OFF
        audioTile.label.text = if (Server.audioOn) "소리 끄기" else "소리 켜기"
        qualityTile.label.text = "화질: " + when (Server.quality) { 720 -> "가볍게"; 1600 -> "선명하게"; else -> "보통" }
        powerTile.label.text = if (Server.powerSave) "절전 켜짐" else "절전 모드"
        powerTile.icon.color = if (Server.powerSave) C.ok else Color.WHITE
        statsTile.label.text = if (Server.showStats) "상태 숨기기" else "연결 상태"
        statsTile.icon.color = if (Server.showStats) C.accent else Color.WHITE
        padTile.label.text = if (Server.padOn) "조이스틱 끄기" else "조이스틱 켜기"
        padTile.icon.color = if (Server.padOn && padAvailable) C.accent else Color.WHITE
    }

    /** 화면 방향에 맞춰 버튼 줄·툴 패널·손잡이 위치를 정한다. */
    private fun arrange() {
        val land = isLandscape()
        val size = dp(52)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        body.orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        stage.layoutParams = LinearLayout.LayoutParams(if (land) 0 else match, if (land) match else 0, 1f)
        bar.orientation = if (land) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        bar.layoutParams = LinearLayout.LayoutParams(if (land) size else match, if (land) match else size)
        bar.setPadding(0, if (land) dp(6) else 0, 0, if (land) dp(6) else 0)
        for (v in barButtons) v.layoutParams = LinearLayout.LayoutParams(if (land) match else dp(58), if (land) dp(50) else match)
        for (v in barSpacers) v.layoutParams = LinearLayout.LayoutParams(if (land) match else 0, if (land) 0 else match, 1f)

        grid.columnCount = if (land) 3 else 4
        tools.layoutParams = FrameLayout.LayoutParams(
            if (land) dp(282) else match,
            if (land) match else ViewGroup.LayoutParams.WRAP_CONTENT,
            if (land) Gravity.END else Gravity.BOTTOM,
        ).apply { if (land) marginEnd = size else bottomMargin = size }

        handle.layoutParams = FrameLayout.LayoutParams(if (land) dp(26) else dp(84), if (land) dp(84) else dp(26),
            if (land) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        handlePill.layoutParams = FrameLayout.LayoutParams(if (land) dp(5) else dp(56), if (land) dp(56) else dp(5), Gravity.CENTER)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    private fun toggleTools() = if (tools.visibility == View.VISIBLE) closeTools() else openTools()

    private fun openTools() {
        toolsTitle.text = instName
        updateTiles()
        tools.visibility = View.VISIBLE
        toolsBtn.color = C.accent
        // 버튼 줄 쪽에서 살짝 밀려 나온다
        val land = isLandscape()
        tools.alpha = 0f
        tools.translationX = if (land) dp(24).toFloat() else 0f
        tools.translationY = if (land) 0f else dp(24).toFloat()
        tools.animate().alpha(1f).translationX(0f).translationY(0f).setDuration(150).start()
    }

    private fun closeTools() {
        if (tools.visibility != View.VISIBLE) return
        tools.animate().cancel()
        tools.visibility = View.GONE
        toolsBtn.color = Color.argb(225, 255, 255, 255)
    }

    /** '메뉴 숨기기': 버튼 줄을 숨겨 화면을 넓게 쓰고, 끝에 손잡이만 남긴다. */
    private fun setBarHidden(hidden: Boolean) {
        barHidden = hidden
        bar.visibility = if (hidden || inPip) View.GONE else View.VISIBLE
        handle.visibility = if (hidden && !inPip) View.VISIBLE else View.GONE
        if (hidden) flashStatus(if (isLandscape()) "오른쪽 끝 손잡이를 누르면 메뉴가 다시 나옵니다" else "아래쪽 손잡이를 누르면 메뉴가 다시 나옵니다")
    }

    // ---------- 생명주기 ----------
    // 작은 창(PiP)에서는 onPause만 오고 계속 보여야 하므로, 연결은 onStart/onStop에서 열고 닫는다.

    override fun onStart() {
        super.onStart()
        started = true
        resumedNow = true
        connect()
        main.post(statsTick)
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
    }

    override fun onStop() {
        super.onStop()
        started = false
        resumedNow = false
        main.removeCallbacks(statsTick)
        disconnect()
    }

    /** 홈 버튼 등으로 나갈 때 작은 창으로 계속 보여 준다 (설정에서 끌 수 있음). */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        cancelNavKey()
        if (Server.autoPip && ws != null && !busy) enterPip()
    }

    private fun pipParams(): PictureInPictureParams {
        val w = if (rot % 2 == 1) bufH else bufW
        val h = if (rot % 2 == 1) bufW else bufH
        val b = PictureInPictureParams.Builder()
        if (w > 0 && h > 0) {
            // 안드로이드가 허용하는 비율(약 1:2.39 ~ 2.39:1) 안으로 맞춘다
            val r = (w.toFloat() / h).coerceIn(1f / 2.3f, 2.3f)
            b.setAspectRatio(Rational((r * 1000).toInt(), 1000))
        }
        return b.build()
    }

    private fun enterPip() {
        try { enterPictureInPictureMode(pipParams()) }
        catch (_: Exception) { flashStatus("이 폰에서는 작은 창을 쓸 수 없습니다") }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (inPip) {
            // 작은 창에선 버튼·글자를 숨기고, 화면 수를 줄여 배터리·데이터를 아낀다
            closeTools()
            hideTextBar()
            bar.visibility = View.GONE
            handle.visibility = View.GONE
            stats.visibility = View.GONE
            status.visibility = View.GONE
        } else {
            // 작은 창을 닫으면(X) 화면이 멈춘 뒤 이 알림이 온다 → 원격도 끝낸다
            if (!started) { finish(); return }
            bar.visibility = if (barHidden) View.GONE else View.VISIBLE
            handle.visibility = if (barHidden) View.VISIBLE else View.GONE
            hideSystemBars()
        }
        placePad()
        applyFpsCap()
    }

    /** 절전 모드나 작은 창이면 PC가 화면을 초당 15장까지만 보내게 한다. */
    private fun applyFpsCap() {
        val cap = if (Server.powerSave || inPip) SAVE_FPS else 0
        ws?.send("{\"k\":\"fps\",\"v\":$cap}")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars() else cancelNavKey()
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                // 쓸어서 꺼낸 폰 바가 '나와 있다'는 것을 앱이 알 수 있는 방식 (잠깐 겹쳐 뜨는 방식은 앱에 알려 주지 않아서
                // 그 밑에 깔린 우리 버튼을 잠글 수 없다). 꺼낸 바는 onSysNav가 몇 초 뒤 다시 숨긴다.
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        synchronized(lock) { surface = Surface(st) }
        connect()
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = applyLayout()

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        disconnect()
        synchronized(lock) { surface?.release(); surface = null }
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}

    // ---------- 연결 ----------

    private fun connect() {
        if (ws != null || !resumedNow || synchronized(lock) { surface == null }) return
        val s = ++session
        val codec = if (forceJpeg) "jpeg" else "h264"
        val req = Server.request("/ws/${Uri.encode(avd)}?q=${Server.quality}&codec=$codec").build()
        showStatus("연결하는 중…")
        ws = Server.http.newWebSocket(req, Listener(s))
    }

    private fun disconnect() {
        session++
        main.removeCallbacks(reconnectRunnable)
        ws?.cancel()
        ws = null
        rttMs = -1
        synchronized(lock) {
            decoder?.release(); decoder = null
            audio?.release(); audio = null
        }
        for (i in slots.indices) slots[i] = -1
        if (::pad.isInitialized) pad.reset()   // PC가 끊길 때 키를 뗀다
        for (k in keyViews) k.reset()
    }

    private val reconnectRunnable = Runnable { connect() }

    private fun reconnect(delayMs: Long) {
        disconnect()
        main.postDelayed(reconnectRunnable, delayMs)
    }

    private inner class Listener(val s: Int) : WebSocketListener() {
        private fun current() = s == session

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!current()) return
            val cap = if (Server.powerSave || inPip) SAVE_FPS else 0
            if (cap > 0) webSocket.send("{\"k\":\"fps\",\"v\":$cap}")
            if (Server.audioOn) {
                synchronized(lock) { if (audio == null) audio = AudioPlayer() }
                webSocket.send("{\"k\":\"audio\",\"on\":true}")
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!current()) return
            val msg = try { JSONObject(text) } catch (_: Exception) { return }
            if (msg.optString("k") == "ime") {
                // 안드로이드 글자 칸이 열리면 폰 키보드를 띄우고, 닫히면 같이 닫는다
                val on = msg.optBoolean("on")
                main.post { if (current() && !inPip) { if (on) showTextBar() else hideTextBar() } }
                return
            }
            if (msg.optString("k") == "pong") {
                rttMs = SystemClock.elapsedRealtime() - msg.optLong("t")
                return
            }
            if (msg.optString("k") != "codec") return
            val h264 = msg.optString("v") == "h264"
            codecName = if (h264) "H.264" else "JPEG"
            val hint = if (h264) "H.264로 연결됨" + (if (msg.optString("enc") == "h264_nvenc") " (GPU 인코딩)" else "") else "JPEG로 연결됨"
            val padNow = msg.optBoolean("pad", false)
            val keysNow = msg.optBoolean("keys", false)
            main.post {
                if (!current()) return@post
                padAvailable = padNow
                keysAvailable = keysNow
                if (keysFor != avd) loadKeys()
                placePad()
                flashStatus(hint)
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!current() || bytes.size < 1) return
            val b = bytes.toByteArray()
            when (b[0].toInt()) {
                1 -> { frames.incrementAndGet(); drawJpeg(b, s); webSocket.send(ACK) }
                2 -> {
                    frames.incrementAndGet()
                    webSocket.send(ACK)
                    if (b.size > 3) synchronized(lock) { decoder?.submit(b, 3, (b[1].toInt() and 1) == 1, b[2].toInt() and 3) }
                }
                3 -> synchronized(lock) { audio?.write(b, 1) }
                4 -> startDecoder(b.copyOfRange(1, b.size), s)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            main.post {
                if (!current()) return@post
                when (code) {
                    401 -> { disconnect(); showStatus("접속 비밀번호가 바뀌었습니다. 목록에서 'PC 바꾸기'로 QR을 다시 찍어 주세요.") }
                    404 -> { showStatus("인스턴스가 아직 준비되지 않았습니다. 기다리는 중…"); reconnect(2000) }
                    else -> { showStatus("연결이 끊겼습니다. 다시 연결하는 중…"); reconnect(1500) }
                }
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            main.post {
                if (!current()) return@post
                showStatus("연결이 끊겼습니다. 다시 연결하는 중…")
                reconnect(1500)
            }
        }
    }

    // ---------- 화면 ----------

    private fun startDecoder(avcc: ByteArray, s: Int) {
        synchronized(lock) {
            decoder?.release(); decoder = null
            val sf = surface ?: return
            val scale = min(1.0, Server.quality.toDouble() / maxOf(devW, devH))
            val gw = ((devW * scale).toInt() / 2 * 2).coerceAtLeast(16)
            val gh = ((devH * scale).toInt() / 2 * 2).coerceAtLeast(16)
            try {
                decoder = VideoDecoder(sf, avcc, gw, gh,
                    onPicture = { w, h, r -> main.post { if (s == session) setPicture(w, h, r, jpeg = false) } },
                    onError = { main.post { if (s == session) fallbackToJpeg() } })
            } catch (e: Exception) {
                main.post { if (s == session) fallbackToJpeg() }
            }
        }
    }

    private fun fallbackToJpeg() {
        if (forceJpeg) return
        forceJpeg = true
        reconnect(300)
        flashStatus("이 폰에서 H.264를 풀 수 없어서 JPEG로 바꿨습니다")
    }

    /** JPEG는 서버에서 이미 똑바로 돌려서 온다. Surface에 직접 그린다. */
    private fun drawJpeg(b: ByteArray, s: Int) {
        val bmp = BitmapFactory.decodeByteArray(b, 1, b.size - 1) ?: return
        synchronized(lock) {
            val sf = surface ?: return
            try {
                val c = sf.lockCanvas(null)
                try {
                    c.drawColor(Color.BLACK)
                    val k = min(c.width.toFloat() / bmp.width, c.height.toFloat() / bmp.height)
                    val w = bmp.width * k; val h = bmp.height * k
                    val l = (c.width - w) / 2; val t = (c.height - h) / 2
                    c.drawBitmap(bmp, null, RectF(l, t, l + w, t + h), null)
                } finally {
                    sf.unlockCanvasAndPost(c)
                }
            } catch (_: Exception) { }
        }
        val w = bmp.width; val h = bmp.height
        bmp.recycle()
        main.post { if (s == session) setPicture(w, h, 0, jpeg = true) }
    }

    private fun setPicture(w: Int, h: Int, r: Int, jpeg: Boolean) {
        if (status.visibility == View.VISIBLE && !statusFlashing) status.visibility = View.GONE
        if (w == bufW && h == bufH && r == rot && jpeg == jpegMode) return
        bufW = w; bufH = h; rot = r; jpegMode = jpeg
        applyLayout()
    }

    /** 그림을 화면에 맞추고(회전 포함), 폰 방향을 안드로이드 화면 방향에 맞춘다. */
    private fun applyLayout() {
        val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
        if (vw <= 0 || vh <= 0 || bufW <= 0 || bufH <= 0) return
        val shownW = if (rot % 2 == 1) bufH else bufW
        val shownH = if (rot % 2 == 1) bufW else bufH
        val s = min(vw / shownW, vh / shownH)
        val w = shownW * s; val h = shownH * s
        drawRect.set((vw - w) / 2, (vh - h) / 2, (vw + w) / 2, (vh + h) / 2)

        if (jpegMode) {
            tv.setTransform(null)
        } else {
            // TextureView는 버퍼를 뷰 전체에 늘려 그린다 → 크기 맞추고 가운데 기준으로 반시계 회전
            val m = Matrix()
            m.setScale(bufW * s / vw, bufH * s / vh)
            m.postTranslate(-bufW * s / 2, -bufH * s / 2)
            m.postRotate(-90f * rot)
            m.postTranslate(vw / 2, vh / 2)
            tv.setTransform(m)
        }
        placePad()

        if (inPip) {
            // 작은 창은 방향을 못 바꾸므로, 세로·가로가 바뀌면 창 비율만 맞춘다
            try { setPictureInPictureParams(pipParams()) } catch (_: Exception) { }
            return
        }
        val want = if (shownW >= shownH) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        if (requestedOrientation != want) requestedOrientation = want
    }

    // ---------- 터치 ----------

    private fun onScreenTouch(e: MotionEvent) {
        // 폰 바를 꺼내 놓고 화면을 다시 만지면 폰 바를 바로 넣는다
        if (sysNavShown && e.actionMasked == MotionEvent.ACTION_DOWN) hideSystemBars()
        if (tools.visibility == View.VISIBLE && e.actionMasked == MotionEvent.ACTION_DOWN) {
            closeTools()
            return
        }
        if (drawRect.width() <= 0) return
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val u = (e.getX(i) - drawRect.left) / drawRect.width()
                val v = (e.getY(i) - drawRect.top) / drawRect.height()
                if (u < 0 || u > 1 || v < 0 || v > 1) return
                val slot = slots.indexOf(-1)
                if (slot < 0) return
                slots[slot] = e.getPointerId(i)
                downTimes[slot] = e.eventTime
                sendTouch(slot, u, v, true)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.pointerCount) {
                    val slot = slots.indexOf(e.getPointerId(i))
                    if (slot < 0) continue
                    sendTouch(slot, (e.getX(i) - drawRect.left) / drawRect.width(), (e.getY(i) - drawRect.top) / drawRect.height(), true)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                val slot = slots.indexOf(e.getPointerId(i))
                if (slot < 0) return
                val u = (e.getX(i) - drawRect.left) / drawRect.width()
                val v = (e.getY(i) - drawRect.top) / drawRect.height()
                // 너무 짧게 닿았다 떼면 안드로이드가 탭으로 안 볼 때가 있어서 최소 40ms는 누르고 있게 한다
                val held = e.eventTime - downTimes[slot]
                if (held >= MIN_TOUCH_MS) {
                    sendTouch(slot, u, v, false)
                    slots[slot] = -1
                } else {
                    slots[slot] = -2   // 뗄 때까지 다른 손가락이 못 쓰게 잡아 둔다
                    val s = session
                    main.postDelayed({
                        if (s == session) sendTouch(slot, u, v, false)
                        if (slots[slot] == -2) slots[slot] = -1
                    }, MIN_TOUCH_MS - held)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                for (slot in slots.indices) if (slots[slot] >= 0) { sendTouch(slot, 0.5f, 0.5f, false); slots[slot] = -1 }
            }
        }
    }

    private fun sendTouch(slot: Int, u: Float, v: Float, down: Boolean) {
        val x = u.coerceIn(0f, 1f); val y = v.coerceIn(0f, 1f)
        ws?.send(String.format(Locale.US, "{\"k\":\"t\",\"i\":%d,\"x\":%.5f,\"y\":%.5f,\"d\":%d}", slot, x, y, if (down) 1 else 0))
    }

    private fun sendKey(name: String) {
        ws?.send(JSONObject().put("k", "key").put("n", name).toString())
    }

    // ---------- 조이스틱 ----------

    /** 조이스틱 방향키를 누르거나 뗀다. name: Left, Right, Up, Down. */
    private fun sendHold(name: String, down: Boolean) {
        ws?.send("{\"k\":\"hold\",\"n\":\"$name\",\"d\":${if (down) 1 else 0}}")
    }

    /** 조이스틱(과 키 버튼)을 보이거나 숨기고, 그림이 놓인 곳에 맞춰 크기와 자리를 정한다. */
    private fun placePad() {
        val usable = padAvailable && !inPip && drawRect.width() > 0
        if (!usable && padEditing) endPadEdit()
        placeKeys()
        if (!usable || !Server.padOn) {
            if (pad.visibility == View.VISIBLE) { pad.releaseAll(); pad.visibility = View.GONE }
            return
        }
        val size = (min(drawRect.width(), drawRect.height()) * Server.padSize).toInt().coerceIn(padMinPx(), padMaxPx())
        padSizePx = size.toFloat()
        // 크기가 그대로면 다시 놓지 않는다 (배치를 다시 부르면 이 함수가 또 불린다)
        if (pad.layoutParams.width != size) pad.layoutParams = FrameLayout.LayoutParams(size, size)
        pad.translationX = (drawRect.left + Server.padX * drawRect.width() - size / 2f)
            .coerceIn(0f, (stage.width - size).coerceAtLeast(0).toFloat())
        pad.translationY = (drawRect.top + Server.padY * drawRect.height() - size / 2f)
            .coerceIn(0f, (stage.height - size).coerceAtLeast(0).toFloat())
        pad.visibility = View.VISIBLE
        pad.editing = padEditing
    }

    // 조이스틱 크기의 한계: 너무 작아 못 잡거나 화면을 다 덮지 않게
    private fun padMinPx() = dp(72)
    private fun padMaxPx() = min(stage.width, stage.height).coerceAtLeast(dp(72))

    /** 조절 중: 조이스틱이 손가락을 따라 움직이고, 손을 떼면 그 자리를 기억한다. */
    private fun movePad(dx: Float, dy: Float, done: Boolean) {
        val size = padSizePx.toInt()
        pad.translationX = (pad.translationX + dx).coerceIn(0f, (stage.width - size).coerceAtLeast(0).toFloat())
        pad.translationY = (pad.translationY + dy).coerceIn(0f, (stage.height - size).coerceAtLeast(0).toFloat())
        if (done) savePad()
    }

    /** 조절 중: 왼쪽 위는 그대로 두고 크기를 바꾼다. 손을 떼면 그 크기를 기억한다. */
    private fun resizePad(delta: Float, done: Boolean) {
        // 화면 밖으로 나가지 않는 데까지만 커진다
        val room = min(stage.width - pad.translationX, stage.height - pad.translationY)
        padSizePx = (padSizePx + delta).coerceIn(padMinPx().toFloat(), min(padMaxPx().toFloat(), room).coerceAtLeast(padMinPx().toFloat()))
        val size = padSizePx.toInt()
        if (pad.layoutParams.width != size) pad.layoutParams = FrameLayout.LayoutParams(size, size)
        if (done) savePad()
    }

    /** 지금 조이스틱의 자리(가운데)와 크기를 보이는 화면에 대한 비율로 기억한다. */
    private fun savePad() {
        if (drawRect.width() <= 0 || drawRect.height() <= 0) return
        val size = padSizePx
        Server.padX = ((pad.translationX + size / 2f - drawRect.left) / drawRect.width()).coerceIn(0f, 1f)
        Server.padY = ((pad.translationY + size / 2f - drawRect.top) / drawRect.height()).coerceIn(0f, 1f)
        Server.padSize = (size / min(drawRect.width(), drawRect.height())).coerceIn(0.1f, 1f)
    }

    private fun togglePad() {
        if (!padAvailable) { flashStatus("조이스틱은 PC 프로그램 창에서만 쓸 수 있습니다"); return }
        Server.padOn = !Server.padOn
        updateTiles()
        placePad()
        closeTools()
        flashStatus(if (Server.padOn) "조이스틱을 켰습니다 · 툴의 '조이스틱 조절'로 자리와 크기를 바꿀 수 있습니다" else "조이스틱을 껐습니다")
    }

    /** 조이스틱 조절: 방향키는 보내지 않고, 끌어서 옮기고 모서리 점으로 크기를 바꾼다. 키 버튼도 같이 옮길 수 있다. */
    private fun startPadEdit() {
        closeTools()
        if (!padAvailable) { flashStatus("조이스틱은 PC 프로그램 창에서만 쓸 수 있습니다"); return }
        if (!Server.padOn) { Server.padOn = true; updateTiles() }
        beginEdit()
    }

    /** 조절 모드로 들어간다. 위쪽 줄의 '완료'나 폰의 뒤로 가기로 끝난다. */
    private fun beginEdit() {
        if (inPip || drawRect.width() <= 0) return
        padEditing = true
        placePad()
        val keysVisible = if (keysAvailable) View.VISIBLE else View.GONE
        addKeyBtn.visibility = keysVisible
        keySizeBtns.visibility = keysVisible
        editHint.text = if (keysAvailable) "끌어서 옮깁니다 · 키 버튼은 누르면 바꾸거나 지울 수 있습니다 · 조이스틱은 오른쪽 아래 점으로 크기를 바꿉니다"
        else "조이스틱을 끌어서 옮기고, 오른쪽 아래 점을 끌어 크기를 바꿉니다"
        editBar.visibility = View.VISIBLE
    }

    private fun endPadEdit() {
        if (!padEditing) return
        padEditing = false
        pad.editing = false
        for (k in keyViews) k.editing = false
        editBar.visibility = View.GONE
        if (pad.visibility == View.VISIBLE) savePad()
    }

    /** 조절 중 화면 위쪽에 뜨는 줄: [키 추가] [작게] [크게] [완료]와 그 아래 한 줄 안내. */
    private fun buildEditBar(): LinearLayout {
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        fun pill(text: String, primary: Boolean = false, onClick: () -> Unit) =
            label(text, 13f, if (primary) C.onAccent else Color.WHITE, bold = primary).apply {
                background = if (primary) rounded(C.accent, 16) else rounded(Color.argb(235, 9, 15, 24), 16, Color.argb(170, 255, 255, 255))
                setPadding(dp(14), dp(8), dp(14), dp(8))
                gravity = Gravity.CENTER
                isClickable = true
                contentDescription = text
                setOnClickListener { onClick() }
            }
        fun gap() = LinearLayout.LayoutParams(wrap, wrap).apply { marginEnd = dp(6) }
        addKeyBtn = pill("키 추가") { addKey() }
        keySizeBtns = LinearLayout(this).apply {
            addView(pill("작게") { changeKeySize(-0.015f) }, gap())
            addView(pill("크게") { changeKeySize(0.015f) })
        }
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(addKeyBtn, gap())
            addView(keySizeBtns, gap())
            addView(pill("완료", primary = true) { endPadEdit() })
        }
        editHint = label("", 11.5f, Color.argb(235, 255, 255, 255)).apply {
            background = rounded(Color.argb(175, 9, 15, 24), 10)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            gravity = Gravity.CENTER
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(row)
            addView(editHint, LinearLayout.LayoutParams(wrap, wrap).apply { topMargin = dp(6) })
        }
    }

    // ---------- 키 버튼 ----------

    /** 지금 대상에 기억해 둔 키 버튼들을 화면에 올린다 (대상이 바뀌면 다시 부른다). */
    private fun loadKeys() {
        for (v in keyViews) { v.release(); stage.removeView(v) }
        keyViews.clear()
        keysFor = avd
        val saved = try { JSONArray(Server.keyButtons(avd)) } catch (_: Exception) { JSONArray() }
        for (i in 0 until saved.length()) {
            val o = saved.optJSONObject(i) ?: continue
            val name = o.optString("k")
            if (PcKeys.known(name)) newKeyView(name, o.optDouble("x", 0.5).toFloat(), o.optDouble("y", 0.5).toFloat())
        }
    }

    private fun newKeyView(name: String, x: Float, y: Float): KeyButtonView {
        val v = KeyButtonView(this, name,
            onKey = { n, down -> sendHold(n, down) },
            onDrag = { view, dx, dy, done -> moveKey(view, dx, dy, done) },
            onPick = { view -> editKey(view) })
        v.posX = x.coerceIn(0f, 1f)
        v.posY = y.coerceIn(0f, 1f)
        v.visibility = View.GONE
        // 조이스틱 바로 위, 안내 글자·입력 칸보다는 아래에 놓는다
        stage.addView(v, stage.indexOfChild(pad) + 1, FrameLayout.LayoutParams(dp(56), dp(56)))
        keyViews += v
        return v
    }

    private fun keySizePx() = (min(drawRect.width(), drawRect.height()) * Server.keySize).toInt().coerceIn(dp(34), dp(150))

    /** 키 버튼들을 보이거나 숨기고, 그림이 놓인 곳에 맞춰 크기와 자리를 정한다. */
    private fun placeKeys() {
        val show = keysAvailable && !inPip && drawRect.width() > 0
        val size = keySizePx()
        for (v in keyViews) {
            if (!show) {
                if (v.visibility == View.VISIBLE) { v.release(); v.visibility = View.GONE }
                continue
            }
            // 크기가 그대로면 다시 놓지 않는다 (배치를 다시 부르면 이 함수가 또 불린다)
            if (v.layoutParams.width != size) v.layoutParams = FrameLayout.LayoutParams(size, size)
            v.translationX = (drawRect.left + v.posX * drawRect.width() - size / 2f)
                .coerceIn(0f, (stage.width - size).coerceAtLeast(0).toFloat())
            v.translationY = (drawRect.top + v.posY * drawRect.height() - size / 2f)
                .coerceIn(0f, (stage.height - size).coerceAtLeast(0).toFloat())
            v.editing = padEditing
            v.visibility = View.VISIBLE
        }
    }

    /** 조절 중: 키 버튼이 손가락을 따라 움직이고, 손을 떼면 그 자리를 기억한다. */
    private fun moveKey(v: KeyButtonView, dx: Float, dy: Float, done: Boolean) {
        val size = v.width
        v.translationX = (v.translationX + dx).coerceIn(0f, (stage.width - size).coerceAtLeast(0).toFloat())
        v.translationY = (v.translationY + dy).coerceIn(0f, (stage.height - size).coerceAtLeast(0).toFloat())
        if (!done || drawRect.width() <= 0 || drawRect.height() <= 0) return
        v.posX = ((v.translationX + size / 2f - drawRect.left) / drawRect.width()).coerceIn(0f, 1f)
        v.posY = ((v.translationY + size / 2f - drawRect.top) / drawRect.height()).coerceIn(0f, 1f)
        saveKeys()
    }

    private fun saveKeys() {
        val arr = JSONArray()
        for (v in keyViews) arr.put(JSONObject().put("k", v.name).put("x", v.posX.toDouble()).put("y", v.posY.toDouble()))
        Server.saveKeyButtons(keysFor, arr.toString())
    }

    private fun changeKeySize(delta: Float) {
        Server.keySize = (Server.keySize + delta).coerceIn(0.08f, 0.32f)
        placeKeys()
    }

    /** 툴의 '키 버튼': 조절 모드로 들어가고, 아직 올린 키가 없으면 바로 고르게 한다. */
    private fun startKeyEdit() {
        closeTools()
        if (!padAvailable) { flashStatus("키 버튼은 PC 프로그램 창에서만 쓸 수 있습니다"); return }
        if (!keysAvailable) { flashStatus("키 버튼을 쓰려면 PC의 리모플을 1.0.5 이상으로 올려야 합니다"); return }
        beginEdit()
        if (padEditing && keyViews.isEmpty()) addKey()
    }

    /** 키를 여러 개 골라 한 번에 올린다 (숫자 줄, F1~F12처럼 여럿이 필요할 때 하나씩 올리지 않게). */
    private fun addKey() = pickKey("올릴 키를 고릅니다", multi = true) { names ->
        // 하나만 올릴 때는 엄지가 닿는 오른쪽 아래부터, 여러 개는 위쪽에서 가로로 줄지어 놓는다. 그다음은 끌어서 옮기면 된다
        val spots = freeSpots(bottomRightFirst = names.size == 1)
        names.forEachIndexed { i, name ->
            val (x, y) = spots.getOrNull(i) ?: (0.5f to 0.5f)
            newKeyView(name, x, y)
        }
        placeKeys()
        saveKeys()
    }

    /**
     * 새 키 버튼을 놓을 빈 자리들 (버튼 가운데, 보이는 화면 기준 0~1). 화면을 버튼 크기의 칸으로 나누고,
     * 다른 키 버튼이나 조이스틱이 이미 있는 칸은 뺀다.
     */
    private fun freeSpots(bottomRightFirst: Boolean): List<Pair<Float, Float>> {
        val w = drawRect.width(); val h = drawRect.height()
        if (w <= 0 || h <= 0) return emptyList()
        val step = keySizePx() * 1.08f
        val cols = (w / step).toInt().coerceAtLeast(1)
        val rows = (h / step).toInt().coerceAtLeast(1)
        // 여러 개를 놓을 때는 둘째 줄부터: 맨 윗줄은 조절 중에 위쪽 줄(키 추가·완료)에 가린다
        val rowOrder = if (bottomRightFirst) (0 until rows).toList() else (1 until rows) + 0
        val spots = ArrayList<Pair<Float, Float>>()
        for (r in rowOrder) for (c in 0 until cols) {
            val fromEdgeX = (c + 0.5f) * step / w
            val fromEdgeY = (r + 0.5f) * step / h
            val x = if (bottomRightFirst) 1f - fromEdgeX else fromEdgeX
            val y = if (bottomRightFirst) 1f - fromEdgeY else fromEdgeY
            val px = drawRect.left + x * w
            val py = drawRect.top + y * h
            val onKey = keyViews.any { kotlin.math.abs(it.posX - x) * w < step * 0.9f && kotlin.math.abs(it.posY - y) * h < step * 0.9f }
            val onPad = pad.visibility == View.VISIBLE &&
                px > pad.translationX - step / 2 && px < pad.translationX + pad.width + step / 2 &&
                py > pad.translationY - step / 2 && py < pad.translationY + pad.height + step / 2
            if (!onKey && !onPad) spots += x to y
        }
        return spots
    }

    /** 조절 중에 키 버튼을 눌렀을 때: 다른 키로 바꾸거나 지운다. */
    private fun editKey(v: KeyButtonView) {
        AlertDialog.Builder(this)
            .setTitle("${PcKeys.label(v.name)} 키 버튼")
            .setItems(arrayOf("다른 키로 바꾸기", "지우기")) { _, i ->
                if (i == 0) pickKey("바꿀 키를 고릅니다", multi = false) { v.name = it.first(); saveKeys() }
                else {
                    v.release()
                    stage.removeView(v)
                    keyViews -= v
                    saveKeys()
                }
            }
            .setNegativeButton("취소", null)
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    /**
     * 키 고르기 창: 묶음별로 키를 늘어놓는다.
     * multi가 아니면 하나를 누르는 순간 닫히면서 그 키를 돌려준다 (키 바꾸기).
     * multi면 여러 개를 눌러 고른 뒤 '올리기'로 한 번에 돌려준다. 이미 화면에 올린 키는 흐리게 보이고 고를 수 없다.
     */
    private fun pickKey(title: String, multi: Boolean, onPicked: (List<String>) -> Unit) {
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val land = isLandscape()
        var dialog: AlertDialog? = null
        val chosen = LinkedHashSet<String>()
        val have = if (multi) keyViews.map { it.name }.toSet() else emptySet()
        fun paint(cell: TextView, on: Boolean) {
            cell.background = pressable(if (on) rounded(C.accentSoft, 8, C.accent) else rounded(C.panel, 8, C.line), 8)
            cell.setTextColor(if (on) C.accent else C.text)
        }
        fun updateOk() {
            val ok = dialog?.getButton(AlertDialog.BUTTON_POSITIVE) ?: return
            ok.isEnabled = chosen.isNotEmpty()
            ok.text = if (chosen.isEmpty()) "올리기" else "${chosen.size}개 올리기"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        if (multi) box.addView(label("여러 개를 고른 뒤 '올리기'를 누릅니다. 아래로 내리면 글자와 그 밖의 키가 있습니다.", 12f, C.sub),
            LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(2) })
        for (group in PcKeys.groups) {
            box.addView(label(group.title, 12f, C.sub), LinearLayout.LayoutParams(match, wrap).apply { topMargin = dp(10); bottomMargin = dp(4) })
            // 글자가 긴 키(Space, Shift)가 있는 묶음은 칸을 넓게 잡는다
            val wide = group.keys.any { it.label.length > 3 }
            val cells = GridLayout(this).apply { columnCount = if (wide) (if (land) 6 else 4) else (if (land) 10 else 6) }
            for (key in group.keys) {
                val cell = label(key.label, 14f, C.text).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    setPadding(0, dp(9), 0, dp(9))
                    contentDescription = "${key.label} 키"
                }
                paint(cell, false)
                if (key.name in have) {
                    cell.alpha = 0.3f
                    cell.contentDescription = "${key.label} 키 (이미 올림)"
                } else {
                    cell.isClickable = true
                    cell.setOnClickListener {
                        if (!multi) { dialog?.dismiss(); onPicked(listOf(key.name)); return@setOnClickListener }
                        val on = chosen.add(key.name)
                        if (!on) chosen.remove(key.name)
                        paint(cell, on)
                        updateOk()
                    }
                }
                cells.addView(cell, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply {
                    width = 0
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                })
            }
            box.addView(cells, LinearLayout.LayoutParams(match, wrap))
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply {
                isScrollbarFadingEnabled = false   // 아래에 더 있다는 것이 보이게 스크롤 막대를 계속 보여 준다
                addView(box)
            })
            .setNegativeButton("취소", null)
            .setOnDismissListener { hideSystemBars() }
        if (multi) builder.setPositiveButton("올리기") { _, _ -> if (chosen.isNotEmpty()) onPicked(chosen.toList()) }
        dialog = builder.show()
        updateOk()
    }

    // ---------- 메뉴 동작 ----------

    /** 화면 아래 입력 줄: [글자 칸][⌫][보내기]. 폰 키보드로 쓰고 보내면 안드로이드 글자 칸에 붙여 넣는다. */
    /**
     * 글자 입력 칸: 흰 칸 하나뿐이다. 엔터로 보내고, 빈 칸에서 엔터·지우기를 누르면 그 키가 그대로 PC로 간다
     * (이미 보낸 글자를 지우거나, 게임 채팅을 보낼 때). 키보드를 내리면 칸도 같이 사라진다.
     */
    private fun buildTextBar(): View {
        textIn = object : EditText(this) {
            // 화면 키보드의 지우기는 키 입력이 아니라 '앞 글자 지우기' 요청으로 오므로 여기서 받는다
            override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
                val base = super.onCreateInputConnection(outAttrs) ?: return null
                return object : InputConnectionWrapper(base, true) {
                    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                        if (text.isEmpty() && beforeLength > 0) { sendKey("Backspace"); return true }
                        return super.deleteSurroundingText(beforeLength, afterLength)
                    }
                    override fun sendKeyEvent(event: KeyEvent): Boolean {
                        if (text.isEmpty() && event.keyCode == KeyEvent.KEYCODE_DEL) {
                            if (event.action == KeyEvent.ACTION_DOWN) sendKey("Backspace")
                            return true
                        }
                        return super.sendKeyEvent(event)
                    }
                }
            }

            // 폰에 붙인 진짜 키보드의 지우기
            override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
                if (keyCode == KeyEvent.KEYCODE_DEL && text.isEmpty()) { sendKey("Backspace"); return true }
                return super.onKeyDown(keyCode, event)
            }
        }.apply {
            hint = "쓰고 엔터로 보냅니다"
            setHintTextColor(Color.rgb(132, 147, 160))
            setTextColor(Color.rgb(16, 20, 28))
            textSize = 16f
            background = rounded(Color.WHITE, 12)
            elevation = dp(6).toFloat()
            setPadding(dp(14), dp(11), dp(14), dp(11))
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            isSingleLine = true
            setOnEditorActionListener { _, action, event ->
                val enterKey = event != null && event.keyCode == KeyEvent.KEYCODE_ENTER
                if (action == EditorInfo.IME_ACTION_SEND || enterKey) {
                    if (event == null || event.action == KeyEvent.ACTION_DOWN) submitText()
                    true
                } else false
            }
        }
        return textIn
    }

    private fun showTextBar() {
        textBar.visibility = View.VISIBLE
        kbBtn.visibility = View.VISIBLE
        textIn.requestFocus()
        // 보이게 한 직후에는 창 포커스가 아직이라 키보드가 안 뜰 때가 있어서 한 박자 뒤에 연다
        textIn.post {
            if (Build.VERSION.SDK_INT >= 30) window.insetsController?.show(WindowInsets.Type.ime())
            else getSystemService(InputMethodManager::class.java)?.showSoftInput(textIn, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideTextBar() {
        if (textBar.visibility != View.VISIBLE) return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(textIn.windowToken, 0)
        textIn.clearFocus()
        textBar.visibility = View.GONE
        kbBtn.visibility = View.INVISIBLE
        hideSystemBars()
    }

    /** 쓴 글자를 보낸다. 빈 칸이면 엔터를 보낸다 (게임 채팅 보내기·검색 등). */
    private fun submitText() {
        val s = textIn.text.toString()
        if (s.isEmpty()) { sendKey("Enter"); return }
        ws?.send(JSONObject().put("k", "text").put("s", s).toString())
        textIn.setText("")
    }

    private fun toggleAudio() {
        val on = !Server.audioOn
        Server.audioOn = on
        synchronized(lock) {
            if (on) { if (audio == null && ws != null) audio = AudioPlayer() }
            else { audio?.release(); audio = null }
        }
        ws?.send("{\"k\":\"audio\",\"on\":$on}")
        updateTiles()
        flashStatus(if (on) "소리를 켰습니다" else "소리를 껐습니다")
    }

    private fun cycleQuality() {
        Server.quality = when (Server.quality) { 720 -> 1080; 1080 -> 1600; else -> 720 }
        updateTiles()
        bufW = 0; bufH = 0
        reconnect(100)
    }

    // ---------- 절전 모드·연결 상태 ----------

    private fun togglePowerSave() {
        Server.powerSave = !Server.powerSave
        updateTiles()
        applyFpsCap()
        flashStatus(if (Server.powerSave) "절전 모드: 화면을 초당 ${SAVE_FPS}장만 받습니다" else "절전 모드를 껐습니다")
    }

    private fun toggleStats() {
        Server.showStats = !Server.showStats
        updateTiles()
        if (!Server.showStats) stats.visibility = View.GONE
    }

    /**
     * 1초마다 받은 화면 수를 세고, 2초마다 지연을 잰다.
     * 버튼 줄의 연결 아이콘 색(초록·노랑·빨강)과 툴 패널 머리글도 여기서 바꾼다.
     */
    private val statsTick = object : Runnable {
        var n = 0
        override fun run() {
            val fps = frames.getAndSet(0)
            if (!inPip) {
                if (n++ % 2 == 0) ws?.send("{\"k\":\"ping\",\"t\":${SystemClock.elapsedRealtime()}}")
                val rtt = rttMs
                val line = buildString {
                    append(if (rtt >= 0) "지연 ${rtt}ms" else "지연 —")
                    append(" · ${fps}fps")
                    if (codecName.isNotEmpty()) append(" · $codecName")
                    if (Server.powerSave) append(" · 절전")
                }
                netIcon.color = when {
                    ws == null -> C.off
                    rtt < 0 -> C.sub
                    rtt < 80 -> C.ok
                    rtt < 200 -> Color.rgb(255, 196, 61)
                    else -> C.danger
                }
                if (tools.visibility == View.VISIBLE) toolsSub.text = if (ws != null) line else "연결하는 중"
                if (Server.showStats) {
                    stats.text = line
                    stats.visibility = if (ws != null) View.VISIBLE else View.GONE
                }
            }
            main.postDelayed(this, 1000)
        }
    }

    // ---------- 화면 캡처 ----------

    /** 지금 화면을 PC에서 원본 크기로 받아 폰 갤러리(사진/Remople)에 저장한다. */
    private fun takeScreenshot() {
        if (busy) return
        busy = true
        showSticky("캡처하는 중…")
        val target = avd
        io.execute {
            val msg = try {
                val (png, r) = Server.screenshot(target)
                var bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: throw IOException("그림을 읽지 못했습니다")
                if (r % 4 != 0) {
                    // 세로 앱은 프레임버퍼가 누워 있으므로 보이는 방향(반시계 90°×r)으로 세운다
                    val m = Matrix().apply { postRotate(-90f * r) }
                    val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    bmp.recycle(); bmp = rotated
                }
                saveToGallery(bmp)
                bmp.recycle()
                "캡처를 갤러리(사진 › Remople)에 저장했습니다"
            } catch (e: AuthException) { "접속 비밀번호가 바뀌었습니다" }
            catch (e: Exception) { "캡처하지 못했습니다: ${e.message}" }
            main.post { busy = false; flashStatus(msg) }
        }
    }

    private fun saveToGallery(bmp: Bitmap) {
        val name = "Remople_${java.text.SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(java.util.Date())}.png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Remople")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("갤러리에 저장할 수 없습니다")
        try {
            contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                ?: throw IOException("갤러리에 저장할 수 없습니다")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    // ---------- 파일·APK 보내기 ----------

    private fun pickFiles() {
        if (busy) return
        busy = true   // 파일 고르는 동안 작은 창으로 바뀌지 않게
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_FILES)
        } catch (_: Exception) {
            busy = false
            flashStatus("파일을 고를 수 없습니다")
        }
    }

    @Deprecated("Activity 기본 API")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILES) return
        val uris = mutableListOf<Uri>()
        if (resultCode == RESULT_OK && data != null) {
            data.clipData?.let { c -> for (i in 0 until c.itemCount) uris += c.getItemAt(i).uri }
            if (uris.isEmpty()) data.data?.let { uris += it }
        }
        if (uris.isEmpty()) { busy = false; return }
        uploadFiles(uris)
    }

    /** 고른 파일을 차례로 보낸다. APK는 설치되고, 나머지는 안드로이드 Download 폴더로 간다. */
    private fun uploadFiles(uris: List<Uri>) {
        val target = avd
        showSticky("보내는 중…")
        io.execute {
            val results = mutableListOf<String>()
            for ((i, uri) in uris.withIndex()) {
                var name = "file"
                var size = -1L
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        c.getString(0)?.let { name = it }
                        if (!c.isNull(1)) size = c.getLong(1)
                    }
                }
                val prefix = if (uris.size > 1) "(${i + 1}/${uris.size}) " else ""
                val isApk = name.endsWith(".apk", ignoreCase = true)
                results += try {
                    val (_, message) = Server.upload(target, name, size,
                        open = { contentResolver.openInputStream(uri) ?: throw IOException("파일을 열 수 없습니다") },
                        progress = { pct ->
                            main.post {
                                showSticky(if (pct >= 100 && isApk) "${prefix}설치하는 중… $name" else "${prefix}보내는 중 $pct% · $name")
                            }
                        })
                    message
                } catch (e: AuthException) { "접속 비밀번호가 바뀌었습니다" }
                catch (e: Exception) { "$name: 보내지 못했습니다 (${e.message})" }
            }
            main.post {
                busy = false
                showSticky(results.joinToString("\n"))
                main.postDelayed(clearStatus, 4000)
            }
        }
    }

    // ---------- 인스턴스 바꾸기 ----------

    private fun chooseInstance() {
        if (busy) return
        io.execute {
            val list = try { Server.listInstances() } catch (_: IOException) { null }
            main.post {
                if (isFinishing) return@post
                if (list == null) { flashStatus("목록을 불러오지 못했습니다"); return@post }
                val others = list.filter { it.avd != avd }
                if (others.isEmpty()) { flashStatus("다른 인스턴스가 없습니다"); return@post }
                val names = others.map { it.name + when { it.booted -> "" ; it.running -> "  (부팅 중)"; else -> "  (꺼짐 · 누르면 켭니다)" } }
                AlertDialog.Builder(this)
                    .setTitle("인스턴스 바꾸기")
                    .setItems(names.toTypedArray()) { _, i -> switchTo(others[i]) }
                    .setNegativeButton("취소", null)
                    .setOnDismissListener { hideSystemBars() }
                    .show()
            }
        }
    }

    /** 다른 인스턴스로 넘어간다. 꺼져 있으면 켜고, 부팅이 끝나면 연결한다. */
    private fun switchTo(inst: Server.Instance) {
        busy = true
        showSticky(if (inst.booted) "${inst.name}(으)로 바꾸는 중…" else "${inst.name} 켜는 중… (1분쯤 걸립니다)")
        io.execute {
            var ready = inst.booted
            if (!ready) {
                try { if (!inst.running) Server.post("/api/instances/${Uri.encode(inst.avd)}/start") } catch (_: IOException) { }
                // 최대 3분까지 2초마다 부팅이 끝났는지 본다
                for (i in 0 until 90) {
                    Thread.sleep(2000)
                    if (isFinishing) return@execute
                    val now = try { Server.listInstances().firstOrNull { it.avd == inst.avd } } catch (_: IOException) { null }
                    if (now?.booted == true) { ready = true; break }
                }
            }
            main.post {
                busy = false
                if (!ready) { flashStatus("${inst.name}이(가) 아직 준비되지 않았습니다"); return@post }
                hideTextBar()
                avd = inst.avd
                instName = inst.name
                toolsTitle.text = inst.name
                devW = inst.width; devH = inst.height
                intent.putExtra(EXTRA_AVD, inst.avd).putExtra(EXTRA_NAME, inst.name)
                    .putExtra(EXTRA_W, inst.width).putExtra(EXTRA_H, inst.height)
                bufW = 0; bufH = 0
                reconnect(100)
                flashStatus("${inst.name}(으)로 바꿨습니다")
            }
        }
    }

    // ---------- 안내 글자 ----------

    private fun showStatus(t: String) {
        main.removeCallbacks(clearStatus)
        statusFlashing = false
        status.text = t
        status.visibility = View.VISIBLE
    }

    /** 화면이 계속 와도 사라지지 않는 진행 안내 (다음 안내가 오면 바뀐다). */
    private fun showSticky(t: String) {
        showStatus(t)
        statusFlashing = true
    }

    private fun flashStatus(t: String) {
        showStatus(t)
        statusFlashing = true
        main.postDelayed(clearStatus, 2500)
    }

    override fun onDestroy() {
        super.onDestroy()
        main.removeCallbacksAndMessages(null)
        disconnect()
        io.shutdown()
    }
}
