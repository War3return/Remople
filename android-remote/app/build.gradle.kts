import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
}

// 배포용 서명 키. 저장소 밖(%USERPROFILE%\.appplayer-signing)에 두고 깃허브에는 올리지 않는다.
// 이 키를 잃으면 친구들 폰 앱이 자동 업데이트를 못 받아(서명이 달라서) 한 번 지우고 다시 깔아야 한다.
val signingProps: Properties? = File(System.getenv("USERPROFILE") ?: "", ".appplayer-signing\\signing.properties")
    .takeIf { it.exists() }
    ?.let { f -> Properties().also { p -> f.inputStream().use { p.load(it) } } }

android {
    namespace = "com.remople.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.remople.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 6
        versionName = "1.4"
        // 실제 폰(arm64) + 에뮬레이터(x86_64). 앱 내장 테일스케일이 CPU별 네이티브 코드라 필요하다
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    signingConfigs {
        if (signingProps != null) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 키가 없는 PC(다른 사람이 소스를 받아 빌드)에서는 디버그 키로 서명한다
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // PC 화면의 QR을 찍는 스캐너 (Google Play 서비스 화면을 써서 카메라 권한이 필요 없다)
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // 앱 내장 테일스케일 (tsbridge/build.ps1로 만든다)
    implementation(files(System.getenv("LOCALAPPDATA") + "\\AppPlayerBuild\\tsbridge\\tsmobile.aar"))
}
