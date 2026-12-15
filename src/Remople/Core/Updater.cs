using System.Diagnostics;
using System.Reflection;
using Velopack;
using Velopack.Sources;

namespace Remople.Core;

/// <summary>
/// PC 앱 자동 업데이트 (Velopack + 깃허브 Releases).
/// 켜고 조금 뒤, 그리고 몇 시간마다 새 버전을 확인해서 조용히 받아 둔다.
/// 받아 둔 버전은 '다시 시작'을 누르거나, 앱을 끌 때 적용된다.
/// 설치본(Setup.exe로 깐 것)에서만 동작하고, 개발 중 빌드에서는 아무것도 안 한다.
/// </summary>
public static class Updater
{
    /// <summary>새 버전을 올리는 깃허브 저장소 (공개 저장소라 토큰이 필요 없다).</summary>
    public const string RepoUrl = "https://github.com/War3return/Remople";

    /// <summary>
    /// 폰 앱(APK)을 바로 받는 주소. 창의 '폰 앱 받기' QR에 담는다.
    /// release.ps1이 릴리스마다 이 이름으로 APK를 같이 올려서, 늘 최신 릴리스의 파일로 이어진다.
    /// </summary>
    public const string PhoneAppUrl = RepoUrl + "/releases/latest/download/remople.apk";

    static readonly TimeSpan FirstDelay = TimeSpan.FromSeconds(15);
    static readonly TimeSpan Interval = TimeSpan.FromHours(6);

    static UpdateManager? _mgr;
    static int _started;

    /// <summary>받아 두고 적용을 기다리는 새 버전 (없으면 null).</summary>
    public static UpdateInfo? Ready { get; private set; }
    public static event Action? Changed;

    public static string CurrentVersion =>
        _mgr?.CurrentVersion?.ToString()
        ?? Assembly.GetExecutingAssembly().GetName().Version?.ToString(3) ?? "?";

    public static bool IsInstalled => _mgr?.IsInstalled == true;

    /// <summary>시험할 때는 REMOPLE_UPDATE_URL(로컬 폴더나 주소)로 업데이트 위치를 바꿀 수 있다.</summary>
    static UpdateManager Create()
    {
        var custom = Environment.GetEnvironmentVariable("REMOPLE_UPDATE_URL");
        return string.IsNullOrEmpty(custom)
            ? new UpdateManager(new GithubSource(RepoUrl, null, false))
            : new UpdateManager(custom);
    }

    public static void Start()
    {
        if (Interlocked.Exchange(ref _started, 1) == 1) return;
        try { _mgr = Create(); }
        catch (Exception ex) { Debug.WriteLine($"[Updater] {ex.Message}"); return; }
        if (!_mgr.IsInstalled) return;
        _ = LoopAsync();
    }

    static async Task LoopAsync()
    {
        await Task.Delay(FirstDelay);
        while (true)
        {
            await CheckOnceAsync();
            await Task.Delay(Interval);
        }
    }

    static async Task CheckOnceAsync()
    {
        if (_mgr == null || Ready != null) return;
        try
        {
            var info = await _mgr.CheckForUpdatesAsync();
            if (info == null) return;
            await _mgr.DownloadUpdatesAsync(info);
            Ready = info;
            Changed?.Invoke();
        }
        catch (Exception ex)
        {
            // 인터넷이 없거나 깃허브가 막혀도 앱은 그대로 쓴다. 다음 주기에 다시 시도
            Debug.WriteLine($"[Updater] 확인 실패: {ex.Message}");
        }
    }

    public static string? ReadyVersion => Ready?.TargetFullRelease.Version.ToString();

    /// <summary>지금 바로 새 버전을 적용하고 앱을 다시 켠다 (이 프로세스는 곧 끝난다).</summary>
    public static void ApplyAndRestart()
    {
        if (_mgr == null || Ready == null) return;
        _mgr.ApplyUpdatesAndRestart(Ready.TargetFullRelease);
    }

    /// <summary>앱을 끌 때 받아 둔 새 버전이 있으면, 끝난 뒤 조용히 적용한다 (다시 켜지는 않음).</summary>
    public static void ApplyOnExit()
    {
        if (_mgr == null || Ready == null) return;
        try { _mgr.WaitExitThenApplyUpdates(Ready.TargetFullRelease, silent: true, restart: false); }
        catch (Exception ex) { Debug.WriteLine($"[Updater] 종료 시 적용 실패: {ex.Message}"); }
    }
}
