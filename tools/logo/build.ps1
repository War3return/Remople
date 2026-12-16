# 리모플 로고 원본(tools\logo\source.png)에서 앱에 쓰는 아이콘·로고 파일들을 만든다. 로고를 바꿨을 때만 다시 돌린다.
#
#   powershell -File tools\logo\build.ps1                    → 아이콘·로고 파일 만들기
#   powershell -File tools\logo\build.ps1 -Preview <폴더>    → 확인용 PNG도 그 폴더에 저장
#
# 원본은 어두운 바탕 위에 [초록 R 심볼] + [흰 "리모플" 글자]가 가로로 놓인 그림이다.
# 왼쪽 덩어리(심볼)를 잘라 아이콘을 만들고, 전체를 여백만 다듬어 가로형 로고로 쓴다.
# 아이콘 바탕은 원본 바탕색 그대로라 자른 자리가 티 나지 않는다.
# 폰 앱 아이콘 바탕색(android-remote/app/src/main/res/drawable/ic_launcher_background.xml)도 같은 색이어야 한다.
param([string]$Preview)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName PresentationCore, WindowsBase
Add-Type @'
using System;
public static class LogoScan {
    // 네 귀퉁이 8x8 평균 = 바탕색 (B, G, R)
    public static int[] Background(byte[] px, int w, int h) {
        long b = 0, g = 0, r = 0; int n = 0;
        int[] xs = { 0, w - 8 }, ys = { 0, h - 8 };
        foreach (int x0 in xs) foreach (int y0 in ys)
            for (int y = y0; y < y0 + 8; y++) for (int x = x0; x < x0 + 8; x++) {
                int i = (y * w + x) * 4; b += px[i]; g += px[i + 1]; r += px[i + 2]; n++;
            }
        return new[] { (int)(b / n), (int)(g / n), (int)(r / n) };
    }
    static bool IsContent(byte[] px, int i, int[] bg, int thr) {
        return Math.Abs(px[i] - bg[0]) > thr || Math.Abs(px[i + 1] - bg[1]) > thr || Math.Abs(px[i + 2] - bg[2]) > thr;
    }
    // 그림이 있는 세로줄 표시
    public static bool[] Columns(byte[] px, int w, int h, int[] bg, int thr) {
        var cols = new bool[w];
        for (int x = 0; x < w; x++) for (int y = 0; y < h; y++) if (IsContent(px, (y * w + x) * 4, bg, thr)) { cols[x] = true; break; }
        return cols;
    }
    // x0..x1 사이에서 그림이 있는 맨 윗줄·맨 아랫줄
    public static int[] RowRange(byte[] px, int w, int h, int[] bg, int thr, int x0, int x1) {
        int top = -1, bottom = -1;
        for (int y = 0; y < h; y++) for (int x = x0; x <= x1; x++) if (IsContent(px, (y * w + x) * 4, bg, thr)) { if (top < 0) top = y; bottom = y; break; }
        return new[] { top, bottom };
    }
    // x0,y0에서 cw×ch를 잘라, 바깥과 이어진 바탕만 투명하게 만든 BGRA를 돌려준다 (심볼 안쪽의 어두운 부분은 남는다).
    // 가장자리의 반쯤 섞인 점은 섞인 정도를 투명도로 바꾸고 색에서 바탕색을 빼서, 어떤 바탕 위에서도 테두리가 깨끗하다.
    public static byte[] CutOut(byte[] px, int w, int x0, int y0, int cw, int ch, int[] bg) {
        const int Near = 24;
        var o = new byte[cw * ch * 4];
        var diff = new int[cw * ch];
        for (int y = 0; y < ch; y++) for (int x = 0; x < cw; x++) {
            int s = ((y0 + y) * w + x0 + x) * 4, d = (y * cw + x) * 4;
            o[d] = px[s]; o[d + 1] = px[s + 1]; o[d + 2] = px[s + 2]; o[d + 3] = 255;
            diff[y * cw + x] = Math.Max(Math.Abs(px[s] - bg[0]), Math.Max(Math.Abs(px[s + 1] - bg[1]), Math.Abs(px[s + 2] - bg[2])));
        }
        // 심볼 안쪽의 어두운 부분(재생 버튼 둘레)은 좁은 틈으로 바깥 바탕과 이어져 있다. 그대로 번지면 안쪽까지
        // 투명해져서 밝은 바탕에서 흰 삼각형이 묻힌다. 그래서 반지름 R인 둥근 붓이 통째로 들어가는 자리로만 번진다:
        // 폭이 2R보다 좁은 틈은 못 지나가고, 틈과 안쪽은 어두운 색 그대로 남는다.
        const int R = 16;
        var src = (byte[])o.Clone();    // 고치기 전 색 (가장자리 색을 이웃에서 가져올 때 쓴다)
        var room = new bool[cw * ch];   // 붓 중심을 둘 수 있는 자리
        for (int y = 0; y < ch; y++) for (int x = 0; x < cw; x++) {
            bool ok = true;
            for (int dy = -R; dy <= R && ok; dy++) for (int dx = -R; dx <= R; dx++) {
                if (dx * dx + dy * dy > R * R) continue;
                int nx = x + dx, ny = y + dy;
                if (nx >= 0 && ny >= 0 && nx < cw && ny < ch && diff[ny * cw + nx] > Near) { ok = false; break; }
            }
            room[y * cw + x] = ok;
        }
        var seed = new bool[cw * ch];   // 테두리에서 붓이 닿는 중심들
        var stack = new System.Collections.Generic.Stack<int>();
        for (int x = 0; x < cw; x++) { stack.Push(x); stack.Push((ch - 1) * cw + x); }
        for (int y = 0; y < ch; y++) { stack.Push(y * cw); stack.Push(y * cw + cw - 1); }
        while (stack.Count > 0) {
            int p = stack.Pop();
            if (seed[p] || !room[p]) continue;
            seed[p] = true;
            int x = p % cw, y = p / cw;
            if (x > 0) stack.Push(p - 1); if (x < cw - 1) stack.Push(p + 1);
            if (y > 0) stack.Push(p - cw); if (y < ch - 1) stack.Push(p + cw);
        }
        const int Win = R + 3;
        for (int y = 0; y < ch; y++) for (int x = 0; x < cw; x++) {
            int p = y * cw + x, d = p * 4;
            // 가장 가까운 붓 중심까지의 거리: R 이하면 붓이 덮는 바깥이다
            double best = 1e9;
            for (int dy = -Win; dy <= Win; dy++) for (int dx = -Win; dx <= Win; dx++) {
                int nx = x + dx, ny = y + dy;
                if (nx < 0 || ny < 0 || nx >= cw || ny >= ch || !seed[ny * cw + nx]) continue;
                double dist = Math.Sqrt(dx * dx + dy * dy);
                if (dist < best) best = dist;
            }
            if (diff[p] <= Near) {
                // 바탕색: 붓이 덮으면 투명, 아니면(좁은 틈·안쪽) 어두운 색으로 남긴다. 경계 한 칸은 부드럽게
                double a = Math.Max(0, Math.Min(1, best - (R - 0.5)));
                if (a <= 0) { o[d] = o[d + 1] = o[d + 2] = o[d + 3] = 0; } else o[d + 3] = (byte)(a * 255);
            } else if (best <= R + 2.5) {
                // 바깥과 맞닿은 가장자리: 바탕색이 섞여 어두워진 점이다. 둘레 3칸에서 가장 선명한 점을 제 색으로 보고,
                // 그 색을 쓰되 섞인 만큼만 투명하게 한다 (이렇게 안 하면 밝은 바탕에서 어두운 실선이 남는다)
                int m = p;
                for (int dy = -3; dy <= 3; dy++) for (int dx = -3; dx <= 3; dx++) {
                    int nx = x + dx, ny = y + dy;
                    if (nx >= 0 && ny >= 0 && nx < cw && ny < ch && diff[ny * cw + nx] > diff[m]) m = ny * cw + nx;
                }
                double a = diff[p] / (double)diff[m];
                if (a < 0.97) { o[d] = src[m * 4]; o[d + 1] = src[m * 4 + 1]; o[d + 2] = src[m * 4 + 2]; o[d + 3] = (byte)(a * 255); }
            }
        }
        return o;
    }
    // 바탕과 거의 같은 점은 정확히 바탕색으로 (원본 바탕의 잔무늬 제거)
    public static void Flatten(byte[] px, int[] bg, int thr) {
        for (int i = 0; i < px.Length; i += 4)
            if (!IsContent(px, i, bg, thr)) { px[i] = (byte)bg[0]; px[i + 1] = (byte)bg[1]; px[i + 2] = (byte)bg[2]; px[i + 3] = 255; }
    }
}
'@
$root = Split-Path (Split-Path $PSScriptRoot)

