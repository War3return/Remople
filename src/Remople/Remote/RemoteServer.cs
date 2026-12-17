using System.Collections.Concurrent;
using System.IO;
using System.Net.WebSockets;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using Remople.Core;
using Remople.Remote.Ld;
using Remople.Remote.Win;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Http;
using Microsoft.AspNetCore.Http.Features;
using Microsoft.Extensions.Logging;

namespace Remople.Remote;

/// <summary>
/// 폰 원격 접속 서버. 이 PC에서 돌고 있는 LD플레이어 화면이나 사용자가 고른 PC 프로그램 창을
/// 폰 앱(또는 폰 브라우저)으로 보내고 터치를 받아 넣는다.
/// 짝지은 폰의 비밀번호나 QR 코드에 담긴 토큰이 있어야 접속된다.
/// 화면: H.264(PC에 ffmpeg가 있을 때) 또는 JPEG. 폰이 받았다고 알려 온 만큼만 앞서 보내서 지연이 쌓이지 않는다.
/// 터치: LD플레이어는 ADB 디버깅이 켜져 있으면 여러 손가락, 아니면 한 손가락 (<see cref="LdTarget"/>).
///       PC 프로그램 창은 진짜 마우스로 한 손가락 (<see cref="WindowTarget"/>).
///
/// 인스턴스 이름은 "ld-번호" 또는 "win-열쇠"다. 주소에 {avd}라고 적힌 자리가 그 이름이다 (폰 앱과 맞춘 예전 이름).
///
/// 서버 → 폰 바이너리 메시지 첫 바이트: 1=JPEG, 2=H.264 프레임[플래그,회전], 3=소리 PCM, 4=H.264 설정(avcC)
/// </summary>
public static class RemoteServer
{
    const string CookieName = "ap_token";
    const byte MsgJpeg = 1, MsgH264Frame = 2, MsgAudio = 3, MsgH264Config = 4;

    static WebApplication? _app;
    static CancellationTokenSource _kick = new();

    public static bool IsRunning => _app != null;
    public static int SessionCount;
    public static event Action? StateChanged;

    /// <summary>Tailscale HTTPS가 켜져 있으면 그 주소 (예: https://mypc.tail1234.ts.net:8450).</summary>
    public static string? HttpsBaseUrl { get; set; }

    // ---------- 켜기 / 끄기 ----------

    public static async Task StartAsync()
    {
        if (_app != null) return;
        var builder = WebApplication.CreateSlimBuilder();
        builder.Logging.ClearProviders();
        // 이 PC 안에서만 연다. 폰은 앱 내장 테일스케일(TsBridge)이나 Tailscale HTTPS(serve)를 거쳐 들어온다.
        // 같은 와이파이의 다른 기기는 직접 붙을 수 없다.
        builder.WebHost.UseUrls($"http://127.0.0.1:{AppSettings.Current.RemotePort}");
        var app = builder.Build();
        app.UseWebSockets(new WebSocketOptions { KeepAliveInterval = TimeSpan.FromSeconds(15) });
        MapRoutes(app);
        await app.StartAsync();
        _app = app;
        TsBridge.Start();
        _ = H264Encoder.EncoderNameAsync(); // 인코더 확인을 미리 해 둔다 (첫 접속 지연 줄이기)
        StateChanged?.Invoke();
    }

    public static async Task StopAsync()
    {
        var app = _app;
        _app = null;
        TsBridge.Stop();
        KickAllSessions();
        if (app != null)
        {
            await app.StopAsync();
            await app.DisposeAsync();
        }
        StateChanged?.Invoke();
    }

    /// <summary>연결된 폰을 모두 끊는다 (토큰을 새로 만들었을 때).</summary>
    public static void KickAllSessions()
    {
        var old = Interlocked.Exchange(ref _kick, new CancellationTokenSource());
        old.Cancel();
    }

    /// <summary>
    /// 폰 브라우저로 여는 주소 (QR용). 서버가 이 PC 안(127.0.0.1)에서만 열리므로
    /// 따로 설치한 Tailscale의 HTTPS(serve)가 켜져 있을 때만 있다.
    /// </summary>
    public static List<(string Label, string Url)> Addresses()
    {
        var result = new List<(string, string)>();
        if (HttpsBaseUrl != null)
            result.Add(("Tailscale HTTPS (브라우저 · H.264)", $"{HttpsBaseUrl}/?t={AppSettings.Current.RemoteToken}"));
        return result;
    }

    // ---------- 폰 짝짓기 (앱 내장 테일스케일) ----------

    static readonly SemaphoreSlim PairGate = new(1, 1);

    /// <summary>
    /// 폰이 짝짓기를 요청하면 PC 화면에 허용 창을 띄운다. 허용하면 그 폰 전용 비밀번호를 만들어 준다.
    /// 확인 번호는 폰 화면에도 같이 보여서, 내가 누른 폰이 맞는지 맞춰 볼 수 있다.
    /// </summary>
    static async Task<IResult> PairAsync(HttpContext ctx)
    {
        string name, code;
        try
        {
            using var doc = await JsonDocument.ParseAsync(ctx.Request.Body, cancellationToken: ctx.RequestAborted);
            name = doc.RootElement.TryGetProperty("name", out var n) ? n.GetString() ?? "" : "";
            code = doc.RootElement.TryGetProperty("code", out var c) ? c.GetString() ?? "" : "";
        }
        catch (Exception ex) when (ex is JsonException or IOException or OperationCanceledException) { return Results.BadRequest(); }
        name = new string(name.Where(ch => !char.IsControl(ch)).ToArray()).Trim();
        if (name.Length > 40) name = name[..40];
        if (name.Length == 0) name = "폰";
        if (code.Length != 4 || !code.All(char.IsAsciiDigit)) return Results.BadRequest();

        // 한 번에 하나씩만 (허용 창이 여러 개 뜨지 않게)
        if (!await PairGate.WaitAsync(0)) return Results.StatusCode(429);
        try
        {
            bool ok = await Application.Current.Dispatcher.InvokeAsync(() => AskPair(name, code));
            // 폰이 기다리다 포기했으면 비밀번호를 만들지 않는다
            if (!ok || ctx.RequestAborted.IsCancellationRequested) return Results.StatusCode(403);
            var phone = new PairedPhone { Name = name, Token = AppSettings.NewToken() };
            // 다른 스레드가 목록을 읽는 중일 수 있어 통째로 바꿔 끼운다
            AppSettings.Current.Phones = [.. AppSettings.Current.Phones, phone];
            AppSettings.Current.Save();
            StateChanged?.Invoke();
            return Results.Json(new { token = phone.Token, pc = TsBridge.Name ?? Environment.MachineName });
        }
        finally { PairGate.Release(); }
    }

