using System.IO;
using System.Runtime.InteropServices;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using LibVLCSharp.Shared;
using XVault.Core;
using MediaPlayer = LibVLCSharp.Shared.MediaPlayer;

namespace XVault.App;

public static class ImageLoader
{
    /// <summary>Decodes an image (honouring EXIF orientation), optionally downscaled so its long edge is maxPx. Frozen.</summary>
    public static BitmapSource Load(Stream s, int maxPx = 0)
    {
        int orientation = 1, w = 0, h = 0;
        try
        {
            var probe = BitmapFrame.Create(s, BitmapCreateOptions.DelayCreation | BitmapCreateOptions.IgnoreColorProfile, BitmapCacheOption.None);
            w = probe.PixelWidth;
            h = probe.PixelHeight;
            if (probe.Metadata is BitmapMetadata md && md.GetQuery("System.Photo.Orientation") is ushort o) orientation = o;
        }
        catch { }
        s.Position = 0;
        var bi = new BitmapImage();
        bi.BeginInit();
        bi.CacheOption = BitmapCacheOption.OnLoad;
        bi.CreateOptions = BitmapCreateOptions.IgnoreColorProfile;
        bi.StreamSource = s;
        if (maxPx > 0 && w > 0 && h > 0 && Math.Max(w, h) > maxPx)
        {
            if (w >= h) bi.DecodePixelWidth = maxPx; else bi.DecodePixelHeight = maxPx;
        }
        bi.EndInit();
        BitmapSource result = bi;
        var t = orientation switch
        {
            2 => new TransformGroup { Children = { new ScaleTransform(-1, 1) } },
            3 => new TransformGroup { Children = { new RotateTransform(180) } },
            4 => new TransformGroup { Children = { new ScaleTransform(1, -1) } },
            5 => new TransformGroup { Children = { new RotateTransform(90), new ScaleTransform(-1, 1) } },
            6 => new TransformGroup { Children = { new RotateTransform(90) } },
            7 => new TransformGroup { Children = { new RotateTransform(270), new ScaleTransform(-1, 1) } },
            8 => new TransformGroup { Children = { new RotateTransform(270) } },
            _ => null,
        };
        if (t != null) result = new TransformedBitmap(result, t);
        result.Freeze();
        return result;
    }

    public static byte[] ToJpeg(BitmapSource src, int quality = 82)
    {
        var enc = new JpegBitmapEncoder { QualityLevel = quality };
        enc.Frames.Add(BitmapFrame.Create(src));
        using var ms = new MemoryStream();
        enc.Save(ms);
        return ms.ToArray();
    }
}

/// <summary>Makes thumbnails at ingest time without touching the Windows thumbnail cache.</summary>
public sealed class Thumbnailer : IThumbnailer, IDisposable
{
    public const int Size = 320;
    LibVLC? _vlc;

    public byte[]? MakeJpeg(string path, string type)
    {
        if (type == "image")
        {
            using var fs = File.OpenRead(path);
            return ImageLoader.ToJpeg(ImageLoader.Load(fs, Size));
        }
        if (type == "video") return GrabVideoFrame(path);
        return null;
    }

    byte[]? GrabVideoFrame(string path)
    {
        _vlc ??= new LibVLC("--no-audio", "--quiet", "--no-osd", "--no-spu", "--avcodec-hw=none");
        using var media = new Media(_vlc, path, FromType.FromPath);
        media.AddOption(":no-audio");
        if (media.Parse(MediaParseOptions.ParseLocal).Wait(8000) == false) return null;
        var vt = media.Tracks.FirstOrDefault(t => t.TrackType == TrackType.Video);
        uint vw = vt.Data.Video.Width, vh = vt.Data.Video.Height;
        if (vw == 0 || vh == 0) return null;
        if (vt.Data.Video.SarDen > 0 && vt.Data.Video.SarNum > 0)
            vw = (uint)(vw * (double)vt.Data.Video.SarNum / vt.Data.Video.SarDen);
        double scale = Math.Min(1.0, (double)Size / Math.Max(vw, vh));
        uint w = Math.Max(2, (uint)(vw * scale) & ~1u), h = Math.Max(2, (uint)(vh * scale) & ~1u);
        uint pitch = w * 4;
        var buffer = Marshal.AllocHGlobal((int)(pitch * h));
        int frames = 0;
        bool seeked = false;
        using var done = new ManualResetEventSlim();
        MediaPlayer.LibVLCVideoLockCb lockCb = (IntPtr opaque, IntPtr planes) =>
        {
            Marshal.WriteIntPtr(planes, buffer);
            return IntPtr.Zero;
        };
        MediaPlayer.LibVLCVideoDisplayCb displayCb = (opaque, picture) =>
        {
            if (++frames >= 2 && seeked) done.Set();
        };
        try
        {
            using var mp = new MediaPlayer(media) { Mute = true };
            mp.SetVideoFormat("RV32", w, h, pitch);
            mp.SetVideoCallbacks(lockCb, null, displayCb);
            using var started = new ManualResetEventSlim();
            mp.Playing += (_, _) => started.Set();
            mp.EncounteredError += (_, _) => { started.Set(); done.Set(); };
            mp.EndReached += (_, _) => done.Set();
            mp.Play();
            if (!started.Wait(8000)) { mp.Stop(); return null; }
            long dur = media.Duration;
            if (dur > 4000) mp.Time = Math.Min(dur / 10, 30_000); // a frame ~10% in, not a black intro
            frames = 0;
            seeked = true;
            done.Wait(8000);
            mp.Stop();
            if (frames == 0) return null;
            var bmp = System.Windows.Media.Imaging.BitmapSource.Create((int)w, (int)h, 96, 96, PixelFormats.Bgr32, null,
                buffer, (int)(pitch * h), (int)pitch);
            bmp.Freeze();
            return ImageLoader.ToJpeg(bmp);
        }
        finally
        {
            GC.KeepAlive(lockCb);
            GC.KeepAlive(displayCb);
            Marshal.FreeHGlobal(buffer);
        }
    }

    public void Dispose() => _vlc?.Dispose();
}
