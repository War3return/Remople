using System.Diagnostics;
using System.IO;
using System.Text.Json;

namespace Remople.Remote;

/// <summary>
/// Tailscale Serve로 원격 서버를 HTTPS로 연다 (Tailscale에 로그인한 내 기기에서만 보임, 인터넷 공개 아님).
/// 폰 브라우저의 H.264 디코더(WebCodecs)와 홈 화면 설치(PWA)는 HTTPS에서만 동작해서 필요하다.
/// 이 PC는 다른 서비스들도 Serve를 쓰므로, 비어 있는 포트만 골라 쓰고 남의 설정은 절대 덮어쓰지 않는다.
/// </summary>
static class TailscaleHelper
{
    /// <summary>원격 서버용으로 고를 HTTPS 포트 범위 (이미 쓰는 포트는 건너뛴다).</summary>
    const int FirstPort = 8450, LastPort = 8499;

    static string? Exe
    {
        get
        {
            var p = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), "Tailscale", "tailscale.exe");
            return File.Exists(p) ? p : null;
        }
    }

    public static bool Installed => Exe != null;

    static async Task<(int Code, string Output)> RunAsync(string args, int timeoutMs = 15_000)
    {
        if (Exe == null) return (-1, "Tailscale이 설치되어 있지 않습니다");
        var psi = new ProcessStartInfo(Exe, args)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        using var p = Process.Start(psi)!;
        var o = p.StandardOutput.ReadToEndAsync();
        var e = p.StandardError.ReadToEndAsync();
        using var cts = new CancellationTokenSource(timeoutMs);
        try { await p.WaitForExitAsync(cts.Token); }
        catch { try { p.Kill(true); } catch { } return (-1, "시간 초과"); }
        return (p.ExitCode, (await o + await e).Trim());
    }

    /// <summary>
    /// 지금 Serve 설정을 읽는다: 쓰는 포트 전체, 그리고 http://127.0.0.1:{localPort}로 보내는 HTTPS 주소(있으면).
    /// </summary>
    static async Task<(HashSet<int> UsedPorts, string? UrlForLocal)?> ReadServeAsync(int localPort)
    {
        var (code, output) = await RunAsync("serve status --json");
        if (code != 0) return null;
        var used = new HashSet<int>();
        string? url = null;
        if (string.IsNullOrWhiteSpace(output) || output.Trim() == "{}") return (used, null);
        try
        {
            using var doc = JsonDocument.Parse(output);
            if (doc.RootElement.TryGetProperty("TCP", out var tcp))
                foreach (var p in tcp.EnumerateObject())
                    if (int.TryParse(p.Name, out var port)) used.Add(port);

            string[] targets = [$"http://127.0.0.1:{localPort}", $"http://localhost:{localPort}"];
            if (doc.RootElement.TryGetProperty("Web", out var web))
                foreach (var host in web.EnumerateObject())   // 예: "mypc.tail1234.ts.net:8450"
                {
                    if (!host.Value.TryGetProperty("Handlers", out var handlers)) continue;
                    if (!handlers.TryGetProperty("/", out var root)) continue;
                    if (!root.TryGetProperty("Proxy", out var proxy)) continue;
                    if (targets.Contains(proxy.GetString()?.TrimEnd('/')))
                        url = "https://" + (host.Name.EndsWith(":443") ? host.Name[..^4] : host.Name);
                }
        }
        catch (JsonException) { return null; }
        return (used, url);
    }

    /// <summary>원격 서버(localPort)로 연결된 HTTPS 주소가 이미 있으면 돌려준다 (토큰 제외).</summary>
    public static async Task<string?> ServingUrlAsync(int localPort) =>
        (await ReadServeAsync(localPort))?.UrlForLocal;

    /// <summary>
    /// 비어 있는 HTTPS 포트를 골라 https://{이름}:{포트} → http://127.0.0.1:{localPort} 를 연다.
    /// 이미 쓰는 포트(다른 Serve/Funnel 설정)는 건드리지 않는다.
    /// </summary>
    public static async Task<(int Code, string Output)> EnableAsync(int localPort)
    {
        var state = await ReadServeAsync(localPort);
        if (state == null) return (-1, "Tailscale Serve 상태를 읽지 못했습니다. Tailscale이 켜져 있는지 확인해 주세요.");
        if (state.Value.UrlForLocal != null) return (0, state.Value.UrlForLocal);

        for (int port = FirstPort; port <= LastPort; port++)
        {
            if (state.Value.UsedPorts.Contains(port)) continue;
            return await RunAsync($"serve --bg --https={port} http://127.0.0.1:{localPort}");
        }
        return (-1, $"{FirstPort}~{LastPort} 포트가 모두 사용 중입니다.");
    }
}
