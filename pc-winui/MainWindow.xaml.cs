using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Net.Http;
using System.Net.Http.Json;
using System.Runtime.InteropServices;
using System.Text.Json.Serialization;
using System.Windows.Input;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Animation;
using Windows.Graphics;
using WinRT.Interop;

namespace PhoneSync;

public sealed class ClipboardItemVm : INotifyPropertyChanged
{
    public event PropertyChangedEventHandler? PropertyChanged;

    public long ID { get; init; }
    public bool IsPhone { get; init; }
    public bool ShowSource { get; init; } = true;
    public long UpdatedAt { get; init; }
    public string Mime { get; init; } = "text/plain";
    public string Text { get; init; } = "";
    public long SizeBytes { get; init; }
    public bool Available { get; init; } = true;
    public bool Pinned { get; init; }

    public bool IsImage => Mime.StartsWith("image/", StringComparison.OrdinalIgnoreCase);
    public bool IsFile => string.Equals(Mime, "file/ref", StringComparison.OrdinalIgnoreCase);
    public Visibility ImageVisibility => IsImage ? Visibility.Visible : Visibility.Collapsed;
    public Visibility FileVisibility => IsFile ? Visibility.Visible : Visibility.Collapsed;
    public Visibility TextVisibility => (!IsImage && !IsFile) ? Visibility.Visible : Visibility.Collapsed;
    public string ImageFallbackLabel => Available ? Text : $"{Text}（文件已离线或已移动）";
    public string SizeLabel => FormatSize(SizeBytes);
    public string FileExt => IsFile ? System.IO.Path.GetExtension(Text).TrimStart('.').ToUpperInvariant() : "";
    public string FileMetaLabel => string.IsNullOrEmpty(FileExt)
        ? (SizeBytes == 0 ? "文件夹" : SizeLabel)
        : $"{FileExt} · {SizeLabel}";

    public string SourceGlyph => IsPhone ? "\uE8EA" : "\uE7F4";
    public Visibility SourceVisibility => ShowSource ? Visibility.Visible : Visibility.Collapsed;
    public string PinGlyph => Pinned ? "\uE735" : "\uE734";
    public double ActionsIdleOpacity => Pinned ? 0.9 : 0.0;
    public Brush PinForeground => Pinned
        ? (Application.Current.Resources.TryGetValue("AccentTextFillColorPrimaryBrush", out var a) && a is Brush ab ? ab : new SolidColorBrush(Colors.LightSkyBlue))
        : (Application.Current.Resources.TryGetValue("TextFillColorSecondaryBrush", out var s) && s is Brush sb ? sb : new SolidColorBrush(Colors.Gray));

    private string _metaText = "";
    public string MetaText
    {
        get => _metaText;
        init => _metaText = value;
    }

    public void UpdateMeta(string metaText)
    {
        if (string.Equals(_metaText, metaText, StringComparison.Ordinal)) return;
        _metaText = metaText;
        PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(nameof(MetaText)));
    }

    public Visibility PinnedVisibility => Pinned ? Visibility.Visible : Visibility.Collapsed;

    private static string FormatSize(long bytes)
    {
        if (bytes < 1024) return $"{bytes} B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return $"{kb:F1} KB";
        double mb = kb / 1024.0;
        if (mb < 1024) return $"{mb:F1} MB";
        return $"{mb / 1024.0:F2} GB";
    }
}

public sealed partial class MainWindow : Window
{
    private const int PopoverWidthDip = 368;
    private const int PopoverHeightDip = 560;
    private const int GWL_STYLE = -16;
    private const int GWL_EXSTYLE = -20;
    private const int WS_BORDER = 0x00800000;
    private const int WS_DLGFRAME = 0x00400000;
    private const int WS_SYSMENU = 0x00080000;
    private const int WS_EX_WINDOWEDGE = 0x00000100;
    private const uint SWP_NOSIZE = 0x0001;
    private const uint SWP_NOMOVE = 0x0002;
    private const uint SWP_NOZORDER = 0x0004;
    private const uint SWP_FRAMECHANGED = 0x0020;

    private const uint DWMWA_USE_IMMERSIVE_DARK_MODE = 20;
    private const uint DWMWA_WINDOW_CORNER_PREFERENCE = 33;
    private const uint DWMWA_BORDER_COLOR = 34;
    private const uint DWMWA_COLOR_NONE = 0xFFFFFFFE;
    private const uint DWMWCP_ROUND = 2;
    private const uint SPI_GETWORKAREA = 0x0030;

    private readonly Action _onQuit;
    private readonly HttpClient _http = new() { BaseAddress = new Uri(App.ApiBase), Timeout = TimeSpan.FromSeconds(2) };
    private readonly HttpClient _sseHttp = new() { BaseAddress = new Uri(App.ApiBase), Timeout = Timeout.InfiniteTimeSpan };
    private readonly CancellationTokenSource _sseCts = new();
    private readonly ObservableCollection<ClipboardItemVm> _items = [];
    private readonly DispatcherTimer _pollTimer;
    private readonly DispatcherTimer _toastTimer;
    private readonly DispatcherTimer _searchTimer;

    private IntPtr _hwnd;
    private AppWindow _appWindow = null!;
    private bool _isVisible;
    private bool _isSettings;
    private bool _showPairWhenConnected;
    private bool _showFingerprintDetails;
    private bool _showAuditLogs;
    private string _fullFingerprint = "";
    private bool _suppressToggles;
    private string _filterSource = "all";
    private string _lastListSig = "";
    private string _lastPairUri = "";
    private string _lastDevicesSig = "";
    private byte[]? _peerWallpaperBytes;
    private int _peerWallpaperVer;
    private long _lastPeerWpFetchMs;
    private long _lastShownMs;
    private long _lastBlurMs;
    private int? _lastTrayX;

    public ICommand TogglePopoverCommand { get; }
    public ICommand OpenPanelCommand { get; }
    public ICommand OpenMountCommand { get; }
    public ICommand ExitCommand { get; }

