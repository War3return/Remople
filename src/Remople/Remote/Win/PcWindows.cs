using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using Remople.Core;

namespace Remople.Remote.Win;

/// <summary>폰으로 보낼 PC 프로그램 창 하나 (지금 떠 있는 것).</summary>
sealed record PcWindow(string Key, string Name, IntPtr Hwnd, int Width, int Height, bool Elevated)
{
    /// <summary>원격 주소와 폰 앱에서 이 창을 가리키는 이름 (win-열쇠).</summary>
    public string Id => PcWindows.IdPrefix + Key;
    /// <summary>관리자 권한으로 실행된 프로그램인데 이 앱은 아니라서, 화면만 보이고 터치가 들어가지 않는다.</summary>
    public bool InputBlocked => Elevated && !Elevation.IsElevated;
}

/// <summary>'창 추가'에서 고를 수 있는 창 하나.</summary>
public sealed record WindowChoice(string Title, string Process, string Class);

/// <summary>
/// LD플레이어 말고 사용자가 직접 고른 PC 프로그램 창(PC 게임 등). 고른 창은 설정에 "프로그램 이름 + 창 종류"로 적어 두고,
/// 그 프로그램이 떠 있는 동안만 폰 목록에 나타난다 (프로그램을 대신 켜거나 끄지는 않는다).
/// </summary>
static class PcWindows
{
    public const string IdPrefix = "win-";

