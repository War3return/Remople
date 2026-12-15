using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Text;
using Microsoft.Win32;

namespace Remople.Remote.Ld;

/// <summary>LD플레이어 인스턴스 하나 (<c>ldconsole list2</c>의 한 줄).</summary>
sealed record LdInstance(int Index, string Title, IntPtr TopWindow, IntPtr RenderWindow, bool AndroidStarted, int Pid, int VBoxPid, int Width, int Height)
{
    /// <summary>원격 주소와 폰 앱에서 이 인스턴스를 가리키는 이름 (ld-번호).</summary>
    public string Id => LdPlayer.IdPrefix + Index;
    public bool Running => Pid > 0;
    /// <summary>안드로이드가 다 켜졌고 게임 화면 창이 있다 = 원격으로 볼 수 있다.</summary>
    public bool Ready => Running && AndroidStarted && RenderWindow != IntPtr.Zero;
}

/// <summary>
/// 이 PC에 깔린 LD플레이어를 찾아 그 관리 도구(ldconsole.exe)로 인스턴스 목록·켜기·끄기·키 입력을 한다.
/// LD플레이어 설정은 건드리지 않는다 (ADB 디버깅이 꺼져 있어도 된다. 켜져 있으면 <see cref="LdTouchInjector"/>가 여러 손가락 터치에 쓴다).
/// 주의: ldconsole의 getprop·setprop·adb·push·pull은 "emulator-(5554+번호×2)"라는 adb 기기로 보내는데,
/// 그 이름이 이 PC의 안드로이드 에뮬레이터(Android Studio)와 겹칠 수 있어(LD 0번 = emulator-5554) 여기서는 쓰지 않는다.
/// </summary>
static class LdPlayer
{
    public const string IdPrefix = "ld-";

    static readonly Lazy<string?> ConsolePath = new(FindConsole);
    static readonly SemaphoreSlim ListLock = new(1, 1);
    static IReadOnlyList<LdInstance> _cache = [];
    static long _cacheTick = -10_000;

    public static bool Installed => ConsolePath.Value != null;

    static string? FindConsole()
    {
        var dirs = new List<string>();
        // 1) 지금 켜져 있는 LD플레이어 옆
        foreach (var p in Process.GetProcessesByName("dnplayer"))
        {
            try { if (p.MainModule?.FileName is { } f) dirs.Add(Path.GetDirectoryName(f)!); } catch { }
            p.Dispose();
        }
        // 2) 프로그램 제거 정보에 적힌 설치 폴더
        foreach (var (hive, view) in new[]
                 {
                     (RegistryHive.LocalMachine, RegistryView.Registry64), (RegistryHive.LocalMachine, RegistryView.Registry32),
                     (RegistryHive.CurrentUser, RegistryView.Registry64),
                 })
        {
            try
            {
                using var root = RegistryKey.OpenBaseKey(hive, view);
                using var un = root.OpenSubKey(@"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall");
                if (un == null) continue;
                foreach (var name in un.GetSubKeyNames())
                {
                    using var k = un.OpenSubKey(name);
                    if (k?.GetValue("DisplayName") is not string dn || !dn.StartsWith("LDPlayer", StringComparison.OrdinalIgnoreCase)) continue;
                    if (k.GetValue("UninstallString") is string us && Path.GetDirectoryName(us.Trim('"')) is { } d) dirs.Add(d);
                    if (k.GetValue("InstallLocation") is string il && il.Length > 0) dirs.Add(il);
                }
            }
            catch { }
        }
        foreach (var d in dirs)
            foreach (var exe in new[] { "ldconsole.exe", "dnconsole.exe" })
            {
                var path = Path.Combine(d, exe);
                if (File.Exists(path)) return path;
            }
        return null;
    }

    /// <summary>LD플레이어가 깔린 폴더 (그 안에 LD플레이어가 쓰는 adb.exe도 있다). 없으면 null.</summary>
    public static string? InstallDir => ConsolePath.Value is { } exe ? Path.GetDirectoryName(exe) : null;

    /// <summary>인스턴스 목록. 폰이 자주 물어봐도 프로그램을 매번 띄우지 않게 1.5초 동안은 앞의 결과를 쓴다.</summary>
    public static async Task<IReadOnlyList<LdInstance>> ListAsync()
    {
        if (!Installed) return [];
        await ListLock.WaitAsync();
        try
        {
            if (Environment.TickCount64 - _cacheTick < 1500) return _cache;
            var text = await RunAsync(4000, "list2");
            if (text != null) _cache = Parse(text);
            _cacheTick = Environment.TickCount64;
            return _cache;
        }
        finally { ListLock.Release(); }
    }

