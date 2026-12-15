# 테일스케일 내장 부품을 빌드한다.
#  - remople-ts.exe : PC 앱플레이어가 함께 실행하는 보조 프로그램 (Remople.csproj가 출력 폴더로 복사)
#  - tsmobile.aar     : 폰 앱(android-remote/app)이 쓰는 라이브러리
# 사용법: powershell -File tsbridge\build.ps1   (그다음 폰 앱 → PC 앱 순서로 빌드)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$build = "$env:LOCALAPPDATA\AppPlayerBuild"
$env:PATH = "$build\go\bin;$build\gopath\bin;C:\Program Files\Android\Android Studio\jbr\bin;$env:PATH"
$env:GOPATH = "$build\gopath"
$env:GOTELEMETRY = 'off'
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$env:ANDROID_NDK_HOME = (Get-ChildItem "$env:ANDROID_HOME\ndk" | Sort-Object Name | Select-Object -Last 1).FullName
$out = "$build\tsbridge"
New-Item -ItemType Directory -Force $out | Out-Null

Push-Location $root
try {
    # ts_omit_logtail: 테일스케일 서버로 기록을 보내지 않는다
    go build -tags ts_omit_logtail -trimpath -ldflags "-s -w" -o "$out\remople-ts.exe" ./cmd/remople-ts
    if ($LASTEXITCODE -ne 0) { throw "remople-ts 빌드 실패" }
    gomobile bind -target android/arm64,android/amd64 -androidapi 29 -tags ts_omit_logtail -trimpath -ldflags "-s -w" -o "$out\tsmobile.aar" ./tsmobile
    if ($LASTEXITCODE -ne 0) { throw "tsmobile 빌드 실패" }
} finally { Pop-Location }
"{0}\remople-ts.exe, tsmobile.aar 완료" -f $out