# ---------- 원본 읽기 ----------
$decoder = [System.Windows.Media.Imaging.BitmapDecoder]::Create([Uri]"$PSScriptRoot\source.png", 'PreservePixelFormat', 'OnLoad')
$bgra = New-Object System.Windows.Media.Imaging.FormatConvertedBitmap $decoder.Frames[0], ([System.Windows.Media.PixelFormats]::Bgra32), $null, 0
$W = $bgra.PixelWidth; $H = $bgra.PixelHeight
$px = New-Object byte[] ($W * $H * 4)
$bgra.CopyPixels($px, $W * 4, 0)
$bg = [LogoScan]::Background($px, $W, $H)
[LogoScan]::Flatten($px, $bg, 10)
$source = [System.Windows.Media.Imaging.BitmapSource]::Create($W, $H, 96, 96, [System.Windows.Media.PixelFormats]::Bgra32, $null, $px, $W * 4)
$bgColor = [System.Windows.Media.Color]::FromRgb($bg[2], $bg[1], $bg[0])
$bgBrush = New-Object System.Windows.Media.SolidColorBrush $bgColor
"원본 {0}x{1}, 바탕색 #{2:X2}{3:X2}{4:X2}" -f $W, $H, $bg[2], $bg[1], $bg[0]

# ---------- 심볼과 전체 범위 찾기: 빈 세로줄이 50개 넘게 이어지는 첫 틈 앞까지가 심볼 ----------
$cols = [LogoScan]::Columns($px, $W, $H, $bg, 40)
$first = [Array]::IndexOf($cols, $true); $last = [Array]::LastIndexOf($cols, $true)
$symEnd = $last; $gap = 0
for ($x = $first; $x -le $last; $x++) {
    if ($cols[$x]) { $gap = 0 } else { $gap++; if ($gap -eq 50) { $symEnd = $x - 50; break } }
}
$symRows = [LogoScan]::RowRange($px, $W, $H, $bg, 40, $first, $symEnd)
$allRows = [LogoScan]::RowRange($px, $W, $H, $bg, 40, $first, $last)
$symRect = New-Object System.Windows.Int32Rect $first, $symRows[0], ($symEnd - $first + 1), ($symRows[1] - $symRows[0] + 1)
$symbol = New-Object System.Windows.Media.Imaging.CroppedBitmap $source, $symRect
"심볼 범위 x {0}~{1}, y {2}~{3} ({4}x{5})" -f $first, $symEnd, $symRows[0], $symRows[1], $symRect.Width, $symRect.Height

