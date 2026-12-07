using System.Collections.ObjectModel;
using System.ComponentModel;
using System.IO;
using System.Runtime.CompilerServices;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Input;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using Microsoft.Win32;
using XVault.Core;

namespace XVault.App;

public sealed class ItemVm(VaultItem item) : INotifyPropertyChanged
{
    public VaultItem Item { get; } = item;
    public string Id => Item.Id;
    public string Name => Item.Meta.Name;
    public bool IsVideo => Item.Meta.IsVideo;
    public Visibility VideoBadge => IsVideo ? Visibility.Visible : Visibility.Collapsed;
    public string Tooltip => $"{Name}\n{FormatSize(Item.Meta.Size)} · added {Item.Meta.Added.ToLocalTime():yyyy-MM-dd HH:mm}";
    BitmapSource? _thumb;
    public BitmapSource? Thumb { get => _thumb; set { _thumb = value; Raise(); Raise(nameof(Placeholder)); } }
    public string Placeholder => _thumb != null ? "" : IsVideo ? "video" : "photo";

    public static string FormatSize(long b) => b switch
    {
        < 1024 => $"{b} B",
        < 1 << 20 => $"{b / 1024.0:0.#} KB",
        < 1 << 30 => $"{b / 1048576.0:0.#} MB",
        _ => $"{b / 1073741824.0:0.##} GB",
    };

    public event PropertyChangedEventHandler? PropertyChanged;
    void Raise([CallerMemberName] string? p = null) => PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(p));
}

public partial class MainWindow : Window
{
    readonly ObservableCollection<ItemVm> _items = [];
    readonly ICollectionView _view;
    CancellationTokenSource? _thumbCts;
    readonly DispatcherTimer _idle = new() { Interval = TimeSpan.FromSeconds(20) };
    DateTime _lastInput = DateTime.UtcNow;
    readonly List<ViewerWindow> _viewers = [];

    static App A => App.Instance;

    public MainWindow()
    {
        InitializeComponent();
        _view = CollectionViewSource.GetDefaultView(_items);
        _view.Filter = o => Matches((ItemVm)o);
        Gallery.ItemsSource = _view;
        InputManager.Current.PreProcessInput += (_, e) =>
        {
            if (e.StagingItem.Input is MouseButtonEventArgs or KeyEventArgs or MouseWheelEventArgs) _lastInput = DateTime.UtcNow;
        };
        _idle.Tick += (_, _) => CheckIdle();
        _idle.Start();
    }

    // ---------- state ----------

    /// <summary>Shows setup, lock screen or gallery according to the vault state.</summary>
    public void Refresh()
    {
        SetupPanel.Visibility = LockPanel.Visibility = SettingsPanel.Visibility = Visibility.Collapsed;
        if (A.Vault == null)
        {
            SetupVault.Text = A.Settings.VaultPath;
            SetupInbox.Text = A.Settings.InboxPath;
            SetupPanel.Visibility = Visibility.Visible;
            SetupPw1.Focus();
        }
        else if (!A.Vault.IsUnlocked)
        {
            LockInfo.Text = $"New photos and videos dropped into\n{A.Settings.InboxPath}\nare still encrypted while locked.";
            UnlockError.Text = "";
            LockPanel.Visibility = Visibility.Visible;
            Dispatcher.BeginInvoke(() => UnlockPw.Focus(), DispatcherPriority.Input);
        }
        UpdateCount();
        if (A.Watcher != null && string.IsNullOrEmpty(StatusText.Text)) SetStatus("Watching " + A.Watcher.Inbox);
    }

    public void SetStatus(string s) => StatusText.Text = s;

    void UpdateCount()
    {
        int photos = _items.Count(i => !i.IsVideo), videos = _items.Count - photos;
        CountText.Text = A.Vault?.IsUnlocked == true ? $"{photos} photos · {videos} videos" : "";
        Empty.Visibility = A.Vault?.IsUnlocked == true && _items.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        Empty.Text = $"The vault is empty.\nDrop photos or videos into\n{A.Settings.InboxPath}";
    }

