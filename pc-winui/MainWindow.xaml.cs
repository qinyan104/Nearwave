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
    private readonly DispatcherTimer _pairCountdownTimer;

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
    private long _pairExpiresAtMs;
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

        _pairCountdownTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1) };
        _pairCountdownTimer.Tick += (_, _) => UpdatePairCountdownUi();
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
            _pairCountdownTimer.Stop();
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
        _pairCountdownTimer.Stop();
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

            PairCodeText.Text = FormatPairCode(s.PairCode);
            _pairExpiresAtMs = s.PairExpiresAt;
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
            UpdatePairCountdownUi();
            if (_isVisible && _isSettings && showPair && _pairExpiresAtMs > NowMs())
            {
                if (!_pairCountdownTimer.IsEnabled) _pairCountdownTimer.Start();
            }
            else
            {
                _pairCountdownTimer.Stop();
            }
            if (showPair && !string.IsNullOrWhiteSpace(s.PairURI) && s.PairURI != _lastPairUri)
            {
                _lastPairUri = s.PairURI;
                var qrUri = $"{App.ApiBase}/api/pair/qr.png?style=glass&t={NowMs()}";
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

        // Calm, native Windows 11 Fluent 2 glass card (cohesive with Dark Acrylic panel — zero harsh colors)
        var cardBg = new LinearGradientBrush
        {
            StartPoint = new Windows.Foundation.Point(0, 0),
            EndPoint = new Windows.Foundation.Point(1, 1)
        };
        cardBg.GradientStops.Add(new GradientStop
        {
            Color = online ? Windows.UI.Color.FromArgb(0x18, 0xFF, 0xFF, 0xFF) : Windows.UI.Color.FromArgb(0x10, 0xFF, 0xFF, 0xFF),
            Offset = 0.0
        });
        cardBg.GradientStops.Add(new GradientStop
        {
            Color = online ? Windows.UI.Color.FromArgb(0x0E, 0xFF, 0xFF, 0xFF) : Windows.UI.Color.FromArgb(0x0A, 0xFF, 0xFF, 0xFF),
            Offset = 1.0
        });

        var card = new Border
        {
            Background = cardBg,
            BorderBrush = new SolidColorBrush(online
                ? Windows.UI.Color.FromArgb(0x22, 0xFF, 0xFF, 0xFF)
                : Windows.UI.Color.FromArgb(0x14, 0xFF, 0xFF, 0xFF)),
            BorderThickness = new Thickness(1),
            CornerRadius = new CornerRadius(12),
            Padding = new Thickness(14, 12, 14, 12)
        };

        var row = new Grid { ColumnSpacing = 14 };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        // Left: Pure miniature portrait phone mockup (no opaque corner dot sticker)
        var deviceVisual = BuildDeviceVisual(d.Platform, online, hasPeerWallpaper);

        // Center: Clean 3-line hierarchy (Device Name / Dot + Calm Status / Crisp Capability Caption)
        var deviceTitle = FriendlyDeviceName(d.DeviceName, d.DeviceID);
        var infoStack = new StackPanel { Spacing = 3.5, VerticalAlignment = VerticalAlignment.Center };
        infoStack.Children.Add(new TextBlock
        {
            Text = deviceTitle,
            Style = (Style)Application.Current.Resources["BodyStrongTextBlockStyle"],
            FontSize = 14.5,
            TextTrimming = TextTrimming.CharacterEllipsis
        });

        var lastSeen = d.LastSeenAt > 0 ? FormatTime(d.LastSeenAt) : "";
        var statusRow = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
        statusRow.Children.Add(new Microsoft.UI.Xaml.Shapes.Ellipse
        {
            Width = 6,
            Height = 6,
            VerticalAlignment = VerticalAlignment.Center,
            Fill = online
                ? GetThemeBrush("SystemFillColorSuccessBrush")
                : GetThemeBrush("SystemFillColorNeutralBrush")
        });
        statusRow.Children.Add(new TextBlock
        {
            Text = online
                ? "已连接 · mTLS 1.3"
                : (string.IsNullOrEmpty(lastSeen) ? "当前离线" : $"离线 · {lastSeen}"),
            Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
            FontSize = 12,
            Foreground = online
                ? new SolidColorBrush(Windows.UI.Color.FromArgb(0xDC, 0xFF, 0xFF, 0xFF))
                : GetThemeBrush("TextFillColorSecondaryBrush"),
            TextTrimming = TextTrimming.CharacterEllipsis
        });
        infoStack.Children.Add(statusRow);

        infoStack.Children.Add(new TextBlock
        {
            Text = online ? $"{mountDrive}\\ 已挂载 · 双向剪贴板" : "等待局域网重连",
            Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
            FontSize = 11.5,
            Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(0x96, 0xFF, 0xFF, 0xFF)),
            TextTrimming = TextTrimming.CharacterEllipsis
        });

        // Right: Quiet native Fluent actions (Disconnect when online + Unpair icon with confirmation Flyout)
        var actionsPanel = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 6,
            VerticalAlignment = VerticalAlignment.Center
        };

        if (online)
        {
            var disconnectBtn = new Button
            {
                Content = "断开",
                Tag = d.DeviceID,
                Height = 28,
                Padding = new Thickness(11, 0, 11, 0),
                CornerRadius = new CornerRadius(6),
                Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0x16, 0xFF, 0xFF, 0xFF)),
                BorderBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(0x20, 0xFF, 0xFF, 0xFF)),
                BorderThickness = new Thickness(1),
                FontSize = 12
            };
            disconnectBtn.Click += DisconnectDevice_Click;
            actionsPanel.Children.Add(disconnectBtn);
        }

        // Native Fluent 2 inline confirmation Flyout for revoking trust (zero redundant menu items, zero accidental clicks)
        var confirmFlyout = new Flyout { Placement = Microsoft.UI.Xaml.Controls.Primitives.FlyoutPlacementMode.BottomEdgeAlignedRight };
        var confirmStack = new StackPanel { Spacing = 8, MaxWidth = 220 };
        confirmStack.Children.Add(new TextBlock
        {
            Text = $"解除与 {deviceTitle} 的配对？",
            Style = (Style)Application.Current.Resources["BodyStrongTextBlockStyle"],
            FontSize = 13,
            TextWrapping = TextWrapping.Wrap
        });
        confirmStack.Children.Add(new TextBlock
        {
            Text = "将吊销信任证书并断开同步，之后需重新扫码配对。",
            Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
            Foreground = GetThemeBrush("TextFillColorSecondaryBrush"),
            TextWrapping = TextWrapping.Wrap
        });
        var confirmBtns = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 8,
            HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(0, 2, 0, 0)
        };
        var cancelBtn = new Button
        {
            Content = "取消",
            Height = 28,
            Padding = new Thickness(10, 0, 10, 0),
            CornerRadius = new CornerRadius(6),
            FontSize = 12
        };
        cancelBtn.Click += (_, _) => confirmFlyout.Hide();
        var confirmRevokeBtn = new Button
        {
            Content = "确认解除",
            Tag = d.DeviceID,
            Height = 28,
            Padding = new Thickness(10, 0, 10, 0),
            CornerRadius = new CornerRadius(6),
            FontSize = 12,
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0x38, 0xE8, 0x11, 0x23)),
            BorderBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(0x55, 0xFF, 0x7A, 0x85)),
            BorderThickness = new Thickness(1),
            Foreground = new SolidColorBrush(Windows.UI.Color.FromArgb(0xFF, 0xFF, 0xA3, 0xAC))
        };
        confirmRevokeBtn.Click += (s, args) =>
        {
            confirmFlyout.Hide();
            RevokeDevice_Click(s, args);
        };
        confirmBtns.Children.Add(cancelBtn);
        confirmBtns.Children.Add(confirmRevokeBtn);
        confirmStack.Children.Add(confirmBtns);
        confirmFlyout.Content = confirmStack;

        var revokeIconBtn = new Button
        {
            Width = 28,
            Height = 28,
            Padding = new Thickness(0),
            CornerRadius = new CornerRadius(6),
            Background = new SolidColorBrush(Colors.Transparent),
            BorderThickness = new Thickness(0),
            Content = new FontIcon
            {
                Glyph = "\uE74D",
                FontSize = 12.5,
                Foreground = GetThemeBrush("TextFillColorSecondaryBrush")
            },
            Flyout = confirmFlyout
        };
        ToolTipService.SetToolTip(revokeIconBtn, "解除配对（吊销信任）");
        actionsPanel.Children.Add(revokeIconBtn);

        Grid.SetColumn(deviceVisual, 0);
        Grid.SetColumn(infoStack, 1);
        Grid.SetColumn(actionsPanel, 2);
        row.Children.Add(deviceVisual);
        row.Children.Add(infoStack);
        row.Children.Add(actionsPanel);
        card.Child = row;

        if (!string.IsNullOrWhiteSpace(d.Fingerprint))
        {
            var plat = string.IsNullOrWhiteSpace(d.Platform) ? "未知平台" : d.Platform;
            ToolTipService.SetToolTip(card, $"平台：{plat}\nSHA-256：{d.Fingerprint}");
        }
        return card;
    }

    private FrameworkElement BuildDeviceVisual(string? platform, bool online, bool hasPeerWallpaper)
    {
        var p = (platform ?? "").Trim().ToLowerInvariant();
        bool isPhone = string.IsNullOrEmpty(p) || p.Contains("android") || p.Contains("ios") || p.Contains("phone") || p.Contains("mobile");
        if (!isPhone)
        {
            return CreateRoundedDeviceBadge(platform, online);
        }

        // Fixed-size pure miniature phone chassis (34x62) showing live portrait wallpaper cleanly
        var screenFallback = new LinearGradientBrush
        {
            StartPoint = new Windows.Foundation.Point(0, 0),
            EndPoint = new Windows.Foundation.Point(0.8, 1)
        };
        if (online)
        {
            screenFallback.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x26, 0x4A, 0x7A), Offset = 0.0 });
            screenFallback.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x16, 0x24, 0x3A), Offset = 1.0 });
        }
        else
        {
            screenFallback.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x24, 0x28, 0x30), Offset = 0.0 });
            screenFallback.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xFF, 0x16, 0x18, 0x1E), Offset = 1.0 });
        }

        // Precision machined-titanium smartphone miniature (36x66) with metallic bezel sheen,
        // side hardware keys, OLED glass reflection, micro speaker pill & home bar.
        var host = new Grid
        {
            Width = 36,
            Height = 66,
            VerticalAlignment = VerticalAlignment.Center
        };

        // Subtle side volume rocker & power button protruding on the right edge
        var sideKeyBrush = new SolidColorBrush(online
            ? Windows.UI.Color.FromArgb(0x66, 0xFF, 0xFF, 0xFF)
            : Windows.UI.Color.FromArgb(0x30, 0xFF, 0xFF, 0xFF));
        host.Children.Add(new Border
        {
            Width = 1.5,
            Height = 8,
            CornerRadius = new CornerRadius(0, 1, 1, 0),
            Background = sideKeyBrush,
            HorizontalAlignment = HorizontalAlignment.Right,
            VerticalAlignment = VerticalAlignment.Top,
            Margin = new Thickness(0, 14, 0, 0)
        });
        host.Children.Add(new Border
        {
            Width = 1.5,
            Height = 5,
            CornerRadius = new CornerRadius(0, 1, 1, 0),
            Background = sideKeyBrush,
            HorizontalAlignment = HorizontalAlignment.Right,
            VerticalAlignment = VerticalAlignment.Top,
            Margin = new Thickness(0, 25, 0, 0)
        });

        // Screen content (live wallpaper + subtle diagonal OLED glass reflection + micro earpiece + home bar)
        var screenGrid = new Grid
        {
            HorizontalAlignment = HorizontalAlignment.Stretch,
            VerticalAlignment = VerticalAlignment.Stretch
        };
        if (hasPeerWallpaper)
        {
            var wpBmp = new Microsoft.UI.Xaml.Media.Imaging.BitmapImage
            {
                DecodePixelWidth = 180,
                UriSource = new Uri($"{App.ApiBase}/api/wallpaper/peer?v={_peerWallpaperVer}")
            };
            screenGrid.Children.Add(new Image
            {
                Source = wpBmp,
                HorizontalAlignment = HorizontalAlignment.Stretch,
                VerticalAlignment = VerticalAlignment.Stretch,
                Stretch = Stretch.UniformToFill,
                Opacity = online ? 0.96 : 0.34
            });
        }

        // Diagonal OLED glass specular sheen (gives authentic curved-glass depth over flat image)
        var glassSheen = new LinearGradientBrush
        {
            StartPoint = new Windows.Foundation.Point(0, 0),
            EndPoint = new Windows.Foundation.Point(1, 0.85)
        };
        glassSheen.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0x2E, 0xFF, 0xFF, 0xFF), Offset = 0.0 });
        glassSheen.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0x0A, 0xFF, 0xFF, 0xFF), Offset = 0.34 });
        glassSheen.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0x00, 0xFF, 0xFF, 0xFF), Offset = 0.42 });
        glassSheen.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0x18, 0x00, 0x00, 0x00), Offset = 1.0 });
        screenGrid.Children.Add(new Border
        {
            Background = glassSheen,
            IsHitTestVisible = false
        });

        // Subtle dark micro earpiece slot tucked near top bezel (replaces harsh floating black dot)
        screenGrid.Children.Add(new Border
        {
            Width = 7,
            Height = 1.6,
            CornerRadius = new CornerRadius(1),
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0x66, 0x00, 0x00, 0x00)),
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Top,
            Margin = new Thickness(0, 2.5, 0, 0)
        });

        // Whisper-fine bottom gesture pill
        screenGrid.Children.Add(new Border
        {
            Width = 10,
            Height = 1.2,
            CornerRadius = new CornerRadius(1),
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(online ? (byte)0xA8 : (byte)0x42, 0xFF, 0xFF, 0xFF)),
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Bottom,
            Margin = new Thickness(0, 0, 0, 2.5)
        });

        // Brushed titanium metallic outer rim gradient (top-left bright specular -> mid satin -> subtle bottom-right glint)
        var rimBrush = new LinearGradientBrush
        {
            StartPoint = new Windows.Foundation.Point(0, 0),
            EndPoint = new Windows.Foundation.Point(1, 1)
        };
        if (online)
        {
            rimBrush.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0xB8, 0xFF, 0xFF, 0xFF), Offset = 0.0 });
            rimBrush.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0x3D, 0xC8, 0xD4, 0xE8), Offset = 0.48 });
            rimBrush.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0x7A, 0xFF, 0xFF, 0xFF), Offset = 1.0 });
        }
        else
        {
            rimBrush.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0x48, 0xFF, 0xFF, 0xFF), Offset = 0.0 });
            rimBrush.GradientStops.Add(new GradientStop { Color = Windows.UI.Color.FromArgb(0x20, 0xFF, 0xFF, 0xFF), Offset = 1.0 });
        }

        // Ultra-thin dark OLED inner glass lip (0.75px) nested inside the brushed titanium rim
        var innerOled = new Border
        {
            CornerRadius = new CornerRadius(6.8),
            Background = screenFallback,
            BorderBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(0xD8, 0x0B, 0x0D, 0x12)),
            BorderThickness = new Thickness(0.75),
            Child = screenGrid
        };

        // Grounding soft shadow halo around the chassis
        var shadowHalo = new Border
        {
            Width = 34.5,
            Height = 65,
            CornerRadius = new CornerRadius(8.8),
            BorderBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(0x42, 0x00, 0x00, 0x00)),
            BorderThickness = new Thickness(1),
            HorizontalAlignment = HorizontalAlignment.Left,
            VerticalAlignment = VerticalAlignment.Center,
            Child = new Border
            {
                CornerRadius = new CornerRadius(8),
                BorderBrush = rimBrush,
                BorderThickness = new Thickness(1.15),
                Child = innerOled
            }
        };

        host.Children.Add(shadowHalo);
        return host;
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
        ClearUnpinnedBtn.Visibility = show ? Visibility.Collapsed : Visibility.Visible;
        SettingsVersionText.Visibility = show ? Visibility.Visible : Visibility.Collapsed;
        var activeBg = new SolidColorBrush(Windows.UI.Color.FromArgb(0x1F, 0xFF, 0xFF, 0xFF));
        var idleBg = new SolidColorBrush(Colors.Transparent);
        ClipboardBtn.Background = show ? idleBg : activeBg;
        SettingsBtn.Background = show ? activeBg : idleBg;
        if (show)
        {
            _lastDevicesSig = "";
            _ = RefreshDevicesAsync();
            _ = RefreshPeerWallpaperAsync();
            _ = RefreshStatusAsync();
        }
        else
        {
            _pairCountdownTimer.Stop();
        }
    }

    private static string FormatPairCode(string? code)
    {
        var c = (code ?? "").Trim();
        if (c.Length == 6) return $"{c[..3]} {c[3..]}";
        return string.IsNullOrEmpty(c) ? "--- ---" : c;
    }

    private void UpdatePairCountdownUi()
    {
        var remainMs = _pairExpiresAtMs - NowMs();
        if (_pairExpiresAtMs <= 0 || remainMs <= 0)
        {
            PairCountdownText.Text = "配对码已过期 · 点击右上角刷新";
            PairCountdownText.Foreground = GetThemeBrush("SystemFillColorCautionBrush");
            PairQrBorder.Opacity = 0.28;
            PairCodeText.Text = "--- ---";
            _pairCountdownTimer.Stop();
            return;
        }
        var totalSec = (int)Math.Ceiling(remainMs / 1000.0);
        var min = totalSec / 60;
        var sec = totalSec % 60;
        PairCountdownText.Text = $"手机扫码免输 IP · 剩余 {min:D2}:{sec:D2}";
        PairCountdownText.Foreground = totalSec <= 30
            ? GetThemeBrush("SystemFillColorCautionBrush")
            : GetThemeBrush("TextFillColorSecondaryBrush");
        PairQrBorder.Opacity = 1.0;
    }

    private async void ShowPairBtn_Click(object sender, RoutedEventArgs e)
    {
        _showPairWhenConnected = !_showPairWhenConnected;
        // Auto-refresh an expired pairing code when user opens the pair section
        if (_showPairWhenConnected && (_pairExpiresAtMs <= NowMs() || string.IsNullOrWhiteSpace(_lastPairUri)))
        {
            _lastPairUri = "";
            try { await _http.PostAsync("/api/pair/refresh", null); } catch { }
        }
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
        [JsonPropertyName("pairExpiresAt")] public long PairExpiresAt { get; set; }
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
