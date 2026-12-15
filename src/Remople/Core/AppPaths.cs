using System.IO;

namespace Remople.Core;

/// <summary>앱 데이터 폴더 (설정·내장 테일스케일 상태).</summary>
public static class AppPaths
{
    /// <summary>
    /// 기본은 %APPDATA%\Remople. 환경 변수 REMOPLE_HOME을 주면 거기를 쓴다
    /// (설치본 업데이트를 시험할 때 개발 중인 앱과 설정·테일스케일 상태가 섞이지 않게).
    /// </summary>
    public static string Data { get; } =
        Environment.GetEnvironmentVariable("REMOPLE_HOME") is { Length: > 0 } custom
            ? custom
            : Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Remople");
}
