package com.remople.app

import android.content.Context
import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 접속 비밀번호(토큰)가 틀렸을 때. PC에서 비밀번호를 새로 만들면 생긴다. */
class AuthException : IOException("unauthorized")

/**
 * PC 앱플레이어 원격 서버 주소·토큰을 저장하고 API를 부른다.
 * 서버는 브라우저용으로 쿠키(ap_token)로 확인하므로, 앱도 같은 쿠키를 직접 붙인다.
 */
object Server {
    private lateinit var prefs: SharedPreferences
    private lateinit var appCtx: Context

    fun init(ctx: Context) {
        if (::prefs.isInitialized) return
        appCtx = ctx.applicationContext
        prefs = appCtx.getSharedPreferences("server", Context.MODE_PRIVATE)
        // 앱 내장 테일스케일로 짝지은 PC면 미리 켜 둔다 (붙는 데 몇 초 걸린다)
        if (viaTailnet) Thread { runCatching { Tailnet.ensureStarted(appCtx) } }.start()
    }

    /** 앱 내장 테일스케일로 짝지은 PC인지 (아니면 예전 QR 주소). */
    val viaTailnet: Boolean get() = prefs.getString("pcIp", null) != null

    /** PC 서버 주소. 내장 테일스케일이면 127.0.0.1의 중계 포트. 처음 부를 때 테일스케일을 켜므로 잠깐 걸릴 수 있다. */
    val baseUrl: String?
        get() = prefs.getString("pcIp", null)?.let { Tailnet.localBase(appCtx, it) } ?: prefs.getString("base", null)
    private val token: String? get() = prefs.getString("token", null)
    val configured: Boolean get() = (viaTailnet || prefs.getString("base", null) != null) && token != null

    /** 화면에 보여 줄 PC 이름·주소 (토큰 없이). */
    val displayHost: String
        get() = prefs.getString("pcName", null)
            ?: prefs.getString("base", null)?.toHttpUrlOrNull()?.host ?: ""

    /** PC가 짝짓기를 거절했거나 응답하지 않았을 때. */
    class PairException(message: String) : IOException(message)

    /**
     * 테일넷의 PC에 짝짓기를 요청한다. PC 화면에 허용 창이 뜨고, '예'를 누르면 이 폰 전용 비밀번호를 받아 저장한다.
     * code는 폰과 PC 화면에 같이 보여 주는 확인 번호. 최대 2분 기다린다.
     */
    @Throws(IOException::class)
    fun pair(pc: Tailnet.Pc, code: String) {
        val base = Tailnet.localBase(appCtx, pc.ip)
        val name = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
        val body = org.json.JSONObject().put("name", name).put("code", code).toString()
            .toRequestBody("application/json".toMediaType())
        val client = http.newBuilder().readTimeout(2, TimeUnit.MINUTES).build()
        client.newCall(Request.Builder().url("$base/api/pair").post(body).build()).execute().use { r ->
            when (r.code) {
                200 -> {
                    val t = org.json.JSONObject(r.body!!.string()).optString("token")
                    if (t.length < 16) throw IOException("PC 응답이 올바르지 않습니다")
                    prefs.edit()
                        .putString("pcIp", pc.ip)
                        .putString("pcName", pc.label)
                        .putString("token", t)
                        .remove("base")
                        .apply()
                }
                403 -> throw PairException("PC에서 허용하지 않았습니다")
                429 -> throw PairException("PC에 다른 허용 창이 떠 있습니다. 그 창을 먼저 닫아 주세요.")
                404 -> throw PairException("PC 리모플이 옛 버전입니다. PC 앱을 업데이트해 주세요.")
                else -> throw IOException("HTTP ${r.code}")
            }
        }
    }

    /** 화질 = 긴 변 픽셀 (720 / 1080 / 1600). */
    var quality: Int
        get() = prefs.getInt("quality", 1080)
        set(v) = prefs.edit().putInt("quality", v).apply()

