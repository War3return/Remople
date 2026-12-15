package com.remople.app

import android.content.Context
import android.os.Build
import org.json.JSONObject
import tsmobile.Tsmobile
import java.io.File

/**
 * 앱 안에 넣은 테일스케일 (tsbridge/tsmobile, gomobile AAR).
 * 폰에 테일스케일 앱이 없어도 이 앱이 직접 테일넷 기기로 로그인한다. VPN 권한은 쓰지 않는다.
 * PC 앱플레이어(테일넷 이름이 remople-로 시작)를 찾고, 127.0.0.1 포트로 그 PC의 :8790 에 잇는다.
 */
object Tailnet {
    /** PC 쪽 보조 프로그램이 테일넷에서 받는 포트 (PC의 TsBridge.TailnetPort와 같아야 한다). */
    const val PC_PORT = 8790
    private const val PHONE_PREFIX = "remople-phone"

    data class Pc(val name: String, val ip: String, val online: Boolean) {
        /** "remople-" 를 뗀 보기 좋은 이름 */
        val label: String get() = name.removePrefix("remople-")
    }

    data class Status(val state: String, val authUrl: String, val ip: String, val pcs: List<Pc>, val error: String)

    @Volatile private var started = false
    private val forwards = HashMap<String, Int>()

    /** 테일스케일을 켠다 (한 번만). 디스크를 읽으므로 되도록 화면 스레드가 아닌 곳에서 부른다. */
    @Synchronized
    fun ensureStarted(ctx: Context) {
        if (started) return
        val dir = File(ctx.applicationContext.filesDir, "tailscale").apply { mkdirs() }
        Tsmobile.start(dir.absolutePath, hostName())
        started = true
    }

    private fun hostName(): String {
        val model = Build.MODEL.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(30)
        return "$PHONE_PREFIX-${model.ifEmpty { "android" }}"
    }

    /** 지금 상태와 테일넷의 앱플레이어 PC 목록. 네트워크를 쓰지 않지만 몇 ms 걸릴 수 있다. */
    fun status(): Status {
        val o = JSONObject(Tsmobile.statusJSON())
        val peers = o.optJSONArray("peers")
        val pcs = (0 until (peers?.length() ?: 0)).map { peers!!.getJSONObject(it) }
            .filter { val n = it.optString("name"); n.startsWith("remople-") && !n.startsWith(PHONE_PREFIX) }
            .map { Pc(it.optString("name"), it.optString("ip"), it.optBoolean("online")) }
            .sortedWith(compareBy({ !it.online }, { it.name }))
        return Status(o.optString("state"), o.optString("authURL"), o.optString("ip"), pcs, o.optString("error"))
    }

    /** 이 PC로 이어지는 로컬 주소 (http://127.0.0.1:포트). 포트는 앱이 켜져 있는 동안 그대로다. */
    @Synchronized
    fun localBase(ctx: Context, pcIp: String): String {
        ensureStarted(ctx)
        val port = forwards.getOrPut(pcIp) { Tsmobile.forward("$pcIp:$PC_PORT").toInt() }
        return "http://127.0.0.1:$port"
    }

    /** 이 폰을 테일넷에서 로그아웃한다 (다른 계정으로 다시 로그인할 때). */
    fun logout() = Tsmobile.logout()
}
