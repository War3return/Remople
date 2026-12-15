using System.Diagnostics;
using System.IO;
using System.Threading.Channels;

namespace Remople.Remote;

/// <summary>
/// ffmpeg로 RGB 프레임을 H.264로 압축한다 (NVIDIA가 있으면 하드웨어, 없으면 x264).
/// 출력은 FLV로 받는다. FLV는 태그마다 길이가 붙어 있어서, 다음 프레임을 기다리지 않고
/// 프레임 하나가 끝나는 즉시 꺼낼 수 있다 (화면이 멈춰 있어도 마지막 프레임이 바로 나간다).
/// </summary>
sealed class H264Encoder : IAsyncDisposable
{
    /// <summary>IsConfig=true면 AVCDecoderConfigurationRecord(폰 디코더 설정), 아니면 AVCC 프레임.</summary>
    public sealed record Packet(bool IsConfig, bool IsKey, byte[] Data);

    readonly Process _proc;
    readonly Stream _stdin;
    readonly Channel<Packet> _out = Channel.CreateUnbounded<Packet>(new() { SingleReader = true });

    public int Width { get; }
    public int Height { get; }
    public bool Bgra { get; }
    public ChannelReader<Packet> Output => _out.Reader;

    // ---------- ffmpeg 찾기 / 인코더 고르기 ----------

    public static string? FfmpegPath { get; } = FindFfmpeg();

    static string? FindFfmpeg()
    {
        foreach (var dir in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(Path.PathSeparator))
        {
            try
            {
                var p = Path.Combine(dir.Trim(), "ffmpeg.exe");
                if (File.Exists(p)) return p;
            }
            catch { }
        }
        var winget = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Microsoft", "WinGet");
        var link = Path.Combine(winget, "Links", "ffmpeg.exe");
        if (File.Exists(link)) return link;
        try
        {
            return Directory.EnumerateFiles(Path.Combine(winget, "Packages"), "ffmpeg.exe", SearchOption.AllDirectories).FirstOrDefault();
        }
        catch { return null; }
    }

    static readonly Lazy<Task<string?>> ChosenEncoder = new(PickEncoderAsync);

    /// <summary>쓸 수 있는 인코더 이름 (h264_nvenc / libx264). 둘 다 없으면 null.</summary>
    public static Task<string?> EncoderNameAsync() => ChosenEncoder.Value;

    static async Task<string?> PickEncoderAsync()
    {
        if (FfmpegPath == null) return null;
        foreach (var enc in new[] { "h264_nvenc", "libx264" })
        {
            var psi = new ProcessStartInfo(FfmpegPath,
                $"-hide_banner -loglevel error -f lavfi -i color=c=black:s=256x256 -frames:v 1 -c:v {enc} -f null -")
            { UseShellExecute = false, CreateNoWindow = true, RedirectStandardError = true };
            using var p = Process.Start(psi)!;
            _ = p.StandardError.ReadToEndAsync();
            using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));
            try { await p.WaitForExitAsync(cts.Token); } catch { try { p.Kill(true); } catch { } continue; }
            if (p.ExitCode == 0) return enc;
        }
        return null;
    }

    // ---------- 시작 ----------

    /// <param name="bgra">넣을 프레임이 BGRA(4바이트)면 true, RGB(3바이트)면 false</param>
    /// <param name="maxEdge">긴 변이 이보다 크면 압축하면서 줄인다 (0 = 줄이지 않음)</param>
    public static async Task<H264Encoder?> StartAsync(int width, int height, int kbps, bool bgra = false, int maxEdge = 0)
    {
        var enc = await EncoderNameAsync();
        return enc == null ? null : new H264Encoder(width, height, kbps, enc, bgra, maxEdge);
    }

    H264Encoder(int width, int height, int kbps, string encoder, bool bgra, int maxEdge)
    {
        Width = width;
        Height = height;
        Bgra = bgra;
        string codecArgs = encoder == "h264_nvenc"
            ? "-c:v h264_nvenc -preset p1 -tune ull -zerolatency 1 -delay 0 -rc cbr"
            : "-c:v libx264 -preset ultrafast -tune zerolatency";
        string scale = "";
        int longEdge = Math.Max(width, height);
        if (maxEdge > 0 && longEdge > maxEdge)
        {
            int sw = Math.Max(2, width * maxEdge / longEdge & ~1), sh = Math.Max(2, height * maxEdge / longEdge & ~1);
            scale = $"scale={sw}:{sh}:flags=bilinear,";
        }
        // 홀수 크기는 H.264(4:2:0)로 못 넣어서 1픽셀 잘라 짝수로 맞춘다
        string args =
            "-hide_banner -loglevel error -fflags nobuffer " +
            $"-f rawvideo -pix_fmt {(bgra ? "bgra" : "rgb24")} -video_size {width}x{height} -framerate 60 -i pipe:0 -an " +
            $"-vf {scale}crop=trunc(iw/2)*2:trunc(ih/2)*2:0:0,format=yuv420p " +
            $"{codecArgs} -b:v {kbps}k -maxrate {kbps}k -bufsize {kbps / 2}k -g 120 -bf 0 -profile:v baseline " +
            "-flush_packets 1 -f flv pipe:1";

        _proc = Process.Start(new ProcessStartInfo(FfmpegPath!, args)
        {
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
        })!;
        _ = _proc.StandardError.ReadToEndAsync();
        _stdin = _proc.StandardInput.BaseStream;
        _ = Task.Run(ReadFlvAsync);
    }

    /// <summary>프레임 하나를 넣는다. 크기가 다르면 false (새 인코더를 만들어야 함).</summary>
    public bool WriteFrame(RemoteFrame frame)
    {
        if (frame.Width != Width || frame.Height != Height || frame.Bgra != Bgra) return false;
        int bytes = Width * Height * frame.BytesPerPixel;
        if (frame.Pixels.Length < bytes) return false;
        try
        {
            _stdin.Write(frame.Pixels.Span[..bytes]);
            _stdin.Flush();
            return true;
        }
        catch { return false; }
    }

    // ---------- FLV 읽기 ----------

    async Task ReadFlvAsync()
    {
        var s = _proc.StandardOutput.BaseStream;
        var header = new byte[13];   // FLV 헤더 9 + 첫 PreviousTagSize 4
        var tag = new byte[11];
        var tail = new byte[4];
        try
        {
            await s.ReadExactlyAsync(header);
            while (true)
            {
                await s.ReadExactlyAsync(tag);
                int type = tag[0];
                int size = (tag[1] << 16) | (tag[2] << 8) | tag[3];
                var data = new byte[size];
                await s.ReadExactlyAsync(data);
                await s.ReadExactlyAsync(tail);
                if (type != 9 || size < 5) continue;          // 비디오 태그만

                bool key = (data[0] >> 4) == 1;
                int packetType = data[1];                    // 0=설정(SPS/PPS), 1=프레임
                var payload = data[5..];
                if (packetType == 0) _out.Writer.TryWrite(new Packet(true, true, payload));
                else if (packetType == 1) _out.Writer.TryWrite(new Packet(false, key, payload));
            }
        }
        catch { }
        finally { _out.Writer.TryComplete(); }
    }

    public async ValueTask DisposeAsync()
    {
        try { _stdin.Close(); } catch { }
        try
        {
            using var cts = new CancellationTokenSource(1000);
            await _proc.WaitForExitAsync(cts.Token);
        }
        catch { try { _proc.Kill(true); } catch { } }
        _proc.Dispose();
    }
}