# 바탕을 투명하게 따낸 심볼 (PC 아이콘·창 머리용). 둥근 붓(반지름 16)이 심볼 둘레를 돌 수 있게 20칸 넓혀서 자른다
$cut = New-Object System.Windows.Int32Rect ($symRect.X - 20), ($symRect.Y - 20), ($symRect.Width + 40), ($symRect.Height + 40)
$cutPx = [LogoScan]::CutOut($px, $W, $cut.X, $cut.Y, $cut.Width, $cut.Height, $bg)
$symbolClear = [System.Windows.Media.Imaging.BitmapSource]::Create($cut.Width, $cut.Height, 96, 96, [System.Windows.Media.PixelFormats]::Bgra32, $null, $cutPx, $cut.Width * 4)

function ConvertTo-Bitmap($visual, [int]$width, [int]$height) {
    $bmp = New-Object System.Windows.Media.Imaging.RenderTargetBitmap $width, $height, 96, 96, ([System.Windows.Media.PixelFormats]::Pbgra32)
    $bmp.Render($visual)
    $bmp
}

# 아이콘 한 장. $fit: 심볼의 긴 쪽이 캔버스에서 차지하는 비율. $radius: 모서리 둥글기(512 기준, 0이면 네모 꽉 채움)
function New-Icon([int]$size, [double]$fit, [double]$radius) {
    $visual = New-Object System.Windows.Media.DrawingVisual
    [System.Windows.Media.RenderOptions]::SetBitmapScalingMode($visual, 'HighQuality')
    $dc = $visual.RenderOpen()
    $box = New-Object System.Windows.Rect 0, 0, $size, $size
    $r = $radius * $size / 512.0
    if ($radius -gt 0) { $dc.DrawRoundedRectangle($bgBrush, $null, $box, $r, $r) } else { $dc.DrawRectangle($bgBrush, $null, $box) }
    $k = $fit * $size / [math]::Max($symRect.Width, $symRect.Height)
    $w = $symRect.Width * $k; $h = $symRect.Height * $k
    if ($radius -gt 0) { $dc.PushClip((New-Object System.Windows.Media.RectangleGeometry $box, $r, $r)) }
    $dc.DrawImage($symbol, (New-Object System.Windows.Rect (($size - $w) / 2), (($size - $h) / 2), $w, $h))
    $dc.Close()
    ConvertTo-Bitmap $visual $size $size
}
# PC용: 투명 바탕에 심볼만 꽉 차게. 제목 표시줄(16px)처럼 작은 곳에서도 심볼이 최대한 크게 보인다
# (어두운 네모 배지 안에 넣으면 여백만큼 심볼이 작아져 작은 크기에서 뭉개진다)
function New-Badge([int]$size) {
    $visual = New-Object System.Windows.Media.DrawingVisual
    [System.Windows.Media.RenderOptions]::SetBitmapScalingMode($visual, 'HighQuality')
    $dc = $visual.RenderOpen()
    # 크기는 심볼 자체에 맞춘다 (둘레에 넓혀 자른 투명한 부분은 캔버스 밖으로 나가도 된다)
    $k = 0.96 * $size / [math]::Max($symRect.Width, $symRect.Height)
    $w = $cut.Width * $k; $h = $cut.Height * $k
    $dc.DrawImage($symbolClear, (New-Object System.Windows.Rect (($size - $w) / 2), (($size - $h) / 2), $w, $h))
    $dc.Close()
    ConvertTo-Bitmap $visual $size $size
}

