using System.Security.Cryptography;
using System.Text.Json.Nodes;

namespace XVault.Core;

/// <summary>
/// Duplicate check. <c>&lt;vault&gt;/hashes.xvi</c> is an encrypted blob (kind 3) holding
/// <c>{"sha256":{"&lt;id&gt;":"&lt;hex&gt;"}}</c>, the SHA-256 of each item's plain content (same file as on Android).
/// Only items of the same size as an incoming file are compared, so hashes are filled in lazily.
/// Needs the vault unlocked: while locked the inbox still ingests everything, and <see cref="RemoveDuplicates"/>
/// cleans up after the next unlock. Thread-safe (inbox thread and UI).
/// </summary>
public sealed class Hashes
{
    readonly Vault _v;
    readonly Dictionary<string, string> _byId;
    readonly Dictionary<long, List<string>> _bySize = new();
    readonly Dictionary<string, DateTime> _added = new();
    readonly object _sync = new();
    bool _dirty;

    Hashes(Vault v, Dictionary<string, string> byId) { _v = v; _byId = byId; }

    public static string IndexPath(Vault v) => Path.Combine(v.Root, "hashes.xvi");

    /// <summary>Reads the index and the vault listing. Null if the vault is locked.</summary>
    public static Hashes? Load(Vault v)
    {
        if (!v.IsUnlocked) return null;
        var map = new Dictionary<string, string>();
        try
        {
            if (File.Exists(IndexPath(v)))
            {
                using var s = v.OpenRead(IndexPath(v));
                var o = JsonNode.Parse(s)?["sha256"]?.AsObject();
                if (o != null) foreach (var kv in o) if (kv.Value != null) map[kv.Key] = kv.Value.GetValue<string>();
            }
        }
        catch { /* unreadable index: rebuilt lazily */ }
        List<VaultItem> items;
        try { items = v.ListItems(); } catch { return null; }
        var h = new Hashes(v, map);
        var ids = items.Select(i => i.Id).ToHashSet();
        foreach (var k in map.Keys.Where(k => !ids.Contains(k)).ToList()) { map.Remove(k); h._dirty = true; } // deleted items
        foreach (var it in items) h.Track(it.Id, it.Meta.Size, it.Meta.Added);
        return h;
    }

    void Track(string id, long size, DateTime added)
    {
        if (!_bySize.TryGetValue(size, out var l)) _bySize[size] = l = new List<string>();
        l.Add(id);
        _added[id] = added;
    }

    /// <summary>Hash of a vault item, from the index or by decrypting it. Null if it cannot be read (e.g. locked).</summary>
    string? HashOf(string id)
    {
        if (_byId.TryGetValue(id, out var h)) return h;
        try
        {
            using var s = _v.OpenRead(_v.MediaPath(id));
            h = Hex(SHA256.HashData(s));
        }
        catch { return null; }
        _byId[id] = h; _dirty = true;
        return h;
    }

    /// <summary>Id of an item with the same content, or null. <paramref name="open"/> opens the incoming file.</summary>
    public string? FindDuplicate(long size, Func<Stream> open)
    {
        lock (_sync)
        {
            if (!_bySize.TryGetValue(size, out var candidates) || candidates.Count == 0) return null;
            string mine;
            using (var s = open()) mine = Hex(SHA256.HashData(s));
            foreach (var id in candidates)
                if (HashOf(id) == mine) return id;
            return null;
        }
    }

    public void Added(string id, long size, byte[] sha256, DateTime added)
    {
        lock (_sync) { _byId[id] = Hex(sha256); _dirty = true; Track(id, size, added); }
    }

    public void Removed(string id)
    {
        lock (_sync)
        {
            if (_byId.Remove(id)) _dirty = true;
            _added.Remove(id);
            foreach (var l in _bySize.Values) l.Remove(id);
        }
    }

    /// <summary>
    /// Deletes items whose content equals an older item's (files that arrived while the vault was locked).
    /// Returns the ids removed.
    /// </summary>
    public List<string> RemoveDuplicates()
    {
        var removed = new List<string>();
        lock (_sync)
        {
            foreach (var group in _bySize.Values.Where(g => g.Count > 1).ToList())
            {
                var seen = new Dictionary<string, string>(); // hash -> id kept
                foreach (var id in group.OrderBy(i => _added.GetValueOrDefault(i)).ToList())
                {
                    var h = HashOf(id);
                    if (h == null) continue;
                    if (seen.ContainsKey(h)) { _v.Delete(id); removed.Add(id); }
                    else seen[h] = id;
                }
            }
        }
        foreach (var id in removed) Removed(id);
        return removed;
    }

    /// <summary>Writes the index if it changed. Needs only the public key.</summary>
    public void Save()
    {
        lock (_sync)
        {
            if (!_dirty) return;
            var o = new JsonObject();
            foreach (var kv in _byId.OrderBy(k => k.Key)) o[kv.Key] = kv.Value;
            var bytes = System.Text.Encoding.UTF8.GetBytes(new JsonObject { ["sha256"] = o }.ToJsonString());
            var path = IndexPath(_v);
            var tmp = path + ".tmp";
            using (var ms = new MemoryStream(bytes))
            using (var outp = File.Create(tmp))
            {
                var (k, _) = BlobWriter.Write(ms, bytes.Length, outp, _v.PublicKey, Fmt.KindIndex,
                    new ItemMeta { Name = "hashes", Type = "index", Mime = "application/json", Added = DateTime.UtcNow });
                CryptographicOperations.ZeroMemory(k);
                outp.Flush(true);
            }
            File.Move(tmp, path, true);
            _dirty = false;
        }
    }

    static string Hex(byte[] b) => Convert.ToHexString(b).ToLowerInvariant();
}
