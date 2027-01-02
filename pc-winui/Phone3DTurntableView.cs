using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.Security.Cryptography;
using Microsoft.UI;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;

namespace PhoneSync;

/// <summary>
/// Ultra-lightweight pseudo-3D 360-degree turntable for Redmi K60 Youmang.
/// - Manual 360° drag with smooth inertial coasting (no unsolicited hover auto-spin).
/// - Double-tap resets smoothly to the iconic Youmang 3/4 back hero angle.
/// - Remembers the user's chosen resting angle across card refreshes.
/// - Dynamically composites the phone's real live wallpaper (peer_wallpaper.jpg) onto
///   all front-facing 3D frames via pre-baked UV maps, with disk caching & zero idle CPU.
/// </summary>
public sealed class Phone3DTurntableView : Grid
{
    public const int FrameCount = 120;
    private const int HeroFrame = 0;       // Iconic 3/4 Youmang jade glass back + K60 Deco
    private const int FrontHeroFrame = 60; // Iconic 3/4 front screen angle
    private const int FramePixelSize = 192;

    private static readonly object _cacheLock = new();
    private static readonly BitmapImage?[] _frames = new BitmapImage?[FrameCount];
    private static readonly List<WeakReference<Phone3DTurntableView>> _instances = [];
    private static string? _activeWallpaperDir;
    private static string? _activeWallpaperHash;
    private static double _savedFramePos = HeroFrame;

    private readonly Microsoft.UI.Xaml.Controls.Image _image;
    private readonly Stopwatch _clock = new();

    private bool _animating;
    private double _lastTickSec;
    private double _framePos;
    private double _velocityFps;
    private double? _snapTarget;
    private bool _isDragging;
    private double _lastPointerX;
    private double _lastMoveSec;

    private static string BaseAssetDir =>
        System.IO.Path.Combine(AppContext.BaseDirectory, "Assets", "k60_youmang");

    public static bool HasAssets() =>
        System.IO.File.Exists(System.IO.Path.Combine(BaseAssetDir, "frame_000.png"));

    private static string ResolveFramePath(int index)
    {
        var fileName = $"frame_{index:D3}.png";
        var wpDir = _activeWallpaperDir;
        if (!string.IsNullOrEmpty(wpDir))
        {
            var custom = System.IO.Path.Combine(wpDir, fileName);
            if (System.IO.File.Exists(custom))
                return custom;
        }
        return System.IO.Path.Combine(BaseAssetDir, fileName);
    }

    private static BitmapImage GetFrame(int index)
    {
        index = ((index % FrameCount) + FrameCount) % FrameCount;
        lock (_cacheLock)
        {
            var existing = _frames[index];
            if (existing is not null)
                return existing;

            var bmp = new BitmapImage
            {
                DecodePixelHeight = FramePixelSize,
                CreateOptions = BitmapCreateOptions.IgnoreImageCache,
                UriSource = new Uri(ResolveFramePath(index))
            };
            _frames[index] = bmp;
            return bmp;
        }
    }

    private static void EnsureAllFramesLoaded()
    {
        lock (_cacheLock)
        {
            for (int i = 0; i < FrameCount; i++)
            {
                if (_frames[i] is not null) continue;
                _frames[i] = new BitmapImage
                {
                    DecodePixelHeight = FramePixelSize,
                    CreateOptions = BitmapCreateOptions.IgnoreImageCache,
                    UriSource = new Uri(ResolveFramePath(i))
                };
            }
        }
    }

    /// <summary>
    /// Composites the peer phone's live wallpaper onto all front-facing UV frames on a background thread
    /// and hot-swaps active views seamlessly. Cached on disk by wallpaper hash so subsequent launches are instant.
    /// </summary>
    public static async Task ApplyPeerWallpaperAsync(byte[] wallpaperBytes)
    {
        if (wallpaperBytes is null || wallpaperBytes.Length == 0 || !HasAssets())
            return;

        var hash = Convert.ToHexString(SHA256.HashData(wallpaperBytes))[..16].ToLowerInvariant();
        if (string.Equals(hash, _activeWallpaperHash, StringComparison.Ordinal))
            return;

        var cacheRoot = System.IO.Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "PhoneSync", "k60_wp_cache");
        var targetDir = System.IO.Path.Combine(cacheRoot, hash);
        var readyFlag = System.IO.Path.Combine(targetDir, ".ready_v1");