    delegate bool EnumProc(IntPtr h, IntPtr l);
    delegate int TextProc(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc f, IntPtr l);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr h);
    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr h);
    [DllImport("user32.dll")] static extern IntPtr GetWindow(IntPtr h, uint cmd);
    [DllImport("user32.dll", EntryPoint = "GetWindowLongPtrW")] static extern IntPtr GetWindowLongPtr(IntPtr h, int index);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetClassName(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
    [DllImport("user32.dll")] static extern bool GetClientRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] static extern bool GetWindowPlacement(IntPtr h, ref WINDOWPLACEMENT p);
    [DllImport("user32.dll")] static extern IntPtr SetThreadDpiAwarenessContext(IntPtr ctx);
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr h, int attr, out int value, int size);

    [StructLayout(LayoutKind.Sequential)] struct RECT { public int L, T, R, B; }
    [StructLayout(LayoutKind.Sequential)]
    struct WINDOWPLACEMENT { public int Length, Flags, ShowCmd, MinX, MinY, MaxX, MaxY; public RECT Normal; }

    const uint GwOwner = 4;
    const int GwlExStyle = -20, DwmCloaked = 14;
    const long WsExToolWindow = 0x80, WsExNoActivate = 0x0800_0000;
    static readonly IntPtr PerMonitorV2 = new(-4);

    sealed record Raw(IntPtr Hwnd, string Title, string Class, int Pid, string Process);

    /// <summary>모니터 배율과 상관없이 실제 픽셀 좌표가 나오게, 이 스레드만 잠깐 배율 인식을 바꿔서 실행한다.</summary>
    public static T Physical<T>(Func<T> read)
    {
        var old = SetThreadDpiAwarenessContext(PerMonitorV2);
        try { return read(); }
        finally { if (old != IntPtr.Zero) SetThreadDpiAwarenessContext(old); }
    }

    /// <summary>작업 표시줄에 나올 만한 창들: 보이고, 제목이 있고, 다른 창에 딸리지 않았고, 이 앱의 창이 아닌 것.</summary>
    static List<Raw> Enumerate()
    {
        var list = new List<Raw>();
        var names = new Dictionary<uint, string>();
        uint self = (uint)Environment.ProcessId;
        EnumWindows((h, _) =>
        {
            if (!IsWindowVisible(h) || GetWindow(h, GwOwner) != IntPtr.Zero) return true;
            long ex = GetWindowLongPtr(h, GwlExStyle).ToInt64();
            if ((ex & (WsExToolWindow | WsExNoActivate)) != 0) return true;
            // 가려 둔 창 (다른 가상 데스크톱, 떠 있지 않은 스토어 앱)
            if (DwmGetWindowAttribute(h, DwmCloaked, out int cloaked, sizeof(int)) == 0 && cloaked != 0) return true;
            string title = Text(h, GetWindowText);
            if (title.Length == 0) return true;
            GetWindowThreadProcessId(h, out uint pid);
            if (pid == self) return true;
            if (!names.TryGetValue(pid, out var name))
            {
                try { using var p = Process.GetProcessById((int)pid); name = p.ProcessName; }
                catch { name = ""; }
                names[pid] = name;
            }
            if (name.Length > 0) list.Add(new Raw(h, title, Text(h, GetClassName), (int)pid, name));
            return true;
        }, IntPtr.Zero);
        return list;
    }

    /// <summary>기록에 적을 창 설명: 프로그램 이름 [창 종류] (관리자 권한이면 표시). 창 제목은 적지 않는다.</summary>
    public static string Describe(IntPtr h)
    {
        if (h == IntPtr.Zero) return "없음";
        GetWindowThreadProcessId(h, out uint pid);
        string name;
        try { using var p = Process.GetProcessById((int)pid); name = p.ProcessName; }
        catch { name = "?"; }
        return $"{name} [{Text(h, GetClassName)}]{(Elevation.IsProcessElevated((int)pid) ? " (관리자 권한)" : "")}";
    }

    static string Text(IntPtr h, TextProc read)
    {
        var sb = new StringBuilder(256);
        read(h, sb, sb.Capacity);
        return sb.ToString();
    }

    /// <summary>창 안쪽(제목 표시줄·테두리 뺀 부분)의 실제 픽셀 크기. 최소화돼 있으면 되살렸을 때의 창 크기로 어림한다.</summary>
    static (int W, int H) Size(IntPtr h) => Physical(() =>
    {
        if (IsIconic(h))
        {
            var p = new WINDOWPLACEMENT { Length = Marshal.SizeOf<WINDOWPLACEMENT>() };
            return GetWindowPlacement(h, ref p) ? (Math.Max(0, p.Normal.R - p.Normal.L), Math.Max(0, p.Normal.B - p.Normal.T)) : (0, 0);
        }
        return GetClientRect(h, out var rc) ? (rc.R - rc.L, rc.B - rc.T) : (0, 0);
    });

    /// <summary>
    /// 적어 둔 창에 맞는 지금의 창. 같은 프로그램의 창 중 종류(클래스)까지 같은 것을 먼저 찾고,
    /// 없으면(켤 때마다 종류 이름이 바뀌는 프로그램) 그 프로그램의 가장 큰 창을 쓴다.
    /// </summary>
    static Raw? Match(SavedWindow saved, List<Raw> all)
    {
        var same = all.Where(r => r.Process.Equals(saved.Process, StringComparison.OrdinalIgnoreCase)).ToList();
        if (same.Count == 0) return null;
        var exact = same.Where(r => r.Class == saved.Class).ToList();
        return (exact.Count > 0 ? exact : same).MaxBy(r => { var (w, h) = Size(r.Hwnd); return (long)w * h; });
    }

    static PcWindow ToWindow(SavedWindow saved, Raw raw)
    {
        var (w, h) = Size(raw.Hwnd);
        return new PcWindow(saved.Id, saved.Name, raw.Hwnd, w, h, Elevation.IsProcessElevated(raw.Pid));
    }

    /// <summary>고른 창 전부와, 그 창이 지금 떠 있으면 그 상태 (PC 화면의 목록용).</summary>
    public static List<(SavedWindow Saved, PcWindow? Live)> All()
    {
        var saved = AppSettings.Current.Windows;
        if (saved.Count == 0) return [];
        var all = Enumerate();
        return saved.Select(s => (s, Match(s, all) is { } raw ? ToWindow(s, raw) : null)).ToList();
    }

    /// <summary>고른 창 중 지금 떠 있는 것 (폰 목록용).</summary>
    public static List<PcWindow> List() => All().Where(x => x.Live != null).Select(x => x.Live!).ToList();

    public static PcWindow? Find(string id) =>
        id.StartsWith(IdPrefix, StringComparison.Ordinal) ? List().FirstOrDefault(w => w.Id == id) : null;

    /// <summary>'창 추가'에 보여 줄 창들. LD플레이어(따로 목록에 나온다)와 이미 고른 프로그램은 뺀다.</summary>
    public static List<WindowChoice> Choices()
    {
        var saved = AppSettings.Current.Windows;
        return Enumerate()
            .Where(r => !r.Process.Equals("dnplayer", StringComparison.OrdinalIgnoreCase))
            .Where(r => r.Class is not ("Progman" or "WorkerW" or "Windows.UI.Core.CoreWindow"))
            .Where(r => !saved.Any(s => s.Process.Equals(r.Process, StringComparison.OrdinalIgnoreCase) && s.Class == r.Class))
            .Select(r => new WindowChoice(r.Title, r.Process, r.Class))
            .DistinctBy(c => (c.Process.ToLowerInvariant(), c.Class))
            .OrderBy(c => c.Title, StringComparer.CurrentCultureIgnoreCase)
            .ToList();
    }

    public static void Add(WindowChoice choice)
    {
        var name = choice.Title.Length > 40 ? choice.Title[..40] : choice.Title;
        // 다른 스레드가 목록을 읽는 중일 수 있어 통째로 바꿔 끼운다
        AppSettings.Current.Windows = [.. AppSettings.Current.Windows, new SavedWindow { Name = name, Process = choice.Process, Class = choice.Class }];
        AppSettings.Current.Save();
    }

    public static void Remove(string key)
    {
        AppSettings.Current.Windows = AppSettings.Current.Windows.Where(w => w.Id != key).ToList();
        AppSettings.Current.Save();
    }
}
