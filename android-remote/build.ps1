# 폰 원격 앱(APK)을 빌드해서 PC 앱에 넣는다.
# PC 앱은 이 APK를 원격 서버의 /app.apk 로 내려준다 (폰 브라우저에서 받아 설치).
# 사용법: powershell -File android-remote\build.ps1   (그다음 PC 앱을 다시 빌드)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
if (-not (Test-Path "$root\local.properties")) {
    "sdk.dir=" + ("$env:LOCALAPPDATA\Android\Sdk" -replace '\\', '\\') | Out-File "$root\local.properties" -Encoding ascii
}
Push-Location $root
try {
    & .\gradlew.bat --project-cache-dir "$env:LOCALAPPDATA\AppPlayerBuild\android\.gradle" :app:assembleRelease --console=plain -q
    if ($LASTEXITCODE -ne 0) { throw "Gradle 빌드 실패 ($LASTEXITCODE)" }
} finally { Pop-Location }

# 빌드한 APK와 versionCode를 PC 앱 Assets에 넣는다 (폰이 PC에 새 버전이 있는지 versionCode로 안다).
foreach ($m in @(@{ Module = 'app'; Name = 'remople' })) {
    $apk = "$env:LOCALAPPDATA\AppPlayerBuild\android\$($m.Module)\outputs\apk\release\$($m.Module)-release.apk"
    $dest = Join-Path $root "..\src\Remople\Assets\$($m.Name).apk"
    Copy-Item $apk $dest -Force
    $code = [regex]::Match((Get-Content "$root\$($m.Module)\build.gradle.kts" -Raw), 'versionCode\s*=\s*(\d+)').Groups[1].Value
    if (-not $code) { throw "$($m.Module): versionCode를 찾지 못했습니다" }
    Set-Content (Join-Path $root "..\src\Remople\Assets\$($m.Name).version") $code -Encoding ascii -NoNewline
    "APK: {0:N2} MB → {1}" -f ((Get-Item $dest).Length / 1MB), (Resolve-Path $dest)
}
