using System.IO;
using System.Security.Cryptography;
using System.Text.Json;

namespace Remople.Core;

/// <summary>앱 전체 설정. %APPDATA%\Remople\settings.json 에 저장한다.</summary>
public sealed class AppSettings
{
    public bool RemoteEnabled { get; set; }
    public int RemotePort { get; set; } = 8790;
    /// <summary>폰 원격 접속용 비밀 토큰. QR 코드로만 전달한다.</summary>
    public string RemoteToken { get; set; } = NewToken();
    /// <summary>앱 내장 테일스케일로 짝지은 폰들. 폰마다 비밀번호가 따로 있어 하나씩 끊을 수 있다.</summary>
    public List<PairedPhone> Phones { get; set; } = [];
    /// <summary>LD플레이어 말고 폰으로 보낼 PC 프로그램 창들 ('창 추가'로 고른 것).</summary>
    public List<SavedWindow> Windows { get; set; } = [];
    /// <summary>켤 때 관리자 권한으로 다시 켠다 (관리자 권한으로 실행된 프로그램 창에 터치를 넣으려면 필요하다).</summary>
    public bool RunAsAdmin { get; set; }

    static readonly string Dir = AppPaths.Data;
    static readonly string FilePath = Path.Combine(Dir, "settings.json");
    static readonly JsonSerializerOptions Json = new() { WriteIndented = true };

    public static AppSettings Current { get; } = Load();

    static AppSettings Load()
    {
        try
        {
            if (File.Exists(FilePath))
                return JsonSerializer.Deserialize<AppSettings>(File.ReadAllText(FilePath)) ?? new AppSettings();
        }
        catch { /* 깨진 파일이면 기본값으로 */ }
        var s = new AppSettings();
        s.Save();
        return s;
    }

    public void Save()
    {
        Directory.CreateDirectory(Dir);
        File.WriteAllText(FilePath, JsonSerializer.Serialize(this, Json));
    }

    public static string NewToken() =>
        Convert.ToBase64String(RandomNumberGenerator.GetBytes(32)).TrimEnd('=').Replace('+', '-').Replace('/', '_');
}

/// <summary>
/// 폰으로 보낼 PC 프로그램 창. 창 번호는 켤 때마다 바뀌므로 프로그램 이름(Process)과 창 종류(Class)로 다시 찾는다.
/// Name은 고를 때의 창 제목이고 폰 목록에 그대로 나온다.
/// </summary>
public sealed class SavedWindow
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N")[..8];
    public string Name { get; set; } = "";
    public string Process { get; set; } = "";
    public string Class { get; set; } = "";
}

/// <summary>짝지은 폰 한 대. Token은 그 폰만 아는 접속 비밀번호.</summary>
public sealed class PairedPhone
{
    public string Id { get; set; } = Guid.NewGuid().ToString("N")[..8];
    public string Name { get; set; } = "";
    public string Token { get; set; } = "";
    public DateTime Added { get; set; } = DateTime.Now;
}
