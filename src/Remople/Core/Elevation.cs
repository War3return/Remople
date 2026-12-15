using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;

namespace Remople.Core;

/// <summary>
/// 관리자 권한. 관리자 권한으로 실행된 프로그램(일부 PC 게임)의 창에는 일반 권한 프로그램이 넣는 마우스·키보드가
/// 윈도우에서 막힌다(UIPI). 그런 창을 폰으로 조작하려면 이 앱도 관리자 권한으로 켜야 한다.
/// </summary>
static class Elevation
{
    [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr OpenProcess(uint access, bool inherit, int pid);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool OpenProcessToken(IntPtr process, uint access, out IntPtr token);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool GetTokenInformation(IntPtr token, int cls, out int value, int size, out int returned);
    [DllImport("kernel32.dll")] static extern bool CloseHandle(IntPtr h);

    const uint ProcessQueryLimitedInformation = 0x1000, TokenQuery = 8;
    const int TokenElevation = 20, ErrorAccessDenied = 5;
    const string WaitArg = "--wait-pid";

    /// <summary>이 앱이 지금 관리자 권한으로 돌고 있는지.</summary>
    public static bool IsElevated { get; } = Environment.IsPrivilegedProcess;

    /// <summary>다른 프로그램이 관리자 권한으로 돌고 있는지. 들여다볼 수조차 없으면 그렇다고 본다.</summary>
    public static bool IsProcessElevated(int pid)
    {
        var process = OpenProcess(ProcessQueryLimitedInformation, false, pid);
        if (process == IntPtr.Zero) return Marshal.GetLastWin32Error() == ErrorAccessDenied;
        try
        {
            if (!OpenProcessToken(process, TokenQuery, out var token)) return Marshal.GetLastWin32Error() == ErrorAccessDenied;
            try { return GetTokenInformation(token, TokenElevation, out int elevated, sizeof(int), out _) && elevated != 0; }
            finally { CloseHandle(token); }
        }
        finally { CloseHandle(process); }
    }

    /// <summary>
    /// 이 앱을 관리자 권한으로 하나 더 띄운다 (윈도우가 허용할지 묻는다). 띄웠으면 true — 부른 쪽은 곧바로 끝내야 한다.
    /// 새로 뜬 쪽은 이쪽이 완전히 끝날 때까지 기다렸다가 시작한다 (<see cref="WaitForPrevious"/>).
    /// 사용자가 허용하지 않으면 false.
    /// </summary>
    public static bool Relaunch()
    {
        if (Environment.ProcessPath is not { } exe) return false;
        try
        {
            Process.Start(new ProcessStartInfo(exe)
            {
                UseShellExecute = true,
                Verb = "runas",
                Arguments = $"{WaitArg} {Environment.ProcessId}",
            })?.Dispose();
            return true;
        }
        catch (Win32Exception) { return false; }
    }

    /// <summary>관리자 권한으로 다시 띄워진 경우, 앞의 것이 끝나서 포트와 테일스케일을 놓을 때까지 기다린다.</summary>
    public static void WaitForPrevious(string[] args)
    {
        int i = Array.IndexOf(args, WaitArg);
        if (i < 0 || i + 1 >= args.Length || !int.TryParse(args[i + 1], out int pid)) return;
        try
        {
            using var previous = Process.GetProcessById(pid);
            previous.WaitForExit(15_000);
        }
        catch { /* 이미 끝났다 */ }
    }
}