    var audioOn: Boolean
        get() = prefs.getBoolean("audio", false)
        set(v) = prefs.edit().putBoolean("audio", v).apply()

    /** PC QR 코드의 주소(예: https://pc.tailxxxx.ts.net:8450/?t=...)를 저장한다. 앱플레이어 주소가 아니면 false. */
    fun saveFromUrl(raw: String): Boolean {
        val url = raw.trim().toHttpUrlOrNull() ?: return false
        val t = url.queryParameter("t") ?: return false
        if (t.length < 16) return false
        prefs.edit()
            .putString("base", "${url.scheme}://${url.host}:${url.port}")
            .putString("token", t)
            .remove("pcIp")
            .remove("pcName")
            .apply()
        return true
    }

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    fun request(path: String): Request.Builder =
        Request.Builder().url(baseUrl + path).header("Cookie", "ap_token=$token")

    data class Instance(
        val avd: String, val name: String, val width: Int, val height: Int,
        val running: Boolean, val booted: Boolean,
        /** false면 폰에서 끌 수 없다 (PC 프로그램 창). 예전 PC 앱은 이 값을 안 보내므로 없으면 true. */
        val canStop: Boolean = true,
    )

    /** 인스턴스 목록. 네트워크에서 부르므로 화면 스레드에서 부르지 말 것. */
    @Throws(IOException::class)
    fun listInstances(): List<Instance> {
        http.newCall(request("/api/instances").build()).execute().use { r ->
            if (r.code == 401) throw AuthException()
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val arr = JSONArray(r.body!!.string())
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Instance(
                    o.getString("avd"), o.getString("name"), o.getInt("width"), o.getInt("height"),
                    o.getBoolean("running"), o.getBoolean("booted"), o.optBoolean("canStop", true),
                )
            }
        }
    }

    /**
     * 첫 화면 카드에 넣을 작은 미리보기(JPEG).
     * 빈 배열 = PC가 지금 화면을 못 잡음(창이 최소화돼 있을 때 등), null = 미리보기가 없는 예전 PC 앱이거나 인스턴스가 사라짐.
     */
    @Throws(IOException::class)
    fun preview(avd: String): ByteArray? =
        http.newCall(request("/api/instances/${android.net.Uri.encode(avd)}/preview").build()).execute().use { r ->
            when (r.code) {
                200 -> r.body!!.bytes()
                204 -> ByteArray(0)
                401 -> throw AuthException()
                else -> null
            }
        }

    /** 절전 모드: 화면을 초당 15장까지만 받는다. */
    var powerSave: Boolean
        get() = prefs.getBoolean("powerSave", false)
        set(v) = prefs.edit().putBoolean("powerSave", v).apply()

    /** 화면 왼쪽 위에 지연·프레임 수를 보여 줄지. */
    var showStats: Boolean
        get() = prefs.getBoolean("stats", false)
        set(v) = prefs.edit().putBoolean("stats", v).apply()

    /** PC 프로그램 창에서 화면 위 조이스틱(방향키)을 보여 줄지. */
    var padOn: Boolean
        get() = prefs.getBoolean("pad", true)
        set(v) = prefs.edit().putBoolean("pad", v).apply()

    /** 조이스틱 가운데의 자리: 보이는 화면의 가로·세로를 0~1로 본 값. */
    var padX: Float
        get() = prefs.getFloat("padX", 0.13f)
        set(v) = prefs.edit().putFloat("padX", v).apply()
    var padY: Float
        get() = prefs.getFloat("padY", 0.62f)
        set(v) = prefs.edit().putFloat("padY", v).apply()

    /** 조이스틱 크기: 보이는 화면의 짧은 변을 1로 본 값. */
    var padSize: Float
        get() = prefs.getFloat("padSize", 0.36f)
        set(v) = prefs.edit().putFloat("padSize", v).apply()

    /** 키 버튼 크기: 보이는 화면의 짧은 변을 1로 본 값. */
    var keySize: Float
        get() = prefs.getFloat("keySize", 0.15f)
        set(v) = prefs.edit().putFloat("keySize", v).apply()

    /**
     * 화면에 올려 둔 키 버튼들. 게임마다 쓰는 키가 달라서 대상(PC 프로그램 창)마다 따로 기억한다.
     * JSON 배열: [{"k":"Alt","x":0.9,"y":0.8}, …] — k는 키 이름(PcKeys), x·y는 버튼 가운데의 자리(보이는 화면 기준 0~1).
     */
    fun keyButtons(avd: String): String = prefs.getString("keys:$avd", null) ?: "[]"
    fun saveKeyButtons(avd: String, json: String) = prefs.edit().putString("keys:$avd", json).apply()

    /** 홈으로 나가면 작은 창(PiP)으로 계속 보여 줄지. */
    var autoPip: Boolean
        get() = prefs.getBoolean("autoPip", true)
        set(v) = prefs.edit().putBoolean("autoPip", v).apply()

    /** 파일 보내기·업데이트 받기처럼 오래 걸리는 요청용. */
    private val slowHttp: OkHttpClient by lazy {
        http.newBuilder().readTimeout(10, TimeUnit.MINUTES).writeTimeout(10, TimeUnit.MINUTES).build()
    }

    private fun check(r: okhttp3.Response) {
        if (r.code == 401) throw AuthException()
        if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
    }

    /** PC에 들어 있는 폰 앱의 versionCode. 없으면 0. */
    @Throws(IOException::class)
    fun latestAppVersion(): Int =
        http.newCall(request("/api/app").build()).execute().use { r ->
            check(r)
            org.json.JSONObject(r.body!!.string()).optInt("versionCode", 0)
        }

    /** 새 버전 APK를 받아 파일로 저장한다. progress(0~100) */
    @Throws(IOException::class)
    fun downloadApp(dest: java.io.File, progress: (Int) -> Unit) {
        slowHttp.newCall(request("/app.apk").build()).execute().use { r ->
            check(r)
            val body = r.body!!
            val total = body.contentLength()
            body.byteStream().use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        if (pct != last) { last = pct; progress(pct) }
                    }
                }
            }
        }
    }

    /** 지금 화면 PNG와 회전값(반시계 90°×N). */
    @Throws(IOException::class)
    fun screenshot(avd: String): Pair<ByteArray, Int> =
        slowHttp.newCall(request("/api/instances/${android.net.Uri.encode(avd)}/screenshot").build()).execute().use { r ->
            check(r)
            r.body!!.bytes() to (r.header("X-Rotation")?.toIntOrNull() ?: 0)
        }

    /**
     * 파일을 PC로 보내 안드로이드에 넣는다 (APK면 설치, 아니면 Download 폴더). 결과 안내 글을 돌려준다.
     * open은 매번 새 스트림을 연다 (OkHttp가 다시 보낼 수도 있어서).
     */
    @Throws(IOException::class)
    fun upload(avd: String, name: String, size: Long, open: () -> java.io.InputStream, progress: (Int) -> Unit): Pair<Boolean, String> {
        val body = object : okhttp3.RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun writeTo(sink: okio.BufferedSink) {
                open().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        done += n
                        val pct = if (size > 0) (done * 100 / size).toInt() else 0
                        if (pct != last) { last = pct; progress(pct) }
                    }
                }
            }
        }
        val path = "/api/instances/${android.net.Uri.encode(avd)}/upload?name=${android.net.Uri.encode(name)}"
        slowHttp.newCall(request(path).post(body).build()).execute().use { r ->
            check(r)
            val o = org.json.JSONObject(r.body!!.string())
            return o.optBoolean("ok") to o.optString("message")
        }
    }

    @Throws(IOException::class)
    fun post(path: String) {
        val body = ByteArray(0).toRequestBody("application/json".toMediaType())
        http.newCall(request(path).post(body).build()).execute().use { r ->
            if (r.code == 401) throw AuthException()
            if (!r.isSuccessful) throw IOException(r.body?.string()?.take(200) ?: "HTTP ${r.code}")
        }
    }
}
