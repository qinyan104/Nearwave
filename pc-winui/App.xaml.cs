using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Threading;
using Microsoft.UI.Xaml;

namespace PhoneSync;

public partial class App : Application
{
    public const string ApiBase = "http://127.0.0.1:48195";
    private static Mutex? _singleInstance;
    private MainWindow? _window;
    private Process? _backendProc;

    public App()
    {
        InitializeComponent();
        UnhandledException += (_, e) =>
        {
            File.AppendAllText(Path.Combine(AppContext.BaseDirectory, "crash.log"), $"[{DateTime.Now}] UI: {e.Message}\n{e.Exception}\n\n");
        };
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
        {
            File.AppendAllText(Path.Combine(AppContext.BaseDirectory, "crash.log"), $"[{DateTime.Now}] DOMAIN: {e.ExceptionObject}\n\n");
        };
        TaskScheduler.UnobservedTaskException += (_, e) =>
        {
            File.AppendAllText(Path.Combine(AppContext.BaseDirectory, "crash.log"), $"[{DateTime.Now}] TASK: {e.Exception}\n\n");
        };
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        try
        {
            _singleInstance = new Mutex(true, "Global\\PhoneSyncWinUI_SingleInstance", out bool createdNew);
            if (!createdNew)
            {
                Exit();
                return;
            }

            EnsureBackendRunning();
            _window = new MainWindow(ShutdownAll);
            // Stay hidden in system tray on launch (never flash on screen).
            _window.InitializeHidden();
        }
        catch (Exception ex)
        {
            File.AppendAllText(Path.Combine(AppContext.BaseDirectory, "crash.log"), $"[{DateTime.Now}] OnLaunched: {ex}\n\n");
            throw;
        }
    }

    private void EnsureBackendRunning()
    {
        if (IsBackendAlive()) return;
        Thread.Sleep(250);
        if (IsBackendAlive()) return;

        var exeDir = AppContext.BaseDirectory;
        string[] candidates =
        [
            Path.Combine(exeDir, "phonesync-core.exe"),
            Path.GetFullPath(Path.Combine(exeDir, "..", "..", "..", "..", "..", "pc", "phonesync.exe")),
            Path.GetFullPath(Path.Combine(exeDir, "..", "pc", "phonesync.exe")),
        ];
        var backendPath = candidates.FirstOrDefault(File.Exists);
        if (backendPath is null) return;

        try
        {
            _backendProc = Process.Start(new ProcessStartInfo
            {
                FileName = backendPath,
                Arguments = "daemon",
                WorkingDirectory = Path.GetDirectoryName(backendPath)!,
                UseShellExecute = false,
                CreateNoWindow = true,
            });
            for (int i = 0; i < 10; i++)
            {
                Thread.Sleep(150);
                if (IsBackendAlive()) break;
            }
        }
        catch { }
    }

    private static bool IsBackendAlive()
    {
        try
        {
            using var cli = new HttpClient { Timeout = TimeSpan.FromMilliseconds(600) };
            var resp = cli.GetAsync($"{ApiBase}/api/status").GetAwaiter().GetResult();
            return resp.IsSuccessStatusCode;
        }
        catch
        {
            return false;
        }
    }

    public void ShutdownAll()
    {
        try
        {
            _window?.DisposeTray();
        }
        catch { }

        try
        {
            using var cli = new HttpClient { Timeout = TimeSpan.FromMilliseconds(400) };
            cli.PostAsync($"{ApiBase}/api/quit", null).GetAwaiter().GetResult();
        }
        catch { }

        try
        {
            if (_backendProc is { HasExited: false })
            {
                _backendProc.Kill(true);
            }
        }
        catch { }

        try
        {
            _singleInstance?.ReleaseMutex();
            _singleInstance?.Dispose();
        }
        catch { }

        try
        {
            _window?.Close();
        }
        catch { }

        Environment.Exit(0);
    }
}