    void LoadItems()
    {
        _thumbCts?.Cancel();
        _items.Clear();
        var vault = A.Vault!;
        var errors = new List<string>();
        foreach (var it in vault.ListItems(errors.Add)) _items.Add(new ItemVm(it));
        if (errors.Count > 0) SetStatus($"{errors.Count} item(s) could not be read: {errors[0]}");
        UpdateCount();
        LoadThumbs(_items.ToList());
    }

    void LoadThumbs(List<ItemVm> list)
    {
        var cts = _thumbCts = new CancellationTokenSource();
        var vault = A.Vault!;
        Task.Run(() =>
        {
            foreach (var vm in list)
            {
                if (cts.IsCancellationRequested) return;
                if (!vm.Item.HasThumb) continue;
                try
                {
                    using var ds = vault.OpenRead(vault.ThumbPath(vm.Id));
                    var bmp = ImageLoader.Load(ds);
                    Dispatcher.BeginInvoke(() => { if (!cts.IsCancellationRequested) vm.Thumb = bmp; });
                }
                catch { /* locked meanwhile, or thumb unreadable */ }
            }
        });
    }

    public void OnItemAdded(string id)
    {
        UpdateCount();
        var vault = A.Vault;
        if (vault?.IsUnlocked != true) return;
        try
        {
            var vm = new ItemVm(vault.ReadItem(id));
            _items.Insert(0, vm);
            UpdateCount();
            LoadThumbs([vm]);
        }
        catch { }
    }

    public void OnItemsRemoved(IReadOnlyCollection<string> ids)
    {
        foreach (var vm in _items.Where(i => ids.Contains(i.Id)).ToList()) _items.Remove(vm);
        UpdateCount();
    }

    public void OnLocked()
    {
        _thumbCts?.Cancel();
        CloseViewers();
        _items.Clear();
        GC.Collect();
        Refresh();
    }

    public void CloseViewers()
    {
        foreach (var v in _viewers.ToList()) v.Close();
        _viewers.Clear();
    }

    void CheckIdle()
    {
        int mins = A.Settings.AutoLockMinutes;
        if (mins <= 0 || A.Vault?.IsUnlocked != true) return;
        if (_viewers.Any(v => v.IsPlayingVideo)) { _lastInput = DateTime.UtcNow; return; }
        if (DateTime.UtcNow - _lastInput > TimeSpan.FromMinutes(mins)) A.Lock();
    }

    bool Matches(ItemVm vm)
    {
        if (FPhotos.IsChecked == true && vm.IsVideo) return false;
        if (FVideos.IsChecked == true && !vm.IsVideo) return false;
        var q = Search.Text.Trim();
        return q.Length == 0 || vm.Name.Contains(q, StringComparison.OrdinalIgnoreCase);
    }

    void Filter_Changed(object sender, RoutedEventArgs e) => _view?.Refresh();

    // ---------- window ----------

    protected override void OnClosing(CancelEventArgs e)
    {
        // Closing hides to the tray and locks; the inbox keeps being watched. Exit from the tray menu.
        e.Cancel = true;
        Hide();
        A.Lock();
    }

    protected override void OnStateChanged(EventArgs e)
    {
        base.OnStateChanged(e);
        if (WindowState == WindowState.Minimized && A.Vault?.IsUnlocked == true && !_viewers.Any(v => v.IsPlayingVideo))
            A.Lock();
    }

    // ---------- setup / unlock ----------

