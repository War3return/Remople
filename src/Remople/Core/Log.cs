using System.IO;

namespace Remople.Core;

/// <summary>
/// 문제가 생겼을 때 원인을 볼 수 있게 남기는 기록 (%APPDATA%\Remople\remople.log).
/// 연결이 시작되고 끝난 때, 창을 앞으로 못 꺼냈을 때, 터치를 못 넣었을 때처럼 드문 일만 적는다. 비밀번호(토큰)는 적지 않는다.
/// 파일이 커지면 앞의 것을 remople.old.log로 한 번 밀어 두고 새로 쓴다.
/// </summary>
static class Log
{
    const long MaxBytes = 512 * 1024;
    static readonly object Gate = new();
    static readonly string FilePath = Path.Combine(AppPaths.Data, "remople.log");
    static readonly string OldPath = Path.Combine(AppPaths.Data, "remople.old.log");
    static readonly Dictionary<string, long> LastAt = [];

    public static void Write(string message)
    {
        try
        {
            lock (Gate)
            {
                Directory.CreateDirectory(AppPaths.Data);
                var info = new FileInfo(FilePath);
                if (info.Exists && info.Length > MaxBytes) File.Move(FilePath, OldPath, true);
                File.AppendAllText(FilePath, $"{DateTime.Now:MM-dd HH:mm:ss.fff} {message}{Environment.NewLine}");
            }
        }
        catch { /* 기록을 못 남겨도 앱은 그대로 돈다 */ }
    }

    /// <summary>같은 일이 되풀이될 때 기록이 쏟아지지 않게, 같은 key로는 seconds초에 한 줄만 적는다.</summary>
    public static void Every(string key, int seconds, string message)
    {
        long now = Environment.TickCount64;
        lock (Gate)
        {
            if (LastAt.TryGetValue(key, out long last) && now - last < seconds * 1000L) return;
            LastAt[key] = now;
        }
        Write(message);
    }
}
