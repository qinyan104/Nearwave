using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Runtime.InteropServices;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;

namespace PhoneSync;

/// <summary>
/// Resolves native Windows Explorer file-type icons via shell32 SHGetFileInfoW.
/// Saves one PNG per extension into %LOCALAPPDATA%\PhoneSync\icon_cache\ so WinUI 3
/// always loads from a stable file URI (no MemoryStream disposal / 0xc000027b crashes).
/// </summary>
internal static class ShellFileIconProvider
{
    private const uint SHGFI_ICON = 0x000000100;
    private const uint SHGFI_LARGEICON = 0x000000000;
    private const uint SHGFI_USEFILEATTRIBUTES = 0x000000010;
    private const uint FILE_ATTRIBUTE_NORMAL = 0x00000080;
    private const uint FILE_ATTRIBUTE_DIRECTORY = 0x00000010;

    private static readonly string CacheDir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "PhoneSync",
        "icon_cache");

    private static readonly Dictionary<string, string?> PathCache = new(StringComparer.OrdinalIgnoreCase);

    public static void ApplyIconAsync(string fileName, bool isFolder, Action<string?> onReady)
    {
        var ext = isFolder ? "_dir" : Path.GetExtension(fileName).TrimStart('.').ToLowerInvariant();
        if (string.IsNullOrEmpty(ext)) ext = "bin";
        if (PathCache.TryGetValue(ext, out var cached))
        {
            onReady(cached);
            return;
        }
        var safeKey = string.Concat(ext.Select(c => Path.GetInvalidFileNameChars().Contains(c) ? '_' : c));
        var pngPath = Path.Combine(CacheDir, $"{safeKey}.png");
        if (File.Exists(pngPath))
        {
            PathCache[ext] = pngPath;
            onReady(pngPath);
            return;
        }
        // Run shell32 SHGetFileInfoW on a background thread so third-party shell handlers
        // never re-enter or crash WinUI 3's UI/STA message loop.
        Task.Run(() =>
        {
            var resolved = GetIconPath(fileName, isFolder);
            onReady(resolved);
        });
    }

    public static string? GetIconPath(string fileName, bool isFolder)
    {
        try
        {
            var ext = isFolder ? "_dir" : Path.GetExtension(fileName).TrimStart('.').ToLowerInvariant();
            if (string.IsNullOrEmpty(ext)) ext = "bin";
            if (PathCache.TryGetValue(ext, out var cached)) return cached;

            Directory.CreateDirectory(CacheDir);
            var safeKey = string.Concat(ext.Select(c => Path.GetInvalidFileNameChars().Contains(c) ? '_' : c));
            var pngPath = Path.Combine(CacheDir, $"{safeKey}.png");

            if (!File.Exists(pngPath))
            {
                var shfi = new SHFILEINFO();
                var lookupName = isFolder ? "folder" : $"placeholder.{ext}";
                var attrs = isFolder ? FILE_ATTRIBUTE_DIRECTORY : FILE_ATTRIBUTE_NORMAL;

                var res = SHGetFileInfoW(
                    lookupName,
                    attrs,
                    ref shfi,
                    (uint)Marshal.SizeOf<SHFILEINFO>(),
                    SHGFI_ICON | SHGFI_LARGEICON | SHGFI_USEFILEATTRIBUTES);

                if (res != IntPtr.Zero && shfi.hIcon != IntPtr.Zero)
                {
                    try
                    {
                        using var icon = Icon.FromHandle(shfi.hIcon);
                        using var bmp = icon.ToBitmap();
                        bmp.Save(pngPath, ImageFormat.Png);
                    }
                    finally
                    {
                        DestroyIcon(shfi.hIcon);
                    }
                }
            }

            var result = File.Exists(pngPath) ? pngPath : null;
            PathCache[ext] = result;
            return result;
        }
        catch (Exception ex)
        {
            try
            {
                File.AppendAllText(Path.Combine(AppContext.BaseDirectory, "crash.log"), $"[{DateTime.Now}] ShellIcon: {ex}\n");
            }
            catch { }
            return null;
        }
    }

    public static ImageSource? GetIcon(string fileName, bool isFolder)
    {
        try
        {
            var pngPath = GetIconPath(fileName, isFolder);
            if (pngPath is null) return null;
            return new BitmapImage(new Uri(pngPath));
        }
        catch (Exception ex)
        {
            try
            {
                File.AppendAllText(Path.Combine(AppContext.BaseDirectory, "crash.log"), $"[{DateTime.Now}] ShellIconImg: {ex}\n");
            }
            catch { }
            return null;
        }
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct SHFILEINFO
    {
        public IntPtr hIcon;
        public int iIcon;
        public uint dwAttributes;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 260)]
        public string szDisplayName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 80)]
        public string szTypeName;
    }

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    private static extern IntPtr SHGetFileInfoW(
        string pszPath,
        uint dwFileAttributes,
        ref SHFILEINFO psfi,
        uint cbFileInfo,
        uint uFlags);

    [DllImport("user32.dll")]
    private static extern bool DestroyIcon(IntPtr hIcon);
}
