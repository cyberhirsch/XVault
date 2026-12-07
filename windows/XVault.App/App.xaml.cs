using System.IO;
using System.Windows;
using System.Windows.Threading;
using LibVLCSharp.Shared;
using XVault.Core;
using Forms = System.Windows.Forms;
using Drawing = System.Drawing;

namespace XVault.App;

public partial class App : Application
{
    const string MutexName = "XVault.Win.SingleInstance";
    const string ShowEventName = "XVault.Win.Show";
    Mutex? _mutex;
    EventWaitHandle? _showEvent;
    Forms.NotifyIcon? _tray;
    Thumbnailer? _thumbs;
    LibVLC? _vlc;
    Ingestor? _ingestor;

    public Settings Settings { get; private set; } = new();
    public Vault? Vault { get; private set; }
    public InboxWatcher? Watcher { get; private set; }
    public MainWindow MainWin { get; private set; } = null!;
    public static App Instance => (App)Current;

    public LibVLC Vlc => _vlc ??= new LibVLC("--no-video-title-show", "--quiet");

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);
        _mutex = new Mutex(true, MutexName, out bool first);
        _showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ShowEventName);
        if (!first)
        {
            _showEvent.Set(); // bring the running instance forward
            Shutdown();
            return;
        }
        new Thread(() =>
        {
            while (_showEvent.WaitOne()) Dispatcher.BeginInvoke(ShowMain);
        }) { IsBackground = true }.Start();

        DispatcherUnhandledException += (_, a) =>
        {
            TestLog("UNHANDLED " + a.Exception);
            MessageBox.Show(a.Exception.Message, "XVault", MessageBoxButton.OK, MessageBoxImage.Error);
            a.Handled = true;
        };

        LibVLCSharp.Shared.Core.Initialize();
        Settings = Settings.Load();
        if (Vault.Exists(Settings.VaultPath)) OpenVault();

        CreateTray();
        MainWin = new MainWindow();
        MainWin.Refresh();
        if (!e.Args.Contains("--tray") || Vault == null) ShowMain();
    }

    /// <summary>Opens (locked) the vault at Settings.VaultPath and starts the inbox watcher.</summary>
    public void OpenVault()
    {
        Watcher?.Dispose();
        Vault?.Dispose();
        Vault = Vault.Open(Settings.VaultPath);
        Ingestor.CleanTemp(Vault);
        StartWatcher();
    }

    public void CreateVault(string password)
    {
        Watcher?.Dispose();
        Vault?.Dispose();
        Vault = Vault.Create(Settings.VaultPath, password);
        Settings.Save();
        StartWatcher();
    }

    /// <summary>Test-only log; written only when XVAULT_HOME is set, so real file names never hit disk.</summary>
    public static void TestLog(string s)
    {
        var home = Environment.GetEnvironmentVariable("XVAULT_HOME");
        if (home == null) return;
        try { File.AppendAllText(Path.Combine(home, "log.txt"), $"{DateTime.Now:HH:mm:ss.fff} {s}{Environment.NewLine}"); } catch { }
    }

    public void StartWatcher()
    {
        Watcher?.Dispose();
        Watcher = null;
        if (Vault == null) return;
        _thumbs ??= new Thumbnailer();
        var keep = Vault.IsUnlocked ? _ingestor?.Hashes : null; // inbox moved while unlocked: keep the duplicate check
        _ingestor = new Ingestor(Vault, _thumbs) { Hashes = keep };
        Watcher = new InboxWatcher(Settings.InboxPath, _ingestor);
        Watcher.Ingested += r => { TestLog($"ingested {r.Source} -> {r.Id} err={r.Error}"); Dispatcher.BeginInvoke(() => OnIngested(r)); };
        Watcher.Status += s => { TestLog(s); Dispatcher.BeginInvoke(() => MainWin?.SetStatus(s)); };
        TestLog("watching " + Watcher.Inbox);
    }

    void OnIngested(IngestResult r)
    {
        var name = Path.GetFileName(r.Source);
        if (r.Error != null)
        {
            MainWin.SetStatus($"Could not encrypt {name}: {r.Error}");
            _tray?.ShowBalloonTip(4000, "XVault", $"Could not encrypt {name}: {r.Error}", Forms.ToolTipIcon.Warning);
            return;
        }
        if (r.Duplicate) { MainWin.SetStatus($"{name} is already in the vault — original removed"); return; }
        MainWin.SetStatus($"Encrypted and moved {name}");
        MainWin.OnItemAdded(r.Id!);
    }

    /// <summary>
    /// After unlock: loads the duplicate index for the inbox and removes duplicates that came in while locked.
    /// </summary>
    public async void OnUnlocked()
    {
        var v = Vault; var ing = _ingestor;
        if (v == null || ing == null) return;
        var (h, removed) = await Task.Run(() =>
        {
            var h = Hashes.Load(v);
            var removed = h?.RemoveDuplicates() ?? [];
            try { h?.Save(); } catch { }
            return (h, removed);
        });
        if (!v.IsUnlocked || v != Vault) return; // locked again meanwhile
        ing.Hashes = h;
        TestLog($"duplicate index loaded, removed {removed.Count}");
        if (removed.Count > 0) { MainWin.OnItemsRemoved(removed); MainWin.SetStatus($"Removed {removed.Count} duplicate(s) that arrived while locked"); }
    }

    public void Lock()
    {
        if (_ingestor != null) _ingestor.Hashes = null;
        Vault?.Lock();
        MainWin?.OnLocked();
    }

    public void ShowMain()
    {
        if (MainWin == null) return;
        MainWin.Show();
        if (MainWin.WindowState == WindowState.Minimized) MainWin.WindowState = WindowState.Normal;
        MainWin.Activate();
    }

    void CreateTray()
    {
        var menu = new Forms.ContextMenuStrip();
        menu.Items.Add("Open XVault", null, (_, _) => ShowMain());
        menu.Items.Add("Open inbox folder", null, (_, _) => OpenInbox());
        menu.Items.Add("Lock", null, (_, _) => Lock());
        menu.Items.Add(new Forms.ToolStripSeparator());
        menu.Items.Add("Exit", null, (_, _) => ExitApp());
        _tray = new Forms.NotifyIcon
        {
            Icon = MakeIcon(),
            Text = "XVault — watching inbox",
            Visible = true,
            ContextMenuStrip = menu,
        };
        _tray.DoubleClick += (_, _) => ShowMain();
    }

    public void OpenInbox()
    {
        Directory.CreateDirectory(Settings.InboxPath);
        System.Diagnostics.Process.Start("explorer.exe", $"\"{Settings.InboxPath}\"");
    }

    static Drawing.Icon MakeIcon()
    {
        using var bmp = new Drawing.Bitmap(32, 32);
        using (var g = Drawing.Graphics.FromImage(bmp))
        {
            g.SmoothingMode = Drawing.Drawing2D.SmoothingMode.AntiAlias;
            g.Clear(Drawing.Color.Transparent);
            using var bg = new Drawing.SolidBrush(Drawing.Color.FromArgb(0x24, 0x42, 0x5A));
            g.FillEllipse(bg, 1, 1, 30, 30);
            using var pen = new Drawing.Pen(Drawing.Color.FromArgb(0x7F, 0xC7, 0xFF), 4) { StartCap = Drawing.Drawing2D.LineCap.Round, EndCap = Drawing.Drawing2D.LineCap.Round };
            g.DrawLine(pen, 10, 10, 22, 22);
            g.DrawLine(pen, 22, 10, 10, 22);
        }
        return Drawing.Icon.FromHandle(bmp.GetHicon());
    }

    public void ExitApp()
    {
        Watcher?.Dispose();
        Vault?.Dispose();
        if (_tray != null) { _tray.Visible = false; _tray.Dispose(); }
        _thumbs?.Dispose();
        MainWin?.CloseViewers();
        Shutdown();
    }

    protected override void OnExit(ExitEventArgs e)
    {
        _mutex?.Dispose();
        base.OnExit(e);
    }
}
