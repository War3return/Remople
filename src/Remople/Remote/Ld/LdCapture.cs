using System.Runtime.InteropServices;
using System.Threading.Channels;
using Vortice.Direct3D;
using Vortice.Direct3D11;
using Vortice.DXGI;
using Vortice.Mathematics;
using Windows.Graphics;
using Windows.Graphics.Capture;
using Windows.Graphics.DirectX;
using Windows.Graphics.DirectX.Direct3D11;
using WinRT;

namespace Remople.Remote.Ld;

/// <summary>
/// 다른 프로그램의 창 하나를 Windows Graphics Capture로 잡아 그 안의 한 영역(자식 창)만 BGRA로 내보낸다.
/// 창이 다른 창에 가려져 있어도 잡히고, 화면이 바뀔 때만 프레임이 온다. 최소화된 창은 프레임이 오지 않는다.
/// (창 캡처 방식과 잠금 순서는 에피크로의 WindowCapture를 참고했다.)
/// </summary>
sealed class LdCapture : IDisposable
{
    [ComImport, Guid("3628E81B-3CAC-4C60-B7F4-23CE0E0C3356"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IGraphicsCaptureItemInterop
    {
        IntPtr CreateForWindow([In] IntPtr window, [In] ref Guid iid);
        IntPtr CreateForMonitor([In] IntPtr monitor, [In] ref Guid iid);
    }

    [ComImport, Guid("A9B3D012-3DF2-4EE3-B8D1-8695F457D3C1"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IDirect3DDxgiInterfaceAccess
    {
        IntPtr GetInterface([In] ref Guid iid);
    }

    [DllImport("d3d11.dll", ExactSpelling = true)]
    static extern int CreateDirect3D11DeviceFromDXGIDevice(IntPtr dxgiDevice, out IntPtr graphicsDevice);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr h);
    [DllImport("user32.dll")] static extern IntPtr SetThreadDpiAwarenessContext(IntPtr ctx);
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr h, int attr, out RECT r, int size);
    [DllImport("user32.dll")] static extern bool GetClientRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] static extern bool ClientToScreen(IntPtr h, ref POINT p);
    [StructLayout(LayoutKind.Sequential)] struct RECT { public int L, T, R, B; }
    [StructLayout(LayoutKind.Sequential)] struct POINT { public int X, Y; }

    const int DwmExtendedFrameBounds = 9;
    static readonly IntPtr PerMonitorV2 = new(-4);
    static readonly Guid CaptureItemIid = new("79C3F95B-31F7-4EC2-A464-632EF5D30760");
    const string SessionType = "Windows.Graphics.Capture.GraphicsCaptureSession";

    readonly IntPtr _top, _region;
    readonly ID3D11Device _device;
    readonly ID3D11DeviceContext _context;
    readonly IDirect3DDevice _winrtDevice;
    readonly GraphicsCaptureItem _item;
    readonly Direct3D11CaptureFramePool _pool;
    readonly GraphicsCaptureSession _session;
    readonly object _gate = new();
    readonly Channel<RemoteFrame> _frames = Channel.CreateBounded<RemoteFrame>(
        new BoundedChannelOptions(1) { FullMode = BoundedChannelFullMode.DropOldest, SingleReader = true });
    // 프레임마다 새로 잡으면 초당 수백 MB가 버려져서 몇 개를 돌려 쓴다 (받는 쪽은 곧바로 압축해 넘긴다)
    readonly byte[][] _buffers = new byte[4][];
    int _next;
    ID3D11Texture2D? _staging;
    int _stagingW, _stagingH;
    SizeInt32 _poolSize;
    bool _disposed;

    /// <summary>잘라 낸 화면. 받는 쪽이 느리면 오래된 장은 버리고 가장 새 장만 남는다. 창이 닫히면 끝난다.</summary>
    public ChannelReader<RemoteFrame> Frames => _frames.Reader;

    /// <summary>창 캡처는 Windows 10 1903부터 된다.</summary>
    public static bool IsSupported
    {
        get
        {
            try { return Windows.Foundation.Metadata.ApiInformation.IsApiContractPresent("Windows.Foundation.UniversalApiContract", 8) && GraphicsCaptureSession.IsSupported(); }
            catch { return false; }
        }
    }

    /// <param name="top">잡을 최상위 창</param>
    /// <param name="region">그 안에서 내보낼 영역을 차지하는 자식 창 (게임 화면). top과 같으면 창 안쪽 전체</param>
    public LdCapture(IntPtr top, IntPtr region)
    {
        _top = top;
        _region = region;

        D3D11.D3D11CreateDevice(null, DriverType.Hardware, DeviceCreationFlags.BgraSupport,
            [FeatureLevel.Level_11_1, FeatureLevel.Level_11_0], out ID3D11Device? device, out ID3D11DeviceContext? context).CheckError();
        _device = device!;
        _context = context!;
        using (var dxgi = _device.QueryInterface<IDXGIDevice>())
        {
            Marshal.ThrowExceptionForHR(CreateDirect3D11DeviceFromDXGIDevice(dxgi.NativePointer, out var devPtr));
            try { _winrtDevice = MarshalInterface<IDirect3DDevice>.FromAbi(devPtr); }
            finally { Marshal.Release(devPtr); }
        }

        var interop = GraphicsCaptureItem.As<IGraphicsCaptureItemInterop>();
        var iid = CaptureItemIid;
        var itemPtr = interop.CreateForWindow(top, ref iid);
        try { _item = GraphicsCaptureItem.FromAbi(itemPtr); }
        finally { Marshal.Release(itemPtr); }
        _item.Closed += (_, _) => _frames.Writer.TryComplete();

        _poolSize = _item.Size;
        _pool = Direct3D11CaptureFramePool.CreateFreeThreaded(_winrtDevice, DirectXPixelFormat.B8G8R8A8UIntNormalized, 2, _poolSize);
        _pool.FrameArrived += OnFrameArrived;
        _session = _pool.CreateCaptureSession(_item);
        // 마우스 커서와 노란 테두리는 빼고 잡는다. 테두리 끄기는 Windows 11에만 있다.
        try { _session.IsCursorCaptureEnabled = false; } catch { }
        try
        {
            if (Windows.Foundation.Metadata.ApiInformation.IsPropertyPresent(SessionType, "IsBorderRequired")) _session.IsBorderRequired = false;
        }
        catch { }
        _session.StartCapture();
    }

    void OnFrameArrived(Direct3D11CaptureFramePool sender, object args)
    {
        SizeInt32? recreate = null;
        try
        {
            using var frame = sender.TryGetNextFrame();
            if (frame == null) return;
            var content = frame.ContentSize;
            if (content.Width != _poolSize.Width || content.Height != _poolSize.Height) recreate = content;

            // 게임 화면 영역 = 자식 창의 화면 좌표 − 캡처 프레임의 원점(DWM이 그리는 창 테두리).
            // 모니터마다 배율이 달라도 실제 픽셀 좌표가 나오게 이 스레드만 잠깐 배율 인식을 바꾼다.
            RECT fb, rr;
            var old = SetThreadDpiAwarenessContext(PerMonitorV2);
            try
            {
                if (DwmGetWindowAttribute(_top, DwmExtendedFrameBounds, out fb, Marshal.SizeOf<RECT>()) != 0) return;
                if (_region == _top)
                {
                    // 자식 창이 따로 없는 프로그램(PC 게임 등): 창 안쪽(제목 표시줄·테두리 뺀 부분) 전체
                    var origin = new POINT();
                    if (!GetClientRect(_top, out var client) || !ClientToScreen(_top, ref origin)) return;
                    rr = new RECT { L = origin.X, T = origin.Y, R = origin.X + client.R, B = origin.Y + client.B };
                }
                else if (!GetWindowRect(_region, out rr)) return;
            }
            finally { if (old != IntPtr.Zero) SetThreadDpiAwarenessContext(old); }

            int maxW = Math.Min(content.Width, _poolSize.Width), maxH = Math.Min(content.Height, _poolSize.Height);
            int x0 = Math.Clamp(rr.L - fb.L, 0, maxW), y0 = Math.Clamp(rr.T - fb.T, 0, maxH);
            int x1 = Math.Clamp(rr.R - fb.L, 0, maxW), y1 = Math.Clamp(rr.B - fb.T, 0, maxH);
            int w = (x1 - x0) & ~1, h = (y1 - y0) & ~1;   // H.264는 짝수 크기만 받는다
            if (w < 16 || h < 16) return;

            var access = frame.Surface.As<IDirect3DDxgiInterfaceAccess>();
            var texIid = typeof(ID3D11Texture2D).GUID;
            using var tex = new ID3D11Texture2D(access.GetInterface(ref texIid));

            lock (_gate)
            {
                if (_disposed) return;
                if (_staging == null || _stagingW != w || _stagingH != h)
                {
                    _staging?.Dispose();
                    _staging = _device.CreateTexture2D(new Texture2DDescription
                    {
                        Width = (uint)w, Height = (uint)h, MipLevels = 1, ArraySize = 1,
                        Format = Format.B8G8R8A8_UNorm, SampleDescription = new SampleDescription(1, 0),
                        Usage = ResourceUsage.Staging, CPUAccessFlags = CpuAccessFlags.Read,
                    });
                    _stagingW = w;
                    _stagingH = h;
                }
                _context.CopySubresourceRegion(_staging, 0, 0, 0, 0, tex, 0, new Box(x0, y0, 0, x0 + w, y0 + h, 1));

                int bytes = w * h * 4;
                var buf = _buffers[_next];
                if (buf == null || buf.Length != bytes) buf = _buffers[_next] = new byte[bytes];
                _next = (_next + 1) % _buffers.Length;

                var map = _context.Map(_staging, 0, MapMode.Read);
                try
                {
                    unsafe
                    {
                        fixed (byte* dst = buf)
                            for (int y = 0; y < h; y++)
                                Buffer.MemoryCopy((byte*)map.DataPointer + (long)y * map.RowPitch, dst + (long)y * w * 4, w * 4, w * 4);
                    }
                }
                finally { _context.Unmap(_staging, 0); }
                _frames.Writer.TryWrite(new RemoteFrame(w, h, true, buf));
            }
        }
        catch
        {
            // 창이 닫히는 순간 등: 이 장만 버린다
        }
        finally
        {
            // 창 크기가 바뀌면 프레임 풀을 새 크기로 다시 만든다. 잠금 안에서 하면 캡처 콜백과 서로 기다린다.
            if (recreate is { } size && size.Width > 0 && size.Height > 0)
            {
                bool go;
                lock (_gate) { go = !_disposed; if (go) _poolSize = size; }
                if (go)
                    try { sender.Recreate(_winrtDevice, DirectXPixelFormat.B8G8R8A8UIntNormalized, 2, size); } catch { }
            }
        }
    }

    /// <summary>대상 창이 아직 있는지 (LD플레이어를 끄면 false).</summary>
    public bool WindowAlive => IsWindow(_top) && IsWindow(_region);

    public void Dispose()
    {
        lock (_gate)
        {
            if (_disposed) return;
            _disposed = true;
        }
        _frames.Writer.TryComplete();
        try { _pool.FrameArrived -= OnFrameArrived; } catch { }
        try { _session.Dispose(); } catch { }
        try { _pool.Dispose(); } catch { }
        lock (_gate)
        {
            _staging?.Dispose();
            _staging = null;
        }
        try { _winrtDevice.Dispose(); } catch { }
        _context.Dispose();
        _device.Dispose();
    }
}