    async void Create_Click(object sender, RoutedEventArgs e)
    {
        SetupError.Text = "";
        if (SetupPw1.Password.Length < 8) { SetupError.Text = "Use at least 8 characters."; return; }
        if (SetupPw1.Password != SetupPw2.Password) { SetupError.Text = "The passwords do not match."; return; }
        var vaultPath = SetupVault.Text.Trim();
        var inbox = SetupInbox.Text.Trim();
        if (!Path.IsPathFullyQualified(vaultPath) || !Path.IsPathFullyQualified(inbox)) { SetupError.Text = "Both folders need a full path."; return; }
        if (IsInside(inbox, vaultPath) || IsInside(vaultPath, inbox)) { SetupError.Text = "The inbox and the vault must be separate folders."; return; }
        if (Directory.Exists(vaultPath) && Directory.EnumerateFileSystemEntries(vaultPath).Any() && !Vault.Exists(vaultPath))
        { SetupError.Text = "The vault folder must be empty or new."; return; }
        A.Settings.VaultPath = vaultPath;
        A.Settings.InboxPath = inbox;
        var pw = SetupPw1.Password;
        BtnCreate.IsEnabled = false;
        BtnCreate.Content = "Creating…";
        try
        {
            if (Vault.Exists(vaultPath))
            {
                // Existing vault at that path: open it instead of overwriting.
                A.Settings.Save();
                A.OpenVault();
                if (!await Task.Run(() => A.Vault!.Unlock(pw))) { Refresh(); return; }
            }
            else await Task.Run(() => A.CreateVault(pw));
            SetupPw1.Clear(); SetupPw2.Clear();
            Refresh();
            LoadItems();
            A.OnUnlocked();
            SetStatus("Watching " + A.Settings.InboxPath);
        }
        catch (Exception ex) { SetupError.Text = ex.Message; }
        finally { BtnCreate.IsEnabled = true; BtnCreate.Content = "Create vault"; }
    }

    static bool IsInside(string child, string parent)
    {
        var c = Path.GetFullPath(child).TrimEnd('\\') + "\\";
        var p = Path.GetFullPath(parent).TrimEnd('\\') + "\\";
        return c.StartsWith(p, StringComparison.OrdinalIgnoreCase);
    }

    void SetupPw_KeyDown(object sender, KeyEventArgs e) { if (e.Key == Key.Enter) Create_Click(sender, e); }
    void UnlockPw_KeyDown(object sender, KeyEventArgs e) { if (e.Key == Key.Enter) Unlock_Click(sender, e); }

    async void Unlock_Click(object sender, RoutedEventArgs e)
    {
        var pw = UnlockPw.Password;
        if (pw.Length == 0 || A.Vault == null) return;
        BtnUnlock.IsEnabled = false;
        UnlockError.Text = "";
        BtnUnlock.Content = "Unlocking…";
        bool ok = await Task.Run(() => A.Vault.Unlock(pw));
        BtnUnlock.IsEnabled = true;
        BtnUnlock.Content = "Unlock";
        UnlockPw.Clear();
        if (!ok) { UnlockError.Text = "Wrong password."; UnlockPw.Focus(); return; }
        _lastInput = DateTime.UtcNow;
        Refresh();
        LoadItems();
        A.OnUnlocked();
    }

    void Lock_Click(object sender, RoutedEventArgs e) => A.Lock();
    void Inbox_Click(object sender, RoutedEventArgs e) => A.OpenInbox();

    // ---------- gallery ----------

    ItemVm? Selected => Gallery.SelectedItem as ItemVm;

    void Gallery_DoubleClick(object sender, MouseButtonEventArgs e) => OpenSelected();
    void Open_Click(object sender, RoutedEventArgs e) => OpenSelected();

