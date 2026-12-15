using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using Remople.Core;

namespace Remople.Remote.Ld;

/// <summary>
/// LD플레이어에 손가락 여러 개를 넣는 통로. 창에 마우스 메시지를 보내는 방식은 손가락 하나가 한계라,
/// LD플레이어 설정에서 ADB 디버깅이 켜져 있으면 adb로 안드로이드 안에 작은 도우미(ldtouch.dex)를 띄워 그쪽으로 넣는다.
/// ADB가 꺼져 있으면 <see cref="StartAsync"/>가 null을 돌려주고, 부르는 쪽은 마우스 방식을 그대로 쓴다.
/// </summary>
sealed class LdTouchInjector : IAsyncDisposable
{
    const string RemoteDex = "/data/local/tmp/remople-ldtouch.dex";

    readonly Process _proc;
    readonly Stream _stdin;
    readonly string _serial;
    readonly object _lock = new();
    volatile bool _dead;

    LdTouchInjector(Process proc, string serial)
    {
        _proc = proc;
        _stdin = proc.StandardInput.BaseStream;
        _serial = serial;
    }

    public bool Alive => !_dead && !_proc.HasExited;

    /// <summary>LD플레이어 인스턴스의 adb 포트. 번호 0이 5555, 하나 늘 때마다 2씩 커진다.</summary>
    static int AdbPort(LdInstance ld) => 5555 + ld.Index * 2;

    /// <summary>
    /// 이 인스턴스에 여러 손가락 터치를 넣을 수 있는 상태인지 (LD플레이어 설정에서 ADB 디버깅이 켜져 있는지).
    /// 같은 포트를 다른 프로그램(안드로이드 에뮬레이터 등)이 쓰고 있을 수 있다. 엉뚱한 기기에 터치를 넣지 않게,
    /// 그 포트를 연 프로그램이 바로 이 LD 인스턴스의 가상 머신인지 확인한다.
    /// </summary>
    public static bool Available(LdInstance ld) =>
        Adb.ExePath != null && ld.VBoxPid > 0 && ListenerPid(AdbPort(ld)) == ld.VBoxPid;

    public static async Task<LdTouchInjector?> StartAsync(LdInstance ld, CancellationToken ct)
    {
        if (!Available(ld)) return null;
        string serial = $"127.0.0.1:{AdbPort(ld)}";
        LdTouchInjector? injector = null;
        try { injector = await ConnectAsync(serial, ct); }
        catch { }
        // 안드로이드가 아직 준비되지 않았으면(부팅 중, 잠금 화면) 포트만 열려 있고 응답이 없어서
        // adb 목록에 '오프라인' 기기가 남는다. 실패했을 때는 흔적을 지운다
        if (injector == null)
            try { await Adb.RunGlobalAsync($"disconnect {serial}", default, 5_000); } catch { }
        return injector;
    }

