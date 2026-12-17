namespace Remople.Remote;

/// <summary>
/// 화면 한 장. Bgra=false면 RGB(픽셀당 3바이트), true면 BGRA(4바이트). 줄 사이 여백은 없다.
/// Pixels는 다음 몇 장이 나올 때까지만 유효하다 (받은 쪽은 곧바로 압축해서 넘긴다).
/// </summary>
sealed record RemoteFrame(int Width, int Height, bool Bgra, ReadOnlyMemory<byte> Pixels)
{
    public int BytesPerPixel => Bgra ? 4 : 3;
}

/// <summary>
/// 폰으로 보낼 수 있는 화면 하나: LD플레이어 창(<see cref="Ld.LdTarget"/>) 또는 PC 프로그램 창(<see cref="Win.WindowTarget"/>).
/// 원격 세션 하나가 하나씩 만들어 쓰고 끝나면 버린다.
/// </summary>
interface IRemoteTarget : IAsyncDisposable
{
    /// <summary>
    /// 대상 창이 없어졌는지 (게임을 껐거나 다시 켜서 창이 새로 떴을 때). true면 연결을 끝낸다 —
    /// 폰이 다시 붙으면서 새로 뜬 창을 찾는다. 그대로 두면 폰에는 마지막 화면만 굳은 채 남는다.
    /// </summary>
    bool Gone => false;

    /// <summary>화면이 반시계로 몇 번(90°×N) 돌아가 있는지. 폰이 그만큼 돌려서 보여 준다.</summary>
    int Rotation { get; }

    /// <summary>안드로이드 글자 칸이 열려 있는지 (알 수 없으면 항상 false).</summary>
    bool ImeShown { get; }
    event Action<bool>? ImeShownChanged;

    /// <summary>바뀐 화면을 계속 내보낸다. 긴 변이 maxEdge를 넘지 않게 줄일 수 있으면 줄인다.</summary>
    IAsyncEnumerable<RemoteFrame> StreamFramesAsync(int maxEdge, CancellationToken ct);

    /// <summary>
    /// 터치. finger=폰의 손가락 번호, u/v=폰에 보이는(똑바로 세운) 화면 위 0~1,
    /// rotation=그 화면을 보낼 때의 회전, down=누름·이동이면 true / 떼면 false.
    /// </summary>
    void Touch(int finger, double u, double v, int rotation, bool down);

    /// <summary>닿아 있는 손가락을 모두 뗀다 (연결이 끊길 때).</summary>
    void ReleaseTouches();

    /// <summary>GoBack, GoHome, AppSwitch, AudioVolumeUp, AudioVolumeDown …</summary>
    void PressNamedKey(string name);

    /// <summary>키보드 키를 누르고 있을 수 있는 대상인지. true면 폰이 화면 위에 조이스틱과 키 버튼을 보여 준다.</summary>
    bool HasKeys => false;

    /// <summary>키를 누른 채로 두거나(down) 뗀다. name: Left, Right, Up, Down, Alt, Ctrl, A, 1, F1 … 받지 않는 대상이나 모르는 이름이면 아무 일도 없다.</summary>
    void HoldKey(string name, bool down) { }

    /// <summary>폰 키보드로 쓴 글자를 넣는다 (한글 포함).</summary>
    Task SendTextAsync(string text);

    /// <summary>48kHz 모노 16비트 PCM. 소리를 못 보내는 대상이면 바로 끝난다.</summary>
    IAsyncEnumerable<ReadOnlyMemory<byte>> StreamAudioAsync(CancellationToken ct);
}
