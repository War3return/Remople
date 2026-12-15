using System.Runtime.InteropServices;

namespace Remople.Remote.Win;

/// <summary>
/// 윈도우에 터치스크린 입력을 넣는다 (가상 터치스크린). 마우스와 달리 손가락을 여러 개(10개까지) 동시에 넣을 수 있고
/// PC의 마우스 커서를 움직이지 않는다. 터치는 화면의 그 자리에 떠 있는 창으로 가므로, 대상 창이 앞에 나와 있어야 한다.
///
/// 윈도우의 규칙 두 가지를 지킨다:
/// - 한 번 넣을 때 지금 닿아 있는 손가락을 전부 같이 적어야 한다 (움직인 것만 보내면 거절된다).
/// - 닿은 채로 가만히 있는 손가락도 계속 알려 줘야 한다. 소식이 끊기면 윈도우가 손가락을 뗀 것으로 친다
///   → 닿아 있는 동안 전용 스레드가 같은 자리를 계속 다시 보낸다 (PC가 바빠도 늦지 않게 다른 작업과 섞지 않는다).
/// 자리(손가락 번호)는 프로그램 전체에서 하나씩만 쓸 수 있어서, 폰 여러 대가 붙어도 여기서 한데 모아 넣는다.
/// </summary>
static class TouchInjector
{
    [DllImport("user32.dll", SetLastError = true)] static extern bool InitializeTouchInjection(uint maxCount, uint mode);
    [DllImport("user32.dll", SetLastError = true)] static extern bool InjectTouchInput(uint count, [In] POINTER_TOUCH_INFO[] contacts);

    [StructLayout(LayoutKind.Sequential)] struct POINT { public int X, Y; }
    [StructLayout(LayoutKind.Sequential)] struct RECT { public int L, T, R, B; }

    [StructLayout(LayoutKind.Sequential)]
    struct POINTER_INFO
    {
        public uint PointerType, PointerId, FrameId, PointerFlags;
        public IntPtr SourceDevice, HwndTarget;
        public POINT PixelLocation, HimetricLocation, PixelLocationRaw, HimetricLocationRaw;
        public uint Time, HistoryCount;
        public int InputData;
        public uint KeyStates;
        public ulong PerformanceCount;
        public int ButtonChangeType;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct POINTER_TOUCH_INFO
    {
        public POINTER_INFO Pointer;
        public uint TouchFlags, TouchMask;
        public RECT Contact, ContactRaw;
        public uint Orientation, Pressure;
    }

    const uint PtTouch = 2, FeedbackNone = 3;
    const uint InRange = 0x0002, InContact = 0x0004, Down = 0x0001_0000, Update = 0x0002_0000, Up = 0x0004_0000;
    const uint MaskContactArea = 1, MaskOrientation = 2, MaskPressure = 4;
    const int Max = 10, KeepAliveMs = 60, GiveUpMs = 300;

    // Lost: 윈도우가 이미 뗀 것으로 친 손가락. 더는 보내지 않지만, 주인이 뗄 때까지 자리는 남겨 둔다
    enum Phase { Free, New, Held, Lifting, Lost }
    struct Slot { public Phase Phase; public int X, Y; }

    static readonly object Gate = new();
    static readonly Slot[] Slots = new Slot[Max];
    static readonly ManualResetEventSlim Touching = new(false);
    static Thread? _keepAlive;
    static long _failingSince;   // 넣기가 계속 실패하기 시작한 때 (0 = 잘 들어가는 중)
    // 처음 쓸 때 한 번 준비한다 (앱을 켜자마자 가상 터치스크린을 만들지 않는다). 터치 주입이 없는 윈도우면 false
    static readonly Lazy<bool> Ready = new(() =>
    {
        try { return InitializeTouchInjection(Max, FeedbackNone); }
        catch (EntryPointNotFoundException) { return false; }
    });

    /// <summary>이 앱을 켠 뒤로 터치가 한 번이라도 들어갔는지. 그랬다면 그 뒤의 실패는 잠깐의 일(잠금 화면 등)이다.</summary>
    public static bool EverWorked { get; private set; }

    /// <summary>마지막으로 넣지 못했을 때 윈도우가 알려 준 오류 번호 (기록용).</summary>
    public static int LastError { get; private set; }

    /// <summary>손가락 하나를 댄다. 화면의 실제 픽셀 좌표. 돌려주는 값은 그 손가락의 자리 번호, 넣지 못했으면 -1.</summary>
    public static int Press(int x, int y)
    {
        lock (Gate)
        {
            if (!Ready.Value) return -1;
            int slot = Array.FindIndex(Slots, s => s.Phase == Phase.Free);
            if (slot < 0) return -1;
            Slots[slot] = new Slot { Phase = Phase.New, X = x, Y = y };
            // 먼저 닿아 있던 손가락을 윈도우가 이미 뗀 것으로 쳤으면, 그 손가락 때문에 새 손가락까지 통째로 거절된다.
            // 그런 손가락은 버리고 새 손가락만 다시 넣어 본다
            if (!Inject() && !(DropHeld() && Inject()))
            {
                Slots[slot].Phase = Phase.Free;
                return -1;
            }
            StartKeepAlive();
            return slot;
        }
    }

