# 배포판 만들기: PC 앱(폰 앱·내장 테일스케일 포함)을 Velopack 설치 파일로 묶는다.
#
#   powershell -File release.ps1                 → 빌드 + 묶기 (결과: %LOCALAPPDATA%\AppPlayerBuild\release\Releases)
#   powershell -File release.ps1 -SkipNative     → tsbridge·폰 앱 빌드는 건너뛰고 PC 앱만 다시
#   powershell -File release.ps1 -Upload         → 묶은 뒤 깃허브 Releases에 올림 (gh 로그인 필요)
#
# 버전은 src\Remople\Remople.csproj 의 <Version>. 올릴 때마다 먼저 올려 둔다.
# 친구들 PC의 앱은 깃허브의 최신 릴리스를 보고 스스로 업데이트한다 (Core\Updater.cs).
param([switch]$Upload, [switch]$SkipNative)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$proj = "$root\src\Remople\Remople.csproj"

$version = [regex]::Match((Get-Content $proj -Raw), '<Version>([^<]+)</Version>').Groups[1].Value
if (-not $version) { throw "csproj에서 <Version>을 찾지 못했습니다" }
# 업데이트를 받는 주소는 앱 코드(Updater.RepoUrl)와 같아야 한다
$repo = [regex]::Match((Get-Content "$root\src\Remople\Core\Updater.cs" -Raw), 'RepoUrl = "([^"]+)"').Groups[1].Value
if (-not $repo) { throw "Updater.cs에서 RepoUrl을 찾지 못했습니다" }

$out = "$env:LOCALAPPDATA\AppPlayerBuild\release"
$publish = "$out\publish"
$releases = "$out\Releases"
"버전 $version → $releases"

if (-not $SkipNative) {
    & "$root\tsbridge\build.ps1"
    & "$root\android-remote\build.ps1"
}
# 폰 앱 APK: PC 앱에 들어가고(/app.apk), 올릴 때는 릴리스에도 따로 올라간다
$apk = "$root\src\Remople\Assets\remople.apk"
if (-not (Test-Path $apk)) { throw "폰 앱 APK가 없습니다: $apk (android-remote\build.ps1을 먼저 돌려 주세요)" }

# 1) PC 앱 게시 (닷넷을 같이 넣어서 친구 PC에 따로 깔 것이 없게)
if (Test-Path $publish) { Remove-Item $publish -Recurse -Force }
dotnet publish $proj -c Release -r win-x64 --self-contained true -o $publish -p:DebugType=none --nologo -v q
if ($LASTEXITCODE -ne 0) { throw "dotnet publish 실패 ($LASTEXITCODE)" }
foreach ($f in 'Remople.exe', 'remople-ts.exe') {
    if (-not (Test-Path "$publish\$f")) { throw "$f 가 게시 폴더에 없습니다 (tsbridge\build.ps1을 먼저 돌렸는지 확인)" }
}

# 2) 이전 버전과의 차이(델타) 업데이트를 만들려면 지난 릴리스가 Releases 폴더에 있어야 한다
if ($Upload) {
    vpk download github --repoUrl $repo -o $releases
    if ($LASTEXITCODE -ne 0) { "지난 릴리스를 못 받았습니다 (첫 릴리스면 정상)" }
}

# 3) 설치 파일·업데이트 패키지 만들기
vpk pack -u Remople -v $version -p $publish -e Remople.exe `
    --packTitle '리모플' --packAuthors 'Remople' --icon "$root\src\Remople\Assets\remople.ico" -o $releases
if ($LASTEXITCODE -ne 0) { throw "vpk pack 실패 ($LASTEXITCODE)" }

# 4) 깃허브에 올리기 (토큰은 gh 로그인에서 가져오고 화면에 찍지 않는다)
if ($Upload) {
    $env:VPK_TOKEN = (gh auth token)
    try {
        vpk upload github --repoUrl $repo -o $releases --publish --tag "v$version" --releaseName "리모플 $version"
        if ($LASTEXITCODE -ne 0) { throw "vpk upload 실패 ($LASTEXITCODE)" }
    } finally { Remove-Item Env:VPK_TOKEN -ErrorAction SilentlyContinue }

    # 폰 앱도 같은 릴리스에 올린다. PC 앱의 '폰 앱 받기' QR이 최신 릴리스의 이 이름을 가리킨다 (Updater.PhoneAppUrl).
    # 빠뜨리면 QR 주소가 404가 되므로 실패하면 멈춘다.
    gh release upload "v$version" $apk --repo ($repo -replace '^https://github\.com/', '') --clobber
    if ($LASTEXITCODE -ne 0) { throw "폰 앱 APK 올리기 실패 ($LASTEXITCODE) - 릴리스 v$version 에 remople.apk 를 직접 올려 주세요" }
}

Get-ChildItem $releases | Where-Object { $_.Name -like "*$version*" -or $_.Name -like '*Setup*' } |
    ForEach-Object { "{0,-45} {1,8:N1} MB" -f $_.Name, ($_.Length / 1MB) }
