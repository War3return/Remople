using System.ComponentModel;
using System.IO;
using System.Reflection;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using Remople.Core;
using Remople.Remote;
using Remople.Remote.Ld;
using Remople.Remote.Win;
using QRCoder;

namespace Remople;

/// <summary>LD플레이어 목록 한 줄.</summary>
public sealed record LdRow(string Name, string Detail, Brush DotBrush);

/// <summary>PC 프로그램 창 목록 한 줄. Key는 설정에 적어 둔 창의 번호(빼기 버튼용).</summary>
public sealed record WinRow(string Key, string Name, string Detail, Brush DotBrush);

/// <summary>
/// 앱의 하나뿐인 창. 폰 원격을 켜고 끄고, 폰으로 볼 수 있는 LD플레이어 인스턴스·PC 프로그램 창과
/// 테일스케일·연결된 폰 상태를 보여 준다. 이 창을 닫으면 앱(원격)도 끝난다.
/// </summary>
public partial class MainWindow : Window
{
    sealed record Address(string Label, string Url);

    static readonly Brush OffBrush = new SolidColorBrush(Color.FromRgb(0x4A, 0x4C, 0x57));

    readonly DispatcherTimer _ldTimer = new() { Interval = TimeSpan.FromSeconds(3) };
    bool _ldBusy;
    bool _closeConfirmed;
    /// <summary>'폰 앱 QR' 버튼으로 사용자가 정한 표시 여부. 누른 적이 없으면 null.</summary>
    bool? _apkQrWanted;

    public MainWindow()
    {
        InitializeComponent();
        // 공개 주소라 비밀이 없다. 깃허브 최신 릴리스의 폰 앱 APK로 이어진다
        ApkQrImage.Source = MakeQr(Updater.PhoneAppUrl);
        RemoteServer.StateChanged += OnServerState;
        TsBridge.Changed += OnServerState;
        Updater.Changed += OnUpdateChanged;
        _ldTimer.Tick += async (_, _) => await RefreshLdAsync();
        Loaded += async (_, _) =>
        {
            UpdateUpdateBar();
            _ldTimer.Start();
            await RefreshLdAsync();
        };
        Closed += (_, _) =>
        {
            _ldTimer.Stop();
            RemoteServer.StateChanged -= OnServerState;
            TsBridge.Changed -= OnServerState;
            Updater.Changed -= OnUpdateChanged;
        };
        Refresh();
        _ = CheckHttpsAsync();
    }

    void OnServerState() => Dispatcher.BeginInvoke(UpdateStatus);
    void OnUpdateChanged() => Dispatcher.BeginInvoke(UpdateUpdateBar);

    // ---------- 새 버전 ----------

    void UpdateUpdateBar()
    {
        VersionText.Text = "v" + Updater.CurrentVersion;
        if (Updater.ReadyVersion is not { } v) { UpdateBar.Visibility = Visibility.Collapsed; return; }
        UpdateText.Text = $"새 버전 v{v}을 받아 뒀습니다. 지금 다시 시작하거나, 앱을 끌 때 자동으로 바뀝니다.";
        UpdateBar.Visibility = Visibility.Visible;
    }

    void Update_Click(object sender, RoutedEventArgs e) => Updater.ApplyAndRestart();

    // ---------- LD플레이어 목록 ----------

