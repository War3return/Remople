using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;

namespace Remople.Remote.Ld;

/// <summary>
/// LD플레이어 창을 원격 대상으로 쓴다.
/// 화면: 창 캡처에서 게임 화면만 잘라 보낸다 (PC에 보이는 창 크기 그대로라 창을 줄이면 화질도 준다. 최소화돼 있으면 붙을 때 되살린다).
/// 터치: 게임 화면 창에 마우스 메시지를 직접 보낸다 — 창이 뒤에 있어도 되고 PC 마우스를 움직이지 않는다.
///       마우스는 하나라 손가락도 하나만 넣을 수 있다 (두 손가락째는 무시).
///       LD플레이어 설정에서 ADB 디버깅을 켜 두면 <see cref="LdTouchInjector"/>로 손가락을 여러 개 넣는다.
/// 버튼·글자: LD플레이어 관리 도구(ldconsole)로 보낸다. 소리는 아직 보내지 못한다.
/// </summary>
sealed class LdTarget(LdInstance ld) : IRemoteTarget
{
    [DllImport("user32.dll")] static extern bool PostMessage(IntPtr h, uint msg, IntPtr w, IntPtr l);
    [DllImport("user32.dll")] static extern bool GetClientRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr h);
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr h);
    [DllImport("user32.dll")] static extern bool ShowWindow(IntPtr h, int cmd);
    [StructLayout(LayoutKind.Sequential)] struct RECT { public int L, T, R, B; }
    const int SwShowNoActivate = 4;

    /// <summary>LD플레이어를 껐거나 다시 켜서 이 창이 없어졌다.</summary>
    public bool Gone => !IsWindow(ld.TopWindow) || !IsWindow(ld.RenderWindow);

    const uint WmMouseMove = 0x0200, WmLButtonDown = 0x0201, WmLButtonUp = 0x0202;
    static readonly IntPtr MkLButton = new(1);

    int _finger = -1;          // 지금 마우스로 넣고 있는 폰 손가락 번호 (-1 = 없음)
    IntPtr _lastPos;
    // LD플레이어의 ADB 디버깅이 켜져 있을 때만 생긴다. 있으면 손가락을 여러 개 넣을 수 있다
    volatile LdTouchInjector? _injector;
    readonly CancellationTokenSource _disposed = new();
    int _injectorStarted;

    public int Rotation => 0;  // LD플레이어 창은 이미 똑바로 서 있다
    public bool ImeShown => false;
    public event Action<bool>? ImeShownChanged { add { } remove { } }

    public async IAsyncEnumerable<RemoteFrame> StreamFramesAsync(int maxEdge, [EnumeratorCancellation] CancellationToken ct)
    {
        // 최소화된 창은 화면이 오지 않는다. 폰에서 보려고 붙었으니 창을 되살리되, PC에서 하던 일의 포커스는 뺏지 않는다
        if (IsIconic(ld.TopWindow)) ShowWindow(ld.TopWindow, SwShowNoActivate);
        // 여러 손가락 통로는 준비에 몇 초 걸린다. 화면은 기다리지 않고 먼저 보내고, 그동안 터치는 마우스 방식으로 넣는다
        if (Interlocked.Exchange(ref _injectorStarted, 1) == 0) _ = StartInjectorAsync();
        using var capture = new LdCapture(ld.TopWindow, ld.RenderWindow);
        await foreach (var frame in capture.Frames.ReadAllAsync(ct))
            yield return frame;
    }

    /// <summary>
    /// 여러 손가락 통로를 열고, 보는 동안 살아 있게 지킨다.
    /// 안드로이드가 잠금 화면에 있거나 부팅 중이면 처음엔 안 열리므로 가끔 다시 해 보고, 도우미가 중간에 죽어도 되살린다.
    /// ADB 디버깅이 꺼진 인스턴스는 포트 확인에서 바로 끝나서 adb를 띄우지 않는다.
    /// </summary>
    async Task StartInjectorAsync()
    {
        try
        {
            while (!_disposed.IsCancellationRequested)
            {
                // 죽은 도우미는 새로 열기 전에 치운다 (치울 때 adb 연결을 끊으므로, 순서가 바뀌면 새 통로까지 끊긴다)
                if (_injector is { Alive: false } dead && Interlocked.CompareExchange(ref _injector, null, dead) == dead)
                    await dead.DisposeAsync();
                if (_injector == null && await LdTouchInjector.StartAsync(ld, _disposed.Token) is { } fresh)
                {
                    _injector = fresh;
                    // 여는 사이에 연결이 끝났으면 DisposeAsync가 이미 지나갔다 — 여기서 닫는다
                    if (_disposed.IsCancellationRequested && Interlocked.Exchange(ref _injector, null) is { } late)
                        await late.DisposeAsync();
                }
                await Task.Delay(InjectorRetryMs, _disposed.Token);
            }
        }
        catch { }
    }

    const int InjectorRetryMs = 10_000;

    public void Touch(int finger, double u, double v, int rotation, bool down)
    {
        // 마우스로 누르고 있는 손가락이 없을 때만 여러 손가락 통로로 넘어간다 (누른 채로 통로가 바뀌면 손가락이 남는다)
        if (_finger == -1 && _injector is { Alive: true } injector)
        {
            injector.Send(finger, u, v, down);
            return;
        }
        if (_finger != -1 && finger != _finger) return;   // 마우스 방식은 두 손가락째를 넣을 방법이 없다
        if (!down && _finger == -1) return;
        if (!GetClientRect(ld.RenderWindow, out var rc)) return;
        int x = (int)Math.Round(Math.Clamp(u, 0, 1) * Math.Max(0, rc.R - rc.L - 1));
        int y = (int)Math.Round(Math.Clamp(v, 0, 1) * Math.Max(0, rc.B - rc.T - 1));
        _lastPos = new IntPtr((y << 16) | (x & 0xFFFF));

        if (!down)
        {
            PostMessage(ld.RenderWindow, WmLButtonUp, IntPtr.Zero, _lastPos);
            _finger = -1;
        }
        else if (_finger == -1)
        {
            _finger = finger;
            PostMessage(ld.RenderWindow, WmLButtonDown, MkLButton, _lastPos);
        }
        else
        {
            PostMessage(ld.RenderWindow, WmMouseMove, MkLButton, _lastPos);
        }
    }

    public void ReleaseTouches()
    {
        _injector?.Reset();
        if (_finger == -1) return;
        PostMessage(ld.RenderWindow, WmLButtonUp, IntPtr.Zero, _lastPos);
        _finger = -1;
    }

    public void PressNamedKey(string name)
    {
        string? key = name switch
        {
            "GoBack" => "back",
            "GoHome" => "home",
            "AppSwitch" => "menu",
            "AudioVolumeUp" => "volumeup",
            "AudioVolumeDown" => "volumedown",
            _ => null,
        };
        if (key != null) _ = LdPlayer.KeyAsync(ld, key);
    }

    public Task SendTextAsync(string text) => LdPlayer.InputTextAsync(ld, text);

    public async IAsyncEnumerable<ReadOnlyMemory<byte>> StreamAudioAsync([EnumeratorCancellation] CancellationToken ct)
    {
        await Task.CompletedTask;
        yield break;
    }

    public async ValueTask DisposeAsync()
    {
        _disposed.Cancel();
        if (Interlocked.Exchange(ref _injector, null) is { } injector) await injector.DisposeAsync();
    }
}