    static bool AskPair(string name, string code)
    {
        var owner = Application.Current.Windows.OfType<Window>().FirstOrDefault(w => w.IsActive) ?? Application.Current.MainWindow;
        if (owner is { WindowState: WindowState.Minimized }) owner.WindowState = WindowState.Normal;
        owner?.Activate();
        var text = $"'{name}' 폰이 이 PC에 원격으로 연결하려고 합니다.\n\n확인 번호: {code}\n\n폰 화면의 번호와 같고, 내 폰이 맞으면 '예'를 눌러 주세요.";
        var r = owner != null
            ? MessageBox.Show(owner, text, "폰 연결 허용", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No)
            : MessageBox.Show(text, "폰 연결 허용", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
        return r == MessageBoxResult.Yes;
    }

    /// <summary>짝지은 폰 하나를 끊는다 (그 폰의 비밀번호를 지운다).</summary>
    public static void RemovePhone(string id)
    {
        AppSettings.Current.Phones = AppSettings.Current.Phones.Where(p => p.Id != id).ToList();
        AppSettings.Current.Save();
        KickAllSessions(); // 다른 폰은 자동으로 다시 붙는다
        StateChanged?.Invoke();
    }

    // ---------- 라우트 ----------

    static void MapRoutes(WebApplication app)
    {
        app.MapGet("/", (HttpContext ctx) =>
        {
            if (ctx.Request.Query.TryGetValue("t", out var t) && TokenMatches(t.ToString()))
            {
                ctx.Response.Cookies.Append(CookieName, t.ToString(), new CookieOptions
                {
                    HttpOnly = true,
                    // Strict면 홈 화면에 설치한 앱으로 켤 때 쿠키가 빠질 수 있다.
                    // Lax도 다른 사이트에서 보내는 POST·WebSocket에는 쿠키를 안 붙여서 충분히 안전하다.
                    SameSite = SameSiteMode.Lax,
                    MaxAge = TimeSpan.FromDays(365),
                    Path = "/",
                });
                return Results.Redirect("/"); // 주소창에서 토큰을 지운다
            }
            if (!Authorized(ctx))
                return Results.Content(UnauthorizedHtml, "text/html; charset=utf-8", statusCode: 401);
            return Results.Content(PageHtml.Value, "text/html; charset=utf-8");
        });

        // 홈 화면 설치(PWA)용. 비밀이 없는 파일이라 토큰 없이도 준다 (브라우저가 쿠키 없이 가져가기도 한다).
        app.MapGet("/manifest.webmanifest", () => Results.Text(ManifestJson, "application/manifest+json; charset=utf-8"));
        app.MapGet("/sw.js", (HttpContext ctx) =>
        {
            ctx.Response.Headers.CacheControl = "no-cache";
            return Results.Text(ServiceWorkerJs, "text/javascript; charset=utf-8");
        });
        app.MapGet("/icon-{size:int}.png", (int size) =>
            size is 192 or 512 ? Results.Bytes(Resource($"icon-{size}.png"), "image/png") : Results.NotFound());

        // 폰 원격 전용 앱. 접속 권한이 있는 폰(QR로 들어온 브라우저)만 받을 수 있다.
        app.MapGet("/app.apk", (HttpContext ctx) =>
        {
            if (!Authorized(ctx)) return Results.Unauthorized();
            if (Assembly.GetExecutingAssembly().GetManifestResourceInfo("remople.apk") == null) return Results.NotFound();
            return Results.File(Resource("remople.apk"), "application/vnd.android.package-archive", "remople.apk");
        });

        // 폰 앱 짝짓기: 비밀번호 없이 부르지만, PC에서 '예'를 눌러야만 비밀번호가 나간다
        // (RequestDelegate로 잡히면 결과가 버려지므로 Func로 넘긴다)
        app.MapPost("/api/pair", (Func<HttpContext, Task<IResult>>)PairAsync);

        // 폰 앱 자동 업데이트: PC에 들어 있는 APK의 versionCode (build.ps1이 같이 넣는다)
        app.MapGet("/api/app", (HttpContext ctx) =>
        {
            if (!Authorized(ctx)) return Results.Unauthorized();
            var asm = Assembly.GetExecutingAssembly();
            if (asm.GetManifestResourceInfo("remople.apk") == null || asm.GetManifestResourceInfo("remople.version") == null)
                return Results.Json(new { versionCode = 0 });
            int.TryParse(Encoding.UTF8.GetString(Resource("remople.version")).Trim(), out var code);
            return Results.Json(new { versionCode = code });
        });

        // 지금 화면 그대로 PNG. 창은 이미 똑바로 서 있어서 X-Rotation(폰이 돌릴 횟수)은 늘 0이다.
        app.MapGet("/api/instances/{avd}/screenshot", async (HttpContext ctx, string avd) =>
        {
            if (!Authorized(ctx)) return Results.Unauthorized();
            // 창 캡처 한 장 (창이 최소화돼 있으면 화면이 오지 않는다)
            byte[]? shot;
            if (PcWindows.Find(avd) is { } win) shot = await ScreenshotAsync(win.Hwnd, win.Hwnd);
            else if (await LdPlayer.FindAsync(avd) is { Ready: true } ld) shot = await ScreenshotAsync(ld.TopWindow, ld.RenderWindow);
            else return Results.NotFound();
            if (shot == null) return Results.Problem("화면을 잡지 못했습니다");
            ctx.Response.Headers["X-Rotation"] = "0";
            return Results.Bytes(shot, "image/png");
        });

        // 폰 앱 첫 화면의 카드에 넣는 작은 미리보기(JPEG). 화면이 없으면(창이 최소화돼 있을 때 등) 204.
        app.MapGet("/api/instances/{avd}/preview", async (HttpContext ctx, string avd) =>
        {
            if (!Authorized(ctx)) return Results.Unauthorized();
            IntPtr top, region;
            if (PcWindows.Find(avd) is { } win) top = region = win.Hwnd;
            else if (await LdPlayer.FindAsync(avd) is { Ready: true } ld) { top = ld.TopWindow; region = ld.RenderWindow; }
            else return Results.NotFound();
            var jpeg = await PreviewAsync(avd, top, region);
            return jpeg == null ? Results.NoContent() : Results.Bytes(jpeg, "image/jpeg");
        });

        // 폰에서 보낸 APK를 LD플레이어에 설치한다. 파일 이름은 ?name=
        app.MapPost("/api/instances/{avd}/upload", async (HttpContext ctx, string avd) =>
        {
            if (!Authorized(ctx)) return Results.Unauthorized();
            if (avd.StartsWith(PcWindows.IdPrefix, StringComparison.Ordinal))
                return Results.Json(new { ok = false, message = "PC 프로그램 창에는 파일을 보낼 수 없습니다" });
            if (await LdPlayer.FindAsync(avd) is not { Ready: true } ld) return Results.NotFound();
            var name = SafeFileName(ctx.Request.Query["name"].ToString());
            if (ctx.Features.Get<IHttpMaxRequestBodySizeFeature>() is { IsReadOnly: false } limit)
                limit.MaxRequestBodySize = 4L << 30; // 게임 APK도 받을 수 있게 4GB까지

            var dir = Path.Combine(Path.GetTempPath(), "RemopleUpload", Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(dir);
            var path = Path.Combine(dir, name);
            var keepFor = TimeSpan.Zero;
            try
            {
                await using (var f = File.Create(path))
                    await ctx.Request.Body.CopyToAsync(f, ctx.RequestAborted);

                // LD플레이어 관리 도구로는 APK 설치만 맡길 수 있다. 설치는 LD플레이어가 뒤에서 하므로 파일은 조금 뒤에 지운다.
                if (!name.EndsWith(".apk", StringComparison.OrdinalIgnoreCase))
                    return Results.Json(new { ok = false, message = "LD플레이어에는 APK 파일만 보낼 수 있습니다" });
                keepFor = TimeSpan.FromMinutes(10);
                bool sent = await LdPlayer.InstallApkAsync(ld, path) != null;
                return Results.Json(new { ok = sent, message = sent ? $"LD플레이어에 설치를 맡겼습니다: {name}" : "LD플레이어에 보내지 못했습니다" });
            }
            catch (Exception ex) when (ex is IOException or OperationCanceledException or BadHttpRequestException)
            {
                return Results.Json(new { ok = false, message = "받는 중에 끊겼습니다" });
            }
            finally
            {
                if (keepFor == TimeSpan.Zero)
                    try { Directory.Delete(dir, true); } catch { }
                else
                    _ = Task.Delay(keepFor).ContinueWith(_ => { try { Directory.Delete(dir, true); } catch { } });
            }
        });

        app.MapGet("/api/instances", async (HttpContext ctx) =>
        {
            if (!Authorized(ctx)) return Results.Unauthorized();
            // kind: ld = LD플레이어, window = PC 프로그램 창. canStop이 false면 폰에서 끌 수 없다 (끄기 버튼을 숨긴다)
            var list = (await LdPlayer.ListAsync()).Select(ld => new
            {
                avd = ld.Id,
                name = ld.Title,
                width = ld.Width,
                height = ld.Height,
                running = ld.Running,
                booted = ld.Ready,
                kind = "ld",
                canStop = true,
            // PC 프로그램 창은 떠 있는 것만 나온다 (대신 켜 주지 못한다)
            }).Concat(PcWindows.List().Select(w => new
            {
                avd = w.Id,
                name = w.Name,
                width = w.Width,
                height = w.Height,
                running = true,
                booted = true,
                kind = "window",
                canStop = false,
            }));
            return Results.Json(list);
        });

        app.MapPost("/api/instances/{avd}/start", async (HttpContext ctx, string avd) =>
        {
            if (!Authorized(ctx)) return Results.Unauthorized();
            if (avd.StartsWith(PcWindows.IdPrefix, StringComparison.Ordinal))
                return PcWindows.Find(avd) != null ? Results.Ok() : Results.NotFound();
            if (await LdPlayer.FindAsync(avd) is not { } ld) return Results.NotFound();
            if (!ld.Running) await LdPlayer.LaunchAsync(ld);
            LdPlayer.Invalidate();
            return Results.Ok();
        });

        app.MapPost("/api/instances/{avd}/stop", async (HttpContext ctx, string avd) =>
        {
            if (!Authorized(ctx)) return Results.Unauthorized();
            // PC 프로그램은 폰에서 끄지 않는다 (저장 안 된 것이 날아갈 수 있다)
            if (avd.StartsWith(PcWindows.IdPrefix, StringComparison.Ordinal))
                return Results.Problem("PC 프로그램 창은 폰에서 끌 수 없습니다", statusCode: 409);
            if (await LdPlayer.FindAsync(avd) is not { } ld) return Results.NotFound();
            if (ld.Running) await LdPlayer.QuitAsync(ld);
            LdPlayer.Invalidate();
            return Results.Ok();
        });

        app.Map("/ws/{avd}", async (HttpContext ctx, string avd) =>
        {
            if (!Authorized(ctx)) { ctx.Response.StatusCode = 401; return; }
            if (!ctx.WebSockets.IsWebSocketRequest) { ctx.Response.StatusCode = 400; return; }
            IRemoteTarget? found = !LdCapture.IsSupported ? null
                : PcWindows.Find(avd) is { } win ? new WindowTarget(win)
                : await LdPlayer.FindAsync(avd) is { Ready: true } ld ? new LdTarget(ld)
                : null;
            if (found is not { } target) { ctx.Response.StatusCode = 404; return; }
            int maxEdge = int.TryParse(ctx.Request.Query["q"], out var q) ? Math.Clamp(q, 360, 2400) : 1080;
            bool wantH264 = ctx.Request.Query["codec"] == "h264";

            using var ws = await ctx.WebSockets.AcceptWebSocketAsync();
            using var linked = CancellationTokenSource.CreateLinkedTokenSource(ctx.RequestAborted, _kick.Token);
            Interlocked.Increment(ref SessionCount);
            KeepAwake.Acquire();   // 폰이 붙어 있는 동안은 PC가 절전·잠금으로 넘어가지 않게
            StateChanged?.Invoke();
            long began = Environment.TickCount64;
            string reason = "끊김";
            try
            {
                bool h264 = wantH264 && await H264Encoder.EncoderNameAsync() != null;
                Log.Write($"연결 시작: {avd} · {(h264 ? "H.264" : "JPEG")} · 긴 변 {maxEdge}{(target as WindowTarget)?.Note}");
                var session = new Session(ws, target, maxEdge, h264);
                try { await session.RunAsync(linked.Token); }
                finally { reason = session.EndReason; }
            }
            finally
            {
                await target.DisposeAsync();
                KeepAwake.Release();
                Interlocked.Decrement(ref SessionCount);
                Log.Write($"연결 끝: {avd} · {(Environment.TickCount64 - began) / 1000}초 · {reason}");
                StateChanged?.Invoke();
            }
        });
    }

    /// <summary>폰이 보낸 파일 이름에서 경로·위험한 글자를 뺀다. 비면 날짜로 이름을 짓는다.</summary>
    static string SafeFileName(string raw)
    {
        var name = Path.GetFileName(raw.Replace('\\', '/').Split('/').Last()).Trim();
        var bad = Path.GetInvalidFileNameChars().Concat(['\'', '"', '`', '$', ';', '&', '|']).ToHashSet();
        name = new string(name.Select(c => bad.Contains(c) || char.IsControl(c) ? '_' : c).ToArray()).TrimStart('.', '-');
        if (name.Length > 120) name = name[^120..];
        return name.Length == 0 ? $"phone_{DateTime.Now:yyyyMMdd_HHmmss}" : name;
    }

    static bool Authorized(HttpContext ctx) =>
        ctx.Request.Cookies.TryGetValue(CookieName, out var c) && c != null && TokenMatches(c);

    /// <summary>QR 비밀번호(브라우저용) 또는 짝지은 폰의 비밀번호 중 하나와 같으면 통과.</summary>
    static bool TokenMatches(string candidate)
    {
        var c = Encoding.UTF8.GetBytes(candidate);
        bool ok = CryptographicOperations.FixedTimeEquals(c, Encoding.UTF8.GetBytes(AppSettings.Current.RemoteToken));
        foreach (var p in AppSettings.Current.Phones)
            ok |= CryptographicOperations.FixedTimeEquals(c, Encoding.UTF8.GetBytes(p.Token));
        return ok;
    }

    // ---------- 세션 (폰 한 대) ----------

    sealed class Session(WebSocket ws, IRemoteTarget target, int maxEdge, bool h264)
    {
        readonly SemaphoreSlim _sendLock = new(1, 1);
        readonly SemaphoreSlim _frameReady = new(0, 1);
        // JPEG: 1장 보내고 폰이 받았다고 하면 다음 장. H.264: 최대 3프레임까지 앞서 보낸다.
        readonly SemaphoreSlim _window = new(h264 ? 3 : 1, h264 ? 3 : 1);
        RemoteFrame? _latest;
        volatile int _sentRotation = target.Rotation;
        CancellationTokenSource? _audioCts;
        CancellationToken _ct;
        // 초당 최대 화면 수 (0 = 제한 없음). 폰의 절전 모드·작은 창(PiP)에서 낮춘다.
        volatile int _fpsCap;
        long _lastFrameTick;
        // 터치·키는 전용 스레드가 차례대로 넣는다. 넣다가 막혀도(창을 앞으로 꺼내느라 기다릴 때 등)
        // 폰의 '받았다' 신호와 연결 유지 신호가 같이 밀려서 화면이 멈추거나 연결이 끊기지 않는다.
        readonly BlockingCollection<(long At, Action Run)> _input = new();
        CancellationTokenSource? _stop;
        string? _end;

        /// <summary>연결이 왜 끝났는지 (기록용).</summary>
        public string EndReason => _end ?? "끊김";

        /// <summary>끝난 까닭을 적는다. 먼저 적힌 것이 남는다.</summary>
        void End(string reason) => Interlocked.CompareExchange(ref _end, reason, null);

        const int InputBacklogMax = 64, InputLateMs = 500, AckWaitMs = 3000;

        /// <summary>
        /// 터치·키 하나를 넣을 차례에 세운다. 밀려 있을 때 누름·이동(canDrop)은 버린다 — 다음 것이 곧 온다.
        /// 떼는 것은 버리면 손가락이나 키가 눌린 채 남으므로 반드시 넣는다.
        /// </summary>
        void Enqueue(Action run, bool canDrop = false)
        {
            if (canDrop && _input.Count > InputBacklogMax) return;
            try { _input.Add((Environment.TickCount64, run)); }
            catch (InvalidOperationException) { /* 끝나는 중 */ }
        }

        void InputLoop()
        {
            try
            {
                foreach (var (at, run) in _input.GetConsumingEnumerable(_ct))
                {
                    long late = Environment.TickCount64 - at;
                    if (late > InputLateMs) Log.Every("input-late", 10, $"터치·키 입력이 {late}ms 밀림");
                    try { run(); }
                    catch (Exception ex) { Log.Every("input-error", 10, $"입력을 넣다가 오류: {ex.GetType().Name}: {ex.Message}"); }
                }
            }
            catch (OperationCanceledException) { }
        }

        /// <summary>
        /// 폰이 앞의 화면을 '받았다'고 할 때까지 기다린다. 한참 소식이 없으면 기다리지 않고 보낸다 —
        /// 보낸 줄 알았던 화면이 실제로는 안 나갔으면 그 신호는 영영 오지 않고, 그대로 두면 폰 화면이 굳는다.
        /// </summary>
        async Task WaitWindowAsync()
        {
            if (await _window.WaitAsync(AckWaitMs, _ct)) return;
            Log.Every("ack-wait", 30, $"폰의 '받았다' 신호가 {AckWaitMs / 1000}초 넘게 오지 않아 기다리지 않고 보냄");
            RefillWindow();
        }

        /// <summary>앞서 보낼 수 있는 장 수를 처음으로 되돌린다.</summary>
        void RefillWindow()
        {
            for (int i = 0; i < 3; i++) Signal(_window);
        }

        /// <summary>프레임 제한이 있으면 다음 화면을 보낼 때까지 기다린다.</summary>
        async Task ThrottleAsync()
        {
            int cap = _fpsCap;
            if (cap <= 0) return;
            long wait = 1000 / cap - (Environment.TickCount64 - _lastFrameTick);
            if (wait > 0) await Task.Delay((int)wait, _ct);
            _lastFrameTick = Environment.TickCount64;
        }

        public async Task RunAsync(CancellationToken outer)
        {
            using var cts = CancellationTokenSource.CreateLinkedTokenSource(outer);
            _stop = cts;
            _ct = cts.Token;
            var encName = h264 ? await H264Encoder.EncoderNameAsync() : null;
            // pad: 방향키를 받는 대상(PC 프로그램 창)이면 폰이 조이스틱을 보여 준다
            // keys: 방향키 말고 다른 키도 받는다 (1.0.5부터) → 폰이 화면에 키 버튼을 올릴 수 있다
            await SendTextAsync(JsonSerializer.Serialize(new { k = "codec", v = h264 ? "h264" : "jpeg", enc = encName, pad = target.HasKeys, keys = target.HasKeys }));

            // 안드로이드 글자 칸이 열리고 닫힐 때 폰에 알려서 폰 키보드를 띄우고 닫게 한다
            void OnIme(bool on) => _ = SendImeAsync(on);
            target.ImeShownChanged += OnIme;
            if (target.ImeShown) _ = SendImeAsync(true);

            var input = new Thread(InputLoop) { IsBackground = true, Name = "remote-input" };
            input.Start();
            var producer = Task.Run(ProduceFramesAsync, _ct);
            var sender = Task.Run(async () =>
            {
                try { await (h264 ? SendH264Async() : SendJpegAsync()); }
                catch (Exception ex)
                {
                    if (!_ct.IsCancellationRequested) End($"화면을 보내지 못함 ({ex.GetType().Name}: {ex.Message})");
                }
                finally { cts.Cancel(); }
            }, _ct);

            var buffer = new byte[16 * 1024];
            try
            {
                while (ws.State == WebSocketState.Open && !_ct.IsCancellationRequested)
                {
                    var text = await ReceiveTextAsync(ws, buffer, _ct);
                    if (text == null)
                    {
                        End("폰이 연결을 닫음");
                        break;
                    }
                    try { HandleMessage(text); }
                    catch (Exception ex) when (ex is JsonException or KeyNotFoundException or InvalidOperationException or FormatException)
                    {
                        // 메시지 하나가 이상해도 연결은 그대로 둔다
                        Log.Every("bad-message", 30, $"알 수 없는 메시지를 버림 ({ex.GetType().Name})");
                    }
                }
            }
            catch (Exception ex)
            {
                if (!_ct.IsCancellationRequested) End($"폰과의 연결이 끊김 ({ex.GetType().Name})");
            }
            finally
            {
                target.ImeShownChanged -= OnIme;
                cts.Cancel();
                _audioCts?.Cancel();
                // 넣던 입력이 끝나기를 잠깐 기다렸다가(막혀 있으면 두고 간다),
                // 손가락이 닿은 채로 끊기면 터치가 남으므로 모두 뗀다
                _input.CompleteAdding();
                await Task.Run(() => input.Join(1000));
                try { target.ReleaseTouches(); } catch { }
                try { await Task.WhenAll(producer, sender); } catch { }
                if (ws.State == WebSocketState.Open)
                    try { await ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "bye", CancellationToken.None); } catch { }
            }
        }

        async Task ProduceFramesAsync()
        {
            while (!_ct.IsCancellationRequested)
            {
                try
                {
                    await foreach (var img in target.StreamFramesAsync(maxEdge, _ct))
                    {
                        Interlocked.Exchange(ref _latest, img);
                        Signal(_frameReady);
                    }
                }
                catch (OperationCanceledException) { return; }
                catch (Exception ex) { Log.Every("capture", 10, $"화면을 잡지 못함 ({ex.GetType().Name}: {ex.Message})"); }
                // 창이 없어졌으면(게임을 껐거나 다시 켰을 때) 연결을 끝낸다. 폰이 곧 다시 붙으면서 새로 뜬 창을 찾는다.
                // 붙잡고 있으면 폰에는 마지막 화면만 굳은 채 남고 눌러도 아무 일이 없다
                if (target.Gone)
                {
                    End("대상 창이 닫힘");
                    try { _stop?.Cancel(); } catch (ObjectDisposedException) { }
                    return;
                }
                try { await Task.Delay(500, _ct); } catch { return; }
            }
        }

        async Task SendJpegAsync()
        {
            while (!_ct.IsCancellationRequested)
            {
                await WaitWindowAsync();
                await ThrottleAsync();
                await _frameReady.WaitAsync(_ct);
                var img = Interlocked.Exchange(ref _latest, null);
                int rot = target.Rotation;
                var jpg = img == null ? null : EncodeJpeg(img, rot, 78, maxEdge);
                if (jpg == null) { Signal(_window); continue; }
                _sentRotation = rot;
                await SendBinaryAsync(MsgJpeg, ReadOnlyMemory<byte>.Empty, jpg);
            }
        }

        async Task SendH264Async()
        {
            H264Encoder? enc = null;
            Task? pump = null;
            var rotations = new ConcurrentQueue<int>();   // 넣은 순서대로 나온다 (B프레임 없음)
            int kbps = maxEdge <= 720 ? 2500 : maxEdge <= 1080 ? 5000 : 8000;
            long restartsSince = 0;
            int restarts = 0;
            try
            {
                while (!_ct.IsCancellationRequested)
                {
                    await WaitWindowAsync();
                    await ThrottleAsync();
                    await _frameReady.WaitAsync(_ct);
                    var img = Interlocked.Exchange(ref _latest, null);
                    if (img == null) { Signal(_window); continue; }

                    int w = img.Width, h = img.Height;
                    // 압축기(ffmpeg)가 중간에 죽었으면 새로 띄운다. 그대로 두면 화면이 한 장도 안 나가서 폰 화면이 굳는다.
                    // 띄워도 곧바로 또 죽으면 연결을 끝내서 폰이 처음부터 다시 붙게 한다
                    bool died = enc != null && pump is { IsCompleted: true };
                    if (died)
                    {
                        long now = Environment.TickCount64;
                        if (now - restartsSince > 10_000) { restartsSince = now; restarts = 0; }
                        if (++restarts > 3) throw new InvalidOperationException("영상 압축기가 계속 멈춤");
                        Log.Write("영상 압축기가 멈춰서 다시 띄움");
                    }
                    if (enc == null || died || enc.Width != w || enc.Height != h || enc.Bgra != img.Bgra)
                    {
                        if (enc != null) await enc.DisposeAsync();
                        rotations.Clear();
                        enc = await H264Encoder.StartAsync(w, h, kbps, img.Bgra, maxEdge) ?? throw new InvalidOperationException("인코더 없음");
                        var current = enc;
                        pump = Task.Run(() => PumpAsync(current, rotations));
                        // 앞의 압축기에 넣고 못 꺼낸 장은 폰에 가지 않아서 '받았다'도 오지 않는다. 앞서 보낼 수 있는 장 수를 되돌린다
                        RefillWindow();
                    }
                    rotations.Enqueue(target.Rotation);
                    if (!enc.WriteFrame(img)) { rotations.TryDequeue(out _); Signal(_window); }
                }
            }
            finally
            {
                if (enc != null) await enc.DisposeAsync();
                if (pump != null) try { await pump; } catch { }
            }
        }

        async Task PumpAsync(H264Encoder enc, ConcurrentQueue<int> rotations)
        {
            await foreach (var pkt in enc.Output.ReadAllAsync(_ct))
            {
                if (pkt.IsConfig)
                {
                    await SendBinaryAsync(MsgH264Config, ReadOnlyMemory<byte>.Empty, pkt.Data);
                    continue;
                }
                int rot = rotations.TryDequeue(out var r) ? r : target.Rotation;
                _sentRotation = rot;
                await SendBinaryAsync(MsgH264Frame, new byte[] { (byte)(pkt.IsKey ? 1 : 0), (byte)rot }, pkt.Data);
            }
        }

        async Task StreamAudioAsync(CancellationToken ct)
        {
            try
            {
                await foreach (var pcm in target.StreamAudioAsync(ct))
                    await SendBinaryAsync(MsgAudio, ReadOnlyMemory<byte>.Empty, pcm);
            }
            catch { }
        }

        void HandleMessage(string text)
        {
            using var doc = JsonDocument.Parse(text);
            var root = doc.RootElement;
            switch (root.GetProperty("k").GetString())
            {
                case "ack": // 폰이 화면 한 장을 받았다
                    Signal(_window);
                    break;

                case "t": // 터치: i=손가락 번호, x/y=보이는 화면 기준 0~1, d=1 누름·이동 / 0 뗌
                {
                    int finger = root.GetProperty("i").GetInt32();
                    double x = root.GetProperty("x").GetDouble(), y = root.GetProperty("y").GetDouble();
                    bool down = root.GetProperty("d").GetInt32() == 1;
                    int rotation = _sentRotation;
                    Enqueue(() => target.Touch(finger, x, y, rotation, down), canDrop: down);
                    break;
                }

                case "key": // GoBack, GoHome, AppSwitch, AudioVolumeUp ...
                {
                    string name = root.GetProperty("n").GetString() ?? "";
                    Enqueue(() => target.PressNamedKey(name));
                    break;
                }

                case "hold": // 조이스틱·키 버튼: n=키 이름(Left, Alt, A, F1 …), d=1 누름 / 0 뗌
                {
                    string name = root.GetProperty("n").GetString() ?? "";
                    bool down = root.GetProperty("d").GetInt32() == 1;
                    Enqueue(() => target.HoldKey(name, down));
                    break;
                }

                case "text": // 폰 키보드로 쓴 글자 (한글 가능)
                {
                    var s = root.GetProperty("s").GetString() ?? "";
                    if (s.Length == 0) break;
                    _ = Task.Run(async () =>
                    {
                        try { await target.SendTextAsync(s); } catch { }
                    });
                    break;
                }

                case "fps": // 초당 최대 화면 수 (0 = 제한 없음)
                    _fpsCap = Math.Clamp(root.GetProperty("v").GetInt32(), 0, 120);
                    break;

                case "ping": // 지연 측정: 폰이 보낸 시각을 그대로 돌려준다
                {
                    long t = root.GetProperty("t").GetInt64();
                    _ = Task.Run(async () =>
                    {
                        try { await SendTextAsync(JsonSerializer.Serialize(new { k = "pong", t })); } catch { }
                    });
                    break;
                }

                case "audio": // 소리 켜기/끄기
                {
                    bool on = root.GetProperty("on").GetBoolean();
                    _audioCts?.Cancel();
                    _audioCts = null;
                    if (on)
                    {
                        var acts = CancellationTokenSource.CreateLinkedTokenSource(_ct);
                        _audioCts = acts;
                        _ = Task.Run(() => StreamAudioAsync(acts.Token));
                    }
                    break;
                }
            }
        }

        /// <summary>화면과 소리가 동시에 보내지 않도록 잠그고, [종류 1바이트][머리말][내용]으로 보낸다.</summary>
        async Task SendBinaryAsync(byte type, ReadOnlyMemory<byte> header, ReadOnlyMemory<byte> payload)
        {
            var msg = new byte[1 + header.Length + payload.Length];
            msg[0] = type;
            header.CopyTo(msg.AsMemory(1));
            payload.CopyTo(msg.AsMemory(1 + header.Length));
            await _sendLock.WaitAsync(_ct);
            try { await ws.SendAsync(msg, WebSocketMessageType.Binary, true, _ct); }
            finally { _sendLock.Release(); }
        }

        async Task SendImeAsync(bool on)
        {
            try { await SendTextAsync(JsonSerializer.Serialize(new { k = "ime", on })); }
            catch { /* 끊기는 중이면 무시 */ }
        }

        async Task SendTextAsync(string text)
        {
            await _sendLock.WaitAsync(_ct);
            try { await ws.SendAsync(Encoding.UTF8.GetBytes(text), WebSocketMessageType.Text, true, _ct); }
            finally { _sendLock.Release(); }
        }
    }

    /// <summary>프레임을 WPF 그림으로 옮긴다 (픽셀을 복사하므로 프레임 버퍼가 다시 쓰여도 괜찮다).</summary>
    static unsafe BitmapSource? ToBitmap(RemoteFrame frame)
    {
        int w = frame.Width, h = frame.Height, bpp = frame.BytesPerPixel;
        if (w <= 0 || h <= 0 || frame.Pixels.Length < w * h * bpp) return null;
        fixed (byte* p = frame.Pixels.Span)
            // BGRA의 네 번째 바이트(투명도)는 창 캡처에서 의미가 없어 무시한다
            return BitmapSource.Create(w, h, 96, 96, frame.Bgra ? PixelFormats.Bgr32 : PixelFormats.Rgb24, null, (IntPtr)p, w * h * bpp, w * bpp);
    }

    static byte[]? EncodeJpeg(RemoteFrame frame, int rotation, int quality, int maxEdge)
    {
        var src = ToBitmap(frame);
        if (src == null) return null;
        int longEdge = Math.Max(frame.Width, frame.Height);
        if (maxEdge > 0 && longEdge > maxEdge)
            src = new TransformedBitmap(src, new ScaleTransform((double)maxEdge / longEdge, (double)maxEdge / longEdge));
        if (rotation % 4 != 0)
            src = new TransformedBitmap(src, new RotateTransform((360 - 90 * (rotation % 4)) % 360));
        var enc = new JpegBitmapEncoder { QualityLevel = quality };
        enc.Frames.Add(BitmapFrame.Create(src));
        using var ms = new MemoryStream();
        enc.Save(ms);
        return ms.ToArray();
    }

    /// <summary>창 화면 한 장을 PNG로 (top 창에서 region이 차지하는 부분). 창이 최소화돼 있거나 닫히는 중이면 null.</summary>
    static async Task<byte[]?> ScreenshotAsync(IntPtr top, IntPtr region)
    {
        if (!LdCapture.IsSupported) return null;
        try
        {
            using var capture = new LdCapture(top, region);
            using var cts = new CancellationTokenSource(2500);
            var src = ToBitmap(await capture.Frames.ReadAsync(cts.Token));
            if (src == null) return null;
            var enc = new PngBitmapEncoder();
            enc.Frames.Add(BitmapFrame.Create(src));
            using var ms = new MemoryStream();
            enc.Save(ms);
            return ms.ToArray();
        }
        catch { return null; }
    }

    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr h);