    /// <summary>LD플레이어 인스턴스 상태를 다시 읽는다 (3초마다). 바뀐 것이 없으면 화면을 건드리지 않는다.</summary>
    async Task RefreshLdAsync()
    {
        if (_ldBusy || WindowState == WindowState.Minimized) return;
        _ldBusy = true;
        try
        {
            // LD플레이어 찾기·관리 도구 실행·포트 확인은 창이 멈칫하지 않게 다른 스레드에서 한다
            var (installed, items, wins) = await Task.Run(async () =>
            {
                var list = (await LdPlayer.ListAsync())
                    .Select(ld => (Ld: ld, Multi: ld.Ready && LdTouchInjector.Available(ld))).ToList();
                return (LdPlayer.Installed, list, PcWindows.All());
            });

            var running = (Brush)Application.Current.Resources["Running"];
            var starting = (Brush)Application.Current.Resources["Accent"];
            var rows = items.Select(x => new LdRow(
                x.Ld.Title,
                !x.Ld.Running ? "꺼져 있습니다"
                : !x.Ld.Ready ? "켜는 중…"
                : x.Multi ? $"켜짐 · {x.Ld.Width}×{x.Ld.Height} · 여러 손가락 터치"
                : $"켜짐 · {x.Ld.Width}×{x.Ld.Height} · 한 손가락 터치 (LD플레이어 설정 → 기타 설정에서 ADB 디버깅을 켜고 다시 켜면 여러 손가락)",
                x.Ld.Ready ? running : x.Ld.Running ? starting : OffBrush)).ToList();
            if (LdList.ItemsSource is not List<LdRow> old || !old.SequenceEqual(rows)) LdList.ItemsSource = rows;

            string? note = !installed ? "이 PC에서 LD플레이어를 찾지 못했습니다. LD플레이어를 설치하고 한 번 실행한 뒤 이 앱을 다시 켜 주세요."
                : !LdCapture.IsSupported ? "이 윈도우에서는 LD플레이어 화면을 잡을 수 없습니다 (Windows 10 2004 이상이 필요합니다)."
                : rows.Count == 0 ? "LD플레이어에 인스턴스가 없습니다."
                : null;
            NoLdText.Text = note ?? "";
            NoLdText.Visibility = note == null ? Visibility.Collapsed : Visibility.Visible;

            // PC 프로그램 창: 고른 것은 꺼져 있어도 줄이 남는다 (켜면 폰 목록에 다시 나타난다)
            var winRows = wins.Select(x => new WinRow(
                x.Saved.Id,
                x.Saved.Name,
                x.Live is not { } live ? "꺼져 있습니다 · 프로그램을 켜면 폰 목록에 나타납니다"
                : live.InputBlocked ? $"켜짐 · {live.Width}×{live.Height} · 화면만 보입니다 (터치는 관리자 권한 필요)"
                : $"켜짐 · {live.Width}×{live.Height} · 여러 손가락 터치 (누르면 이 창이 앞으로 나옵니다)",
                x.Live == null ? OffBrush : x.Live.InputBlocked ? starting : running)).ToList();
            if (WinList.ItemsSource is not List<WinRow> oldWins || !oldWins.SequenceEqual(winRows)) WinList.ItemsSource = winRows;
            NoWinText.Visibility = winRows.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            UpdateAdminBar(wins.Where(x => x.Live is { InputBlocked: true }).Select(x => x.Saved.Name).ToList());
        }
        catch { /* 다음 주기에 다시 */ }
        finally { _ldBusy = false; }
    }

    // ---------- PC 프로그램 창 ----------

    /// <summary>창을 넣거나 뺀 직후: 돌고 있는 새로 고침이 끝나기를 기다렸다가 곧바로 다시 읽는다.</summary>
    async Task RefreshNowAsync()
    {
        while (_ldBusy) await Task.Delay(30);
        await RefreshLdAsync();
    }

    void AddWindow_Click(object sender, RoutedEventArgs e)
    {
        var choices = PcWindows.Choices();
        WindowChoices.ItemsSource = choices;
        WindowPopupEmpty.Visibility = choices.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        WindowPopup.IsOpen = true;
    }

