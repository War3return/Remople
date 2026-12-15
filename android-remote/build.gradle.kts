plugins {
    id("com.android.application") version "9.1.0" apply false
}

// 빌드 산출물은 OneDrive 밖에 둔다 (동기화 부담 줄이기)
allprojects {
    val local = System.getenv("LOCALAPPDATA")
    if (local != null) layout.buildDirectory.set(file("$local/AppPlayerBuild/android/${project.name}"))
}
