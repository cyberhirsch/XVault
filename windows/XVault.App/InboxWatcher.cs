using System.IO;
using XVault.Core;

namespace XVault.App;

/// <summary>
/// Watches the inbox folder (recursively) and moves stable media files into the vault.
/// Runs on its own STA thread; works while the vault is locked (only the public key is used).
/// </summary>
public sealed class InboxWatcher : IDisposable
{
    readonly string _inbox;
    readonly Ingestor _ingestor;
    readonly Thread _thread;
    readonly AutoResetEvent _wake = new(false);
    readonly FileSystemWatcher? _fsw;
    volatile bool _stop;

    // path -> (size, mtime, first time seen with this size/mtime)
    readonly Dictionary<string, (long Size, DateTime Mtime, DateTime Since)> _seen = new(StringComparer.OrdinalIgnoreCase);
    // path -> signature of a failed attempt; retried only when the file changes
    readonly Dictionary<string, (long Size, DateTime Mtime)> _failed = new(StringComparer.OrdinalIgnoreCase);

    static readonly TimeSpan StableFor = TimeSpan.FromSeconds(2);

    public event Action<IngestResult>? Ingested;
    public event Action<string>? Status;
    public string Inbox => _inbox;

    public InboxWatcher(string inbox, Ingestor ingestor)
    {
        _inbox = Path.GetFullPath(inbox);
        Directory.CreateDirectory(_inbox);
        _ingestor = ingestor;
        try
        {
            _fsw = new FileSystemWatcher(_inbox) { IncludeSubdirectories = true, InternalBufferSize = 64 * 1024 };
            _fsw.Created += (_, _) => _wake.Set();
            _fsw.Changed += (_, _) => _wake.Set();
            _fsw.Renamed += (_, _) => _wake.Set();
            _fsw.EnableRaisingEvents = true;
        }
        catch { _fsw = null; } // polling still works
        _thread = new Thread(Loop) { IsBackground = true, Name = "XVault inbox" };
        _thread.SetApartmentState(ApartmentState.STA);
        _thread.Start();
    }

    void Loop()
    {
        while (!_stop)
        {
            try { Scan(); }
            catch (Exception e) { Status?.Invoke("Inbox error: " + e.Message); }
            // Poll every 2 s even without events: FileSystemWatcher misses events on some network/USB drives.
            _wake.WaitOne(TimeSpan.FromSeconds(2));
        }
    }

    void Scan()
    {
        if (!Directory.Exists(_inbox)) Directory.CreateDirectory(_inbox);
        var now = DateTime.UtcNow;
        var present = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var path in Directory.EnumerateFiles(_inbox, "*", SearchOption.AllDirectories))
        {
            if (_stop) return;
            if (MediaTypes.IsIgnored(path) || MediaTypes.Of(path) == null) continue;
            FileInfo fi;
            try
            {
                fi = new FileInfo(path);
                if ((fi.Attributes & (FileAttributes.Hidden | FileAttributes.System)) != 0) continue;
            }
            catch { continue; }
            present.Add(path);
            var sig = (fi.Length, fi.LastWriteTimeUtc);
            if (_failed.TryGetValue(path, out var f) && f == sig) continue;
            if (!_seen.TryGetValue(path, out var s) || s.Size != sig.Length || s.Mtime != sig.LastWriteTimeUtc)
            {
                _seen[path] = (sig.Length, sig.LastWriteTimeUtc, now);
                continue;
            }
            if (now - s.Since < StableFor) continue;

            Status?.Invoke("Encrypting " + fi.Name + " …");
            var r = _ingestor.Ingest(path);
            _seen.Remove(path);
            if (r.Error == null)
            {
                _failed.Remove(path);
                RemoveEmptyParents(Path.GetDirectoryName(path)!);
            }
            else if (r.Busy)
            {
                // still being written: try again on a later pass
                _seen[path] = (sig.Length, sig.LastWriteTimeUtc, now);
                continue;
            }
            else _failed[path] = sig;
            Ingested?.Invoke(r);
        }
        foreach (var k in _seen.Keys.Where(k => !present.Contains(k)).ToList()) _seen.Remove(k);
        foreach (var k in _failed.Keys.Where(k => !present.Contains(k)).ToList()) _failed.Remove(k);
    }

    void RemoveEmptyParents(string dir)
    {
        try
        {
            while (!string.Equals(Path.GetFullPath(dir).TrimEnd('\\'), _inbox.TrimEnd('\\'), StringComparison.OrdinalIgnoreCase)
                   && dir.StartsWith(_inbox, StringComparison.OrdinalIgnoreCase)
                   && !Directory.EnumerateFileSystemEntries(dir).Any())
            {
                Directory.Delete(dir);
                dir = Path.GetDirectoryName(dir)!;
            }
        }
        catch { }
    }

    public void Dispose()
    {
        _stop = true;
        _wake.Set();
        _fsw?.Dispose();
        _thread.Join(TimeSpan.FromSeconds(5));
    }
}
