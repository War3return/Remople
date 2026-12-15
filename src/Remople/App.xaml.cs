using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using Remople.Core;

namespace Remople;

public partial class App : Application
{
    [DllImport("dwmapi.dll")]
    static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);
    const int DWMWA_USE_IMMERSIVE_DARK_MODE = 20;

    /// <summary>
    /// 진입점. Velopack이 설치·업데이트·삭제 때 이 exe를 특별한 인자로 부르므로
    /// WPF를 띄우기 전에 먼저 처리하게 한다 (그런 경우 여기서 바로 끝난다).
    /// </summary>
    [STAThread]
    static void Main(string[] args)
    {
        Velopack.VelopackApp.Build().Run();
        // 관리자 권한으로 다시 띄워진 경우 앞의 것이 끝나기를 기다리고,
        // 관리자 권한으로 켜기로 해 뒀는데 일반 권한으로 켜졌으면 관리자 권한으로 다시 띄운다 (허용하지 않으면 그대로 켠다)
        Elevation.WaitForPrevious(args);
        if (AppSettings.Current.RunAsAdmin && !Elevation.IsElevated && Elevation.Relaunch()) return;
        var app = new App();
        app.InitializeComponent();
        app.Run();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        Updater.ApplyOnExit();
        base.OnExit(e);
    }

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        Log.Write($"리모플 {typeof(App).Assembly.GetName().Version?.ToString(3)} 시작 · 관리자 권한 {(Elevation.IsElevated ? "켜짐" : "꺼짐")}");
        Updater.Start();

        // 모든 창의 제목 표시줄을 어둡게 (Windows 11)
        EventManager.RegisterClassHandler(typeof(Window), FrameworkElement.LoadedEvent, new RoutedEventHandler((s, _) =>
        {
            var hwnd = new WindowInteropHelper((Window)s).Handle;
            int on = 1;
            DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, ref on, sizeof(int));
        }));

        MainWindow = new MainWindow();
        MainWindow.Show();

        // 지난번에 원격 접속을 켜 뒀으면 다시 켠다
        if (AppSettings.Current.RemoteEnabled)
            _ = Remote.RemoteServer.StartAsync().ContinueWith(t =>
            {
                if (t.IsFaulted) { AppSettings.Current.RemoteEnabled = false; AppSettings.Current.Save(); }
            });
    }
}
