package com.remople.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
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
 * 첫 화면. PC와 아직 연결 안 됐으면 QR 찍기, 연결됐으면 인스턴스 목록(시작·열기·중지).
 */
class MainActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var content: LinearLayout
    private var listBox: LinearLayout? = null
    private var subText: TextView? = null
    private var updateBox: LinearLayout? = null
    private var updating = false
    private var visible = false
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
        val scroll = ScrollView(this).apply {
            setBackgroundColor(C.bg)
            isFillViewport = true
            addView(content)
        }
        // 화면 끝까지 그려지므로(안드로이드 15+) 상태바·내비게이션 바만큼 띄운다
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(scroll)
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
        subText = null
        updateBox = null
        tsBox = null
        lastTsKey = ""
        if (!Server.configured || forceSetup || setupMessage != null) showSetup(setupMessage) else showHome()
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
        content.addView(label("리모플", 24f, bold = true), lp(top = 24))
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
        io.execute {
            val error = try {
                Server.listInstances(); null
            } catch (e: AuthException) {
                "접속 비밀번호가 맞지 않습니다. PC에 지금 떠 있는 QR을 다시 찍어 주세요."
            } catch (e: IOException) {
                "PC에 연결할 수 없습니다. PC 리모플의 원격이 켜져 있는지, 폰의 Tailscale이 켜져 있는지 확인해 주세요."
            }
            main.post {
                if (error == null) { forceSetup = false; render() } else render(error)
            }
        }
    }

    // ---------- 인스턴스 목록 ----------

    private fun showHome() {
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label("리모플", 24f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(label("PC 바꾸기", 13f, C.sub).apply {
            setPadding(dp(10), dp(8), 0, dp(8))
            setOnClickListener { askReconnect() }
        })
        content.addView(header, lp(top = 8, match = true))
        updateBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(updateBox, lp(match = true))
        checkUpdate()
        subText = label("불러오는 중…", 13f, C.sub)
        content.addView(subText, lp(top = 2))
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listBox, lp(top = 12, match = true))

        content.addView(label("화질", 13f, C.sub), lp(top = 28))
        val qRow = LinearLayout(this)
        val chips = mutableListOf<TextView>()
        for ((q, name) in listOf(720 to "가볍게", 1080 to "보통", 1600 to "선명하게")) {
            val chip = label(name, 14f).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
                tag = q
            }
            chip.setOnClickListener {
                Server.quality = q
                chips.forEach { styleChip(it, it.tag == q) }
            }
            styleChip(chip, Server.quality == q)
            chips += chip
            qRow.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        }
        content.addView(qRow, lp(top = 8, match = true))
        content.addView(label("밖에서 데이터로 쓸 땐 '가볍게'를 추천합니다", 12f, C.sub), lp(top = 6))

        content.addView(label("홈으로 나가면", 13f, C.sub), lp(top = 24))
        val pRow = LinearLayout(this)
        val pChips = mutableListOf<TextView>()
        for ((on, name) in listOf(true to "작은 창으로 계속 보기", false to "원격 멈추기")) {
            val chip = label(name, 14f).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(9), 0, dp(9))
                tag = on
            }
            chip.setOnClickListener {
                Server.autoPip = on
                pChips.forEach { styleChip(it, it.tag == on) }
            }
            styleChip(chip, Server.autoPip == on)
            pChips += chip
            pRow.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        }
        content.addView(pRow, lp(top = 8, match = true))

        if (visible) main.post(poll)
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
                    background = rounded(C.panel, 10, C.accent)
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
        v.background = if (on) rounded(C.accent, 8) else rounded(C.panel, 8, C.line)
        v.setTextColor(if (on) Color.WHITE else C.text)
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
                    "PC에서 이 폰의 연결을 끊었습니다. 오른쪽 위 'PC 바꾸기'에서 다시 연결해 주세요."
                e is AuthException ->
                    "접속 비밀번호가 바뀌었습니다. 오른쪽 위 'PC 바꾸기'로 다시 연결해 주세요."
                Server.viaTailnet ->
                    "PC에 연결할 수 없습니다 (${Server.displayHost}). PC가 켜져 있고 리모플의 원격이 켜져 있는지 확인해 주세요."
                else ->
                    "PC에 연결할 수 없습니다 (${Server.displayHost}). PC가 켜져 있는지, 폰의 Tailscale이 켜져 있는지 확인해 주세요."
            }
            subText?.setTextColor(C.danger)
            return
        }
        subText?.text = "${Server.displayHost} · 인스턴스 ${list.size}개"
        subText?.setTextColor(C.sub)

        val open = pendingOpen?.let { p -> list.firstOrNull { it.avd == p && it.booted } }
        if (open != null) {
            pendingOpen = null
            openPlayer(open)
        }

        box.removeAllViews()
        if (list.isEmpty()) box.addView(label("인스턴스가 없습니다. PC에서 먼저 만들어 주세요.", 14f, C.sub), lp(top = 16))
        for (inst in list) box.addView(row(inst))
    }

    private fun row(inst: Server.Instance): View {
        val r = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(14), 0, dp(14))
        }
        val dot = View(this).apply {
            background = rounded(if (inst.booted) C.ok else if (inst.running) C.accent else C.off, 4)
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

        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(r)
        wrap.addView(View(this).apply { setBackgroundColor(C.line) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        return wrap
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
    }
}