    void Gallery_KeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Enter) OpenSelected();
        else if (e.Key == Key.Delete) Delete_Click(sender, e);
    }

    void OpenSelected()
    {
        if (Selected is not { } vm) return;
        var list = _view.Cast<ItemVm>().ToList();
        var v = new ViewerWindow(list, list.IndexOf(vm)) { Owner = this };
        _viewers.Add(v);
        v.Closed += (_, _) => _viewers.Remove(v);
        v.Show();
    }

    void Export_Click(object sender, RoutedEventArgs e)
    {
        var sel = Gallery.SelectedItems.Cast<ItemVm>().ToList();
        if (sel.Count == 0) return;
        var dlg = new OpenFolderDialog { Title = "Export decrypted copies to…" };
        if (dlg.ShowDialog(this) != true) return;
        int n = 0;
        foreach (var vm in sel)
        {
            var target = UniquePath(Path.Combine(dlg.FolderName, vm.Name));
            using var ds = A.Vault!.OpenRead(A.Vault.MediaPath(vm.Id));
            using var fs = File.Create(target);
            ds.CopyTo(fs);
            n++;
        }
        SetStatus($"Exported {n} decrypted file(s) to {dlg.FolderName} — they are NOT protected there.");
    }

    static string UniquePath(string p)
    {
        if (!File.Exists(p)) return p;
        var dir = Path.GetDirectoryName(p)!;
        var stem = Path.GetFileNameWithoutExtension(p);
        var ext = Path.GetExtension(p);
        for (int i = 2; ; i++)
        {
            var c = Path.Combine(dir, $"{stem} ({i}){ext}");
            if (!File.Exists(c)) return c;
        }
    }

    void Delete_Click(object sender, RoutedEventArgs e)
    {
        var sel = Gallery.SelectedItems.Cast<ItemVm>().ToList();
        if (sel.Count == 0) return;
        var what = sel.Count == 1 ? $"\"{sel[0].Name}\"" : $"{sel.Count} items";
        if (MessageBox.Show(this, $"Delete {what} from the vault? This cannot be undone.", "XVault",
                MessageBoxButton.YesNo, MessageBoxImage.Warning, MessageBoxResult.No) != MessageBoxResult.Yes) return;
        foreach (var vm in sel)
        {
            A.Vault!.Delete(vm.Id);
            _items.Remove(vm);
        }
        UpdateCount();
    }

    // ---------- settings ----------

    void Settings_Click(object sender, RoutedEventArgs e)
    {
        if (A.Vault?.IsUnlocked != true) return;
        SetInbox.Text = A.Settings.InboxPath;
        SetVault.Text = A.Settings.VaultPath;
        SetAutoLock.Text = A.Settings.AutoLockMinutes.ToString();
        SetStartup.IsChecked = A.Settings.StartWithWindows;
        NewPw1.Clear(); NewPw2.Clear();
        SettingsError.Text = "";
        SettingsPanel.Visibility = Visibility.Visible;
    }

    void CancelSettings_Click(object sender, RoutedEventArgs e) => SettingsPanel.Visibility = Visibility.Collapsed;

    void SaveSettings_Click(object sender, RoutedEventArgs e)
    {
        SettingsError.Text = "";
        var inbox = SetInbox.Text.Trim();
        if (!Path.IsPathFullyQualified(inbox)) { SettingsError.Text = "The inbox needs a full path."; return; }
        if (IsInside(inbox, A.Settings.VaultPath) || IsInside(A.Settings.VaultPath, inbox)) { SettingsError.Text = "The inbox and the vault must be separate folders."; return; }
        if (!int.TryParse(SetAutoLock.Text, out int mins) || mins < 0) { SettingsError.Text = "Auto-lock must be a number of minutes."; return; }
        if (NewPw1.Password.Length > 0)
        {
            if (NewPw1.Password.Length < 8) { SettingsError.Text = "Use at least 8 characters."; return; }
            if (NewPw1.Password != NewPw2.Password) { SettingsError.Text = "The new passwords do not match."; return; }
            A.Vault!.ChangePassword(NewPw1.Password);
            NewPw1.Clear(); NewPw2.Clear();
            SetStatus("Password changed.");
        }
        bool inboxChanged = !string.Equals(inbox, A.Settings.InboxPath, StringComparison.OrdinalIgnoreCase);
        A.Settings.InboxPath = inbox;
        A.Settings.AutoLockMinutes = mins;
        A.Settings.StartWithWindows = SetStartup.IsChecked == true;
        A.Settings.Save();
        if (inboxChanged) { A.StartWatcher(); SetStatus("Watching " + inbox); }
        SettingsPanel.Visibility = Visibility.Collapsed;
        UpdateCount();
    }

    void PickVault_Click(object sender, RoutedEventArgs e) => Pick(SetupVault);
    void PickInbox_Click(object sender, RoutedEventArgs e) => Pick(SetupInbox);
    void PickSettingsInbox_Click(object sender, RoutedEventArgs e) => Pick(SetInbox);

    void Pick(TextBox target)
    {
        var dlg = new OpenFolderDialog();
        if (Directory.Exists(target.Text)) dlg.InitialDirectory = target.Text;
        if (dlg.ShowDialog(this) == true) target.Text = dlg.FolderName;
    }
}