        bool ok = await Task.Run(() =>
        {
            try
            {
                if (!System.IO.File.Exists(readyFlag))
                {
                    System.IO.Directory.CreateDirectory(targetDir);
                    CompositeAllFrontFrames(wallpaperBytes, targetDir);
                    System.IO.File.WriteAllText(readyFlag, hash);

                    // Clean up stale old wallpaper caches
                    if (System.IO.Directory.Exists(cacheRoot))
                    {
                        foreach (var dir in System.IO.Directory.GetDirectories(cacheRoot))
                        {
                            if (!string.Equals(dir, targetDir, StringComparison.OrdinalIgnoreCase))
                            {
                                try { System.IO.Directory.Delete(dir, recursive: true); } catch { }
                            }
                        }
                    }
                }
                return true;
            }
            catch
            {
                return false;
            }
        });

        if (!ok) return;

        // Swap active wallpaper directory and invalidate only front-facing frames that have custom composites
        List<Phone3DTurntableView> liveViews = [];
        lock (_cacheLock)
        {
            _activeWallpaperHash = hash;
            _activeWallpaperDir = targetDir;
            for (int i = 0; i < FrameCount; i++)
            {
                if (System.IO.File.Exists(System.IO.Path.Combine(targetDir, $"frame_{i:D3}.png")))
                {
                    _frames[i] = null;
                }
            }
            for (int i = _instances.Count - 1; i >= 0; i--)
            {
                if (_instances[i].TryGetTarget(out var view))
                    liveViews.Add(view);
                else
                    _instances.RemoveAt(i);
            }
        }

