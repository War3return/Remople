using System.Runtime.InteropServices;

namespace Remople.Core;

/// <summary>
/// 폰이 붙어 있는 동안 PC가 절전으로 들어가거나 화면 보호기·잠금 화면으로 넘어가지 않게 한다.
/// 폰으로만 보고 있으면 윈도우는 PC를 아무도 안 쓰는 것으로 쳐서(방치형 게임은 한참 누르지도 않는다)
/// 시간이 지나면 절전·잠금으로 넘어가는데, 그러면 연결이 끊기거나 터치가 들어가지 않는다.
/// 폰이 모두 떨어지면 원래대로 돌아간다 (PC의 전원 설정은 건드리지 않는다).
/// </summary>
static class KeepAwake
{
    [DllImport("kernel32.dll", SetLastError = true)] static extern IntPtr PowerCreateRequest(ref REASON_CONTEXT context);
    [DllImport("kernel32.dll")] static extern bool PowerSetRequest(IntPtr request, int type);
    [DllImport("kernel32.dll")] static extern bool PowerClearRequest(IntPtr request, int type);

    // 윈도우의 구조체는 설명 글 자리에 더 큰 묶음도 담을 수 있게 돼 있어서, 그만큼 자리를 남겨 둔다
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct REASON_CONTEXT
    {
        public uint Version, Flags;
        [MarshalAs(UnmanagedType.LPWStr)] public string Reason;
        public IntPtr Reserved1, Reserved2;
    }

    const uint SimpleString = 1;
    const int DisplayRequired = 0, SystemRequired = 1;
    static readonly IntPtr Invalid = new(-1);

    static readonly object Gate = new();
    static IntPtr _request;
    static int _count;

    public static void Acquire()
    {
        lock (Gate)
        {
            if (_count++ > 0) return;
            try
            {
                if (_request == IntPtr.Zero)
                {
                    var context = new REASON_CONTEXT { Version = 0, Flags = SimpleString, Reason = "리모플: 폰이 원격으로 연결돼 있습니다" };
                    var made = PowerCreateRequest(ref context);
                    if (made == IntPtr.Zero || made == Invalid)
                    {
                        Log.Write($"절전 방지를 켜지 못함 (오류 {Marshal.GetLastWin32Error()})");
                        return;
                    }
                    _request = made;
                }
                PowerSetRequest(_request, SystemRequired);
                PowerSetRequest(_request, DisplayRequired);
            }
            catch (EntryPointNotFoundException) { }
        }
    }

    public static void Release()
    {
        lock (Gate)
        {
            if (_count == 0 || --_count > 0 || _request == IntPtr.Zero) return;
            PowerClearRequest(_request, SystemRequired);
            PowerClearRequest(_request, DisplayRequired);
        }
    }
}