function Get-PngBytes($bmp) {
    $enc = New-Object System.Windows.Media.Imaging.PngBitmapEncoder
    $enc.Frames.Add([System.Windows.Media.Imaging.BitmapFrame]::Create($bmp))
    $ms = New-Object System.IO.MemoryStream
    $enc.Save($ms)
    , $ms.ToArray()
}

function Save-Bitmap($bmp, [string]$path) {
    New-Item -ItemType Directory -Force (Split-Path $path) | Out-Null
    [System.IO.File]::WriteAllBytes($path, (Get-PngBytes $bmp))
    "{0,4}x{1,-4} {2}" -f $bmp.PixelWidth, $bmp.PixelHeight, $path
}

# 윈도우 아이콘(.ico): 작은 크기는 32비트 비트맵, 256은 PNG로 넣는다 (탐색기·작업 표시줄이 모두 읽는 조합)
function Save-Ico([int[]]$sizes, [string]$path) {
    $images = foreach ($size in $sizes) {
        $bmp = New-Badge $size
        if ($size -ge 256) { , (Get-PngBytes $bmp) }
        else {
            $straight = New-Object System.Windows.Media.Imaging.FormatConvertedBitmap $bmp, ([System.Windows.Media.PixelFormats]::Bgra32), $null, 0
            $stride = $size * 4
            $pixels = New-Object byte[] ($stride * $size)
            $straight.CopyPixels($pixels, $stride, 0)
            $maskRow = [int]([math]::Ceiling($size / 32.0)) * 4
            $ms = New-Object System.IO.MemoryStream
            $w = New-Object System.IO.BinaryWriter $ms
            $w.Write([int]40); $w.Write([int]$size); $w.Write([int]($size * 2)); $w.Write([int16]1); $w.Write([int16]32)
            $w.Write([int]0); $w.Write([int]($pixels.Length + $maskRow * $size)); $w.Write([int]0); $w.Write([int]0); $w.Write([int]0); $w.Write([int]0)
            for ($y = $size - 1; $y -ge 0; $y--) { $w.Write($pixels, $y * $stride, $stride) }   # 비트맵은 아래 줄부터
            $w.Write((New-Object byte[] ($maskRow * $size)))                                     # 투명도는 알파 채널이 맡으므로 마스크는 0
            $w.Flush()
            , $ms.ToArray()
        }
    }
    $out = New-Object System.IO.MemoryStream
    $w = New-Object System.IO.BinaryWriter $out
    $w.Write([int16]0); $w.Write([int16]1); $w.Write([int16]$sizes.Length)
    $offset = 6 + 16 * $sizes.Length
    for ($i = 0; $i -lt $sizes.Length; $i++) {
        $dim = [byte]$(if ($sizes[$i] -ge 256) { 0 } else { $sizes[$i] })
        $w.Write($dim); $w.Write($dim); $w.Write([byte]0); $w.Write([byte]0); $w.Write([int16]1); $w.Write([int16]32)
        $w.Write([int]$images[$i].Length); $w.Write([int]$offset)
        $offset += $images[$i].Length
    }
    foreach ($img in $images) { $w.Write($img) }
    $w.Flush()
    [System.IO.File]::WriteAllBytes($path, $out.ToArray())
    "ico ({0})  {1}" -f ($sizes -join ','), $path
}

