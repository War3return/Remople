using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using Remople.Core;
using Remople.Remote.Ld;

namespace Remople.Remote.Win;

/// <summary>
/// PC 프로그램 창(PC 게임 등)을 원격 대상으로 쓴다.
/// 화면: 창 캡처에서 창 안쪽(제목 표시줄·테두리 뺀 부분)만 보낸다. 다른 창에 가려져 있어도 잡힌다.
/// 터치: 윈도우에 터치스크린 입력을 넣는다 (<see cref="TouchInjector"/>) — 손가락 여러 개, PC 마우스 커서는 안 움직인다.
///       누르는 순간 그 창이 앞으로 나온다. PC 프로그램은 창에 직접 보내는 입력 메시지를 안 받는 것이 많아서
///       (게임 엔진은 입력을 윈도우에 따로 물어본다) LD플레이어처럼 뒤에서 몰래 넣을 수 없다.
///       누를 자리에 다른 창이 있으면(앞으로 못 꺼냈으면) 엉뚱한 창을 누르지 않게 아예 누르지 않는다.
///       터치 입력을 못 넣는 PC에서는 진짜 마우스로 넣는다 — 한 손가락 = 왼쪽 버튼, PC 마우스 커서가 그 자리로 움직인다.
///       관리자 권한으로 실행된 프로그램이면 이 앱도 관리자 권한이어야 입력이 들어간다 (<see cref="PcWindow.InputBlocked"/>).
/// 조이스틱·키 버튼: 폰 화면 위 조이스틱의 방향은 방향키로, 올려 둔 키 버튼은 그 키로 넣는다 (<see cref="HoldKey"/>).
/// 버튼: '뒤로'만 Esc 키로 보낸다. 글자: 폰 키보드로 쓴 글자를 키 입력으로 넣는다. 소리는 보내지 못한다.
/// </summary>
sealed class WindowTarget(PcWindow win) : IRemoteTarget
{
    [DllImport("user32.dll")] static extern bool GetClientRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] static extern bool ClientToScreen(IntPtr h, ref POINT p);
    [DllImport("user32.dll")] static extern IntPtr WindowFromPoint(POINT p);
    [DllImport("user32.dll")] static extern IntPtr GetAncestor(IntPtr h, uint flags);
    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr h);
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool ShowWindow(IntPtr h, int cmd);
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] static extern bool SetForegroundWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool BringWindowToTop(IntPtr h);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
    [DllImport("user32.dll")] static extern bool AttachThreadInput(uint from, uint to, bool attach);
    [DllImport("kernel32.dll")] static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] static extern bool PeekMessage(out MSG msg, IntPtr h, uint min, uint max, uint remove);
    [DllImport("user32.dll")] static extern void SwitchToThisWindow(IntPtr h, bool altTab);
    [StructLayout(LayoutKind.Sequential)]
    struct MSG { public IntPtr Hwnd; public uint Message; public IntPtr W, L; public uint Time; public int X, Y; public uint Private; }
    [DllImport("user32.dll")] static extern int GetSystemMetrics(int index);
    [DllImport("user32.dll", SetLastError = true)] static extern uint SendInput(uint count, INPUT[] inputs, int size);

    [StructLayout(LayoutKind.Sequential)] struct RECT { public int L, T, R, B; }
    [StructLayout(LayoutKind.Sequential)] struct POINT { public int X, Y; }
    [StructLayout(LayoutKind.Sequential)] struct MOUSEINPUT { public int Dx, Dy; public uint Data, Flags, Time; public IntPtr Extra; }
    [StructLayout(LayoutKind.Sequential)] struct KEYBDINPUT { public ushort Vk, Scan; public uint Flags, Time; public IntPtr Extra; }
    [StructLayout(LayoutKind.Explicit)]
    struct InputUnion { [FieldOffset(0)] public MOUSEINPUT Mouse; [FieldOffset(0)] public KEYBDINPUT Key; }
    [StructLayout(LayoutKind.Sequential)] struct INPUT { public uint Type; public InputUnion U; }

    const int SwShowNoActivate = 4, SwRestore = 9;
    const uint GaRoot = 2;
    const int SmXVirtualScreen = 76, SmYVirtualScreen = 77, SmCxVirtualScreen = 78, SmCyVirtualScreen = 79;
    const uint InputMouse = 0, InputKeyboard = 1;
    const uint MouseMove = 0x0001, MouseLeftDown = 0x0002, MouseLeftUp = 0x0004, MouseVirtualDesk = 0x4000, MouseAbsolute = 0x8000;
    const uint KeyExtended = 0x0001, KeyUp = 0x0002, KeyUnicode = 0x0004;
    const ushort VkEscape = 0x1B, VkReturn = 0x0D, VkMenu = 0x12;
    // 폰에서 누르고 있을 수 있는 키: 이름 → (가상 키, 스캔 코드, 확장 키인지).
    // 조이스틱의 방향키와 폰 화면에 올려 둔 키 버튼이 쓴다. 이름은 폰 앱의 PcKeys와 같아야 한다
    static readonly Dictionary<string, (ushort Vk, ushort Scan, bool Ext)> HoldKeys = BuildHoldKeys();

    static Dictionary<string, (ushort Vk, ushort Scan, bool Ext)> BuildHoldKeys()
    {
        var keys = new Dictionary<string, (ushort Vk, ushort Scan, bool Ext)>
        {
            // 방향키와 그 위의 여섯 키: 숫자판의 같은 키와 구별되게 확장 키로 보낸다
            ["Left"] = (0x25, 0x4B, true), ["Up"] = (0x26, 0x48, true), ["Right"] = (0x27, 0x4D, true), ["Down"] = (0x28, 0x50, true),
            ["Insert"] = (0x2D, 0x52, true), ["Delete"] = (0x2E, 0x53, true), ["Home"] = (0x24, 0x47, true),
            ["End"] = (0x23, 0x4F, true), ["PageUp"] = (0x21, 0x49, true), ["PageDown"] = (0x22, 0x51, true),
            ["Alt"] = (0x12, 0x38, false), ["Ctrl"] = (0x11, 0x1D, false), ["Shift"] = (0x10, 0x2A, false),
            ["Space"] = (0x20, 0x39, false), ["Enter"] = (0x0D, 0x1C, false), ["Esc"] = (0x1B, 0x01, false),
            ["Tab"] = (0x09, 0x0F, false), ["Backspace"] = (0x08, 0x0E, false),
            ["Backquote"] = (0xC0, 0x29, false), ["Minus"] = (0xBD, 0x0C, false), ["Equal"] = (0xBB, 0x0D, false),
            ["BracketLeft"] = (0xDB, 0x1A, false), ["BracketRight"] = (0xDD, 0x1B, false), ["Backslash"] = (0xDC, 0x2B, false),
            ["Semicolon"] = (0xBA, 0x27, false), ["Quote"] = (0xDE, 0x28, false),
            ["Comma"] = (0xBC, 0x33, false), ["Period"] = (0xBE, 0x34, false), ["Slash"] = (0xBF, 0x35, false),
            ["F11"] = (0x7A, 0x57, false), ["F12"] = (0x7B, 0x58, false),
        };
        // 글자와 숫자: 키보드의 한 줄은 스캔 코드가 차례로 이어지고, 가상 키는 그 글자의 코드와 같다
        Row("QWERTYUIOP", 0x10);
        Row("ASDFGHJKL", 0x1E);
        Row("ZXCVBNM", 0x2C);
        Row("1234567890", 0x02);
        for (int i = 0; i < 10; i++) keys[$"F{i + 1}"] = ((ushort)(0x70 + i), (ushort)(0x3B + i), false);
        return keys;

        void Row(string row, int firstScan)
        {
            for (int i = 0; i < row.Length; i++) keys[row[i].ToString()] = (row[i], (ushort)(firstScan + i), false);
        }
    }

    static INPUT HoldInput((ushort Vk, ushort Scan, bool Ext) key, bool up) =>
        Key(key.Vk, key.Scan, (key.Ext ? KeyExtended : 0) | (up ? KeyUp : 0));

    readonly object _gate = new();
    // 터치 방식: 폰 손가락 번호 → 터치 주입 자리 번호
    readonly Dictionary<int, int> _contacts = [];
    bool _useTouch = true;
    // 누르기를 받아 주지 않은 손가락 (그 자리를 다른 창이 덮고 있었다 등). 뗄 때까지 그 손가락은 버린다.
    // 기억해 두지 않으면 손가락이 움직일 때마다 새로 누르는 것으로 보고 창을 앞으로 꺼내려다 입력이 밀린다
    readonly HashSet<int> _rejected = [];
    // 창을 앞으로 꺼내지 못한 때. 그 뒤 잠깐은 다시 해 보지 않는다 (해 볼 때마다 0.4초씩 걸린다)
    long _frontFailedAt = -FrontRetryMs;
    const int FrontRetryMs = 1500;
    // 조이스틱으로 누르고 있는 방향키
    readonly HashSet<string> _held = [];
    // 마우스 방식(터치를 못 넣는 PC)
    int _finger = -1;   // 지금 왼쪽 버튼을 누르고 있는 폰 손가락 번호 (-1 = 없음)
    POINT _last;

    public int Rotation => 0;
    public bool ImeShown => false;
    public event Action<bool>? ImeShownChanged { add { } remove { } }

    public async IAsyncEnumerable<RemoteFrame> StreamFramesAsync(int maxEdge, [EnumeratorCancellation] CancellationToken ct)
    {
        // 최소화된 창은 화면이 오지 않는다. 보려고 붙었으니 되살리되, PC에서 하던 일의 포커스는 뺏지 않는다 (누를 때 앞으로 나온다)
        if (IsIconic(win.Hwnd)) ShowWindow(win.Hwnd, SwShowNoActivate);
        using var capture = new LdCapture(win.Hwnd, win.Hwnd);
        // 창 캡처는 화면이 바뀔 때만 온다. 게임과 달리 가만히 있는 프로그램은 첫 장 뒤로 아무것도 안 와서
        // 영상 압축기가 한 장도 내보내지 못하므로(폰이 검은 화면), 조용한 동안에는 마지막 장을 가끔 다시 보낸다.
        RemoteFrame? last = null;
        long freshAt = Environment.TickCount64;
        while (true)
        {
            RemoteFrame? fresh = null;
            bool closed = false;
            using (var idle = CancellationTokenSource.CreateLinkedTokenSource(ct))
            {
                idle.CancelAfter(IdleRepeatMs);
                try { fresh = await capture.Frames.ReadAsync(idle.Token); }
                catch (OperationCanceledException) when (!ct.IsCancellationRequested) { }
                catch (System.Threading.Channels.ChannelClosedException) { closed = true; }
            }
            if (closed || !IsWindow(win.Hwnd)) yield break;   // 창이 닫혔다
            if (fresh != null) freshAt = Environment.TickCount64;
            // 움직이는 게임인데 새 화면이 한참 오지 않으면 무엇 때문인지 나중에 볼 수 있게 적어 둔다
            else if (Environment.TickCount64 - freshAt > StaleLogMs)
                Log.Every("stale", 60, $"새 화면이 {(Environment.TickCount64 - freshAt) / 1000}초째 오지 않음 · 창 최소화 {(IsIconic(win.Hwnd) ? "됨" : "안 됨")}");
            last = fresh ?? last;
            if (last != null) yield return last;
        }
    }

    const int IdleRepeatMs = 400, StaleLogMs = 10_000;

    public bool Gone => !IsWindow(win.Hwnd);

    /// <summary>기록에 덧붙일 말: 이 창에 입력이 들어갈 수 있는 상태인지.</summary>
    public string Note =>
        win.InputBlocked ? " · 관리자 권한 프로그램인데 리모플은 일반 권한이라 입력이 막힘"
        : win.Elevated ? " · 관리자 권한 프로그램"
        : "";

    public void Touch(int finger, double u, double v, int rotation, bool down)
    {
        lock (_gate)
        {
            // 누르기를 받아 주지 않은 손가락은 뗄 때까지 버린다
            if (_rejected.Contains(finger))
            {
                if (!down) _rejected.Remove(finger);
                return;
            }

            // 마우스로 누르고 있는 중이 아니면 터치로 넣는다 (손가락 여러 개). 터치를 못 넣는 PC에서만 아래 마우스 방식으로 간다
            if (_useTouch && _finger == -1 && TouchByInjection(finger, u, v, down)) return;

            if (_finger != -1 && finger != _finger) return;   // 마우스는 하나라 두 손가락째는 넣을 수 없다
            if (!down && _finger == -1) return;

            if (!down)
            {
                // 뗄 때는 창이 어떻게 됐든 반드시 뗀다 (버튼이 눌린 채 남으면 PC 마우스가 먹통이 된다)
                if (ScreenPoint(u, v) is { } end) { _last = end; Mouse(end, MouseMove); }
                Mouse(_last, MouseLeftUp);
                _finger = -1;
                return;
            }

            if (_finger != -1)
            {
                if (ScreenPoint(u, v) is not { } to) return;
                _last = to;
                Mouse(to, MouseMove);
                return;
            }
            // 누르기 시작
            if (PressPoint(u, v, true) is not { } pt)
            {
                _rejected.Add(finger);
                return;
            }
            _finger = finger;
            _last = pt;
            Mouse(pt, MouseMove);
            Mouse(pt, MouseLeftDown);
        }
    }

    /// <summary>
    /// 새로 누를 자리. 창이 최소화돼 있으면 먼저 되살리고, 첫 손가락이면 창을 앞으로 꺼내 본다.
    /// 못 꺼내도 그 자리에 이 창이 보이면 입력은 들어가므로, "그 자리에 정말 이 창이 있는가"만 확인한다.
    /// 다른 창이 덮고 있으면 엉뚱한 창을 누르지 않게 null을 돌려준다.
    /// </summary>
    POINT? PressPoint(double u, double v, bool first)
    {
        if (first || IsIconic(win.Hwnd)) BringToFront();
        if (ScreenPoint(u, v) is not { } at) return null;
        var there = GetAncestor(WindowFromPoint(at), GaRoot);
        if (there == win.Hwnd) return at;
        Log.Every("covered", 10, $"누른 자리를 다른 창이 덮고 있어 누르지 않음: {PcWindows.Describe(there)}");
        return null;
    }

    /// <summary>
    /// 터치스크린 입력으로 넣는다. 처리했으면 true. 이 PC가 터치 주입을 받지 않아 첫 손가락부터 실패했으면
    /// false를 돌려주고, 그 뒤로 이 연결은 마우스 방식만 쓴다.
    /// </summary>
    bool TouchByInjection(int finger, double u, double v, bool down)
    {
        if (_contacts.TryGetValue(finger, out int slot))
        {
            if (ScreenPoint(u, v) is { } to) TouchInjector.Move(slot, to.X, to.Y);
            if (!down)
            {
                TouchInjector.Release(slot);
                _contacts.Remove(finger);
            }
            return true;
        }
        if (!down) return true;   // 누른 적 없는 손가락을 뗐다
        if (PressPoint(u, v, _contacts.Count == 0) is not { } at)
        {
            _rejected.Add(finger);
            return true;
        }
        int got = TouchInjector.Press(at.X, at.Y);
        if (got >= 0)
        {
            _contacts[finger] = got;
            return true;
        }
        Log.Every("inject", 10, $"터치를 넣지 못함 (윈도우 오류 {TouchInjector.LastError}) · 맨 앞 창: {PcWindows.Describe(GetForegroundWindow())}");
        // 다른 손가락이 들어가 있거나 이 PC에서 터치가 들어간 적이 있으면 잠깐의 실패다 (잠금 화면 등): 이 손가락만 버린다.
        // 한 번 실패했다고 마우스 방식으로 내려가면 그 연결이 끝날 때까지 한 손가락만 되고 PC 커서가 움직인다
        if (_contacts.Count > 0 || TouchInjector.EverWorked)
        {
            _rejected.Add(finger);
            return true;
        }
        _useTouch = false;
        Log.Write("이 PC는 터치 입력을 받지 않아 마우스 방식으로 넣음");
        return false;
    }

    public void ReleaseTouches()
    {
        lock (_gate)
        {
            _rejected.Clear();
            foreach (int slot in _contacts.Values) TouchInjector.Release(slot);
            _contacts.Clear();
            foreach (string name in _held) Send(HoldInput(HoldKeys[name], up: true));
            _held.Clear();
            if (_finger == -1) return;
            Mouse(_last, MouseLeftUp);
            _finger = -1;
        }
    }

    public bool HasKeys => true;

    /// <summary>
    /// 폰 조이스틱의 방향(방향키)과 폰 화면의 키 버튼을 키보드 입력으로 넣는다 (PC 게임은 이동·점프·스킬을 키보드로 받는다).
    /// 누른 채로 두었다가 폰이 떼라고 하면 뗀다.
    /// 키보드 입력은 맨 앞 창으로 가므로, 이 창을 앞으로 꺼내지 못했으면 다른 프로그램에 들어가지 않게 누르지 않는다.
    /// </summary>
    public void HoldKey(string name, bool down)
    {
        if (!HoldKeys.TryGetValue(name, out var key)) return;
        lock (_gate)
        {
            if (!down)
            {
                // 뗄 때는 창이 어떻게 됐든 반드시 뗀다 (키가 눌린 채 남지 않게)
                if (_held.Remove(name)) Send(HoldInput(key, up: true));
                return;
            }
            if (_held.Contains(name) || !BringToFront()) return;
            Send(HoldInput(key, up: false));
            _held.Add(name);
        }
    }

    public void PressNamedKey(string name)
    {
        // PC 프로그램에는 홈·최근 앱·음량 버튼이 없다. '뒤로'만 Esc로 보낸다 (PC 게임에서 닫기·뒤로에 흔히 쓰는 키)
        if (name != "GoBack") return;
        lock (_gate)
        {
            if (_finger != -1 || _contacts.Count > 0 || !BringToFront()) return;
            Send(Key(VkEscape, 0x01, 0), Key(VkEscape, 0x01, KeyUp));
        }
    }

    public Task SendTextAsync(string text)
    {
        lock (_gate)
        {
            if (!BringToFront()) return Task.CompletedTask;
            var inputs = new List<INPUT>(text.Length * 2);
            foreach (char c in text)
            {
                if (c == '\r') continue;
                if (c == '\n') { inputs.Add(Key(VkReturn, 0x1C, 0)); inputs.Add(Key(VkReturn, 0x1C, KeyUp)); continue; }
                inputs.Add(Key(0, c, KeyUnicode));
                inputs.Add(Key(0, c, KeyUnicode | KeyUp));
            }
            if (inputs.Count > 0) Send([.. inputs]);
        }
        return Task.CompletedTask;
    }

    public async IAsyncEnumerable<ReadOnlyMemory<byte>> StreamAudioAsync([EnumeratorCancellation] CancellationToken ct)
    {
        await Task.CompletedTask;
        yield break;
    }

    public ValueTask DisposeAsync()
    {
        ReleaseTouches();
        return ValueTask.CompletedTask;
    }

    // ---------- 입력 ----------

    /// <summary>폰 화면 위 0~1 좌표를 모니터의 실제 픽셀 좌표로. 창이 닫혔거나 최소화돼 있으면 null.</summary>
    POINT? ScreenPoint(double u, double v) => PcWindows.Physical<POINT?>(() =>
    {
        if (IsIconic(win.Hwnd) || !GetClientRect(win.Hwnd, out var rc)) return null;
        int w = rc.R - rc.L, h = rc.B - rc.T;
        if (w < 2 || h < 2) return null;
        var origin = new POINT();
        if (!ClientToScreen(win.Hwnd, ref origin)) return null;
        return new POINT
        {
            X = origin.X + (int)Math.Round(Math.Clamp(u, 0, 1) * (w - 1)),
            Y = origin.Y + (int)Math.Round(Math.Clamp(v, 0, 1) * (h - 1)),
        };
    });

    /// <summary>마우스 입력 하나. 좌표는 모니터 여러 대를 합친 전체 화면을 0~65535로 나눈 값으로 넣는다.</summary>
    static void Mouse(POINT p, uint action)
    {
        var (vx, vy, vw, vh) = PcWindows.Physical(() =>
            (GetSystemMetrics(SmXVirtualScreen), GetSystemMetrics(SmYVirtualScreen), GetSystemMetrics(SmCxVirtualScreen), GetSystemMetrics(SmCyVirtualScreen)));
        if (vw < 2 || vh < 2) return;
        var input = new INPUT { Type = InputMouse };
        input.U.Mouse = new MOUSEINPUT
        {
            Dx = (int)Math.Round((p.X - vx) * 65535.0 / (vw - 1)),
            Dy = (int)Math.Round((p.Y - vy) * 65535.0 / (vh - 1)),
            Flags = action | MouseMove | MouseAbsolute | MouseVirtualDesk,
        };
        Send(input);
    }

    static INPUT Key(ushort vk, ushort scan, uint flags)
    {
        var input = new INPUT { Type = InputKeyboard };
        input.U.Key = new KEYBDINPUT { Vk = vk, Scan = scan, Flags = flags };
        return input;
    }

    static void Send(params INPUT[] inputs) => SendInput((uint)inputs.Length, inputs, Marshal.SizeOf<INPUT>());

    /// <summary>
    /// 창을 맨 앞으로 꺼낸다 (최소화돼 있으면 되살린다). 윈도우는 뒤에 있는 프로그램이 멋대로 앞으로 나오는 것을 막으므로
    /// 방법 세 가지를 차례로 써 본다.
    /// </summary>
    bool BringToFront()
    {
        var h = win.Hwnd;
        if (IsIconic(h)) ShowWindow(h, SwRestore);
        if (GetForegroundWindow() == h) return true;
        // 방금 못 꺼냈으면 잠깐은 다시 해 보지 않는다. 잠금 화면이나 관리자 권한 창이 앞에 있으면 몇 번을 해도 안 되는데,
        // 해 볼 때마다 0.4초씩 걸려서 누를 때마다 입력이 밀린다
        if (Environment.TickCount64 - _frontFailedAt < FrontRetryMs) return false;
        if (TryBringToFront(h)) return true;
        _frontFailedAt = Environment.TickCount64;
        Log.Every("front", 10, $"게임 창을 앞으로 꺼내지 못함 · 맨 앞 창: {PcWindows.Describe(GetForegroundWindow())}");
        return false;
    }

    bool TryBringToFront(IntPtr h)
    {
        // 1) 지금 앞에 있는 창의 입력 스레드에 잠깐 붙어서 꺼낸다. 붙으려면 이 스레드에도 메시지 대기열이 있어야 한다
        PeekMessage(out _, IntPtr.Zero, 0, 0, 0);
        var front = GetForegroundWindow();
        uint frontThread = front != IntPtr.Zero ? GetWindowThreadProcessId(front, out _) : 0, me = GetCurrentThreadId();
        bool attached = frontThread != 0 && frontThread != me && AttachThreadInput(me, frontThread, true);
        try
        {
            BringWindowToTop(h);
            SetForegroundWindow(h);
        }
        finally { if (attached) AttachThreadInput(me, frontThread, false); }
        if (WaitFront(h, 100)) return true;

        // 2) Alt 키가 눌려 있는 동안은 윈도우가 앞으로 나오는 것을 막지 않는다
        Send(Key(VkMenu, 0x38, 0));
        SetForegroundWindow(h);
        Send(Key(VkMenu, 0x38, KeyUp));
        if (WaitFront(h, 150)) return true;

        // 3) Alt+Tab으로 고른 것처럼 바꾼다
        SwitchToThisWindow(h, true);
        return WaitFront(h, 150);
    }

    static bool WaitFront(IntPtr h, int ms)
    {
        for (int waited = 0; ; waited += 10)
        {
            if (GetForegroundWindow() == h) return true;
            if (waited >= ms) return false;
            Thread.Sleep(10);
        }
    }
}