    public static void Move(int slot, int x, int y)
    {
        lock (Gate)
        {
            if (Slots[slot].Phase != Phase.Held) return;
            Slots[slot].X = x;
            Slots[slot].Y = y;
            Refresh();
        }
    }

    public static void Release(int slot)
    {
        lock (Gate)
        {
            if (Slots[slot].Phase == Phase.Lost) Slots[slot].Phase = Phase.Free;
            if (Slots[slot].Phase != Phase.Held) return;
            Slots[slot].Phase = Phase.Lifting;
            Inject();
            Slots[slot].Phase = Phase.Free;   // 넣지 못했어도 자리는 비운다 (윈도우가 곧 스스로 뗀 것으로 친다)
        }
    }

    /// <summary>닿아 있는 손가락을 가만히 있어도 살려 둔다. 닿은 손가락이 없으면 쉰다.</summary>
    static void StartKeepAlive()
    {
        Touching.Set();
        if (_keepAlive != null) return;
        _keepAlive = new Thread(KeepAliveLoop) { IsBackground = true, Name = "touch-keepalive", Priority = ThreadPriority.AboveNormal };
        _keepAlive.Start();
    }

    static void KeepAliveLoop()
    {
        while (true)
        {
            Touching.Wait();
            Thread.Sleep(KeepAliveMs);
            lock (Gate)
            {
                if (Array.Exists(Slots, s => s.Phase == Phase.Held)) Refresh();
                else Touching.Reset();
            }
        }
    }

    /// <summary>
    /// 닿아 있는 손가락들의 소식을 보낸다. 한동안 계속 거절되면 윈도우가 그 손가락들을 이미 뗀 것으로 친 것이므로 버린다
    /// (계속 보내면 그 뒤에 누르는 다른 손가락까지 같이 거절된다).
    /// </summary>
    static void Refresh()
    {
        if (Inject()) return;
        long now = Environment.TickCount64;
        if (_failingSince == 0) _failingSince = now;
        else if (now - _failingSince >= GiveUpMs) DropHeld();
    }

    /// <summary>닿아 있던 손가락을 더는 보내지 않는다. 그런 손가락이 있었으면 true.</summary>
    static bool DropHeld()
    {
        bool any = false;
        for (int i = 0; i < Max; i++)
        {
            if (Slots[i].Phase != Phase.Held) continue;
            Slots[i].Phase = Phase.Lost;
            any = true;
        }
        _failingSince = 0;
        return any;
    }

    /// <summary>지금 닿아 있는 손가락 전부를 한 번에 넣는다 (새로 댄 것·움직인 것·뗀 것이 섞여 있어도 된다).</summary>
    static bool Inject()
    {
        var frame = new List<POINTER_TOUCH_INFO>(Max);
        for (int i = 0; i < Max; i++)
        {
            var s = Slots[i];
            if (s.Phase is Phase.Free or Phase.Lost) continue;
            var info = new POINTER_TOUCH_INFO
            {
                TouchMask = MaskContactArea | MaskOrientation | MaskPressure,
                Contact = new RECT { L = s.X - 2, T = s.Y - 2, R = s.X + 2, B = s.Y + 2 },
                Orientation = 90,
                Pressure = 32000,
            };
            info.Pointer.PointerType = PtTouch;
            info.Pointer.PointerId = (uint)i;
            info.Pointer.PixelLocation = new POINT { X = s.X, Y = s.Y };
            info.Pointer.PointerFlags = s.Phase switch
            {
                Phase.New => Down | InRange | InContact,
                Phase.Lifting => Up,
                _ => Update | InRange | InContact,
            };
            frame.Add(info);
        }
        if (frame.Count == 0) return true;

        var contacts = frame.ToArray();
        int error = 0;
        // 모니터 배율과 상관없이 실제 픽셀 좌표로 들어가게 한다
        bool ok = PcWindows.Physical(() =>
        {
            bool done = InjectTouchInput((uint)contacts.Length, contacts);
            if (!done) error = Marshal.GetLastWin32Error();
            return done;
        });
        if (!ok)
        {
            LastError = error;
            return false;
        }
        EverWorked = true;
        _failingSince = 0;
        for (int i = 0; i < Max; i++)
        {
            if (Slots[i].Phase == Phase.New) Slots[i].Phase = Phase.Held;
            else if (Slots[i].Phase == Phase.Lifting) Slots[i].Phase = Phase.Free;
        }
        return true;
    }
}