    static async Task<LdTouchInjector?> ConnectAsync(string serial, CancellationToken ct)
    {
        // "connected to …" 또는 "already connected to …"가 아니면 안드로이드 쪽 adb가 아직 대답하지 않는 것
        var connect = await Adb.RunGlobalAsync($"connect {serial}", ct, 8_000);
        if (!connect.Output.Contains("connected to", StringComparison.Ordinal)) return null;
        var adb = new Adb(serial);
        bool online = false;
        for (int i = 0; i < 10 && !online; i++)
        {
            online = (await adb.RunAsync("get-state", ct, 3_000)).Output.Trim() == "device";
            if (!online) await Task.Delay(300, ct);
        }
        if (!online) return null;

        var local = Path.Combine(Path.GetTempPath(), "remople-ldtouch.dex");
        await using (var res = typeof(LdTouchInjector).Assembly.GetManifestResourceStream("ldtouch.dex"))
        {
            if (res == null) return null;
            await using var f = File.Create(local);
            await res.CopyToAsync(f, ct);
        }
        if (!(await adb.RunAsync($"push \"{local}\" {RemoteDex}", ct, 20_000)).Ok) return null;

        var psi = new ProcessStartInfo(Adb.ExePath!, $"-s {serial} shell CLASSPATH={RemoteDex} app_process / LdTouch")
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        };
        var p = Process.Start(psi)!;
        using var ready = CancellationTokenSource.CreateLinkedTokenSource(ct);
        ready.CancelAfter(15_000);
        try
        {
            var first = await p.StandardOutput.ReadLineAsync(ready.Token);
            if (first == null || !first.StartsWith("ready", StringComparison.Ordinal)) throw new IOException("도우미가 준비되지 않음");
        }
        catch
        {
            try { p.Kill(true); } catch { }
            p.Dispose();
            return null;
        }
        // 도우미가 내는 글(오류 등)이 쌓여 멈추지 않게 계속 읽어 버린다
        _ = p.StandardOutput.BaseStream.CopyToAsync(Stream.Null);
        _ = p.StandardError.BaseStream.CopyToAsync(Stream.Null);
        return new LdTouchInjector(p, serial);
    }

    /// <summary>손가락 하나의 상태. u·v는 지금 보이는 화면 기준 0~1.</summary>
    public void Send(int finger, double u, double v, bool down) =>
        Write(string.Create(CultureInfo.InvariantCulture, $"{finger} {u:F4} {v:F4} {(down ? 1 : 0)}\n"));

    /// <summary>닿아 있는 손가락을 모두 뗀다.</summary>
    public void Reset() => Write("reset\n");

    void Write(string line)
    {
        if (!Alive) return;
        var bytes = Encoding.ASCII.GetBytes(line);
        lock (_lock)
        {
            if (_dead) return;
            try
            {
                // 안드로이드 쪽이 받지 않으면(adb가 멈췄을 때) 쓰기가 끝나지 않아서 그 뒤의 터치가 모두 막힌다.
                // 오래 걸리면 이 통로를 버린다 — 보는 동안이면 곧 새로 열리고, 그때까지는 마우스 방식으로 들어간다
                var write = Task.Run(() =>
                {
                    _stdin.Write(bytes);
                    _stdin.Flush();
                });
                if (write.Wait(WriteTimeoutMs)) return;
                _dead = true;
                Log.Write("LD플레이어 여러 손가락 통로(adb)가 응답하지 않아 닫음");
                try { _proc.Kill(true); } catch { }
            }
            catch { _dead = true; }
        }
    }

    const int WriteTimeoutMs = 1000;

    public async ValueTask DisposeAsync()
    {
        Reset();
        _dead = true;
        // 입력을 닫으면 도우미가 남은 손가락을 떼고 스스로 끝난다
        try { _stdin.Close(); } catch { }
        try
        {
            using var cts = new CancellationTokenSource(1500);
            await _proc.WaitForExitAsync(cts.Token);
        }
        catch
        {
            try { _proc.Kill(true); } catch { }
        }
        _proc.Dispose();
        try { await Adb.RunGlobalAsync($"disconnect {_serial}", default, 5_000); } catch { }
    }

    // ── 이 PC에서 어떤 포트를 어느 프로그램이 열었는지 ──

    [DllImport("iphlpapi.dll", SetLastError = true)]
    static extern uint GetExtendedTcpTable(IntPtr table, ref int size, bool sort, int ipVersion, int tableClass, uint reserved);

    const int AfInet = 2, TcpTableOwnerPidListener = 3;

    /// <summary>IPv4 TCP 포트를 듣고 있는 프로그램의 pid. 없으면 -1.</summary>
    static int ListenerPid(int port)
    {
        int size = 0;
        GetExtendedTcpTable(IntPtr.Zero, ref size, false, AfInet, TcpTableOwnerPidListener, 0);
        if (size <= 0) return -1;
        var buf = Marshal.AllocHGlobal(size);
        try
        {
            if (GetExtendedTcpTable(buf, ref size, false, AfInet, TcpTableOwnerPidListener, 0) != 0) return -1;
            int count = Marshal.ReadInt32(buf);
            // 한 줄 = 상태, 내 주소, 내 포트, 상대 주소, 상대 포트, pid (4바이트씩). 포트는 네트워크 바이트 순서
            for (int i = 0; i < count; i++)
            {
                IntPtr row = buf + 4 + i * 24;
                int raw = Marshal.ReadInt32(row, 8);
                int localPort = ((raw & 0xFF) << 8) | ((raw >> 8) & 0xFF);
                if (localPort == port) return Marshal.ReadInt32(row, 20);
            }
            return -1;
        }
        finally { Marshal.FreeHGlobal(buf); }
    }
}
