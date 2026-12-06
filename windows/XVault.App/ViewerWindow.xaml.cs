using System.Windows;
using System.Windows.Input;
using System.Windows.Threading;
using LibVLCSharp.Shared;
using XVault.Core;

namespace XVault.App;

/// <summary>Shows one vault item at a time. Decrypts on the fly; nothing is written to disk.</summary>
public partial class ViewerWindow : Window
{
    readonly List<ItemVm> _items;
    int _index;
    MediaPlayer? _mp;
    Media? _media;
    StreamMediaInput? _input;
    DecryptStream? _stream;
    bool _seeking, _full;
    WindowState _prevState;
    readonly DispatcherTimer _tick = new() { Interval = TimeSpan.FromMilliseconds(250) };
    readonly DispatcherTimer _hideBar = new() { Interval = TimeSpan.FromSeconds(2.5) };
    Window? _overlayWindow;

    public bool IsPlayingVideo => _mp?.IsPlaying == true;

    public ViewerWindow(List<ItemVm> items, int index)
    {
        InitializeComponent();
        _items = items;
        _index = Math.Max(0, index);
        _tick.Tick += (_, _) => UpdateTime();
        _hideBar.Tick += (_, _) => { if (_mp?.IsPlaying == true) Bar.Visibility = Visibility.Hidden; _hideBar.Stop(); };
        Loaded += (_, _) => Show(_index);
        Closed += (_, _) => StopVideo();
    }

    void Show(int i)
    {
        if (_items.Count == 0) { Close(); return; }
        _index = (i % _items.Count + _items.Count) % _items.Count;
        var vm = _items[_index];
        StopVideo();
        ErrorText.Text = "";
        Img.Source = null;
        Title = $"{vm.Name} — XVault";
        Caption.Text = VCaption.Text = $"{_index + 1} / {_items.Count}   {vm.Name}";
        var vault = App.Instance.Vault;
        if (vault?.IsUnlocked != true) { Close(); return; }
        try
        {
            if (vm.IsVideo) PlayVideo(vault, vm);
            else ShowImage(vault, vm);
        }
        catch (Exception e)
        {
            Video.Visibility = Visibility.Collapsed;
            ErrorText.Text = $"Cannot open {vm.Name}:\n{e.Message}";
        }
    }

    void ShowImage(Vault vault, ItemVm vm)
    {
        Video.Visibility = Visibility.Collapsed;
        Caption.Visibility = Visibility.Visible;
        using var ds = vault.OpenRead(vault.MediaPath(vm.Id));
        Img.Source = ImageLoader.Load(ds, 4096);
    }

    void PlayVideo(Vault vault, ItemVm vm)
    {
        Caption.Visibility = Visibility.Collapsed;
        Video.Visibility = Visibility.Visible;
        _stream = vault.OpenRead(vault.MediaPath(vm.Id));
        _input = new StreamMediaInput(_stream);
        _media = new Media(App.Instance.Vlc, _input);
        _mp = new MediaPlayer(_media) { Volume = (int)Volume.Value };
        _mp.EncounteredError += (_, _) => Dispatcher.BeginInvoke(() => ErrorText.Text = "Playback failed (unsupported or damaged file).");
        _mp.EndReached += (_, _) => Dispatcher.BeginInvoke(() => { BtnPlay.Content = "▶"; Bar.Visibility = Visibility.Visible; });
        Video.MediaPlayer = _mp;
        _mp.Play();
        BtnPlay.Content = "❚❚";
        Bar.Visibility = Visibility.Visible;
        _tick.Start();
        _hideBar.Start();
        HookOverlayKeys();
    }

    void HookOverlayKeys()
    {
        // VideoView renders its content in a separate overlay window, which receives keyboard input itself.
        Dispatcher.BeginInvoke(() =>
        {
            var w = GetWindow(Overlay);
            if (w != null && w != this && w != _overlayWindow)
            {
                _overlayWindow = w;
                w.PreviewKeyDown += Window_PreviewKeyDown;
            }
        }, DispatcherPriority.Loaded);
    }

