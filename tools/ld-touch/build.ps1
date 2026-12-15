# LdTouch.java → ldtouch.dex 를 만들어 앱 리소스 폴더에 넣는다.
# 필요: Android Studio(JBR의 javac), Android SDK(platforms/android-35, build-tools/35.0.0)
$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
$javac = "C:\Program Files\Android\Android Studio\jbr\bin\javac.exe"
$androidJar = "$sdk\platforms\android-35\android.jar"
$d8 = "$sdk\build-tools\35.0.0\d8.bat"
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"

$work = Join-Path $env:TEMP "remople-ldtouch"
Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$work\classes" | Out-Null

& $javac --release 11 -cp $androidJar -d "$work\classes" "$here\LdTouch.java"
if ($LASTEXITCODE -ne 0) { throw "javac 실패" }
& $d8 --min-api 24 --lib $androidJar --output $work (Get-ChildItem "$work\classes\*.class").FullName
if ($LASTEXITCODE -ne 0) { throw "d8 실패" }

$dest = Join-Path $here "..\..\src\Remople\Assets"
New-Item -ItemType Directory -Force $dest | Out-Null
Copy-Item "$work\classes.dex" (Join-Path $dest "ldtouch.dex") -Force
"만들었습니다: $(Resolve-Path (Join-Path $dest 'ldtouch.dex'))"