    async void WindowChoice_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: WindowChoice choice }) return;
        WindowPopup.IsOpen = false;
        PcWindows.Add(choice);
        await RefreshNowAsync();
    }

    async void RemoveWindow_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string key }) return;
        PcWindows.Remove(key);
        await RefreshNowAsync();
    }

    /// <summary>
    /// 관리자 권한 안내. 터치가 막힌 창이 있으면 관리자 권한으로 다시 시작하라고 알리고,
    /// 이미 관리자 권한으로 켜져 있으면 다음부터 일반 권한으로 돌아갈 수 있게 한다.
    /// </summary>
    void UpdateAdminBar(List<string> blocked)
    {
        if (blocked.Count > 0)
        {
            AdminText.Text = $"관리자 권한으로 실행된 프로그램({string.Join(", ", blocked)})은 화면만 보이고 터치가 들어가지 않습니다. 리모플도 관리자 권한으로 켜야 합니다.";
            AdminButton.Content = "관리자 권한으로 다시 시작";
            AdminButton.Visibility = Visibility.Visible;
            AdminBar.Visibility = Visibility.Visible;
        }
        else if (Elevation.IsElevated)
        {
            bool keep = AppSettings.Current.RunAsAdmin;
            AdminText.Text = keep
                ? "관리자 권한으로 켜져 있습니다. 켤 때마다 윈도우가 허용할지 묻습니다."
                : "관리자 권한으로 켜져 있습니다. 다음에 켤 때는 일반 권한으로 켭니다.";
            AdminButton.Content = "다음부터 일반 권한";
            AdminButton.Visibility = keep ? Visibility.Visible : Visibility.Collapsed;
            AdminBar.Visibility = Visibility.Visible;
        }
        else AdminBar.Visibility = Visibility.Collapsed;
    }

    void Admin_Click(object sender, RoutedEventArgs e)
    {
        if (Elevation.IsElevated)
        {
            AppSettings.Current.RunAsAdmin = false;
            AppSettings.Current.Save();
            UpdateAdminBar([]);
            return;
        }
        // 다음에 켤 때도 관리자 권한으로 켜지게 적어 두고, 지금 것을 닫으면서 관리자 권한으로 다시 띄운다
        AppSettings.Current.RunAsAdmin = true;
        AppSettings.Current.Save();
        if (Elevation.Relaunch())
        {
            _closeConfirmed = true;
            Application.Current.Shutdown();
            return;
        }
        // 윈도우의 허용 창에서 '아니요'를 눌렀다
        AppSettings.Current.RunAsAdmin = false;
        AppSettings.Current.Save();
    }

    // ---------- 원격 켜기 / 끄기 ----------

    void Refresh()
    {
        var list = RemoteServer.Addresses().Select(a => new Address(a.Label, a.Url)).ToList();
        AddressBox.ItemsSource = list;
        AddressBox.SelectedIndex = list.Count > 0 ? 0 : -1;
        bool any = list.Count > 0;
        AddressBox.Visibility = QrBox.Visibility = any ? Visibility.Visible : Visibility.Collapsed;
        NoAddressText.Visibility = any ? Visibility.Collapsed : Visibility.Visible;
        UpdateStatus();
    }

    void UpdateStatus()
    {
        bool on = RemoteServer.IsRunning;
        ToggleButton.Content = on ? "끄기" : "켜기";
        OnPanel.Visibility = on ? Visibility.Visible : Visibility.Collapsed;
        StatusText.Text = !on
            ? "꺼져 있습니다. 켜면 폰 앱으로 이 PC의 LD플레이어와 PC 프로그램 창을 쓸 수 있습니다."
            : RemoteServer.SessionCount > 0
                ? $"켜짐 · 폰 {RemoteServer.SessionCount}대가 보고 있습니다"
                : "켜짐 · 아직 보고 있는 폰이 없습니다";

        // 내장 테일스케일 상태
        TsLoginButton.Visibility = TsBridge.AuthUrl != null ? Visibility.Visible : Visibility.Collapsed;
        TsLogoutButton.Visibility = TsBridge.State == "Running" ? Visibility.Visible : Visibility.Collapsed;
        TsStatusText.Text = !TsBridge.Available
            ? "테일스케일 부품(remople-ts.exe)이 없습니다. 앱을 다시 설치해 주세요."
            : TsBridge.State switch
            {
                "Running" => $"연결됨 · 이 PC 이름 {TsBridge.Name ?? "?"} ({TsBridge.Ip})",
                "NeedsLogin" when TsBridge.AuthUrl != null => "처음 한 번 로그인이 필요합니다. '로그인'을 눌러 테일스케일 계정으로 들어가 주세요.",
                "NeedsLogin" or "Starting" or "NoState" => "켜는 중…",
                "NeedsMachineAuth" => "테일스케일 관리 페이지에서 이 PC를 승인해 주세요.",
                "" when TsBridge.Error != null => $"멈췄습니다: {TsBridge.Error}",
                "" => "꺼져 있습니다",
                var s => s,
            };

        var phones = AppSettings.Current.Phones;
        PhoneList.ItemsSource = phones.ToList();
        NoPhoneText.Visibility = phones.Count == 0 ? Visibility.Visible : Visibility.Collapsed;

        // 폰 앱 받기 QR: 버튼으로 정한 적이 없으면, 아직 연결된 폰이 없을 때만 보인다
        bool showQr = _apkQrWanted ?? phones.Count == 0;
        ApkQrPanel.Visibility = showQr ? Visibility.Visible : Visibility.Collapsed;
        ApkQrButton.Content = showQr ? "폰 앱 QR 숨기기" : "폰 앱 QR";
    }

    void ApkQr_Click(object sender, RoutedEventArgs e)
    {
        _apkQrWanted = ApkQrPanel.Visibility != Visibility.Visible;
        UpdateStatus();
    }

    async void Toggle_Click(object sender, RoutedEventArgs e)
    {
        ToggleButton.IsEnabled = false;
        try
        {
            if (RemoteServer.IsRunning) await RemoteServer.StopAsync();
            else await RemoteServer.StartAsync();
            AppSettings.Current.RemoteEnabled = RemoteServer.IsRunning;
            AppSettings.Current.Save();
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, $"원격 접속을 켜지 못했습니다.\n{ex.Message}\n\n다른 프로그램이 {AppSettings.Current.RemotePort}번 포트를 쓰고 있을 수 있습니다.",
                "원격 접속", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
        finally { ToggleButton.IsEnabled = true; }
        Refresh();
    }

    // ---------- 테일스케일 · 폰 ----------

    void TsLogin_Click(object sender, RoutedEventArgs e)
    {
        if (TsBridge.AuthUrl is { } url && url.StartsWith("https://", StringComparison.Ordinal))
            System.Diagnostics.Process.Start(new System.Diagnostics.ProcessStartInfo(url) { UseShellExecute = true });
    }

    void TsLogout_Click(object sender, RoutedEventArgs e)
    {
        var ok = MessageBox.Show(this,
            "이 PC를 테일넷에서 뺍니다. 짝지은 폰은 이 PC를 찾지 못하게 되고, 다시 쓰려면 같은 계정으로 다시 로그인해야 합니다. 계속하시겠습니까?",
            "테일스케일 로그아웃", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
        if (ok == MessageBoxResult.Yes) TsBridge.Logout();
    }

    void RemovePhone_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: string id }) return;
        var phone = AppSettings.Current.Phones.FirstOrDefault(p => p.Id == id);
        if (phone == null) return;
        var ok = MessageBox.Show(this, $"'{phone.Name}' 폰의 연결을 끊으시겠습니까? 다시 쓰려면 폰에서 다시 연결하고 여기서 허용해야 합니다.",
            "폰 끊기", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
        if (ok == MessageBoxResult.Yes) RemoteServer.RemovePhone(id);
    }

    /// <summary>앱에 들어 있는 폰 앱(APK)을 파일로 저장한다. 폰에 처음 설치할 때 쓴다.</summary>
    void SaveApk_Click(object sender, RoutedEventArgs e)
    {
        var asm = Assembly.GetExecutingAssembly();
        using var src = asm.GetManifestResourceStream("remople.apk");
        if (src == null)
        {
            MessageBox.Show(this, "이 버전에는 폰 앱이 들어 있지 않습니다.", "폰 앱 파일 저장", MessageBoxButton.OK, MessageBoxImage.Information);
            return;
        }
        var dlg = new Microsoft.Win32.SaveFileDialog
        {
            FileName = "remople.apk",
            Filter = "안드로이드 앱 (*.apk)|*.apk",
            InitialDirectory = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile) + "\\Downloads",
        };
        if (dlg.ShowDialog(this) != true) return;
        using (var dst = File.Create(dlg.FileName)) src.CopyTo(dst);
        MessageBox.Show(this, "저장했습니다. 이 파일을 폰으로 보내서 설치하세요.\n(설치할 때 '출처를 알 수 없는 앱 허용'을 한 번 켜야 합니다)",
            "폰 앱 파일 저장", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    // ---------- 브라우저로 열기 (따로 설치한 Tailscale의 HTTPS + QR) ----------

    /// <summary>원격 서버로 연결된 Tailscale HTTPS가 이미 열려 있는지 확인해서 브라우저용 주소로 쓴다.</summary>
    async Task CheckHttpsAsync()
    {
        if (!TailscaleHelper.Installed) return;
        RemoteServer.HttpsBaseUrl = await TailscaleHelper.ServingUrlAsync(AppSettings.Current.RemotePort);
        HttpsPanel.Visibility = RemoteServer.HttpsBaseUrl == null ? Visibility.Visible : Visibility.Collapsed;
        Refresh();
    }

    async void EnableHttps_Click(object sender, RoutedEventArgs e)
    {
        HttpsButton.IsEnabled = false;
        HttpsButton.Content = "켜는 중…";
        var (code, output) = await TailscaleHelper.EnableAsync(AppSettings.Current.RemotePort);
        HttpsButton.IsEnabled = true;
        HttpsButton.Content = "켜기";
        if (code != 0)
        {
            MessageBox.Show(this, $"Tailscale HTTPS를 켜지 못했습니다.\n\n{output}", "Tailscale HTTPS",
                MessageBoxButton.OK, MessageBoxImage.Warning);
            return;
        }
        await CheckHttpsAsync();
    }

    void Address_Changed(object sender, SelectionChangedEventArgs e)
    {
        if (AddressBox.SelectedItem is not Address a) { QrImage.Source = null; return; }
        QrImage.Source = MakeQr(a.Url);
    }

    static BitmapImage MakeQr(string text)
    {
        using var gen = new QRCodeGenerator();
        using var data = gen.CreateQrCode(text, QRCodeGenerator.ECCLevel.M);
        var png = new PngByteQRCode(data).GetGraphic(8);
        var img = new BitmapImage();
        img.BeginInit();
        img.CacheOption = BitmapCacheOption.OnLoad;
        img.StreamSource = new MemoryStream(png);
        img.EndInit();
        img.Freeze();
        return img;
    }

    void Copy_Click(object sender, RoutedEventArgs e)
    {
        if (AddressBox.SelectedItem is Address a) Clipboard.SetText(a.Url);
    }

    void NewToken_Click(object sender, RoutedEventArgs e)
    {
        var ok = MessageBox.Show(this, "QR 비밀번호를 새로 만들면 QR로 연결한 브라우저가 모두 끊기고, 새 QR 코드로 다시 연결해야 합니다. 앱으로 짝지은 폰은 그대로입니다. 계속하시겠습니까?",
            "QR 비밀번호 새로 만들기", MessageBoxButton.YesNo, MessageBoxImage.Question);
        if (ok != MessageBoxResult.Yes) return;
        AppSettings.Current.RemoteToken = AppSettings.NewToken();
        AppSettings.Current.Save();
        RemoteServer.KickAllSessions();
        Refresh();
    }

    // ---------- 닫기 ----------

    /// <summary>창을 닫으면 원격도 꺼진다. 폰이 보고 있는 중이면 한 번 물어본다.</summary>
    protected override void OnClosing(CancelEventArgs e)
    {
        if (!_closeConfirmed && RemoteServer.SessionCount > 0)
        {
            var ok = MessageBox.Show(this, $"폰 {RemoteServer.SessionCount}대가 보고 있습니다. 앱을 끄면 원격이 끊깁니다. 끄시겠습니까?",
                "리모플 종료", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No);
            if (ok != MessageBoxResult.Yes) { e.Cancel = true; return; }
            _closeConfirmed = true;
        }
        base.OnClosing(e);
    }
}
