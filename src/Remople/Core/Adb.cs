using System.Diagnostics;
using System.IO;
using System.Text;

namespace Remople.Core;

/// <summary>
/// adb 명령 래퍼. LD플레이어 인스턴스에 여러 손가락 터치 도우미를 넣을 때만 쓴다
/// (<see cref="Remote.Ld.LdTouchInjector"/>). 기기는 serial(127.0.0.1:포트)로 구분한다.
/// </summary>
sealed class Adb(string serial)
{
    public string Serial { get; } = serial;

    public record Result(int ExitCode, string Output)
    {
        public bool Ok => ExitCode == 0;
    }

    static readonly Lazy<string?> Exe = new(Find);

    /// <summary>adb.exe 위치. 이 PC에 없으면 null.</summary>
    public static string? ExePath => Exe.Value;

    /// <summary>
    /// LD플레이어에 들어 있는 adb를 먼저 쓴다 (LD플레이어가 스스로 쓰는 것과 같은 프로그램이라 서로 부딪히지 않는다).
    /// 없으면 Android Studio가 깐 SDK의 adb를 찾는다.
    /// </summary>
    static string? Find()
    {
        var candidates = new List<string?>
        {
            Remote.Ld.LdPlayer.InstallDir is { } ld ? Path.Combine(ld, "adb.exe") : null,
        };
        foreach (var sdk in new[]
                 {
                     Environment.GetEnvironmentVariable("ANDROID_SDK_ROOT"),
                     Environment.GetEnvironmentVariable("ANDROID_HOME"),
                     Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Android", "Sdk"),
                 })
            if (!string.IsNullOrEmpty(sdk)) candidates.Add(Path.Combine(sdk, "platform-tools", "adb.exe"));
        return candidates.FirstOrDefault(File.Exists);
    }

    public static async Task<Result> RunGlobalAsync(string args, CancellationToken ct = default, int timeoutMs = 120_000)
    {
        if (ExePath is not { } exe) return new Result(-1, "adb 없음");
        var psi = new ProcessStartInfo(exe, args)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
        };
        using var p = Process.Start(psi)!;
        var stdout = p.StandardOutput.ReadToEndAsync(ct);
        var stderr = p.StandardError.ReadToEndAsync(ct);
        using var timeout = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeout.CancelAfter(timeoutMs);
        try { await p.WaitForExitAsync(timeout.Token); }
        catch (OperationCanceledException)
        {
            try { p.Kill(true); } catch { }
            return new Result(-1, "시간 초과");
        }
        return new Result(p.ExitCode, (await stdout + await stderr).Trim());
    }

    public Task<Result> RunAsync(string args, CancellationToken ct = default, int timeoutMs = 120_000) =>
        RunGlobalAsync($"-s {Serial} {args}", ct, timeoutMs);
}
