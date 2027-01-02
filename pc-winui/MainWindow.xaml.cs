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
    private readonly HttpClient _diagHttp = new() { BaseAddress = new Uri(App.ApiBase), Timeout = TimeSpan.FromSeconds(8) };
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
    private bool _showBackupConfig;
    private bool _pickingFolder;
    private bool _backupRunning;
    private bool _suppressBackupToggles;
    private BackupConfigDto _backupConfig = new();
    private List<RemoteAlbumDto> _cachedBackupAlbums = [];
    private long _backupAlbumsFetchedMs;
    private bool _backupAlbumsLoading;
    private bool _diagRunning;
    private string _lastDiagCopyText = "";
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
                if (_pickingFolder) return;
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
            _diagHttp.Dispose();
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
                        else if (ev == "backup")
                        {
                            DispatcherQueue.TryEnqueue(async () =>
                            {
                                if (_isVisible && _isSettings) await RefreshBackupAsync();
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
            var driveLabel = MountDriveLabel.Text;
            var sig = $"drv:{driveLabel}|" + string.Join(",", devs.Select(d =>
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
                PairedDevicesList.Children.Add(BuildHyperConnectDeviceCard(d, driveLabel));
            }
            if (devs.Any(d => d.Connected))
            {
                _ = RefreshPeerWallpaperAsync();
            }
        }
        catch { }
    }

    private Border BuildHyperConnectDeviceCard(DeviceItemDto d, string mountDrive)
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
            Padding = new Thickness(10, 8, 14, 8)
        };

        var row = new Grid { ColumnSpacing = 12 };
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        row.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

        // Left: Minimalist native Windows 11 Fluent 2 device icon badge
        var deviceVisual = BuildDeviceVisual(d.Platform, online);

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

    private FrameworkElement BuildDeviceVisual(string? platform, bool online)
    {
        var p = (platform ?? "").Trim().ToLowerInvariant();
        bool isPhone = string.IsNullOrEmpty(p) || p.Contains("android") || p.Contains("ios") || p.Contains("phone") || p.Contains("mobile");

        if (isPhone && Phone3DTurntableView.HasAssets())
        {
            return new Phone3DTurntableView(online);
        }

        var assetName = isPhone ? "device_phone_qingxue.png" : "device_laptop.png";
        var assetPath = System.IO.Path.Combine(AppContext.BaseDirectory, "Assets", assetName);

        if (System.IO.File.Exists(assetPath))
        {
            return new Image
            {
                Source = new Microsoft.UI.Xaml.Media.Imaging.BitmapImage
                {
                    DecodePixelHeight = 128,
                    UriSource = new Uri(assetPath)
                },
                Width = 46,
                Height = 58,
                Stretch = Stretch.Uniform,
                Opacity = online ? 1.0 : 0.42,
                VerticalAlignment = VerticalAlignment.Center
            };
        }

        // Fallback minimalist Fluent 2 glyph if asset file is absent
        return new Border
        {
            Width = 40,
            Height = 40,
            CornerRadius = new CornerRadius(10),
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0x14, 0xFF, 0xFF, 0xFF)),
            VerticalAlignment = VerticalAlignment.Center,
            Child = new FontIcon
            {
                Glyph = DeviceGlyph(platform),
                FontSize = 18,
                Foreground = new SolidColorBrush(online
                    ? Windows.UI.Color.FromArgb(0xF2, 0xFF, 0xFF, 0xFF)
                    : Windows.UI.Color.FromArgb(0x88, 0xFF, 0xFF, 0xFF)),
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center
            }
        };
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
            _ = Phone3DTurntableView.ApplyPeerWallpaperAsync(bytes);
        }
        catch { }
    }

    private async Task RefreshBackupAsync()
    {
        try
        {
            var cfg = await _http.GetFromJsonAsync<BackupConfigDto>("/api/backup/config");
            if (cfg is not null)
            {
                cfg.SelectedPaths ??= [];
                _backupConfig = cfg;
                _suppressBackupToggles = true;
                AutoBackupToggle.IsOn = cfg.AutoOnConnect;
                _suppressBackupToggles = false;
                BackupDirBriefText.Text = $"目标：{cfg.TargetDir}";
                BackupTargetDirText.Text = cfg.TargetDir;
                if (_showBackupConfig)
                {
                    SyncBackupAlbumCheckboxesInPlace();
                }
            }
            var st = await _http.GetFromJsonAsync<BackupStatusDto>("/api/backup/status");
            if (st is not null)
            {
                ApplyBackupStatusUi(st);
            }
        }
        catch { }
    }

    private void ApplyBackupStatusUi(BackupStatusDto st)
    {
        _backupRunning = st.State is "scanning" or "running";
        BackupActionBtn.Content = _backupRunning ? "取消" : "立即备份";
        BackupProgressPanel.Visibility = _backupRunning ? Visibility.Visible : Visibility.Collapsed;

        if (st.State == "scanning")
        {
            BackupProgressBar.IsIndeterminate = true;
            BackupProgressDetailText.Text = string.IsNullOrWhiteSpace(st.CurrentFile) ? "正在扫描手机相册..." : st.CurrentFile;
            BackupSummaryText.Text = "正在扫描手机相册清单...";
            BackupSummaryText.Foreground = GetThemeBrush("AccentTextFillColorPrimaryBrush");
        }
        else if (st.State == "running")
        {
            BackupProgressBar.IsIndeterminate = st.TotalBytes <= 0 && st.TotalFiles <= 0;
            double pct = st.TotalBytes > 0
                ? Math.Clamp(st.CopiedBytes * 100.0 / st.TotalBytes, 0, 100)
                : (st.TotalFiles > 0 ? Math.Clamp(st.CopiedFiles * 100.0 / st.TotalFiles, 0, 100) : 0);
            BackupProgressBar.Value = pct;
            var speedStr = st.SpeedBps > 0 ? $" · {FormatBytesSize(st.SpeedBps)}/s" : "";
            var skipStr = st.SkippedFiles > 0 ? $" · 跳过 {st.SkippedFiles}" : "";
            BackupProgressDetailText.Text = $"{st.CurrentFile} ({st.CopiedFiles}/{st.TotalFiles}{speedStr}{skipStr})";
            BackupSummaryText.Text = $"正在备份 {st.CopiedFiles}/{st.TotalFiles} ({pct:F0}%)";
            BackupSummaryText.Foreground = GetThemeBrush("AccentTextFillColorPrimaryBrush");
        }
        else if (st.State == "error")
        {
            BackupSummaryText.Text = string.IsNullOrWhiteSpace(st.Error) ? "备份失败" : $"备份失败：{st.Error}";
            BackupSummaryText.Foreground = GetThemeBrush("SystemFillColorCriticalBrush");
        }
        else if (!string.IsNullOrWhiteSpace(st.LastSummary))
        {
            BackupSummaryText.Text = st.LastSummary;
            BackupSummaryText.Foreground = st.State == "completed"
                ? GetThemeBrush("SystemFillColorSuccessBrush")
                : GetThemeBrush("TextFillColorSecondaryBrush");
        }
        else
        {
            BackupSummaryText.Text = $"已选 {(_backupConfig.SelectedPaths?.Count ?? 0)} 个相册 · 原样目录无损备份";
            BackupSummaryText.Foreground = GetThemeBrush("TextFillColorSecondaryBrush");
        }
    }

    private async void BackupActionBtn_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            if (_backupRunning)
            {
                await _http.PostAsync("/api/backup/cancel", null);
                ShowToast("已请求取消备份");
            }
            else
            {
                using var resp = await _http.PostAsync("/api/backup/start", null);
                if (!resp.IsSuccessStatusCode)
                {
                    var body = await resp.Content.ReadAsStringAsync();
                    ShowToast(body.Contains("离线") ? "手机当前离线，请先连接" : "无法启动备份，请检查配置");
                }
            }
            await RefreshBackupAsync();
        }
        catch
        {
            ShowToast("后台服务未响应");
        }
    }

    private async void OpenBackupDir_Click(object sender, RoutedEventArgs e)
    {
        try { await _http.PostAsync("/api/backup/open", null); } catch { }
    }

    private async void ToggleBackupCfgBtn_Click(object sender, RoutedEventArgs e)
    {
        _showBackupConfig = !_showBackupConfig;
        BackupConfigPanel.Visibility = _showBackupConfig ? Visibility.Visible : Visibility.Collapsed;
        ToggleBackupCfgBtn.Content = _showBackupConfig ? "收起" : "配置";
        if (_showBackupConfig)
        {
            // Render immediately from pre-warmed cache (zero wait / zero flicker) when available.
            if (_cachedBackupAlbums.Count > 0)
            {
                if (BackupAlbumsList.Children.Count == 0 || BackupAlbumsList.Children[0] is not CheckBox)
                {
                    RenderBackupAlbumsList(_cachedBackupAlbums);
                }
                else
                {
                    SyncBackupAlbumCheckboxesInPlace();
                }
                _ = RefreshBackupAsync();
                if (NowMs() - _backupAlbumsFetchedMs > 30_000)
                {
                    _ = PrewarmBackupAlbumsAsync();
                }
            }
            else
            {
                await RefreshBackupAsync();
                await RefreshBackupAlbumsAsync(forceRefresh: false);
            }
        }
    }

    private async Task PrewarmBackupAlbumsAsync()
    {
        if (_backupAlbumsLoading) return;
        if (_cachedBackupAlbums.Count > 0 && NowMs() - _backupAlbumsFetchedMs < 30_000) return;
        _backupAlbumsLoading = true;
        try
        {
            var albums = await _diagHttp.GetFromJsonAsync<List<RemoteAlbumDto>>("/api/backup/albums") ?? [];
            if (albums.Count > 0)
            {
                _cachedBackupAlbums = albums;
                _backupAlbumsFetchedMs = NowMs();
                if (_showBackupConfig)
                {
                    RenderBackupAlbumsList(albums);
                }
            }
        }
        catch { }
        finally
        {
            _backupAlbumsLoading = false;
        }
    }

    private async void RefreshBackupAlbums_Click(object sender, RoutedEventArgs e)
    {
        int count = await RefreshBackupAlbumsAsync(forceRefresh: true);
        ShowToast(count > 0 ? $"已刷新 {count} 个手机相册" : "未获取到手机相册");
    }

    private void SyncBackupAlbumCheckboxesInPlace()
    {
        var selectedSet = new HashSet<string>(_backupConfig.SelectedPaths ?? [], StringComparer.OrdinalIgnoreCase);
        var rendered = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var child in BackupAlbumsList.Children)
        {
            if (child is CheckBox cb && cb.Tag is string relPath)
            {
                rendered.Add(relPath);
                bool shouldCheck = selectedSet.Contains(relPath);
                if (cb.IsChecked != shouldCheck)
                {
                    cb.IsChecked = shouldCheck;
                }
            }
        }
        // If phone added a new custom path not yet in the list, refresh the full list.
        if (rendered.Count > 0 && selectedSet.Any(p => !rendered.Contains(p)))
        {
            RenderBackupAlbumsList(_cachedBackupAlbums);
        }
    }

    private async Task<int> RefreshBackupAlbumsAsync(bool forceRefresh = false)
    {
        if (_cachedBackupAlbums.Count == 0 || forceRefresh)
        {
            if (BackupAlbumsList.Children.Count == 0)
            {
                BackupAlbumsList.Children.Add(new TextBlock
                {
                    Text = "正在读取手机相册列表...",
                    Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                    Foreground = GetThemeBrush("TextFillColorSecondaryBrush")
                });
            }
        }

        List<RemoteAlbumDto> albums = [];
        try
        {
            var url = forceRefresh ? "/api/backup/albums?refresh=1" : "/api/backup/albums";
            albums = await _diagHttp.GetFromJsonAsync<List<RemoteAlbumDto>>(url) ?? [];
            if (albums.Count > 0)
            {
                _cachedBackupAlbums = albums;
                _backupAlbumsFetchedMs = NowMs();
            }
        }
        catch { }

        if (albums.Count == 0 && _cachedBackupAlbums.Count > 0)
        {
            albums = _cachedBackupAlbums;
        }
        return RenderBackupAlbumsList(albums);
    }

    private int RenderBackupAlbumsList(List<RemoteAlbumDto> sourceAlbums)
    {
        var albums = new List<RemoteAlbumDto>(sourceAlbums);
        var currentPaths = _backupConfig.SelectedPaths ?? [];
        var selectedSet = new HashSet<string>(currentPaths, StringComparer.OrdinalIgnoreCase);
        // Ensure any previously selected path (e.g. custom folder or while phone offline) stays visible.
        foreach (var p in currentPaths)
        {
            if (!albums.Any(a => string.Equals(a.RelPath, p, StringComparison.OrdinalIgnoreCase)))
            {
                albums.Add(new RemoteAlbumDto { Name = p, RelPath = p });
            }
        }

        BackupAlbumsList.Children.Clear();
        if (albums.Count == 0)
        {
            BackupAlbumsList.Children.Add(new TextBlock
            {
                Text = "手机离线或未检测到相册，请连接手机后点击「刷新相册」",
                Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                Foreground = GetThemeBrush("TextFillColorSecondaryBrush"),
                TextWrapping = TextWrapping.Wrap
            });
            return 0;
        }

        foreach (var a in albums)
        {
            var meta = (a.PhotoCount + a.VideoCount) > 0
                ? $"{a.RelPath} · {a.PhotoCount + a.VideoCount} 项 · {FormatBytesSize(a.TotalBytes)}"
                : a.RelPath;
            var cb = new CheckBox
            {
                IsChecked = selectedSet.Contains(a.RelPath),
                Tag = a.RelPath,
                MinHeight = 28,
                Padding = new Thickness(6, 2, 0, 2),
                Content = new StackPanel
                {
                    Spacing = 0,
                    Children =
                    {
                        new TextBlock
                        {
                            Text = a.Name,
                            Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                            FontWeight = Microsoft.UI.Text.FontWeights.SemiBold
                        },
                        new TextBlock
                        {
                            Text = meta,
                            Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                            Foreground = GetThemeBrush("TextFillColorSecondaryBrush"),
                            FontSize = 11
                        }
                    }
                }
            };
            cb.Click += async (s, _) =>
            {
                if (s is not CheckBox box || box.Tag is not string relPath) return;
                var list = new List<string>(_backupConfig.SelectedPaths ?? []);
                list.RemoveAll(x => string.Equals(x, relPath, StringComparison.OrdinalIgnoreCase));
                if (box.IsChecked == true) list.Add(relPath);
                _backupConfig.SelectedPaths = list; // optimistic update for rapid clicks
                await SaveBackupConfigAsync(selectedPaths: list);
            };
            BackupAlbumsList.Children.Add(cb);
        }
        return albums.Count;
    }

    private async void PickBackupDir_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            _pickingFolder = true;
            var picker = new Windows.Storage.Pickers.FolderPicker();
            picker.FileTypeFilter.Add("*");
            InitializeWithWindow.Initialize(picker, _hwnd);
            var folder = await picker.PickSingleFolderAsync();
            if (folder is not null && !string.IsNullOrWhiteSpace(folder.Path))
            {
                await SaveBackupConfigAsync(targetDir: folder.Path);
                ShowToast("已更新备份目录");
            }
        }
        catch
        {
            ShowToast("打开目录选择器失败");
        }
        finally
        {
            _pickingFolder = false;
        }
    }

    private async void AutoBackupToggle_Toggled(object sender, RoutedEventArgs e)
    {
        if (_suppressBackupToggles) return;
        _backupConfig.AutoOnConnect = AutoBackupToggle.IsOn;
        await SaveBackupConfigAsync(autoOnConnect: AutoBackupToggle.IsOn);
    }

    private async Task SaveBackupConfigAsync(string? targetDir = null, List<string>? selectedPaths = null, bool? autoOnConnect = null)
    {
        try
        {
            // Send only the changed field(s) so toggling AutoOnConnect or changing TargetDir
            // can never overwrite SelectedPaths with a stale/unloaded list.
            var payload = new Dictionary<string, object>();
            if (targetDir is not null) payload["targetDir"] = targetDir;
            if (selectedPaths is not null) payload["selectedPaths"] = selectedPaths;
            if (autoOnConnect is not null) payload["autoOnConnect"] = autoOnConnect.Value;
            if (payload.Count == 0) return;

            using var resp = await _http.PostAsJsonAsync("/api/backup/config", payload);
            if (resp.IsSuccessStatusCode)
            {
                var updated = await resp.Content.ReadFromJsonAsync<BackupConfigDto>();
                if (updated is not null)
                {
                    updated.SelectedPaths ??= [];
                    _backupConfig = updated;
                    BackupDirBriefText.Text = $"目标：{updated.TargetDir}";
                    BackupTargetDirText.Text = updated.TargetDir;
                    if (!_backupRunning)
                    {
                        BackupSummaryText.Text = $"已选 {updated.SelectedPaths.Count} 个相册 · 原样目录无损备份";
                    }
                }
            }
        }
        catch { }
    }

    private static string FormatBytesSize(long bytes)
    {
        if (bytes < 1024) return $"{bytes} B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return $"{kb:F1} KB";
        double mb = kb / 1024.0;
        if (mb < 1024) return $"{mb:F1} MB";
        return $"{mb / 1024.0:F2} GB";
    }

    private async void RunDiagBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_diagRunning) return;
        _diagRunning = true;
        RunDiagBtn.IsEnabled = false;
        RunDiagBtn.Content = "检测中...";
        DiagSummaryText.Text = "正在检测网卡、TUN 代理、防火墙与手机链路...";
        DiagSummaryText.Foreground = GetThemeBrush("TextFillColorSecondaryBrush");
        DiagResultsPanel.Visibility = Visibility.Visible;
        DiagResultsPanel.Children.Clear();
        DiagResultsPanel.Children.Add(new TextBlock
        {
            Text = "正在执行 7 项局域网链路体检，请稍候...",
            Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
            Foreground = GetThemeBrush("TextFillColorSecondaryBrush")
        });

        try
        {
            var report = await _diagHttp.GetFromJsonAsync<DiagReportDto>("/api/diagnostics");
            if (report is null)
            {
                DiagSummaryText.Text = "体检接口返回空结果";
                DiagResultsPanel.Children.Clear();
                return;
            }
            RenderDiagReport(report);
        }
        catch (Exception ex)
        {
            DiagSummaryText.Text = "体检失败：后台服务未响应";
            DiagSummaryText.Foreground = GetThemeBrush("SystemFillColorCriticalBrush");
            DiagResultsPanel.Children.Clear();
            DiagResultsPanel.Children.Add(new TextBlock
            {
                Text = ex.Message,
                Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                Foreground = GetThemeBrush("TextFillColorSecondaryBrush"),
                TextWrapping = TextWrapping.Wrap
            });
        }
        finally
        {
            _diagRunning = false;
            RunDiagBtn.IsEnabled = true;
            RunDiagBtn.Content = "重测";
        }
    }

    private void RenderDiagReport(DiagReportDto report)
    {
        DiagSummaryText.Text = $"{report.Summary}（{report.DurationMs} ms）";
        DiagSummaryText.Foreground = report.Overall switch
        {
            "error" => GetThemeBrush("SystemFillColorCriticalBrush"),
            "warn" => GetThemeBrush("SystemFillColorCautionBrush"),
            _ => GetThemeBrush("SystemFillColorSuccessBrush")
        };

        var sb = new System.Text.StringBuilder();
        sb.AppendLine($"Nearwave 网络体检 [{report.Overall.ToUpperInvariant()}] ({report.DurationMs} ms) — {report.Summary}");

        DiagResultsPanel.Children.Clear();
        foreach (var chk in report.Checks)
        {
            sb.AppendLine($"[{chk.Status.ToUpperInvariant()}] {chk.Title}: {chk.Detail}");
            if (!string.IsNullOrWhiteSpace(chk.Suggestion))
            {
                sb.AppendLine($"  建议: {chk.Suggestion}");
            }

            var dotBrush = chk.Status switch
            {
                "error" => GetThemeBrush("SystemFillColorCriticalBrush"),
                "warn" => GetThemeBrush("SystemFillColorCautionBrush"),
                _ => GetThemeBrush("SystemFillColorSuccessBrush")
            };

            var itemBox = new StackPanel { Spacing = 2 };
            var header = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
            header.Children.Add(new Microsoft.UI.Xaml.Shapes.Ellipse
            {
                Width = 6,
                Height = 6,
                Fill = dotBrush,
                VerticalAlignment = VerticalAlignment.Center
            });
            header.Children.Add(new TextBlock
            {
                Text = chk.Title,
                Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                Foreground = GetThemeBrush("TextFillColorPrimaryBrush"),
                VerticalAlignment = VerticalAlignment.Center
            });
            itemBox.Children.Add(header);

            itemBox.Children.Add(new TextBlock
            {
                Text = chk.Detail,
                Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                Foreground = GetThemeBrush("TextFillColorSecondaryBrush"),
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(12, 0, 0, 0)
            });

            if (!string.IsNullOrWhiteSpace(chk.Suggestion))
            {
                itemBox.Children.Add(new Border
                {
                    Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0x16, 0xFF, 0xB9, 0x00)),
                    BorderBrush = new SolidColorBrush(Windows.UI.Color.FromArgb(0x28, 0xFF, 0xB9, 0x00)),
                    BorderThickness = new Thickness(1),
                    CornerRadius = new CornerRadius(6),
                    Padding = new Thickness(8, 4, 8, 4),
                    Margin = new Thickness(12, 2, 0, 0),
                    Child = new TextBlock
                    {
                        Text = "建议：" + chk.Suggestion,
                        Style = (Style)Application.Current.Resources["CaptionTextBlockStyle"],
                        Foreground = GetThemeBrush("TextFillColorPrimaryBrush"),
                        TextWrapping = TextWrapping.Wrap
                    }
                });
            }
            DiagResultsPanel.Children.Add(itemBox);
        }

        _lastDiagCopyText = sb.ToString().TrimEnd();
        var actionRow = new StackPanel
        {
            Orientation = Orientation.Horizontal,
            Spacing = 8,
            Margin = new Thickness(12, 4, 0, 0)
        };
        var copyBtn = new Button
        {
            Content = "复制体检报告",
            Background = new SolidColorBrush(Windows.UI.Color.FromArgb(0x12, 0xFF, 0xFF, 0xFF)),
            BorderThickness = new Thickness(0),
            CornerRadius = new CornerRadius(6),
            Padding = new Thickness(10, 4, 10, 4),
            FontSize = 11.5
        };
        copyBtn.Click += (_, _) =>
        {
            if (string.IsNullOrWhiteSpace(_lastDiagCopyText)) return;
            var pkg = new Windows.ApplicationModel.DataTransfer.DataPackage();
            pkg.SetText(_lastDiagCopyText);
            Windows.ApplicationModel.DataTransfer.Clipboard.SetContent(pkg);
            ShowToast("已复制体检报告");
        };
        var hideBtn = new Button
        {
            Content = "收起",
            Background = new SolidColorBrush(Colors.Transparent),
            BorderThickness = new Thickness(0),
            CornerRadius = new CornerRadius(6),
            Padding = new Thickness(8, 4, 8, 4),
            FontSize = 11.5,
            Foreground = GetThemeBrush("TextFillColorSecondaryBrush")
        };
        hideBtn.Click += (_, _) => DiagResultsPanel.Visibility = Visibility.Collapsed;
        actionRow.Children.Add(copyBtn);
        actionRow.Children.Add(hideBtn);
        DiagResultsPanel.Children.Add(actionRow);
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
        "photo_backup" => string.IsNullOrWhiteSpace(detail) ? "相册增量备份完成" : $"相册备份：{detail}",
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
            _ = RefreshStatusAsync();
            _ = RefreshBackupAsync();
            _ = PrewarmBackupAlbumsAsync();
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

    private sealed class DiagReportDto
    {
        [JsonPropertyName("generatedAt")] public long GeneratedAt { get; set; }
        [JsonPropertyName("durationMs")] public long DurationMs { get; set; }
        [JsonPropertyName("overall")] public string Overall { get; set; } = "ok";
        [JsonPropertyName("summary")] public string Summary { get; set; } = "";
        [JsonPropertyName("checks")] public List<DiagCheckDto> Checks { get; set; } = [];
    }

    private sealed class DiagCheckDto
    {
        [JsonPropertyName("id")] public string ID { get; set; } = "";
        [JsonPropertyName("title")] public string Title { get; set; } = "";
        [JsonPropertyName("status")] public string Status { get; set; } = "ok";
        [JsonPropertyName("detail")] public string Detail { get; set; } = "";
        [JsonPropertyName("suggestion")] public string Suggestion { get; set; } = "";
    }

    private sealed class BackupConfigDto
    {
        [JsonPropertyName("targetDir")] public string TargetDir { get; set; } = "";
        [JsonPropertyName("selectedPaths")] public List<string> SelectedPaths { get; set; } = [];
        [JsonPropertyName("autoOnConnect")] public bool AutoOnConnect { get; set; }
    }

    private sealed class BackupStatusDto
    {
        [JsonPropertyName("state")] public string State { get; set; } = "idle";
        [JsonPropertyName("currentFile")] public string CurrentFile { get; set; } = "";
        [JsonPropertyName("totalFiles")] public int TotalFiles { get; set; }
        [JsonPropertyName("copiedFiles")] public int CopiedFiles { get; set; }
        [JsonPropertyName("skippedFiles")] public int SkippedFiles { get; set; }
        [JsonPropertyName("failedFiles")] public int FailedFiles { get; set; }
        [JsonPropertyName("totalBytes")] public long TotalBytes { get; set; }
        [JsonPropertyName("copiedBytes")] public long CopiedBytes { get; set; }
        [JsonPropertyName("speedBps")] public long SpeedBps { get; set; }
        [JsonPropertyName("lastSummary")] public string LastSummary { get; set; } = "";
        [JsonPropertyName("error")] public string Error { get; set; } = "";
    }

    private sealed class RemoteAlbumDto
    {
        [JsonPropertyName("name")] public string Name { get; set; } = "";
        [JsonPropertyName("rel_path")] public string RelPath { get; set; } = "";
        [JsonPropertyName("photo_count")] public int PhotoCount { get; set; }
        [JsonPropertyName("video_count")] public int VideoCount { get; set; }
        [JsonPropertyName("total_bytes")] public long TotalBytes { get; set; }
    }
}
