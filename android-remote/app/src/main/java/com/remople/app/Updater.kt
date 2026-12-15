package com.remople.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import java.io.File
import java.io.IOException

/**
 * 폰 앱 자동 업데이트. PC 앱플레이어에 들어 있는 APK가 지금 설치된 것보다 새것이면 받아서 설치한다.
 * PC와 폰 앱은 같은 디버그 키로 서명되므로 덮어 설치된다.
 */
object Updater {
    /** 지금 설치된 버전. */
    fun installedVersion(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    /** PC에 더 새 버전이 있으면 그 versionCode, 없으면 null. 네트워크라 화면 스레드에서 부르지 말 것. */
    @Throws(IOException::class)
    fun newerVersion(ctx: Context): Int? {
        val latest = Server.latestAppVersion()
        return if (latest > installedVersion(ctx)) latest else null
    }

    /** 이 앱이 다른 앱을 설치해도 되는지. 아니면 설정 화면을 열고 false. */
    fun ensureInstallAllowed(activity: Activity): Boolean {
        if (activity.packageManager.canRequestPackageInstalls()) return true
        Toast.makeText(activity, "'이 출처 허용'을 켠 뒤 다시 '업데이트'를 눌러 주세요", Toast.LENGTH_LONG).show()
        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}")))
        return false
    }

    /** APK를 받아 설치를 시작한다 (설치 확인 창은 안드로이드가 띄운다). 네트워크라 화면 스레드에서 부르지 말 것. */
    @Throws(IOException::class)
    fun downloadAndInstall(ctx: Context, progress: (Int) -> Unit) {
        val apk = File(ctx.cacheDir, "update.apk")
        try {
            Server.downloadApp(apk, progress)
            val installer = ctx.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(ctx.packageName)
                if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("app.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(ctx, InstallReceiver::class.java)
                val pi = PendingIntent.getBroadcast(ctx, id, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))
                session.commit(pi.intentSender)
            }
        } finally {
            apk.delete()
        }
    }
}

/** 설치 진행 결과를 받는다. 사용자 확인이 필요하면 안드로이드 설치 확인 창을 띄운다. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.let { ctx.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit // 새 버전으로 바뀌면서 앱이 다시 시작된다
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "알 수 없는 오류"
                Toast.makeText(ctx, "업데이트 설치 실패: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }
}