    const int PreviewEdge = 480, PreviewQuality = 60, PreviewKeepMs = 500, PreviewWaitMs = 1500;
    static readonly ConcurrentDictionary<string, (long At, byte[]? Jpeg)> Previews = new();
    static readonly SemaphoreSlim PreviewGate = new(1, 1);

    /// <summary>
    /// 창 화면을 작게 줄인 JPEG 한 장. 폰 여러 대가 같이 물어도 0.5초에 한 번만 새로 잡고, 한 번에 한 창만 잡는다.
    /// 창이 최소화돼 있으면 화면이 오지 않으므로 null (창을 건드리지 않는다).
    /// </summary>
    static async Task<byte[]?> PreviewAsync(string avd, IntPtr top, IntPtr region)
    {
        if (Previews.TryGetValue(avd, out var kept) && Environment.TickCount64 - kept.At < PreviewKeepMs) return kept.Jpeg;
        await PreviewGate.WaitAsync();
        try
        {
            if (Previews.TryGetValue(avd, out kept) && Environment.TickCount64 - kept.At < PreviewKeepMs) return kept.Jpeg;
            byte[]? jpeg = null;
            if (LdCapture.IsSupported && !IsIconic(top))
            {
                try
                {
                    using var capture = new LdCapture(top, region);
                    using var cts = new CancellationTokenSource(PreviewWaitMs);
                    jpeg = EncodeJpeg(await capture.Frames.ReadAsync(cts.Token), 0, PreviewQuality, PreviewEdge);
                }
                catch { /* 창이 닫히는 중이거나 화면이 제때 안 옴 */ }
            }
            Previews[avd] = (Environment.TickCount64, jpeg);
            return jpeg;
        }
        finally { PreviewGate.Release(); }
    }