    public static async Task<LdInstance?> FindAsync(string id) =>
        id.StartsWith(IdPrefix, StringComparison.Ordinal) && int.TryParse(id.AsSpan(IdPrefix.Length), out int index)
            ? (await ListAsync()).FirstOrDefault(i => i.Index == index)
            : null;

    /// <summary>다음 목록 요청은 새로 읽게 한다 (켜거나 끈 직후).</summary>
    public static void Invalidate() => _cacheTick = -10_000;

    static List<LdInstance> Parse(string text)
    {
        var list = new List<LdInstance>();
        foreach (var line in text.Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            // 번호,이름,최상위 창,게임 화면 창,안드로이드 켜짐,pid,vbox pid,너비,높이,dpi — 이름에 쉼표가 있을 수 있어 뒤에서부터 센다
            var f = line.Split(',');
            if (f.Length < 10 || !int.TryParse(f[0], out int index)) continue;
            int n = f.Length;
            if (!long.TryParse(f[n - 8], out long top) || !long.TryParse(f[n - 7], out long render) ||
                !int.TryParse(f[n - 5], out int pid) || !int.TryParse(f[n - 3], out int w) || !int.TryParse(f[n - 2], out int h)) continue;
            if (!int.TryParse(f[n - 4], out int vboxPid)) vboxPid = -1;
            string title = string.Join(',', f[1..(n - 8)]);
            list.Add(new LdInstance(index, title, new IntPtr(top), new IntPtr(render), f[n - 6] == "1", pid, vboxPid, w, h));
        }
        return list;
    }

    public static Task LaunchAsync(LdInstance i) => RunAsync(15000, "launch", "--index", i.Index.ToString());
    public static Task QuitAsync(LdInstance i) => RunAsync(15000, "quit", "--index", i.Index.ToString());

    /// <summary>back, home, menu, volumeup, volumedown 같은 기기 버튼.</summary>
    public static Task KeyAsync(LdInstance i, string key) =>
        RunAsync(5000, "action", "--index", i.Index.ToString(), "--key", "call.keyboard", "--value", key);

    public static Task InputTextAsync(LdInstance i, string text) =>
        RunAsync(5000, "action", "--index", i.Index.ToString(), "--key", "call.input", "--value", text);

    public static Task<string?> InstallApkAsync(LdInstance i, string path) =>
        RunAsync(120_000, "installapp", "--index", i.Index.ToString(), "--filename", path);

    /// <summary>ldconsole을 한 번 실행하고 출력한 글을 돌려준다. 못 띄웠거나 시간이 넘으면 null.</summary>
    static async Task<string?> RunAsync(int timeoutMs, params string[] args)
    {
        if (ConsolePath.Value is not { } exe) return null;
        var psi = new ProcessStartInfo(exe)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            WorkingDirectory = Path.GetDirectoryName(exe)!,
        };
        foreach (var a in args) psi.ArgumentList.Add(a);
        try
        {
            using var p = Process.Start(psi)!;
            using var ms = new MemoryStream();
            using var cts = new CancellationTokenSource(timeoutMs);
            try
            {
                await p.StandardOutput.BaseStream.CopyToAsync(ms, cts.Token);
                await p.WaitForExitAsync(cts.Token);
            }
            catch (OperationCanceledException)
            {
                try { p.Kill(true); } catch { }
                return null;
            }
            return Decode(ms.ToArray());
        }
        catch { return null; }
    }

    /// <summary>ldconsole 출력은 UTF-8이 아닐 수 있다(한글 이름). UTF-8로 안 읽히면 윈도우 기본 문자표로 읽는다.</summary>
    static string Decode(byte[] bytes)
    {
        try { return new UTF8Encoding(false, throwOnInvalidBytes: true).GetString(bytes); }
        catch (DecoderFallbackException) { }
        try
        {
            Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
            return Encoding.GetEncoding(CultureInfo.CurrentCulture.TextInfo.ANSICodePage).GetString(bytes);
        }
        catch { return Encoding.Latin1.GetString(bytes); }
    }
}