# PC 앱: 실행 파일 아이콘과 창 머리에 넣는 심볼
Save-Ico @(16, 20, 24, 32, 40, 48, 64, 256) "$root\src\Remople\Assets\remople.ico"
Save-Bitmap (New-Badge 160) "$root\src\Remople\Assets\logo.png"
# 폰 브라우저 홈 화면 아이콘 (폰이 둥글게 잘라도 심볼이 남게 여백을 넉넉히)
Save-Bitmap (New-Icon 192 0.52 0) "$root\src\Remople\Remote\icon-192.png"
Save-Bitmap (New-Icon 512 0.52 0) "$root\src\Remople\Remote\icon-512.png"
# 폰 앱: 적응형 아이콘의 앞 그림(108dp 중 가운데 66dp 원 안에 심볼이 들어와야 한다)과, 예비용 PNG
Save-Bitmap (New-Icon 432 0.42 0) "$root\android-remote\app\src\main\res\drawable-xxxhdpi\ic_launcher_foreground.png"
Save-Bitmap (New-Icon 144 0.52 0) "$root\android-remote\app\src\main\res\mipmap-xxhdpi\ic_launcher.png"
Save-Bitmap (New-Icon 192 0.52 0) "$root\android-remote\app\src\main\res\mipmap-xxxhdpi\ic_launcher.png"
# 폰 앱 첫 화면 머리에 넣는 심볼 (투명 바탕)
Save-Bitmap (New-Badge 160) "$root\android-remote\app\src\main\res\drawable-nodpi\logo_mark.png"

# 가로형 로고 (README 머리): 원본에서 그림 둘레 여백만 고르게 남긴다
$pad = [int](($allRows[1] - $allRows[0]) * 0.32)
$x0 = [math]::Max(0, $first - $pad); $y0 = [math]::Max(0, $allRows[0] - $pad)
$x1 = [math]::Min($W - 1, $last + $pad); $y1 = [math]::Min($H - 1, $allRows[1] + $pad)
$banner = New-Object System.Windows.Media.Imaging.CroppedBitmap $source, (New-Object System.Windows.Int32Rect $x0, $y0, ($x1 - $x0 + 1), ($y1 - $y0 + 1))
Save-Bitmap $banner "$PSScriptRoot\remople-logo.png"

if ($Preview) {
    foreach ($size in 16, 24, 32, 48, 256, 512) { Save-Bitmap (New-Badge $size) (Join-Path $Preview "badge-$size.png") }
    Save-Bitmap (New-Icon 512 0.52 0) (Join-Path $Preview 'bleed-512.png')
}