    static async Task<string?> ReceiveTextAsync(WebSocket ws, byte[] buffer, CancellationToken ct)
    {
        using var ms = new MemoryStream();
        while (true)
        {
            var r = await ws.ReceiveAsync(buffer, ct);
            if (r.MessageType == WebSocketMessageType.Close) return null;
            ms.Write(buffer, 0, r.Count);
            if (ms.Length > 1024 * 1024) return null; // 비정상적으로 큰 메시지
            if (r.EndOfMessage) break;
        }
        return Encoding.UTF8.GetString(ms.GetBuffer(), 0, (int)ms.Length);
    }

    /// <summary>세마포어를 하나 채운다. 이미 가득 차 있으면 무시.</summary>
    static void Signal(SemaphoreSlim s)
    {
        try { s.Release(); } catch (SemaphoreFullException) { }
    }

    static readonly Lazy<string> PageHtml = new(() =>
    {
        using var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream("remote.html")!;
        using var reader = new StreamReader(stream, Encoding.UTF8);
        return reader.ReadToEnd();
    });

    static readonly ConcurrentDictionary<string, byte[]> ResourceCache = new();

    static byte[] Resource(string name) => ResourceCache.GetOrAdd(name, n =>
    {
        using var stream = Assembly.GetExecutingAssembly().GetManifestResourceStream(n)!;
        using var ms = new MemoryStream();
        stream.CopyTo(ms);
        return ms.ToArray();
    });

