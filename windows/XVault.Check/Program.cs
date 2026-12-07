// Self-test of the vault format. Usage:
//   XVault.Check                 round-trip tests in a temp folder
//   XVault.Check write <dir>     also writes a test vault to <dir> (for the Android JVM test)
//   XVault.Check read <dir>      reads a test vault written by the Android JVM test
using System.Security.Cryptography;
using XVault.Core;

const string Pw = "pässwörd 🔑";
int fails = 0;
void Check(bool ok, string what) { Console.WriteLine((ok ? "PASS " : "FAIL ") + what); if (!ok) fails++; }

if (args.Length == 3 && args[0] == "create")
{
    Vault.Create(args[1], args[2], 10_000);
    Console.WriteLine("created " + args[1]);
    return 0;
}
if (args.Length == 4 && args[0] == "list")
{
    // list <vault> <pw> <dumpDir>: prints items, writes decrypted thumbnails to dumpDir
    var v = Vault.Open(args[1]);
    if (!v.Unlock(args[2])) { Console.WriteLine("wrong password"); return 1; }
    Directory.CreateDirectory(args[3]);
    foreach (var it in v.ListItems(e => Console.WriteLine("ERR " + e)))
    {
        Console.WriteLine($"{it.Id} {it.Meta.Type,-5} {it.Meta.Size,10} thumb={it.HasThumb} {it.Meta.Name}");
        if (it.HasThumb)
        {
            using var ds = v.OpenRead(v.ThumbPath(it.Id));
            using var fs = File.Create(Path.Combine(args[3], it.Meta.Name + ".thumb.jpg"));
            ds.CopyTo(fs);
        }
    }
    return 0;
}
if (args.Length == 2 && args[0] == "read")
{
    ReadVector(args[1]);
    return fails == 0 ? 0 : 1;
}