    public MainWindow(Action onQuit)
    {
        _onQuit = onQuit;
        TogglePopoverCommand = new RelayCommand(() => DispatcherQueue.TryEnqueue(TogglePopover));
        OpenPanelCommand = new RelayCommand(() => DispatcherQueue.TryEnqueue(ShowPopover));
        OpenMountCommand = new RelayCommand(() => DispatcherQueue.TryEnqueue(async () => await _http.PostAsync("/api/mount/open", null)));
        ExitCommand = new RelayCommand(() => DispatcherQueue.TryEnqueue(() => _onQuit()));
        InitializeComponent();

        ClipListView.ItemsSource = _items;
        TrayIcon.LeftClickCommand = TogglePopoverCommand;
        TrayIcon.DoubleClickCommand = TogglePopoverCommand;

        _hwnd = WindowNative.GetWindowHandle(this);
        var winId = Win32Interop.GetWindowIdFromWindow(_hwnd);
        _appWindow = AppWindow.GetFromWindowId(winId);

        // Native Win11 flyout window: frameless, rounded, always-on-top, hidden from taskbar.
        _appWindow.IsShownInSwitchers = false;
        if (_appWindow.Presenter is OverlappedPresenter presenter)
        {
            presenter.SetBorderAndTitleBar(false, false);
            presenter.IsResizable = false;
            presenter.IsMaximizable = false;
            presenter.IsMinimizable = false;
            presenter.IsAlwaysOnTop = true;
        }
        // Strip leftover Win32 border/frame styles (OverlappedPresenter leaves WS_DLGFRAME|WS_SYSMENU|WS_EX_WINDOWEDGE).
        int style = GetWindowLong(_hwnd, GWL_STYLE);
        style &= ~(WS_BORDER | WS_DLGFRAME | WS_SYSMENU);
        SetWindowLong(_hwnd, GWL_STYLE, style);
        int exStyle = GetWindowLong(_hwnd, GWL_EXSTYLE);
        exStyle &= ~WS_EX_WINDOWEDGE;
        SetWindowLong(_hwnd, GWL_EXSTYLE, exStyle);
        SetWindowPos(_hwnd, IntPtr.Zero, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_FRAMECHANGED);

        uint darkMode = 1;
        DwmSetWindowAttribute(_hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, ref darkMode, sizeof(uint));
        uint roundPref = DWMWCP_ROUND;
        DwmSetWindowAttribute(_hwnd, DWMWA_WINDOW_CORNER_PREFERENCE, ref roundPref, sizeof(uint));
        uint noColor = DWMWA_COLOR_NONE;
        DwmSetWindowAttribute(_hwnd, DWMWA_BORDER_COLOR, ref noColor, sizeof(uint));

        TrayIcon.Icon = CreateTrayIcon();

        RootGrid.KeyDown += (_, e) =>
        {
            if (e.Key == Windows.System.VirtualKey.Escape)
            {
                if (_isSettings) ShowSettings(false);
                else HidePopover();
            }
        };

        Activated += (_, e) =>
        {
            if (e.WindowActivationState == WindowActivationState.Deactivated && _isVisible)
            {
                if (NowMs() - _lastShownMs < 300) return;
                _lastBlurMs = NowMs();
                HidePopover();
            }
        };

        _pollTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(5) };
        _pollTimer.Tick += async (_, _) =>
        {
            if (_isVisible) await RefreshAllAsync();
        };
        _pollTimer.Start();
        _ = RunEventStreamLoopAsync(_sseCts.Token);