    void StopVideo()
    {
        _tick.Stop();
        var mp = _mp; var media = _media; var input = _input; var stream = _stream;
        _mp = null; _media = null; _input = null; _stream = null;
        if (mp == null) return;
        Video.MediaPlayer = null;
        // Stop on a worker thread: libvlc can block while tearing down the decoder.
        Task.Run(() =>
        {
            try { mp.Stop(); } catch { }
            mp.Dispose();
            media?.Dispose();
            input?.Dispose();
            stream?.Dispose();
        });
    }

    void UpdateTime()
    {
        if (_mp == null) return;
        long len = _mp.Length, t = _mp.Time;
        if (!_seeking && len > 0) Seek.Value = _mp.Position;
        TimeText.Text = $"{Fmt(t)} / {Fmt(len)}";
    }

    static string Fmt(long ms)
    {
        if (ms < 0) ms = 0;
        var t = TimeSpan.FromMilliseconds(ms);
        return t.TotalHours >= 1 ? t.ToString(@"h\:mm\:ss") : t.ToString(@"m\:ss");
    }

    void TogglePlay()
    {
        if (_mp == null) return;
        if (_mp.State == VLCState.Ended) { _mp.Stop(); _mp.Play(); }
        else _mp.Pause();
        BtnPlay.Content = _mp.IsPlaying ? "▶" : "❚❚"; // state flips asynchronously
        ShowBar();
    }

    void SeekBy(long ms)
    {
        if (_mp == null || _mp.Length <= 0) return;
        _mp.Time = Math.Clamp(_mp.Time + ms, 0, _mp.Length - 500);
        ShowBar();
    }

    void ShowBar()
    {
        Bar.Visibility = Visibility.Visible;
        _hideBar.Stop();
        _hideBar.Start();
    }

    void ToggleFull()
    {
        if (!_full)
        {
            _prevState = WindowState;
            WindowStyle = WindowStyle.None;
            if (WindowState == WindowState.Maximized) WindowState = WindowState.Normal; // re-maximize to cover taskbar
            WindowState = WindowState.Maximized;
        }
        else
        {
            WindowStyle = WindowStyle.SingleBorderWindow;
            WindowState = _prevState;
        }
        _full = !_full;
    }

    void Window_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        bool video = _mp != null;
        switch (e.Key)
        {
            case Key.Escape: if (_full) ToggleFull(); else Close(); break;
            case Key.F: case Key.F11: ToggleFull(); break;
            case Key.Space: if (video) TogglePlay(); else Show(_index + 1); break;
            case Key.Left: if (video) SeekBy(-10_000); else Show(_index - 1); break;
            case Key.Right: if (video) SeekBy(10_000); else Show(_index + 1); break;
            case Key.PageUp: Show(_index - 1); break;
            case Key.PageDown: Show(_index + 1); break;
            case Key.Up: Volume.Value = Math.Min(100, Volume.Value + 5); ShowBar(); break;
            case Key.Down: Volume.Value = Math.Max(0, Volume.Value - 5); ShowBar(); break;
            default: return;
        }
        e.Handled = true;
    }

    protected override void OnMouseWheel(MouseWheelEventArgs e)
    {
        base.OnMouseWheel(e);
        if (_mp == null) Show(_index + (e.Delta < 0 ? 1 : -1));
    }

    protected override void OnMouseDoubleClick(MouseButtonEventArgs e)
    {
        base.OnMouseDoubleClick(e);
        ToggleFull();
    }

    void Overlay_MouseMove(object sender, MouseEventArgs e) => ShowBar();

    void Overlay_MouseDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ClickCount == 2) ToggleFull();
        else if (e.OriginalSource == Overlay) TogglePlay();
    }

    void Play_Click(object sender, RoutedEventArgs e) => TogglePlay();
    void Full_Click(object sender, RoutedEventArgs e) => ToggleFull();

    void Volume_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_mp != null) _mp.Volume = (int)e.NewValue;
    }

    void Seek_Down(object sender, MouseButtonEventArgs e) => _seeking = true;

    void Seek_Up(object sender, MouseButtonEventArgs e)
    {
        _seeking = false;
        if (_mp != null) _mp.Position = (float)Seek.Value;
    }
}