var root = Path.Combine(Path.GetTempPath(), "xvault-check-" + Guid.NewGuid().ToString("N")[..8]);
try
{
    var v = Vault.Create(root, Pw, 10_000);
    v.Lock();
    Check(!v.Unlock("wrong"), "wrong password rejected");
    v = Vault.Open(root);
    Check(!v.IsUnlocked, "reopened vault is locked");

    // Ingest while locked
    var inbox = Directory.CreateDirectory(Path.Combine(root, "inbox")).FullName;
    var sizes = new[] { 0, 1, Fmt.ChunkSize - 1, Fmt.ChunkSize, Fmt.ChunkSize + 1, 3 * Fmt.ChunkSize + 12345 };
    var originals = new Dictionary<string, byte[]>();
    foreach (var s in sizes)
    {
        var p = Path.Combine(inbox, $"clip_{s}.mp4");
        var data = RandomNumberGenerator.GetBytes(s);
        File.WriteAllBytes(p, data);
        originals[$"clip_{s}.mp4"] = data;
    }
    var ing = new Ingestor(v, null);
    foreach (var f in Directory.GetFiles(inbox))
    {
        var r = ing.Ingest(f);
        Check(r.Error == null && !File.Exists(f), $"ingest {Path.GetFileName(f)} {r.Error}");
    }
    File.WriteAllText(Path.Combine(inbox, "notes.txt"), "x");
    Check(ing.Ingest(Path.Combine(inbox, "notes.txt")).Error != null && File.Exists(Path.Combine(inbox, "notes.txt")), "non-media left in place");

    Check(!v.IsUnlocked, "still locked after ingest");
    Check(v.Unlock(Pw), "unlock with unicode password");
    var items = v.ListItems(e => Check(false, e));
    Check(items.Count == sizes.Length, $"lists {items.Count} items");
    foreach (var it in items)
    {
        using var ds = v.OpenRead(v.MediaPath(it.Id));
        var all = new MemoryStream();
        ds.CopyTo(all);
        Check(all.ToArray().AsSpan().SequenceEqual(originals[it.Meta.Name]), $"decrypt {it.Meta.Name}");
        if (ds.Length > 10)
        {
            // random seeks
            var rnd = new Random(1);
            bool ok = true;
            for (int i = 0; i < 50; i++)
            {
                long off = rnd.NextInt64(ds.Length);
                int len = (int)Math.Min(rnd.Next(1, 3 * Fmt.ChunkSize), ds.Length - off);
                ds.Position = off;
                var buf = new byte[len];
                ds.ReadExactly(buf);
                ok &= buf.AsSpan().SequenceEqual(originals[it.Meta.Name].AsSpan((int)off, len));
            }
            Check(ok, $"seek {it.Meta.Name}");
        }
    }

    // Tamper detection
    var victim = v.MediaPath(items.First(i => i.Meta.Size > Fmt.ChunkSize).Id);
    var bytes = File.ReadAllBytes(victim);
    bytes[^100] ^= 1;
    File.WriteAllBytes(victim, bytes);
    try { using var ds = v.OpenRead(victim); ds.CopyTo(Stream.Null); Check(false, "tamper detected"); }
    catch (CryptographicException) { Check(true, "tamper detected"); }

    // Duplicates
    {
        var dupData = RandomNumberGenerator.GetBytes(5000);
        var same = new byte[5000]; dupData.CopyTo(same, 0); same[^1] ^= 1; // same size, different content
        string F(string n, byte[] d) { var p = Path.Combine(inbox, n); File.WriteAllBytes(p, d); return p; }
        int Count() => v.ListItems().Count;
        var ingU = new Ingestor(v, null) { Hashes = Hashes.Load(v) };
        Check(ingU.Hashes != null, "hash index loads when unlocked");
        int n0 = Count();
        var r1 = ingU.Ingest(F("a.mp4", dupData));
        Check(r1.Error == null && !r1.Duplicate && Count() == n0 + 1, "first copy added");
        var p2 = F("renamed.jpg", dupData);
        var r2 = ingU.Ingest(p2);
        Check(r2.Duplicate && r2.Id == r1.Id && !File.Exists(p2) && Count() == n0 + 1, "renamed copy skipped, original removed");
        var r3 = ingU.Ingest(F("same-size.mp4", same));
        Check(r3.Error == null && !r3.Duplicate && Count() == n0 + 2, "same size, other content added");

        // A copy that arrives while locked is ingested, then removed on the next unlock.
        v.Lock();
        var ingL = new Ingestor(v, null);
        Check(Hashes.Load(v) == null, "no hash index while locked");
        var r4 = ingL.Ingest(F("while-locked.mp4", dupData));
        Check(r4.Error == null && !r4.Duplicate, "locked: copy ingested");
        v.Unlock(Pw);
        var h = Hashes.Load(v)!;
        var removed = h.RemoveDuplicates();
        h.Save();
        Check(removed.Count == 1 && removed[0] == r4.Id && File.Exists(v.MediaPath(r1.Id!)) && Count() == n0 + 2,
            "unlock: newer duplicate removed, older kept");

        // The saved index is read back; a file of a size not in the vault is never hashed.
        var h2 = Hashes.Load(v)!;
        Check(h2.FindDuplicate(5000, () => new MemoryStream(dupData)) == r1.Id, "index reloads and finds the copy");
        bool opened = false;
        Check(h2.FindDuplicate(4321, () => { opened = true; return new MemoryStream(); }) == null && !opened, "unique size: no hashing");
    }

    // Password change
    v.ChangePassword("new");
    v.Lock();
    Check(!Vault.Open(root).Unlock(Pw) && Vault.Open(root).Unlock("new"), "password change");

    if (args.Length == 2 && args[0] == "write") WriteVector(args[1]);
}
finally
{
    Directory.Delete(root, true);
}
Console.WriteLine(fails == 0 ? "ALL PASS" : $"{fails} FAILED");
return fails == 0 ? 0 : 1;

void WriteVector(string dir)
{
    if (Directory.Exists(dir)) Directory.Delete(dir, true);
    var v = Vault.Create(dir, Pw, 10_000);
    var data = new byte[2 * Fmt.ChunkSize + 777];
    for (int i = 0; i < data.Length; i++) data[i] = (byte)(i * 31 + 7);
    var src = Path.Combine(Path.GetTempPath(), "vector.mp4");
    File.WriteAllBytes(src, data);
    var r = new Ingestor(v, null).Ingest(src);
    Check(r.Error == null, "vector written to " + dir);
}

void ReadVector(string dir)
{
    var v = Vault.Open(dir);
    Check(v.Unlock(Pw), "unlock vector vault from other platform");
    var items = v.ListItems(e => Check(false, e));
    Check(items.Count == 1 && items[0].Meta.Name == "vector.mp4", "vector item listed");
    using var ds = v.OpenRead(v.MediaPath(items[0].Id));
    var buf = new MemoryStream();
    ds.CopyTo(buf);
    var d = buf.ToArray();
    bool ok = d.Length == 2 * Fmt.ChunkSize + 777;
    for (int i = 0; ok && i < d.Length; i++) ok = d[i] == (byte)(i * 31 + 7);
    Check(ok, "vector content");
}