    const string ManifestJson = """
        {
          "name": "리모플",
          "short_name": "리모플",
          "id": "/",
          "start_url": "/",
          "scope": "/",
          "display": "fullscreen",
          "orientation": "any",
          "background_color": "#16171B",
          "theme_color": "#16171B",
          "icons": [
            { "src": "/icon-192.png", "sizes": "192x192", "type": "image/png", "purpose": "any" },
            { "src": "/icon-512.png", "sizes": "512x512", "type": "image/png", "purpose": "any" },
            { "src": "/icon-512.png", "sizes": "512x512", "type": "image/png", "purpose": "maskable" }
          ]
        }
        """;

    // 화면은 늘 PC에서 새로 받는다 (저장해 두지 않음). PC가 꺼져 있을 때만 안내 화면을 보여 준다.
    const string ServiceWorkerJs = """
        const OFFLINE = '<!doctype html><html lang="ko"><head><meta charset="utf-8">'
          + '<meta name="viewport" content="width=device-width,initial-scale=1"><title>리모플</title></head>'
          + '<body style="background:#16171B;color:#ECEDF2;font-family:system-ui,sans-serif;padding:32px;line-height:1.6">'
          + '<h2>PC에 연결할 수 없습니다</h2><p>PC가 켜져 있는지, 리모플에서 원격이 켜져 있는지, '
          + '폰의 Tailscale이 연결돼 있는지 확인해 주세요.</p>'
          + '<button onclick="location.reload()" style="font-size:16px;padding:10px 20px;border-radius:10px;border:0;'
          + 'background:#4F8CFF;color:#fff">다시 시도</button></body></html>';
        self.addEventListener('install', () => self.skipWaiting());
        self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));
        self.addEventListener('fetch', e => {
          if (e.request.mode !== 'navigate') return;
          e.respondWith(fetch(e.request).catch(() =>
            new Response(OFFLINE, { headers: { 'Content-Type': 'text/html; charset=utf-8' } })));
        });
        """;

    const string UnauthorizedHtml = """
        <!doctype html><html lang="ko"><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>리모플</title></head>
        <body style="background:#16171B;color:#ECEDF2;font-family:system-ui,sans-serif;padding:32px;line-height:1.6">
        <h2>접속 권한이 없습니다</h2>
        <p>PC의 리모플 창에서 <b>브라우저로 열기</b>를 펼쳐 나오는 QR 코드를 폰 카메라로 다시 찍어 주세요.</p>
        </body></html>
        """;
}
