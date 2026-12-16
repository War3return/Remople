package com.remople.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.io.IOException
import java.util.concurrent.Executors

/**
 * 첫 화면. PC와 아직 연결 안 됐으면 PC 고르기, 연결됐으면 인스턴스 목록.
 * 켜져 있는 인스턴스는 지금 화면이 가로 카드로 보이고(세로 화면은 눕혀서), 카드를 누르면 원격이 열린다. 꺼진 것은 시작 버튼이 나온다.
 */
class MainActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    /** 미리보기 그림 받기 전용. 목록 받기(io)가 그림 때문에 밀리지 않게 따로 둔다. */
    private val previewIo = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var navBar: LinearLayout
    private lateinit var navRow: LinearLayout
    /** 아래 탭 줄에서 고른 탭: 0 = 화면, 1 = 설정 */
    private var tab = 0
    private var listBox: LinearLayout? = null
    private var subText: TextView? = null
    private var statusDot: View? = null
    private var updateBox: LinearLayout? = null
    private var updating = false
    @Volatile private var visible = false

    /** 목록의 카드 한 장. key가 같으면 다시 만들지 않고 미리보기 그림만 갈아 끼운다 (2초마다 깜빡이지 않게). */
    private class Card(val key: String, val view: View, val frame: RatioFrame?, val image: ImageView?, val hint: TextView?)
    private var cards = HashMap<String, Card>()
    private var shownKeys = emptyList<String>()
    /** 마지막으로 받은 미리보기. 원격 화면에서 돌아왔을 때 빈 카드가 잠깐 보이지 않게 남겨 둔다. */
    private val lastPreview = HashMap<String, Bitmap>()
    private var previewBusy = false
    /** 지금 미리보기를 받을 인스턴스들. 목록을 새로 받을 때마다 바뀐다. */
    @Volatile private var previewTargets = emptyList<String>()
    /** 시작을 누른 인스턴스. 부팅이 끝나면 자동으로 연다. */
    private var pendingOpen: String? = null

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            main.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Server.init(this)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(24))
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content)
        }
        // 아래 탭 줄 (PC와 연결된 뒤에만 보인다): 얇은 선 + 탭들
        navRow = LinearLayout(this)
        navBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(View(context).apply { setBackgroundColor(C.line) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            addView(navRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.bg)
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(navBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        // 화면 끝까지 그려지므로(안드로이드 15+) 상태바·내비게이션 바만큼 띄운다
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
    }

    /** 아래 탭 줄을 지금 고른 탭에 맞춰 다시 그린다. */
    private fun buildNav() {
        navRow.removeAllViews()
        listOf(Icon.SCREENS to "화면", Icon.SETTINGS to "설정").forEachIndexed { i, (icon, name) ->
            val on = tab == i
            val color = if (on) C.accent else C.sub
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(8))
                background = pressable(rounded(Color.TRANSPARENT, 12), 12)
                contentDescription = name
                setOnClickListener {
                    if (tab != i) {
                        tab = i
                        scroll.scrollTo(0, 0)
                        render()
                    }
                }
            }
            cell.addView(IconView(this, icon, color), LinearLayout.LayoutParams(dp(24), dp(24)))
            cell.addView(label(name, 11.5f, color, bold = on), lp(top = 3))
            navRow.addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        render()
    }

    override fun onPause() {
        super.onPause()
        visible = false
        main.removeCallbacks(poll)
        main.removeCallbacks(setupPoll)
    }

    private fun render(setupMessage: String? = null) {
        main.removeCallbacks(poll)
        main.removeCallbacks(setupPoll)
        content.removeAllViews()
        listBox = null
        cards = HashMap()
        shownKeys = emptyList()
        previewTargets = emptyList()
        subText = null
        statusDot = null
        updateBox = null
        tsBox = null
        lastTsKey = ""
        val connected = Server.configured && !forceSetup && setupMessage == null
        navBar.visibility = if (connected) View.VISIBLE else View.GONE
        if (!connected) showSetup(setupMessage)
        else {
            buildNav()
            if (tab == TAB_SETTINGS) showSettings() else showHome()
        }
    }

    // ---------- PC 연결 (앱 내장 테일스케일) ----------

    /** 이미 연결된 PC가 있어도 'PC 바꾸기'로 연결 화면을 연 경우 */
    private var forceSetup = false
    private var tsBox: LinearLayout? = null
    private var lastTsKey = ""
    private var pairing = false

    private val setupPoll = object : Runnable {
        override fun run() {
            refreshTailnet()
            main.postDelayed(this, 2000)
        }
    }

    private fun showSetup(message: String? = null) {
        content.addView(brandTitle(), lp(top = 24))
        content.addView(
            label("PC 리모플에서 원격을 켜고, PC와 같은 테일스케일 계정으로 여기서 로그인하면 내 PC가 아래에 나타납니다. " +
                "집 와이파이든 LTE든 어디서나 이어집니다.", 14f, C.sub),
            lp(top = 10)
        )
        if (message != null) content.addView(label(message, 14f, C.danger), lp(top = 14))
        tsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        tsBox!!.addView(label("테일스케일 켜는 중…", 14f, C.sub))
        content.addView(tsBox, lp(top = 20, match = true))
        if (forceSetup && Server.configured) {
            content.addView(button("취소 (${Server.displayHost} 계속 쓰기)") { forceSetup = false; render() }, lp(top = 16, match = true))
        }
        if (visible) main.post(setupPoll)

        content.addView(label("예전 방식: 브라우저 주소(QR)로 연결", 13f, C.sub), lp(top = 40))
        content.addView(button("QR 코드 찍기") { scanQr() }, lp(top = 8, match = true))

        content.addView(label("또는 주소 붙여넣기", 13f, C.sub), lp(top = 20))
        val input = EditText(this).apply {
            hint = "https://…/?t=…"
            setHintTextColor(C.off)
            setTextColor(C.text)
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            background = rounded(C.panel, 8, C.line)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            // 가로 화면에서 키보드가 전체 화면 입력창으로 바뀌지 않게, 키보드의 '이동' 키로도 연결되게
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setOnEditorActionListener { v, _, _ -> connectWith(v.text.toString()); true }
        }
        content.addView(input, lp(top = 8, match = true))
        content.addView(button("연결") { connectWith(input.text.toString()) }, lp(top = 10, match = true))
    }

    private fun refreshTailnet() {
        io.execute {
            val st = try {
                Tailnet.ensureStarted(this)
                Tailnet.status()
            } catch (e: Exception) {
                Tailnet.Status("Error", "", "", emptyList(), e.message ?: "")
            }
            main.post { showTailnet(st) }
        }
    }

    private fun showTailnet(st: Tailnet.Status) {
        val box = tsBox ?: return
        val key = st.state + st.authUrl + st.pcs.joinToString { it.name + it.online }
        if (key == lastTsKey) return
        lastTsKey = key
        box.removeAllViews()
        when {
            st.authUrl.isNotEmpty() -> {
                box.addView(label("처음 한 번, PC와 같은 테일스케일 계정으로 로그인해 주세요.", 14f))
                box.addView(button("테일스케일 로그인", primary = true) { openUrl(st.authUrl) }, lp(top = 10, match = true))
            }
            st.state == "Running" -> {
                box.addView(label("내 PC", 13f, C.sub))
                if (st.pcs.isEmpty()) box.addView(
                    label("아직 PC가 보이지 않습니다. PC 리모플에서 원격을 켜고, PC도 같은 테일스케일 계정으로 로그인했는지 확인해 주세요.", 14f, C.sub),
                    lp(top = 8)
                )
                for (pc in st.pcs) box.addView(pcRow(pc))
                box.addView(label("다른 테일스케일 계정으로 바꾸기", 13f, C.sub).apply {
                    setPadding(0, dp(16), 0, dp(6))
                    setOnClickListener { askLogout() }
                })
            }
            st.state == "Error" || st.state == "Stopped" ->
                box.addView(label("테일스케일을 켜지 못했습니다: ${st.error}", 14f, C.danger))
            else -> box.addView(label("테일스케일 연결 중…", 14f, C.sub))
        }
    }

    private fun pcRow(pc: Tailnet.Pc): View {
        val r = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(14))
        }
        r.addView(View(this).apply { background = rounded(if (pc.online) C.ok else C.off, 4) },
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(12) })
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(label(pc.label, 16f, bold = true).apply { isSingleLine = true })
        texts.addView(label(if (pc.online) "켜짐" else "꺼짐 (PC가 꺼져 있거나 리모플 원격이 꺼져 있습니다)", 12f, C.sub))
        r.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        r.addView(button("연결", primary = pc.online) { if (pc.online) startPair(pc) }.apply { if (!pc.online) alpha = 0.5f })
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(r)
        wrap.addView(View(this).apply { setBackgroundColor(C.line) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        return wrap
    }

    /** PC에 허용을 요청한다. PC 화면의 창에서 '예'를 누르면 이 폰 전용 비밀번호를 받는다. */
    private fun startPair(pc: Tailnet.Pc) {
        if (pairing) return
        pairing = true
        val code = (1000 + java.security.SecureRandom().nextInt(9000)).toString()
        val dlg = AlertDialog.Builder(this)
            .setTitle("${pc.label}에 연결")
            .setMessage("PC 화면에 뜬 창에서 '예'를 눌러 주세요.\n\n확인 번호: $code\n\nPC 창에 같은 번호가 보이는지 확인하세요.")
            .setCancelable(false)
            .setNegativeButton("닫기", null)
            .show()
        Thread {
            val err = try {
                Server.pair(pc, code); null
            } catch (e: Server.PairException) {
                e.message
            } catch (e: IOException) {
                "PC에 연결할 수 없습니다. PC 리모플의 원격이 켜져 있는지 확인해 주세요."
            }
            main.post {
                pairing = false
                if (dlg.isShowing) dlg.dismiss()
                if (err == null) {
                    forceSetup = false
                    tab = 0
                    toast("${pc.label}에 연결했습니다")
                    render()
                } else toast(err)
            }
        }.start()
    }

    private fun askLogout() {
        AlertDialog.Builder(this)
            .setTitle("테일스케일 계정 바꾸기")
            .setMessage("이 폰을 지금 테일스케일 계정에서 로그아웃하시겠습니까? 다시 로그인하면 그 계정의 PC가 보입니다.")
            .setPositiveButton("로그아웃") { _, _ ->
                io.execute {
                    runCatching { Tailnet.logout() }
                    main.post { lastTsKey = ""; refreshTailnet() }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (_: Exception) {
            toast("브라우저를 열 수 없습니다")
        }
    }

    // ---------- PC 연결 (예전 방식: QR) ----------

    private fun scanQr() {
        val options = GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
            .enableAutoZoom()
            .build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { connectWith(it.rawValue ?: "") }
            .addOnFailureListener { toast("QR 스캐너를 열 수 없습니다. 주소를 붙여넣어 주세요.") }
    }

    private fun connectWith(raw: String) {
        if (!Server.saveFromUrl(raw)) {
            toast("리모플 QR 주소가 아닙니다")
            return
        }
        // 주소를 넣느라 뜬 키보드가 다음 화면을 가리지 않게 내린다
        (getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
            .hideSoftInputFromWindow(content.windowToken, 0)
        io.execute {
            val error = try {
                Server.listInstances(); null
            } catch (e: AuthException) {
                "접속 비밀번호가 맞지 않습니다. PC에 지금 떠 있는 QR을 다시 찍어 주세요."
            } catch (e: IOException) {
                "PC에 연결할 수 없습니다. PC 리모플의 원격이 켜져 있는지, 폰의 Tailscale이 켜져 있는지 확인해 주세요."
            }
            main.post {
                if (error == null) { forceSetup = false; tab = 0; render() } else render(error)
            }
        }
    }

    // ---------- 인스턴스 목록 ----------

    private fun showHome() {
        content.addView(brandTitle(), lp(top = 8))
        updateBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(updateBox, lp(match = true))
        checkUpdate()

        // 연결 상태 한 줄: 점 색으로 이어졌는지 보인다
        val status = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        statusDot = View(this).apply { background = rounded(C.off, 4) }
        status.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
        subText = label("불러오는 중…", 13f, C.sub)
        status.addView(subText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(status, lp(top = 10, match = true))

        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listBox, lp(top = 14, match = true))

        if (visible) main.post(poll)
    }

    // ---------- 설정 탭 ----------

    private fun showSettings() {
        content.addView(label("설정", 23f, bold = true).apply { letterSpacing = -0.02f }, lp(top = 8))

        content.addView(label("연결한 PC", 13f, C.sub), lp(top = 24))
        val pc = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(C.panel, 14, C.line)
            setPadding(dp(16), dp(10), dp(10), dp(10))
        }
        pc.addView(label(Server.displayHost, 16f, bold = true).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        pc.addView(button("PC 바꾸기") { askReconnect() })
        content.addView(pc, lp(top = 8, match = true))

        content.addView(label("원격 화질", 13f, C.sub), lp(top = 28))
        content.addView(
            chipRow(listOf(720 to "가볍게", 1080 to "보통", 1600 to "선명하게"), { Server.quality }) { Server.quality = it },
            lp(top = 8, match = true))
        content.addView(label("밖에서 데이터로 쓸 땐 '가볍게'를 추천합니다", 12f, C.sub), lp(top = 8))

        content.addView(label("홈으로 나가면", 13f, C.sub), lp(top = 28))
        content.addView(
            chipRow(listOf(true to "작은 창으로 계속 보기", false to "원격 멈추기"), { Server.autoPip }) { Server.autoPip = it },
            lp(top = 8, match = true))

        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
        if (version != null) content.addView(label("리모플 폰 앱 $version", 12f, C.sub), lp(top = 36))
    }

    /** 머리의 로고 심볼 + 이름. */
    private fun brandTitle(): LinearLayout = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(ImageView(context).apply { setImageResource(R.drawable.logo_mark) },
            LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(10) })
        addView(label("리모플", 23f, bold = true).apply { letterSpacing = -0.02f })
    }

    /** 여럿 중 하나를 고르는 칩 줄. 고른 칩은 민트 테두리로 표시한다 (꽉 채운 색은 주 버튼만 쓴다). */
    private fun <T> chipRow(options: List<Pair<T, String>>, current: () -> T, pick: (T) -> Unit): LinearLayout {
        val row = LinearLayout(this)
        val chips = mutableListOf<Pair<T, TextView>>()
        fun restyle() = chips.forEach { (value, chip) -> styleChip(chip, value == current()) }
        options.forEachIndexed { i, (value, name) ->
            val chip = label(name, 14f).apply {
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(11), dp(6), dp(11))
            }
            chip.setOnClickListener { pick(value); restyle() }
            chips += value to chip
            row.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) marginStart = dp(8) })
        }
        restyle()
        return row
    }

    // ---------- 자동 업데이트 ----------

    /** PC에 새 버전 폰 앱이 있으면 목록 위에 알림 줄을 띄운다. */
    private fun checkUpdate() {
        if (updating) return
        io.execute {
            val newer = try { Updater.newerVersion(this) } catch (_: IOException) { null }
            main.post {
                val box = updateBox ?: return@post
                box.removeAllViews()
                if (newer == null || updating) return@post
                val row = LinearLayout(this).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    background = rounded(C.accentSoft, 14, C.accent)
                    setPadding(dp(14), dp(10), dp(10), dp(10))
                }
                val text = label("새 버전이 있습니다 (지금 ${Updater.installedVersion(this)} → $newer)", 14f)
                row.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(button("업데이트", primary = true) { startUpdate(text) })
                box.addView(row, lp(top = 12, match = true))
            }
        }
    }

    private fun startUpdate(text: TextView) {
        if (updating || !Updater.ensureInstallAllowed(this)) return
        updating = true
        text.text = "받는 중… 0%"
        io.execute {
            val error = try {
                Updater.downloadAndInstall(this) { pct -> main.post { text.text = "받는 중… $pct%" } }
                null
            } catch (e: Exception) { e.message ?: "알 수 없는 오류" }
            main.post {
                updating = false
                text.text = if (error == null) "설치 확인 창에서 '업데이트'를 눌러 주세요" else "업데이트 실패: $error"
            }
        }
    }

    private fun styleChip(v: TextView, on: Boolean) {
        v.background = pressable(if (on) rounded(C.accentSoft, 12, C.accent) else rounded(C.panel, 12, C.line), 12)
        v.setTextColor(if (on) C.accent else C.text)
        v.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun refresh() {
        io.execute {
            val result = try {
                Result.success(Server.listInstances())
            } catch (e: IOException) {
                Result.failure(e)
            }
            main.post { if (visible && listBox != null) show(result) }
        }
    }

    private fun show(result: Result<List<Server.Instance>>) {
        val box = listBox ?: return
        val list = result.getOrElse { e ->
            subText?.text = when {
                e is AuthException && Server.viaTailnet ->
                    "PC에서 이 폰의 연결을 끊었습니다. 아래 설정 탭의 'PC 바꾸기'에서 다시 연결해 주세요."
                e is AuthException ->
                    "접속 비밀번호가 바뀌었습니다. 아래 설정 탭의 'PC 바꾸기'로 다시 연결해 주세요."
                Server.viaTailnet ->
                    "PC에 연결할 수 없습니다 (${Server.displayHost}). PC가 켜져 있고 리모플의 원격이 켜져 있는지 확인해 주세요."
                else ->
                    "PC에 연결할 수 없습니다 (${Server.displayHost}). PC가 켜져 있는지, 폰의 Tailscale이 켜져 있는지 확인해 주세요."
            }
            subText?.setTextColor(C.danger)
            statusDot?.background = rounded(C.danger, 4)
            return
        }
        subText?.text = "${Server.displayHost}의 화면 ${list.size}개"
        subText?.setTextColor(C.sub)
        statusDot?.background = rounded(C.ok, 4)

        val open = pendingOpen?.let { p -> list.firstOrNull { it.avd == p && it.booted } }
        if (open != null) {
            pendingOpen = null
            openPlayer(open)
        }

        // 상태가 그대로인 카드는 그대로 두고, 바뀐 것만 새로 만든다
        val keys = list.map { cardKey(it) }
        if (keys != shownKeys || box.childCount == 0) {
            shownKeys = keys
            box.removeAllViews()
            if (list.isEmpty()) box.addView(
                label("보여 줄 화면이 없습니다. PC에서 LD플레이어를 켜거나, PC 리모플의 '창 추가'로 프로그램 창을 넣어 주세요.", 14f, C.sub),
                lp(top = 16))
            val next = HashMap<String, Card>()
            list.forEachIndexed { i, inst ->
                val card = cards[inst.avd]?.takeIf { it.key == keys[i] } ?: makeCard(inst, keys[i])
                next[inst.avd] = card
                box.addView(card.view, lp(top = if (i == 0) 0 else 14, match = true))
            }
            cards = next
            lastPreview.keys.retainAll(next.keys)
        }
        loadPreviews(list.filter { it.booted }.map { it.avd })
    }

    private fun cardKey(inst: Server.Instance) =
        "${inst.avd}|${inst.name}|${inst.width}x${inst.height}|${inst.running}|${inst.booted}|${inst.canStop}|${pendingOpen == inst.avd}"

    /** 켜져 있는 인스턴스: 지금 화면이 보이는 카드. 누르면 원격이 열린다. */
    private fun makeCard(inst: Server.Instance, key: String): Card {
        if (!inst.booted) return Card(key, offCard(inst), null, null, null)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val shade = C.shade

        val frame = RatioFrame(this).apply {
            // 세로 화면도 눕혀서 보여 주므로 카드는 늘 가로다
            if (inst.width > 0 && inst.height > 0)
                ratio = maxOf(inst.width, inst.height).toFloat() / minOf(inst.width, inst.height)
            background = rounded(C.panel, 18, C.line)
            clipToOutline = true
            val ripple = TypedValue()
            if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true))
                foreground = context.getDrawable(ripple.resourceId)
            setOnClickListener { openPlayer(inst) }
        }
        val image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        frame.addView(image, FrameLayout.LayoutParams(match, match))
        val hint = label("화면 불러오는 중…", 13f, C.sub).apply {
            gravity = Gravity.CENTER
            setPadding(dp(24), 0, dp(24), dp(28))
        }
        frame.addView(hint, FrameLayout.LayoutParams(match, match))

        val tag = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(shade, 14)
            setPadding(dp(10), dp(7), dp(12), dp(7))
        }
        tag.addView(View(this).apply { background = rounded(C.ok, 4) },
            LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
        tag.addView(label(inst.name, 14f, Color.WHITE, bold = true).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(190)
        })
        frame.addView(tag, FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(10), dp(10), dp(10), dp(10))
        })
        if (inst.canStop) frame.addView(
            label("중지", 13f, Color.WHITE).apply {
                background = rounded(shade, 14)
                setPadding(dp(16), dp(9), dp(16), dp(9))
                setOnClickListener { askStop(inst) }
            },
            FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(dp(10), dp(10), dp(10), dp(10))
            })

        val card = Card(key, frame, frame, image, hint)
        lastPreview[inst.avd]?.let { showPreview(card, it) }
        return card
    }

    private fun showPreview(card: Card, bmp: Bitmap) {
        card.image?.setImageBitmap(bmp)
        card.frame?.ratio = bmp.width.toFloat() / bmp.height
        card.hint?.visibility = View.GONE
    }

    /**
     * 켜져 있는 인스턴스의 미리보기를 이 화면이 보이는 동안 계속 돌아가며 받는다 (한 바퀴에 1초 안팎).
     * 원격 화면처럼 매끄럽지는 않아도 첫 화면에서 게임이 어떻게 돌아가는지 보인다.
     */
    private fun loadPreviews(avds: List<String>) {
        previewTargets = avds
        if (previewBusy || avds.isEmpty()) return
        previewBusy = true
        previewIo.execute {
            try {
                while (visible) {
                    val round = previewTargets
                    if (round.isEmpty()) break
                    val began = android.os.SystemClock.elapsedRealtime()
                    for (avd in round) {
                        if (!visible) break
                        val bytes = try { Server.preview(avd) } catch (_: IOException) { null }
                        val bmp = bytes?.takeIf { it.isNotEmpty() }
                            ?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                            ?.let { sideways(it) }
                        main.post { applyPreview(avd, bytes, bmp) }
                    }
                    val rest = PREVIEW_ROUND_MS - (android.os.SystemClock.elapsedRealtime() - began)
                    if (rest > 0) Thread.sleep(rest)
                }
            } catch (_: InterruptedException) {
            } finally {
                main.post { previewBusy = false }
            }
        }
    }

    /** 세로로 긴 화면은 왼쪽으로 눕혀서(화면 위쪽이 카드 왼쪽으로) 모든 카드가 가로로 꽉 차게 한다. */
    private fun sideways(bmp: Bitmap): Bitmap {
        if (bmp.height <= bmp.width) return bmp
        val turn = android.graphics.Matrix().apply { postRotate(-90f) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, turn, true)
    }

    private fun applyPreview(avd: String, bytes: ByteArray?, bmp: Bitmap?) {
        val card = cards[avd] ?: return
        val image = card.image ?: return
        when {
            bmp != null -> {
                lastPreview[avd] = bmp
                showPreview(card, bmp)
            }
            // PC가 화면을 못 잡았다 (창이 최소화돼 있을 때 등). 열면 창이 되살아난다.
            bytes != null -> {
                lastPreview.remove(avd)
                image.setImageDrawable(null)
                card.hint?.text = "미리보기를 가져오지 못했습니다.\n누르면 열립니다."
                card.hint?.visibility = View.VISIBLE
            }
            // 미리보기가 없는 예전 PC 앱이거나 잠깐 끊김: 받아 둔 그림이 있으면 그대로 둔다
            lastPreview[avd] == null -> card.hint?.text = "누르면 열립니다."
        }
    }

    /** 꺼져 있거나 켜지는 중인 인스턴스: 이름과 시작 버튼만 있는 낮은 카드. */
    private fun offCard(inst: Server.Instance): View {
        val r = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(C.panel, 14, C.line)
            setPadding(dp(16), dp(14), dp(12), dp(14))
        }
        val dot = View(this).apply {
            background = rounded(if (inst.booted) C.ok else if (inst.running) C.warn else C.off, 4)
        }
        r.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(12) })

        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(label(inst.name, 16f, bold = true).apply { isSingleLine = true })
        val state = when {
            inst.booted -> "켜짐"
            inst.running -> "부팅 중…"
            pendingOpen == inst.avd -> "켜는 중…"
            else -> "꺼짐"
        }
        texts.addView(label("${inst.width}×${inst.height} · $state", 12f, C.sub))
        r.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        if (inst.running && inst.canStop) {
            r.addView(button("중지") { askStop(inst) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) })
        }
        val action = when {
            inst.booted -> button("열기", primary = true) { openPlayer(inst) }
            inst.running || pendingOpen == inst.avd -> button("기다리는 중", primary = false) { }.apply { alpha = 0.6f }
            else -> button("시작", primary = true) { start(inst) }
        }
        r.addView(action)
        return r
    }

    private fun start(inst: Server.Instance) {
        pendingOpen = inst.avd
        io.execute {
            val err = try { Server.post("/api/instances/${android.net.Uri.encode(inst.avd)}/start"); null } catch (e: IOException) { e.message }
            main.post {
                if (err != null) { pendingOpen = null; toast("시작하지 못했습니다: $err") }
                refresh()
            }
        }
    }

    private fun askStop(inst: Server.Instance) {
        AlertDialog.Builder(this)
            .setTitle("${inst.name} 중지")
            .setMessage("지금 상태를 저장하고 끄시겠습니까?")
            .setPositiveButton("중지") { _, _ ->
                io.execute {
                    try { Server.post("/api/instances/${android.net.Uri.encode(inst.avd)}/stop") } catch (_: IOException) { }
                    main.post { refresh() }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun askReconnect() {
        AlertDialog.Builder(this)
            .setTitle("PC 바꾸기")
            .setMessage("다른 PC에 연결하거나, 이 PC에 다시 연결하시겠습니까?")
            .setPositiveButton("PC 고르기") { _, _ -> forceSetup = true; render() }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun openPlayer(inst: Server.Instance) {
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_AVD, inst.avd)
            putExtra(PlayerActivity.EXTRA_NAME, inst.name)
            putExtra(PlayerActivity.EXTRA_W, inst.width)
            putExtra(PlayerActivity.EXTRA_H, inst.height)
        })
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun lp(top: Int = 0, match: Boolean = false) = LinearLayout.LayoutParams(
        if (match) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(top) }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
        previewIo.shutdown()
    }
}

/**
 * 가로 폭에 맞춰 세로를 정하는 틀. ratio = 가로÷세로 (미리보기 그림의 비율을 그대로 따른다).
 * 혹시 세로로 긴 비율이 들어와도 카드가 화면을 다 차지하지 않게 폭만큼까지만 키운다.
 */
private const val TAB_SETTINGS = 1

/** 미리보기를 한 바퀴 도는 데 들이는 최소 시간. 짧을수록 자주 바뀌지만 PC와 데이터를 더 쓴다. */
private const val PREVIEW_ROUND_MS = 1000L

private class RatioFrame(ctx: Context) : FrameLayout(ctx) {
    var ratio = 16f / 9f
        set(v) {
            if (v > 0f && v != field) { field = v; requestLayout() }
        }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = minOf(w / ratio, w.toFloat()).toInt()
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
    }
}