        foreach (var view in liveViews)
        {
            view.DispatcherQueue.TryEnqueue(view.RefreshCurrentImage);
        }
    }

    private static unsafe void CompositeAllFrontFrames(byte[] wallpaperBytes, string outDir)
    {
        using var wpStream = new System.IO.MemoryStream(wallpaperBytes);
        using var wpSrc = new Bitmap(wpStream);
        using var wpBmp = new Bitmap(wpSrc.Width, wpSrc.Height, PixelFormat.Format32bppArgb);
        using (var g = Graphics.FromImage(wpBmp))
        {
            g.DrawImage(wpSrc, 0, 0, wpSrc.Width, wpSrc.Height);
        }

        int wpW = wpBmp.Width;
        int wpH = wpBmp.Height;
        var wpData = wpBmp.LockBits(new Rectangle(0, 0, wpW, wpH), ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
        try
        {
            byte* wpPtr = (byte*)wpData.Scan0;
            int wpStride = wpData.Stride;

            // Aspect-fill (cover) transform to match K60 display aspect (7.14 / 15.80)
            double scrAspect = 7.14 / 15.80;
            double wpAspect = (double)wpW / wpH;
            double uScale = 1.0, vScale = 1.0;
            if (wpAspect > scrAspect)
                uScale = scrAspect / wpAspect;
            else
                vScale = wpAspect / scrAspect;

            var assetDir = BaseAssetDir;
            for (int idx = 0; idx < FrameCount; idx++)
            {
                var uvPath = System.IO.Path.Combine(assetDir, $"uv_{idx:D3}.png");
                if (!System.IO.File.Exists(uvPath))
                    continue;

                var basePath = System.IO.Path.Combine(assetDir, $"frame_{idx:D3}.png");
                using var baseBmp = new Bitmap(basePath);
                using var uvBmp = new Bitmap(uvPath);

                int w = baseBmp.Width;
                int h = baseBmp.Height;
                var bData = baseBmp.LockBits(new Rectangle(0, 0, w, h), ImageLockMode.ReadWrite, PixelFormat.Format32bppArgb);
                var uData = uvBmp.LockBits(new Rectangle(0, 0, w, h), ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
                try
                {
                    byte* bBase = (byte*)bData.Scan0;
                    byte* uBase = (byte*)uData.Scan0;
                    int bStride = bData.Stride;
                    int uStride = uData.Stride;

                    for (int y = 0; y < h; y++)
                    {
                        byte* bRow = bBase + y * bStride;
                        byte* uRow = uBase + y * uStride;
                        for (int x = 0; x < w; x++)
                        {
                            int off = x * 4;
                            // Format32bppArgb in little-endian memory is [B, G, R, A]
                            byte alpha = uRow[off + 3];
                            if (alpha == 0) continue;

                            // Prevent any subpixel spill outside the opaque phone bezel
                            byte baseAlpha = bRow[off + 3];
                            if (baseAlpha < 215) continue;

                            double u = (uRow[off + 2] / 255.0 - 0.5) * uScale + 0.5;
                            double v = (uRow[off + 1] / 255.0 - 0.5) * vScale + 0.5;
                            double sheen = uRow[off + 0] * 0.85;

                            double fx = Math.Clamp(u * (wpW - 1), 0.0, wpW - 1.001);
                            double fy = Math.Clamp(v * (wpH - 1), 0.0, wpH - 1.001);
                            int x0 = (int)fx;
                            int y0 = (int)fy;
                            double tx = fx - x0;
                            double ty = fy - y0;

                            byte* p00 = wpPtr + y0 * wpStride + x0 * 4;
                            byte* p10 = p00 + 4;
                            byte* p01 = p00 + wpStride;
                            byte* p11 = p01 + 4;

                            double w00 = (1 - tx) * (1 - ty);
                            double w10 = tx * (1 - ty);
                            double w01 = (1 - tx) * ty;
                            double w11 = tx * ty;

                            double wb = p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11;
                            double wg = p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11;
                            double wr = p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11;

                            wb = Math.Min(255.0, wb * 0.96 + sheen);
                            wg = Math.Min(255.0, wg * 0.96 + sheen);
                            wr = Math.Min(255.0, wr * 0.96 + sheen);

                            double t = alpha / 255.0;
                            double inv = 1.0 - t;
                            bRow[off + 0] = (byte)(bRow[off + 0] * inv + wb * t);
                            bRow[off + 1] = (byte)(bRow[off + 1] * inv + wg * t);
                            bRow[off + 2] = (byte)(bRow[off + 2] * inv + wr * t);
                        }
                    }
                }
                finally
                {
                    baseBmp.UnlockBits(bData);
                    uvBmp.UnlockBits(uData);
                }

                var destPath = System.IO.Path.Combine(outDir, $"frame_{idx:D3}.png");
                baseBmp.Save(destPath, ImageFormat.Png);
            }
        }
        finally
        {
            wpBmp.UnlockBits(wpData);
        }
    }

    public Phone3DTurntableView(bool online)
    {
        _framePos = _savedFramePos;

        Width = 74;
        Height = 92;
        VerticalAlignment = VerticalAlignment.Center;
        HorizontalAlignment = HorizontalAlignment.Center;
        Background = new SolidColorBrush(Colors.Transparent);
        Opacity = online ? 1.0 : 0.45;

        int initialIdx = (int)Math.Round(_framePos) % FrameCount;
        _image = new Microsoft.UI.Xaml.Controls.Image
        {
            Source = GetFrame(initialIdx),
            Stretch = Stretch.Uniform,
            HorizontalAlignment = HorizontalAlignment.Center,
            VerticalAlignment = VerticalAlignment.Center,
            IsHitTestVisible = false
        };
        Children.Add(_image);

        ToolTipService.SetToolTip(this, "Redmi K60 · 幽芒\n左右拖动 360° 查看 · 双击翻转正背面");

        PointerPressed += OnPointerPressed;
        PointerMoved += OnPointerMoved;
        PointerReleased += OnPointerReleased;
        PointerCanceled += OnPointerCanceled;
        PointerCaptureLost += OnPointerCanceled;
        DoubleTapped += OnDoubleTapped;
        Unloaded += OnUnloaded;

        lock (_cacheLock)
        {
            _instances.Add(new WeakReference<Phone3DTurntableView>(this));
        }

        // Kick off cached local peer_wallpaper.jpg if present on disk and not yet applied
        if (_activeWallpaperHash is null)
        {
            var localWp = System.IO.Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "PhoneSync", "peer_wallpaper.jpg");
            if (System.IO.File.Exists(localWp))
            {
                _ = Task.Run(async () =>
                {
                    try
                    {
                        var bytes = await System.IO.File.ReadAllBytesAsync(localWp);
                        await ApplyPeerWallpaperAsync(bytes);
                    }
                    catch { }
                });
            }
        }
    }

    private void RefreshCurrentImage()
    {
        int idx = ((int)Math.Round(_framePos) % FrameCount + FrameCount) % FrameCount;
        _image.Source = GetFrame(idx);
    }

    private void StartAnimation()
    {
        if (_animating) return;
        EnsureAllFramesLoaded();
        _clock.Restart();
        _lastTickSec = 0;
        _animating = true;
        CompositionTarget.Rendering += OnRenderFrame;
    }

    private void StopAnimation()
    {
        if (!_animating) return;
        _animating = false;
        CompositionTarget.Rendering -= OnRenderFrame;
        _clock.Stop();
    }

    private void OnUnloaded(object sender, RoutedEventArgs e)
    {
        StopAnimation();
    }

    private void OnDoubleTapped(object sender, DoubleTappedRoutedEventArgs e)
    {
        // Convenient double-tap: smoothly flip between Youmang Back Hero and Live-Wallpaper Front Hero
        _velocityFps = 0;
        double distBack = Math.Abs(ShortestAngleDelta(_framePos, HeroFrame));
        _snapTarget = distBack < 24 ? FrontHeroFrame : HeroFrame;
        StartAnimation();
        e.Handled = true;
    }

    private void OnPointerPressed(object sender, PointerRoutedEventArgs e)
    {
        var pt = e.GetCurrentPoint(this);
        if (!pt.Properties.IsLeftButtonPressed)
            return;

        EnsureAllFramesLoaded();
        _isDragging = true;
        _lastPointerX = pt.Position.X;
        if (!_clock.IsRunning) _clock.Restart();
        _lastMoveSec = _clock.Elapsed.TotalSeconds;
        _velocityFps = 0;
        _snapTarget = null;
        CapturePointer(e.Pointer);
        e.Handled = true;
    }

    private void OnPointerMoved(object sender, PointerRoutedEventArgs e)
    {
        if (!_isDragging)
            return;

        var nowSec = _clock.Elapsed.TotalSeconds;
        var dt = Math.Max(nowSec - _lastMoveSec, 0.004);
        _lastMoveSec = nowSec;

        var x = e.GetCurrentPoint(this).Position.X;
        var dx = x - _lastPointerX;
        _lastPointerX = x;

        // ~125px horizontal drag spans a full 360° (120 frames)
        double deltaFrames = dx * (FrameCount / 125.0);
        double instantFps = deltaFrames / dt;
        _velocityFps = _velocityFps * 0.4 + instantFps * 0.6;

        SetFrame(_framePos + deltaFrames);
        e.Handled = true;
    }

    private void OnPointerReleased(object sender, PointerRoutedEventArgs e)
    {
        if (!_isDragging)
            return;

        _isDragging = false;
        ReleasePointerCapture(e.Pointer);
        e.Handled = true;

        // Coast smoothly to rest at the user's chosen angle (no auto-spin, no forced snap-back)
        _velocityFps = Math.Clamp(_velocityFps, -150.0, 150.0);
        if (Math.Abs(_velocityFps) > 2.0)
        {
            StartAnimation();
        }
        else
        {
            _velocityFps = 0;
            StopAnimation();
        }
    }

    private void OnPointerCanceled(object sender, PointerRoutedEventArgs e)
    {
        if (!_isDragging) return;
        _isDragging = false;
        _velocityFps = 0;
        StopAnimation();
    }

    private void OnRenderFrame(object? sender, object e)
    {
        double nowSec = _clock.Elapsed.TotalSeconds;
        double dt = Math.Clamp(nowSec - _lastTickSec, 0.001, 0.05);
        _lastTickSec = nowSec;

        if (_isDragging)
            return;

        // 1. Frame-rate independent inertial coasting after drag
        if (Math.Abs(_velocityFps) > 1.2)
        {
            SetFrame(_framePos + _velocityFps * dt);
            _velocityFps *= Math.Exp(-6.0 * dt);
            return;
        }
        _velocityFps = 0;

        // 2. Smooth ease-out flip when user double-taps
        if (_snapTarget is double target)
        {
            double diff = ShortestAngleDelta(_framePos, target);
            if (Math.Abs(diff) < 0.15)
            {
                SetFrame(target);
                _snapTarget = null;
                StopAnimation();
            }
            else
            {
                double step = diff * (1.0 - Math.Exp(-9.0 * dt));
                SetFrame(_framePos + step);
            }
            return;
        }

        StopAnimation();
    }

    private void SetFrame(double pos)
    {
        pos %= FrameCount;
        if (pos < 0) pos += FrameCount;
        _framePos = pos;
        _savedFramePos = pos;

        int idx = (int)Math.Round(_framePos) % FrameCount;
        var bmp = GetFrame(idx);
        if (!ReferenceEquals(_image.Source, bmp))
        {
            _image.Source = bmp;
        }
    }

    private static double ShortestAngleDelta(double from, double to)
    {
        double diff = (to - from) % FrameCount;
        if (diff > FrameCount / 2.0) diff -= FrameCount;
        if (diff < -FrameCount / 2.0) diff += FrameCount;
        return diff;
    }
}