        _toastTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(1200) };
        _toastTimer.Tick += (_, _) =>
        {
            _toastTimer.Stop();
            AnimateOpacity(ToastBorder, 0, 140);
        };

        _searchTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(120) };
        _searchTimer.Tick += async (_, _) =>
        {
            _searchTimer.Stop();
            await RefreshListAsync();
        };
    }

    public void InitializeHidden()
    {
        TrayIcon.ForceCreate(enablesEfficiencyMode: false);
        PositionAboveTray();
        _appWindow.Hide();
        _isVisible = false;
    }

    public void DisposeTray()
    {
        try
        {
            _sseCts.Cancel();
            _sseCts.Dispose();
            _sseHttp.Dispose();
            _pollTimer.Stop();
            _toastTimer.Stop();
            _searchTimer.Stop();
            TrayIcon.Dispose();
        }
        catch { }
    }

    private async Task RunEventStreamLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                using var req = new HttpRequestMessage(HttpMethod.Get, "/api/events");
                using var resp = await _sseHttp.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct);
                if (!resp.IsSuccessStatusCode)
                {
                    await Task.Delay(1500, ct);
                    continue;
                }
                await using var stream = await resp.Content.ReadAsStreamAsync(ct);
                using var reader = new System.IO.StreamReader(stream);
                string? currentEvent = null;
                while (!ct.IsCancellationRequested)
                {
                    var line = await reader.ReadLineAsync(ct);
                    if (line is null) break;
                    if (line.StartsWith("event:", StringComparison.Ordinal))
                    {
                        currentEvent = line["event:".Length..].Trim();
                    }
                    else if (line.Length == 0 && !string.IsNullOrEmpty(currentEvent))
                    {
                        var ev = currentEvent;
                        currentEvent = null;
                        if (ev is "state" or "ready")
                        {
                            DispatcherQueue.TryEnqueue(async () =>
                            {
                                _lastDevicesSig = "";
                                await RefreshStatusAsync();
                            });
                        }
                        else if (ev == "clipboard")
                        {
                            DispatcherQueue.TryEnqueue(async () =>
                            {
                                if (_isVisible) await RefreshListAsync();
                            });
                        }
                    }
                }
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
                try { await Task.Delay(1500, ct); } catch { break; }
            }
        }
    }

    private void TogglePopover()
    {
        if (_isVisible)
        {
            HidePopover();
            return;
        }
        if (NowMs() - _lastBlurMs < 350) return;
        if (GetCursorPos(out POINT pt))
        {
            _lastTrayX = pt.X;
        }
        ShowPopover();
    }

    private async void ShowPopover()
    {
        RefreshItemTimes();
        PositionAboveTray();
        _lastShownMs = NowMs();
        _isVisible = true;
        ContentHost.Opacity = 1;
        ContentHost.RenderTransform = null;
        _appWindow.Show(activateWindow: true);
        ShowWindow(_hwnd, 5 /* SW_SHOW */);
        Activate();
        SetForegroundWindow(_hwnd);
        PlayOpenAnimation();
        await RefreshAllAsync();
    }

    private void HidePopover()
    {
        if (!_isVisible) return;
        _isVisible = false;
        PlayCloseAnimation(() => _appWindow.Hide());
    }

    private void PositionAboveTray()
    {
        double dpi = GetDpiForWindow(_hwnd);
        if (dpi <= 0) dpi = 96;
        double scale = dpi / 96.0;

        int winW = (int)Math.Round(PopoverWidthDip * scale);
        int winH = (int)Math.Round(PopoverHeightDip * scale);
        int margin = (int)Math.Round(12 * scale);

        _appWindow.Resize(new SizeInt32(winW, winH));

        if (!SystemParametersInfo(SPI_GETWORKAREA, 0, out RECT work, 0))
            return;

        int x = _lastTrayX.HasValue ? _lastTrayX.Value - winW / 2 : work.Right - winW - margin;
        x = Math.Clamp(x, work.Left + margin, work.Right - winW - margin);
        int y = Math.Max(work.Top + margin, work.Bottom - winH - margin);
        _appWindow.Move(new PointInt32(x, y));
    }

    private void PlayOpenAnimation()
    {
        var transform = new TranslateTransform { Y = 10 };
        ContentHost.RenderTransform = transform;
        var sb = new Storyboard();
        var slide = new DoubleAnimation
        {
            From = 10,
            To = 0,
            Duration = new Duration(TimeSpan.FromMilliseconds(160)),
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
        };
        Storyboard.SetTarget(slide, transform);
        Storyboard.SetTargetProperty(slide, "Y");
        sb.Children.Add(slide);
        // Clear RenderTransform completely at rest so ClearType / vector text stays razor-sharp.
        sb.Completed += (_, _) => ContentHost.RenderTransform = null;
        sb.Begin();
    }

    private void PlayCloseAnimation(Action onDone)
    {
        var transform = new TranslateTransform { Y = 0 };
        ContentHost.RenderTransform = transform;
        var sb = new Storyboard();
        var slide = new DoubleAnimation
        {
            To = 10,
            Duration = new Duration(TimeSpan.FromMilliseconds(100)),
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseIn }
        };
        Storyboard.SetTarget(slide, transform);
        Storyboard.SetTargetProperty(slide, "Y");
        sb.Children.Add(slide);
        sb.Completed += (_, _) =>
        {
            ContentHost.RenderTransform = null;
            onDone();
        };
        sb.Begin();
    }

    private static void AnimateOpacity(UIElement el, double to, int ms)
    {
        var sb = new Storyboard();
        var fade = new DoubleAnimation
        {
            To = to,
            Duration = new Duration(TimeSpan.FromMilliseconds(ms)),
            EasingFunction = new CubicEase { EasingMode = EasingMode.EaseOut }
        };
        Storyboard.SetTarget(fade, el);
        Storyboard.SetTargetProperty(fade, "Opacity");
        sb.Children.Add(fade);
        sb.Begin();
    }

    private void ShowToast(string msg)
    {
        ToastText.Text = msg;
        AnimateOpacity(ToastBorder, 1, 120);
        _toastTimer.Stop();
        _toastTimer.Start();
    }

    private Brush GetThemeBrush(string key) =>
        Application.Current.Resources.TryGetValue(key, out var val) && val is Brush b
            ? b
            : new SolidColorBrush(Colors.Gray);

    private async Task RefreshAllAsync()
    {
        await RefreshStatusAsync();
        await RefreshListAsync();
    }

    private async Task RefreshStatusAsync()
    {
        try
        {
            var s = await _http.GetFromJsonAsync<StatusDto>("/api/status");
            if (s is null) return;

            DeviceNameText.Text = s.PeerConnected ? FriendlyDeviceName(s.PeerName, s.PeerName) : "PhoneSync";
            ProtocolText.Text = s.PeerConnected ? "mTLS 1.3" : "离线";
            MountDriveLabel.Text = s.MountDrive;

            StatusDot.Fill = s.Paused
                ? GetThemeBrush("SystemFillColorCautionBrush")
                : s.PeerConnected
                    ? GetThemeBrush("SystemFillColorSuccessBrush")
                    : GetThemeBrush("SystemFillColorNeutralBrush");
            FootDot.Fill = s.Paused
                ? GetThemeBrush("SystemFillColorCautionBrush")
                : s.PeerConnected
                    ? GetThemeBrush("SystemFillColorSuccessBrush")
                    : GetThemeBrush("SystemFillColorNeutralBrush");
            FootStatusText.Text = s.Paused
                ? "同步已暂停（点击恢复）"
                : s.PeerConnected
                    ? "实时同步中"
                    : "等待手机连接";
            TrayIcon.ToolTipText = s.Paused
                ? "咫尺 · 同步已暂停"
                : s.PeerConnected
                    ? $"咫尺 · 已连接 ({FriendlyDeviceName(s.PeerName, "手机")})"
                    : "咫尺 · 等待手机连接";

            PairCodeText.Text = string.IsNullOrWhiteSpace(s.PairCode) ? "------" : s.PairCode;
            PairIpText.Text = string.IsNullOrWhiteSpace(s.PairIP) ? "IP: -" : $"IP: {s.PairIP}";
            _fullFingerprint = s.Fingerprint ?? "";
            FingerprintText.Text = string.IsNullOrWhiteSpace(_fullFingerprint) ? "-" : _fullFingerprint;
            FingerprintSummaryText.Text = string.IsNullOrWhiteSpace(_fullFingerprint)
                ? "-"
                : (_fullFingerprint.Length > 14 ? $"{_fullFingerprint[..14]}…" : _fullFingerprint);
            var showPair = !s.PeerConnected || _showPairWhenConnected;
            PairCodeSection.Visibility = showPair ? Visibility.Visible : Visibility.Collapsed;
            ShowPairBtn.Visibility = s.PeerConnected ? Visibility.Visible : Visibility.Collapsed;
            ShowPairBtnText.Text = _showPairWhenConnected ? "收起配对码" : "绑定新设备";
            ShowPairBtnIcon.Glyph = _showPairWhenConnected ? "\uE70E" : "\uE710";
            if (showPair && !string.IsNullOrWhiteSpace(s.PairURI) && s.PairURI != _lastPairUri)
            {
                _lastPairUri = s.PairURI;
                var qrUri = $"{App.ApiBase}/api/pair/qr.png?t={NowMs()}";
                PairQrImage.Source = new Microsoft.UI.Xaml.Media.Imaging.BitmapImage(new Uri(qrUri))
                {
                    CreateOptions = Microsoft.UI.Xaml.Media.Imaging.BitmapCreateOptions.IgnoreImageCache
                };
            }
            else if (string.IsNullOrWhiteSpace(s.PairURI))
            {
                _lastPairUri = "";
                PairQrImage.Source = null;
            }

            _suppressToggles = true;
            AutostartToggle.IsOn = s.Autostart;
            PauseToggle.IsOn = s.Paused;
            _suppressToggles = false;

            if (_isSettings)
            {
                await RefreshDevicesAsync();
                _ = RefreshPeerWallpaperAsync();
                if (_showAuditLogs) await RefreshAuditLogsAsync();
            }
        }
        catch { }
    }

    private async Task RefreshDevicesAsync()
    {
        try
        {
            var devs = await _http.GetFromJsonAsync<List<DeviceItemDto>>("/api/devices") ?? [];
            var hasWp = _peerWallpaperBytes is { Length: > 0 };
            var driveLabel = MountDriveLabel.Text;
            var sig = $"wp:{(hasWp ? _peerWallpaperVer : 0)}|drv:{driveLabel}|" + string.Join(",", devs.Select(d =>
            {
                var status = d.Connected ? "online" : FormatTime(d.LastSeenAt);
                return $"{d.DeviceID}:{(d.Connected ? 1 : 0)}:{d.DeviceName}:{d.Platform}:{status}";
            }));
            if (sig == _lastDevicesSig)
                return;
            _lastDevicesSig = sig;

            PairedDevicesList.Children.Clear();
            NoPairedDevicesCard.Visibility = devs.Count == 0 ? Visibility.Visible : Visibility.Collapsed;

            foreach (var d in devs)
            {
                PairedDevicesList.Children.Add(BuildHyperConnectDeviceCard(d, hasWp, driveLabel));
            }
        }
        catch { }
    }

    private Border BuildHyperConnectDeviceCard(DeviceItemDto d, bool hasPeerWallpaper, string mountDrive)
    {
        var online = d.Connected;

        // Sleek deep-slate / indigo ambient gradient fallback matching Android's HyperConnect Hero Card
        var baseGradient = new LinearGradientBrush
        {
            StartPoint = new Windows.Foundation.Point(0, 0),
            EndPoint = new Windows.Foundation.Point(1, 1)
        };
        if (online)
        {
            baseGradient.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x1A, 0x3A, 0x64), Offset = 0.0 });
            baseGradient.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x17, 0x25, 0x3D), Offset = 0.55 });
            baseGradient.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x11, 0x19, 0x28), Offset = 1.0 });
        }
        else
        {
            baseGradient.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x27, 0x2C, 0x36), Offset = 0.0 });
            baseGradient.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x1D, 0x20, 0x28), Offset = 0.55 });
            baseGradient.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x15, 0x18, 0x1F), Offset = 1.0 });
        }

        var card = new Border
        {
            Background = baseGradient,
            BorderBrush = new SolidColorBrush(online
                ? Windows.UI.Color.FromArgb(0x2E, 0xFF, 0xFF, 0xFF)
                : Windows.UI.Color.FromArgb(0x18, 0xFF, 0xFF, 0xFF)),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(12)
        };

        var root = new Grid();

        // Frosted live phone wallpaper backdrop (loaded cleanly via local daemon endpoint)
        if (hasPeerWallpaper)
        {
            var wpBmp = new Microsoft.UI.Xaml.Media.Imaging.BitmapImage
            {
                DecodePixelWidth = 360,
                UriSource = new Uri($"{App.ApiBase}/api/wallpaper/peer?v={_peerWallpaperVer}")
            };
            var wpImg = new Image
            {
                Source = wpBmp,
                Stretch = Stretch.UniformToFill,
                Opacity = online ? 0.52 : 0.22,
                IsHitTestVisible = false
            };
            var scrim = new LinearGradientBrush
            {
                StartPoint = new Windows.Foundation.Point(0, 0),
                EndPoint = new Windows.Foundation.Point(0, 1)
            };
            scrim.GradientStops.Add(new GradientStop
            {
                Color = online ? Windows.UI.Color.FromArgb(0x52, 0x0B, 0x13, 0x24) : Windows.UI.Color.FromArgb(0x88, 0x12, 0x15, 0x1C),
                Offset = 0.0
            });
            scrim.GradientStops.Add(new GradientStop
            {
                Color = online ? Windows.UI.Color.FromArgb(0xB8, 0x0C, 0x14, 0x24) : Windows.UI.Color.FromArgb(0xCC, 0x11, 0x14, 0x1B),
                Offset = 0.6
            });
            scrim.GradientStops.Add(new GradientStop
            {
                Color = online ? Windows.UI.Color.FromArgb(0xE8, 0x0A, 0x10, 0x1C) : Windows.UI.Color.FromArgb(0xEE, 0x0E, 0x11, 0x17),
                Offset = 1.0
            });
            root.Children.Add(wpImg);
            root.Children.Add(new Border { Background = scrim, IsHitTestVisible = false });
        }

        // Foreground layout: Header (Badge + Name + Status Pill + ... Flyout) + Bottom Actions
        var content = new StackPanel
        {
            Padding = new Thickness(14, 14, 14, 13),
            Spacing = 12
        };

        var headerRow = new Grid { ColumnSpacing = 12 };
        headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        var iconBadge = CreateRoundedDeviceBadge(d.Platform, online);

        var infoStack = new StackPanel { Spacing = 5, VerticalAlignment = VerticalAlignment.Center };
        infoStack.Children.Add(new TextBlock
        {
            Text = FriendlyDeviceName(d.DeviceName, d.DeviceID),
            FontSize = 15,
            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
            Foreground = new SolidColorBrush(Colors.White),
            TextTrimming = TextTrimming.CharacterEllipsis
        });

        // Frosted status capsule pill
        var statusPillContent = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
        statusPillContent.Children.Add(new Microsoft.UI.Xaml.Shapes.Ellipse
        {
            Width = 6,
            Height = 6,
            VerticalAlignment = VerticalAlignment.Center,
            Fill = new SolidColorBrush(online
                ? Windows.UI.Color.FromArgb(0xFF, 0x4A, 0xDE, 0x80)
                : Windows.UI.Color.FromArgb(0xFF, 0x94, 0xA3, 0xB8))
        });
        var lastSeen = d.LastSeenAt > 0 ? FormatTime(d.LastSeenAt) : "";
        var subtitle = online
            ? "已连接 · mTLS 1.3"
            : (string.IsNullOrEmpty(lastSeen) ? "当前离线" : $"离线 · {lastSeen}");
        statusPillContent.Children.Add(new TextBlock
        {
            Text = subtitle,
            FontSize = 11.5,
            Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(0xE6, 0xFF, 0xFF, 0xFF)),
            TextTrimming = TextTrimming.CharacterEllipsis
        });
        var statusPill = new Border
        {
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0x46, 0x00, 0x00, 0x00)),
            BorderBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(0x22, 0xFF, 0xFF, 0xFF)),
            BorderThickness = new Thickness(0.75),
            CornerRadius = new CornerRadius(10),
            Padding = new Thickness(8, 2.5, 9, 2.5),
            HorizontalAlignment = HorizontalAlignment.Left,
            Child = statusPillContent
        };
        infoStack.Children.Add(statusPill);

        // Overflow "..." button keeping destructive Revoke tucked safely in a native MenuFlyout
        var flyout = new MenuFlyout { Placement = Microsoft.UI.Xaml.Controls.Primitives.FlyoutPlacementMode.BottomEdgeAlignedRight };
        if (online)
        {
            var openDriveItem = new MenuFlyoutItem
            {
                Text = $"打开 {mountDrive}\\ 手机存储",
                Icon = new FontIcon { Glyph = "\uE8B7" }
            };
            openDriveItem.Click += OpenMount_Click;
            flyout.Items.Add(openDriveItem);
        }
        if (!string.IsNullOrWhiteSpace(d.Fingerprint))
        {
            var fpItem = new MenuFlyoutItem
            {
                Text = "复制设备指纹",
                Icon = new FontIcon { Glyph = "\uE8C8" }
            };
            var peerFp = d.Fingerprint;
            fpItem.Click += (_, _) =>
            {
                var pkg = new Windows.ApplicationModel.DataTransfer.DataPackage();
                pkg.SetText(peerFp);
                Windows.ApplicationModel.DataTransfer.Clipboard.SetContent(pkg);
                ShowToast("已复制手机设备指纹");
            };
            flyout.Items.Add(fpItem);
        }
        if (flyout.Items.Count > 0)
        {
            flyout.Items.Add(new MenuFlyoutSeparator());
        }
        var revokeItem = new MenuFlyoutItem
        {
            Text = "吊销信任（解除配对）",
            Tag = d.DeviceID,
            Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(0xFF, 0xF8, 0x71, 0x71)),
            Icon = new FontIcon
            {
                Glyph = "\uE74D",
                Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(0xFF, 0xF8, 0x71, 0x71))
            }
        };
        revokeItem.Click += RevokeDevice_Click;
        flyout.Items.Add(revokeItem);

        var moreBtn = new Button
        {
            Width = 30,
            Height = 30,
            Padding = new Thickness(0),
            CornerRadius = new CornerRadius(15),
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0x22, 0xFF, 0xFF, 0xFF)),
            BorderBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(0x26, 0xFF, 0xFF, 0xFF)),
            BorderThickness = new Thickness(0.75),
            VerticalAlignment = VerticalAlignment.Top,
            Content = new FontIcon
            {
                Glyph = "\uE712",
                FontSize = 13,
                Foreground = new SolidColorBrush(Colors.White)
            },
            Flyout = flyout
        };
        ToolTipService.SetToolTip(moreBtn, "设备选项（打开磁盘 / 指纹 / 吊销）");

        Grid.SetColumn(iconBadge, 0);
        Grid.SetColumn(infoStack, 1);
        Grid.SetColumn(moreBtn, 2);
        headerRow.Children.Add(iconBadge);
        headerRow.Children.Add(infoStack);
        headerRow.Children.Add(moreBtn);
        content.Children.Add(headerRow);

        // Bottom frosted action bar
        if (online)
        {
            var actionRow = new Grid { ColumnSpacing = 8 };
            actionRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1.25, GridUnitType.Star) });
            actionRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1.0, GridUnitType.Star) });

            var driveBtnContent = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                Spacing = 6,
                HorizontalAlignment = HorizontalAlignment.Center
            };
            driveBtnContent.Children.Add(new FontIcon
            {
                Glyph = "\uE8B7",
                FontSize = 12,
                Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(0xFF, 0x0F, 0x17, 0x2A))
            });
            driveBtnContent.Children.Add(new TextBlock
            {
                Text = $"打开 {mountDrive}\\ 文件",
                FontSize = 12.5,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(0xFF, 0x0F, 0x17, 0x2A))
            });
            var driveBtn = new Button
            {
                HorizontalAlignment = HorizontalAlignment.Stretch,
                Height = 32,
                Padding = new Thickness(10, 0, 10, 0),
                CornerRadius = new CornerRadius(8),
                Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0xEC, 0xFF, 0xFF, 0xFF)),
                BorderThickness = new Thickness(0),
                Content = driveBtnContent
            };
            driveBtn.Click += OpenMount_Click;

            var disconnectBtnContent = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                Spacing = 6,
                HorizontalAlignment = HorizontalAlignment.Center
            };
            disconnectBtnContent.Children.Add(new FontIcon
            {
                Glyph = "\uE8CD",
                FontSize = 12,
                Foreground = new SolidColorBrush(Colors.White)
            });
            disconnectBtnContent.Children.Add(new TextBlock
            {
                Text = "断开连接",
                FontSize = 12.5,
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Foreground = new SolidColorBrush(Colors.White)
            });
            var disconnectBtn = new Button
            {
                Tag = d.DeviceID,
                HorizontalAlignment = HorizontalAlignment.Stretch,
                Height = 32,
                Padding = new Thickness(10, 0, 10, 0),
                CornerRadius = new CornerRadius(8),
                Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0x26, 0xFF, 0xFF, 0xFF)),
                BorderBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(0x2C, 0xFF, 0xFF, 0xFF)),
                BorderThickness = new Thickness(0.75),
                Content = disconnectBtnContent
            };
            disconnectBtn.Click += DisconnectDevice_Click;

            Grid.SetColumn(driveBtn, 0);
            Grid.SetColumn(disconnectBtn, 1);
            actionRow.Children.Add(driveBtn);
            actionRow.Children.Add(disconnectBtn);
            content.Children.Add(actionRow);
        }
        else
        {
            var offlineRow = new Grid { ColumnSpacing = 8 };
            offlineRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            offlineRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var hintText = new TextBlock
            {
                Text = "手机重连后自动恢复同步，点击右上角可管理",
                FontSize = 11.5,
                Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(0xA6, 0xFF, 0xFF, 0xFF)),
                VerticalAlignment = VerticalAlignment.Center,
                TextTrimming = TextTrimming.CharacterEllipsis
            };
            Grid.SetColumn(hintText, 0);
            offlineRow.Children.Add(hintText);
            content.Children.Add(offlineRow);
        }

        root.Children.Add(content);
        card.Child = root;

        if (!string.IsNullOrWhiteSpace(d.Fingerprint))
        {
            var plat = string.IsNullOrWhiteSpace(d.Platform) ? "未知平台" : d.Platform;
            ToolTipService.SetToolTip(card, $"平台：{plat}\nSHA-256：{d.Fingerprint}");
        }
        return card;
    }

    private async Task RefreshPeerWallpaperAsync()
    {
        var now = NowMs();
        if (_peerWallpaperBytes is not null && now - _lastPeerWpFetchMs < 30_000) return;
        if (now - _lastPeerWpFetchMs < 5_000) return;
        _lastPeerWpFetchMs = now;
        try
        {
            using var resp = await _http.GetAsync("/api/wallpaper/peer");
            if (!resp.IsSuccessStatusCode) return;
            var bytes = await resp.Content.ReadAsByteArrayAsync();
            if (bytes.Length == 0) return;
            bool changed = _peerWallpaperBytes is null || !_peerWallpaperBytes.AsSpan().SequenceEqual(bytes);
            if (!changed) return;
            _peerWallpaperBytes = bytes;
            _peerWallpaperVer++;
            _lastDevicesSig = "";
            await RefreshDevicesAsync();
        }
        catch { }
    }

    private async void ToggleAuditBtn_Click(object sender, RoutedEventArgs e)
    {
        _showAuditLogs = !_showAuditLogs;
        AuditLogsPanel.Visibility = _showAuditLogs ? Visibility.Visible : Visibility.Collapsed;
        ToggleAuditBtn.Content = _showAuditLogs ? "收起" : "查看";
        if (_showAuditLogs)
        {
            await RefreshAuditLogsAsync();
        }
    }

    private async Task RefreshAuditLogsAsync()
    {
        try
        {
            var logs = await _http.GetFromJsonAsync<List<AuditLogDto>>("/api/audit?limit=25") ?? [];
            AuditLogsPanel.Children.Clear();
            if (logs.Count == 0)
            {
                AuditLogsPanel.Children.Add(new TextBlock
                {
                    Text = "暂无安全与连接记录",
                    Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                    Foreground = GetThemeBrush("TextFillColorSecondaryBrush")
                });
                return;
            }
            foreach (var item in logs)
            {
                var row = new Grid { ColumnSpacing = 8 };
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

                var title = FormatAuditTitle(item.EventType, item.Detail);
                var left = new TextBlock
                {
                    Text = title,
                    Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                    Foreground = item.EventType is "mtls_reject" or "pair_lockout" or "device_revoke"
                        ? GetThemeBrush("SystemFillColorCautionBrush")
                        : GetThemeBrush("TextFillColorPrimaryBrush"),
                    TextTrimming = TextTrimming.CharacterEllipsis
                };
                var right = new TextBlock
                {
                    Text = FormatTime(item.CreatedAt),
                    Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                    Foreground = GetThemeBrush("TextFillColorSecondaryBrush")
                };
                Grid.SetColumn(left, 0);
                Grid.SetColumn(right, 1);
                row.Children.Add(left);
                row.Children.Add(right);
                if (!string.IsNullOrWhiteSpace(item.Detail))
                {
                    ToolTipService.SetToolTip(row, $"{item.EventType}: {item.Detail}");
                }
                AuditLogsPanel.Children.Add(row);
            }
        }
        catch { }
    }

    private static string FormatAuditTitle(string eventType, string detail) => eventType switch
    {
        "ws_connect" => "手机已建立 mTLS 连接",
        "ws_disconnect" => detail.Contains("manual", StringComparison.OrdinalIgnoreCase) ? "电脑端主动断开" : "手机连接已断开",
        "pair_ok" => $"配对成功 ({detail.Replace("paired ", "")})",
        "pair_reject" => "配对码校验失败",
        "pair_lockout" => "连续输错 5 次，配对码已锁定",
        "mtls_reject" => "已拦截未授权证书访问",
        "device_revoke" => "已吊销设备信任",
        "clipboard_batch" => "收到手机批量剪贴板同步",
        "photo_pull" => "自动拉取新拍摄照片",
        "init" => "初始化本机 mTLS 证书",
        _ => string.IsNullOrWhiteSpace(detail) ? eventType : $"{eventType}: {detail}"
    };

    private Border CreateRoundedDeviceBadge(string? platform, bool connected)
    {
        var p = (platform ?? "").Trim().ToLowerInvariant();
        // Material-Rounded-style crisp filled vector paths (24x24 viewbox) matching Android's MiuixIconBadge.
        string pathData;
        if (p.Contains("ipad") || p.Contains("tablet") || p.Contains("pad"))
        {
            // Rounded tablet
            pathData = "M19,3H5C3.34,3 2,4.34 2,6v12c0,1.66 1.34,3 3,3h14c1.66,0 3,-1.34 3,-3V6C22,4.34 20.66,3 19,3zM18,19H6V5h12V19zM19.5,13c-0.55,0 -1,-0.45 -1,-1s0.45,-1 1,-1s1,0.45 1,1S20.05,13 19.5,13z";
        }
        else if (p.Contains("android") || p.Contains("ios") || p.Contains("phone") || p.Contains("mobile"))
        {
            // Rounded smartphone (bold chassis + crisp screen cutout + pill home indicator)
            pathData = "M16,1.5H8C6.07,1.5 4.5,3.07 4.5,5v14c0,1.93 1.57,3.5 3.5,3.5h8c1.93,0 3.5,-1.57 3.5,-3.5V5C19.5,3.07 17.93,1.5 16,1.5zM17.2,18.2c0,0.66 -0.54,1.2 -1.2,1.2H8c-0.66,0 -1.2,-0.54 -1.2,-1.2V5.8C6.8,5.14 7.34,4.6 8,4.6h8c0.66,0 1.2,0.54 1.2,1.2V18.2zM10.5,20.4h3c0.33,0 0.6,0.27 0.6,0.6s-0.27,0.6 -0.6,0.6h-3c-0.33,0 -0.6,-0.27 -0.6,-0.6S10.17,20.4 10.5,20.4z";
        }
        else
        {
            // Rounded laptop/computer
            pathData = "M20,18c1.1,0 2,-0.9 2,-2V6c0,-1.1 -0.9,-2 -2,-2H4C2.9,4 2,4.9 2,6v10c0,1.1 0.9,2 2,2H1c-0.55,0 -1,0.45 -1,1s0.45,1 1,1h22c0.55,0 1,-0.45 1,-1s-0.45,-1 -1,-1H20zM4,6h16v10H4V6z";
        }

        var tintColor = connected
            ? Windows.UI.Color.FromArgb(0xFF, 0xFF, 0xFF, 0xFF)
            : Windows.UI.Color.FromArgb(0xCC, 0xEC, 0xEE, 0xF5);
        var bgColor = connected
            ? Windows.UI.Color.FromArgb(0x28, 0xFF, 0xFF, 0xFF)
            : Windows.UI.Color.FromArgb(0x18, 0xFF, 0xFF, 0xFF);
        var borderColor = connected
            ? Windows.UI.Color.FromArgb(0x36, 0xFF, 0xFF, 0xFF)
            : Windows.UI.Color.FromArgb(0x1E, 0xFF, 0xFF, 0xFF);

        var path = new Microsoft.UI.Xaml.Shapes.Path
        {
            Data = (Geometry)Microsoft.UI.Xaml.Markup.XamlBindingHelper.ConvertValue(typeof(Geometry), pathData),
            Fill = new SolidColorBrush(tintColor)
        };
        var canvas = new Canvas { Width = 24, Height = 24 };
        canvas.Children.Add(path);
        var viewbox = new Viewbox
        {
            Width = 22,
            Height = 22,
            Stretch = Stretch.Uniform,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
            Child = canvas
        };

        return new Border
        {
            Width = 42,
            Height = 42,
            CornerRadius = new CornerRadius(11),
            Background = new SolidColorBrush(bgColor),
            BorderBrush = new SolidColorBrush(borderColor),
            BorderThickness = new Thickness(0.75),
            VerticalAlignment = VerticalAlignment.Center,
            Child = viewbox
        };
    }

    private static string FriendlyDeviceName(string? rawName, string fallback)
    {
        var name = (rawName ?? "").Trim();
        if (string.IsNullOrEmpty(name)) return string.IsNullOrWhiteSpace(fallback) ? "Redmi K60" : fallback;
        if (name.Contains("23013RK75C", StringComparison.OrdinalIgnoreCase)) return "Redmi K60";
        return name;
    }

    private static string DeviceGlyph(string? platform)
    {
        var p = (platform ?? "").Trim().ToLowerInvariant();
        if (p.Contains("ipad") || p.Contains("tablet") || p.Contains("pad")) return "\uE70A";
        if (p.Contains("android") || p.Contains("ios") || p.Contains("phone") || p.Contains("mobile")) return "\uE8EA";
        return "\uE7F4";
    }

    private void ToggleFingerprintBtn_Click(object sender, RoutedEventArgs e)
    {
        _showFingerprintDetails = !_showFingerprintDetails;
        FingerprintDetailsPanel.Visibility = _showFingerprintDetails ? Visibility.Visible : Visibility.Collapsed;
        ToggleFingerprintBtn.Content = _showFingerprintDetails ? "收起" : "详情";
    }

    private void CopyFingerprint_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrWhiteSpace(_fullFingerprint)) return;
        var pkg = new Windows.ApplicationModel.DataTransfer.DataPackage();
        pkg.SetText(_fullFingerprint);
        Windows.ApplicationModel.DataTransfer.Clipboard.SetContent(pkg);
        ShowToast("已复制完整指纹");
    }

    private async void DisconnectDevice_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement fe && fe.Tag is string deviceId && !string.IsNullOrWhiteSpace(deviceId))
        {
            await _http.PostAsync($"/api/devices/disconnect?id={Uri.EscapeDataString(deviceId)}", null);
            _lastDevicesSig = "";
            await RefreshStatusAsync();
            await RefreshDevicesAsync();
            ShowToast("已断开连接（保留配对）");
        }
    }

    private async void RevokeDevice_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement fe && fe.Tag is string deviceId && !string.IsNullOrWhiteSpace(deviceId))
        {
            await _http.PostAsync($"/api/devices/revoke?id={Uri.EscapeDataString(deviceId)}", null);
            _lastDevicesSig = "";
            _lastPairUri = "";
            await RefreshStatusAsync();
            await RefreshDevicesAsync();
            ShowToast("已吊销设备信任");
        }
    }

    private async Task RefreshListAsync()
    {
        try
        {
            var q = Uri.EscapeDataString(SearchBox.Text?.Trim() ?? "");
            var list = await _http.GetFromJsonAsync<List<ClipboardItemDto>>($"/api/clipboard?q={q}&source={_filterSource}&limit=80") ?? [];
            // Only rebuild ListView when items/state actually changed (eliminates 2s flicker & scroll reset).
            var sig = $"{_filterSource}|{q}|" + string.Join(",", list.Select(x => $"{x.ID}:{(x.IsPhone ? 1 : 0)}:{(x.Pinned ? 1 : 0)}:{(x.Available ? 1 : 0)}:{x.UpdatedAt}"));
            if (sig == _lastListSig)
            {
                RefreshItemTimes();
                return;
            }
            _lastListSig = sig;

            _items.Clear();
            bool showSource = _filterSource == "all";
            foreach (var it in list)
            {
                _items.Add(new ClipboardItemVm
                {
                    ID = it.ID,
                    IsPhone = it.IsPhone,
                    ShowSource = showSource,
                    UpdatedAt = it.UpdatedAt,
                    Mime = string.IsNullOrEmpty(it.Mime) ? "text/plain" : it.Mime,
                    Text = it.Text,
                    SizeBytes = it.SizeBytes,
                    Available = it.Available,
                    Pinned = it.Pinned,
                    MetaText = BuildMetaText(it.IsPhone, showSource, it.UpdatedAt)
                });
            }
            EmptyText.Visibility = _items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
            EmptyText.Text = string.IsNullOrWhiteSpace(SearchBox.Text) ? "暂无剪贴板记录" : "没有匹配内容";
        }
        catch { }
    }

    private void RefreshItemTimes()
    {
        foreach (var vm in _items)
        {
            vm.UpdateMeta(BuildMetaText(vm.IsPhone, vm.ShowSource, vm.UpdatedAt));
        }
    }

    private static string BuildMetaText(bool isPhone, bool showSource, long updatedAt)
    {
        var timeStr = FormatTime(updatedAt);
        return showSource ? $"{(isPhone ? "手机" : "电脑")} · {timeStr}" : timeStr;
    }

    private void ShowSettings(bool show)
    {
        _isSettings = show;
        if (!show) _showPairWhenConnected = false;
        MainView.Visibility = show ? Visibility.Collapsed : Visibility.Visible;
        SettingsView.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
        var activeBg = new SolidColorBrush(Windows.UI.Color.FromArgb(0x1F, 0xFF, 0xFF, 0xFF));
        var idleBg = new SolidColorBrush(Colors.Transparent);
        ClipboardBtn.Background = show ? idleBg : activeBg;
        SettingsBtn.Background = show ? activeBg : idleBg;
        if (show)
        {
            _lastDevicesSig = "";
            _ = RefreshDevicesAsync();
            _ = RefreshPeerWallpaperAsync();
        }
    }

    private async void ShowPairBtn_Click(object sender, RoutedEventArgs e)
    {
        _showPairWhenConnected = !_showPairWhenConnected;
        await RefreshStatusAsync();
    }

    private async void ClipboardBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_isSettings)
        {
            ShowSettings(false);
        }
        else
        {
            await RefreshListAsync();
            ShowToast("已刷新");
        }
    }

    private void SearchBox_TextChanged(AutoSuggestBox sender, AutoSuggestBoxTextChangedEventArgs args)
    {
        _searchTimer.Stop();
        _searchTimer.Start();
    }

    private void SourceBar_SelectionChanged(SelectorBar sender, SelectorBarSelectionChangedEventArgs args)
    {
        if (sender.SelectedItem is SelectorBarItem item && item.Tag is string src)
        {
            _filterSource = src;
            _ = RefreshListAsync();
        }
    }

    private void ClipListView_ContainerContentChanging(ListViewBase sender, ContainerContentChangingEventArgs args)
    {
        if (args.InRecycleQueue) return;
        if (args.Item is not ClipboardItemVm vm) return;
        if (args.ItemContainer?.ContentTemplateRoot is not FrameworkElement root) return;

        try
        {
            if (root.FindName("PreviewImage") is Image previewImg && vm.IsImage)
            {
                var fallback = root.FindName("ImageFallbackText") as TextBlock;
                if (!vm.Available)
                {
                    previewImg.Source = null;
                    previewImg.Visibility = Visibility.Collapsed;
                    if (fallback is not null) fallback.Visibility = Visibility.Visible;
                }
                else
                {
                    previewImg.Visibility = Visibility.Visible;
                    if (fallback is not null) fallback.Visibility = Visibility.Collapsed;
                    var bmp = new Microsoft.UI.Xaml.Media.Imaging.BitmapImage
                    {
                        DecodePixelHeight = 264,
                        UriSource = new Uri($"{App.ApiBase}/api/clipboard/media?id={vm.ID}")
                    };
                    bmp.ImageFailed += (_, _) =>
                    {
                        previewImg.Visibility = Visibility.Collapsed;
                        if (fallback is not null)
                        {
                            fallback.Text = $"{vm.Text}（预览加载失败）";
                            fallback.Visibility = Visibility.Visible;
                        }
                    };
                    previewImg.Source = bmp;
                }
            }
            if (root.FindName("FileTypeIcon") is Image fileIcon && vm.IsFile)
            {
                var targetId = vm.ID;
                fileIcon.Tag = targetId;
                ShellFileIconProvider.ApplyIconAsync(
                    vm.Text,
                    string.IsNullOrEmpty(vm.FileExt) && vm.SizeBytes == 0,
                    pngPath =>
                    {
                        if (pngPath is null) return;
                        DispatcherQueue.TryEnqueue(() =>
                        {
                            if (fileIcon.Tag is long id && id == targetId)
                            {
                                fileIcon.Source = new Microsoft.UI.Xaml.Media.Imaging.BitmapImage(new Uri(pngPath));
                            }
                        });
                    });
            }
        }
        catch { }
    }

    private async void ClipListView_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is ClipboardItemVm vm)
        {
            var resp = await _http.PostAsync($"/api/clipboard/copy?id={vm.ID}", null);
            if (!resp.IsSuccessStatusCode)
                ShowToast("源文件已离线或已移动");
            else
                ShowToast(vm.IsImage || vm.IsFile ? "已在资源管理器中定位" : "已复制");
        }
    }

    private static readonly SolidColorBrush CardIdleBg = new(Windows.UI.Color.FromArgb(0x10, 0xFF, 0xFF, 0xFF));
    private static readonly SolidColorBrush CardHoverBg = new(Windows.UI.Color.FromArgb(0x20, 0xFF, 0xFF, 0xFF));
    private static readonly SolidColorBrush CardIdleBorder = new(Windows.UI.Color.FromArgb(0x14, 0xFF, 0xFF, 0xFF));
    private static readonly SolidColorBrush CardHoverBorder = new(Windows.UI.Color.FromArgb(0x2C, 0xFF, 0xFF, 0xFF));

    private void Row_PointerEntered(object sender, Microsoft.UI.Xaml.Input.PointerRoutedEventArgs e)
    {
        if (sender is Border b)
        {
            b.Background = CardHoverBg;
            b.BorderBrush = CardHoverBorder;
            if (b.FindName("RowActions") is UIElement actions)
            {
                actions.Opacity = 1.0;
            }
        }
    }

    private void Row_PointerExited(object sender, Microsoft.UI.Xaml.Input.PointerRoutedEventArgs e)
    {
        if (sender is Border b)
        {
            b.Background = CardIdleBg;
            b.BorderBrush = CardIdleBorder;
            if (b.FindName("RowActions") is UIElement actions && b.DataContext is ClipboardItemVm vm)
            {
                actions.Opacity = vm.ActionsIdleOpacity;
            }
        }
    }

    private async void PinItem_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement fe && fe.Tag is long id)
        {
            await _http.PostAsync($"/api/clipboard/pin?id={id}", null);
            await RefreshListAsync();
        }
    }

    private async void DeleteItem_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement fe && fe.Tag is long id)
        {
            await _http.PostAsync($"/api/clipboard/delete?id={id}", null);
            await RefreshListAsync();
        }
    }

    private void ToggleSettings_Click(object sender, RoutedEventArgs e) => ShowSettings(!_isSettings);
    private void BackToMain_Click(object sender, RoutedEventArgs e) => ShowSettings(false);
    private void HideBtn_Click(object sender, RoutedEventArgs e) => HidePopover();
    private async void OpenMount_Click(object sender, RoutedEventArgs e) => await _http.PostAsync("/api/mount/open", null);
    private async void RefreshPair_Click(object sender, RoutedEventArgs e)
    {
        _lastPairUri = "";
        await _http.PostAsync("/api/pair/refresh", null);
        await RefreshStatusAsync();
        ShowToast("已刷新配对码");
    }

    private void CopyPairUri_Click(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrWhiteSpace(_lastPairUri))
        {
            ShowToast("暂无配对链接");
            return;
        }
        var pkg = new Windows.ApplicationModel.DataTransfer.DataPackage();
        pkg.SetText(_lastPairUri);
        Windows.ApplicationModel.DataTransfer.Clipboard.SetContent(pkg);
        ShowToast("已复制配对链接");
    }
    private async void ClearUnpinned_Click(object sender, RoutedEventArgs e)
    {
        await _http.PostAsync("/api/clipboard/clear", null);
        await RefreshListAsync();
        ShowToast("已清空未置顶");
    }
    private async void TogglePauseFooter_Click(object sender, RoutedEventArgs e)
    {
        await _http.PostAsync("/api/pause/toggle", null);
        await RefreshStatusAsync();
    }
    private async void AutostartToggle_Toggled(object sender, RoutedEventArgs e)
    {
        if (_suppressToggles) return;
        await _http.PostAsync("/api/autostart/toggle", null);
        await RefreshStatusAsync();
    }
    private async void PauseToggle_Toggled(object sender, RoutedEventArgs e)
    {
        if (_suppressToggles) return;
        await _http.PostAsync("/api/pause/toggle", null);
        await RefreshStatusAsync();
    }

    private void MenuOpenPanel_Click(object sender, RoutedEventArgs e) => ShowPopover();
    private async void MenuOpenMount_Click(object sender, RoutedEventArgs e) => await _http.PostAsync("/api/mount/open", null);
    private void MenuExit_Click(object sender, RoutedEventArgs e) => _onQuit();

    private static string FormatTime(long ms)
    {
        if (ms <= 0) return "";
        var diff = NowMs() - ms;
        if (diff < 60_000) return "刚刚";
        if (diff < 3_600_000) return $"{diff / 60_000} 分钟前";
        var dt = DateTimeOffset.FromUnixTimeMilliseconds(ms).LocalDateTime;
        return dt.Date == DateTime.Today ? dt.ToString("HH:mm") : dt.ToString("M/d HH:mm");
    }

    private static long NowMs() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

    private static System.Drawing.Icon CreateTrayIcon()
    {
        var icoPath = System.IO.Path.Combine(AppContext.BaseDirectory, "Assets", "nearwave.ico");
        if (System.IO.File.Exists(icoPath))
        {
            return new System.Drawing.Icon(icoPath, new System.Drawing.Size(32, 32));
        }
        using var bmp = new System.Drawing.Bitmap(32, 32);
        using (var g = System.Drawing.Graphics.FromImage(bmp))
        {
            g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
            g.Clear(System.Drawing.Color.Transparent);
            using var bg = new System.Drawing.SolidBrush(System.Drawing.Color.FromArgb(255, 10, 132, 255));
            g.FillEllipse(bg, 2, 2, 28, 28);
        }
        return System.Drawing.Icon.FromHandle(bmp.GetHicon());
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    private struct POINT { public int X, Y; }

    [DllImport("user32.dll")]
    private static extern int GetWindowLong(IntPtr hwnd, int nIndex);

    [DllImport("user32.dll")]
    private static extern int SetWindowLong(IntPtr hwnd, int nIndex, int dwNewLong);

    [DllImport("user32.dll")]
    private static extern bool SetWindowPos(IntPtr hwnd, IntPtr hwndInsertAfter, int x, int y, int cx, int cy, uint flags);

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, uint attr, ref uint val, int size);

    [DllImport("user32.dll")]
    private static extern bool SystemParametersInfo(uint uiAction, uint uiParam, out RECT pvParam, uint fWinIni);

    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr hwnd);

    [DllImport("user32.dll")]
    private static extern bool ShowWindow(IntPtr hwnd, int nCmdShow);

    [DllImport("user32.dll")]
    private static extern bool GetCursorPos(out POINT lpPoint);

    private sealed class RelayCommand(Action execute) : ICommand
    {
        public event EventHandler? CanExecuteChanged { add { } remove { } }
        public bool CanExecute(object? parameter) => true;
        public void Execute(object? parameter) => execute();
    }

    private sealed class StatusDto
    {
        [JsonPropertyName("deviceId")] public string DeviceID { get; set; } = "";
        [JsonPropertyName("fingerprint")] public string Fingerprint { get; set; } = "";
        [JsonPropertyName("pairCode")] public string PairCode { get; set; } = "";
        [JsonPropertyName("pairIP")] public string PairIP { get; set; } = "";
        [JsonPropertyName("pairURI")] public string PairURI { get; set; } = "";
        [JsonPropertyName("mountDrive")] public string MountDrive { get; set; } = "Z:";
        [JsonPropertyName("peerConnected")] public bool PeerConnected { get; set; }
        [JsonPropertyName("peerName")] public string PeerName { get; set; } = "";
        [JsonPropertyName("paused")] public bool Paused { get; set; }
        [JsonPropertyName("autostart")] public bool Autostart { get; set; }
    }

    private sealed class DeviceItemDto
    {
        [JsonPropertyName("deviceId")] public string DeviceID { get; set; } = "";
        [JsonPropertyName("deviceName")] public string DeviceName { get; set; } = "";
        [JsonPropertyName("platform")] public string Platform { get; set; } = "";
        [JsonPropertyName("fingerprint")] public string Fingerprint { get; set; } = "";
        [JsonPropertyName("pairedAt")] public long PairedAt { get; set; }
        [JsonPropertyName("lastSeenAt")] public long LastSeenAt { get; set; }
        [JsonPropertyName("connected")] public bool Connected { get; set; }
    }

    private sealed class ClipboardItemDto
    {
        [JsonPropertyName("id")] public long ID { get; set; }
        [JsonPropertyName("isPhone")] public bool IsPhone { get; set; }
        [JsonPropertyName("mime")] public string Mime { get; set; } = "text/plain";
        [JsonPropertyName("text")] public string Text { get; set; } = "";
        [JsonPropertyName("sizeBytes")] public long SizeBytes { get; set; }
        [JsonPropertyName("available")] public bool Available { get; set; } = true;
        [JsonPropertyName("pinned")] public bool Pinned { get; set; }
        [JsonPropertyName("updatedAt")] public long UpdatedAt { get; set; }
    }

    private sealed class AuditLogDto
    {
        [JsonPropertyName("id")] public long ID { get; set; }
        [JsonPropertyName("eventType")] public string EventType { get; set; } = "";
        [JsonPropertyName("deviceId")] public string DeviceID { get; set; } = "";
        [JsonPropertyName("detail")] public string Detail { get; set; } = "";
        [JsonPropertyName("createdAt")] public long CreatedAt { get; set; }
    }
}
