using System.Diagnostics;
using System.IO;
using System.Text.Json;
using Remople.Core;

namespace Remople.Remote;

/// <summary>
/// 앱에 넣은 테일스케일(remople-ts.exe, tsbridge/ 로 만든다)을 원격 서버와 함께 켜고 끈다.
/// 그 프로그램이 이 PC를 테일넷 기기로 로그인시키고, 테일넷 :8790 으로 들어온 폰 연결을
/// 127.0.0.1:원격포트 로 넘긴다. 따로 테일스케일 앱을 깔 필요가 없다.
/// 상태는 그 프로그램이 표준 출력으로 한 줄씩 보내는 JSON을 읽는다.
/// </summary>
public static class TsBridge
{
    /// <summary>폰 앱이 테일넷에서 붙는 포트 (폰 앱과 맞춰야 한다).</summary>
    public const int TailnetPort = 8790;

    static readonly string ExePath = Path.Combine(AppContext.BaseDirectory, "remople-ts.exe");
    static readonly string StateDir = Path.Combine(Core.AppPaths.Data, "tailscale");

    static Process? _proc;
    static readonly object Lock = new();

    public static bool Available => File.Exists(ExePath);
    public static bool IsRunning { get { lock (Lock) return _proc is { HasExited: false }; } }

    /// <summary>NeedsLogin / Starting / Running … (꺼져 있으면 "")</summary>
    public static string State { get; private set; } = "";
    public static string? AuthUrl { get; private set; }
    public static string? Ip { get; private set; }
    /// <summary>테일넷에 보이는 이 PC 이름 (예: remople-desktop-abc)</summary>
    public static string? Name { get; private set; }
    public static string? Error { get; private set; }

    public static event Action? Changed;

    public static void Start()
    {
        lock (Lock)
        {
            if (_proc is { HasExited: false } || !Available) return;
            Error = null;
            var psi = new ProcessStartInfo(ExePath)
            {
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
            };
            psi.ArgumentList.Add("-parent"); psi.ArgumentList.Add(Environment.ProcessId.ToString());
            psi.ArgumentList.Add("-dir"); psi.ArgumentList.Add(StateDir);
            psi.ArgumentList.Add("-hostname"); psi.ArgumentList.Add(HostName());
            psi.ArgumentList.Add("-port"); psi.ArgumentList.Add(TailnetPort.ToString());
            psi.ArgumentList.Add("-target"); psi.ArgumentList.Add($"127.0.0.1:{AppSettings.Current.RemotePort}");
            try
            {
                var p = Process.Start(psi)!;
                _proc = p;
                State = "Starting";
                _ = ReadStatusAsync(p);
                _ = ReadErrorsAsync(p);
            }
            catch (Exception ex)
            {
                Error = ex.Message;
                State = "";
            }
        }
        Changed?.Invoke();
    }

    public static void Stop()
    {
        Process? p;
        lock (Lock) { p = _proc; _proc = null; }
        if (p != null)
        {
            try { if (!p.HasExited) p.Kill(); } catch { }
            p.Dispose();
        }
        State = "";
        AuthUrl = null;
        Ip = null;
        Changed?.Invoke();
    }

    /// <summary>이 PC를 테일넷에서 빼고(기기 키 삭제) 다시 켠다. 다른 계정으로 로그인할 때 쓴다.</summary>
    public static void Logout()
    {
        bool wasRunning = IsRunning;
        Stop();
        try { if (Directory.Exists(StateDir)) Directory.Delete(StateDir, true); } catch (Exception ex) { Error = ex.Message; }
        Name = null;
        if (wasRunning) Start();
    }

    /// <summary>테일넷에 보일 이름. 폰 앱은 "remople-"로 시작하는 기기를 PC로 보여 준다.</summary>
    static string HostName()
    {
        var raw = Environment.MachineName.ToLowerInvariant();
        var clean = new string(raw.Select(c => c is >= 'a' and <= 'z' or >= '0' and <= '9' ? c : '-').ToArray()).Trim('-');
        if (clean.Length == 0) clean = "pc";
        if (clean.Length > 40) clean = clean[..40];
        return "remople-" + clean;
    }

    static async Task ReadStatusAsync(Process p)
    {
        try
        {
            while (await p.StandardOutput.ReadLineAsync() is { } line)
            {
                try
                {
                    using var doc = JsonDocument.Parse(line);
                    var r = doc.RootElement;
                    State = r.TryGetProperty("state", out var s) ? s.GetString() ?? "" : "";
                    AuthUrl = r.TryGetProperty("authURL", out var a) ? a.GetString() : null;
                    Ip = r.TryGetProperty("ip", out var i) ? i.GetString() : null;
                    if (r.TryGetProperty("dns", out var d) && d.GetString() is { Length: > 0 } dns)
                        Name = dns.Split('.')[0];
                    Changed?.Invoke();
                }
                catch (JsonException) { }
            }
        }
        catch { }
        // 프로그램이 스스로 끝났으면(오류 등) 상태를 비운다
        bool mine;
        lock (Lock) mine = _proc == p;
        if (mine)
        {
            State = "";
            Error ??= "테일스케일 보조 프로그램이 멈췄습니다";
            Changed?.Invoke();
        }
    }

    static async Task ReadErrorsAsync(Process p)
    {
        try
        {
            while (await p.StandardError.ReadLineAsync() is { } line)
                if (line.Trim().Length > 0) Error = line.Trim();
        }
        catch { }
    }
}
