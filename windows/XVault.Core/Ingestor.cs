using System.Security.Cryptography;

namespace XVault.Core;

public interface IThumbnailer
{
    /// <summary>Returns JPEG bytes of a small preview, or null.</summary>
    byte[]? MakeJpeg(string path, string type);
}

public static class MediaTypes
{
    static readonly Dictionary<string, (string Type, string Mime)> Map = new(StringComparer.OrdinalIgnoreCase)
    {
        [".jpg"] = ("image", "image/jpeg"), [".jpeg"] = ("image", "image/jpeg"), [".png"] = ("image", "image/png"),
        [".gif"] = ("image", "image/gif"), [".bmp"] = ("image", "image/bmp"), [".webp"] = ("image", "image/webp"),
        [".heic"] = ("image", "image/heic"), [".heif"] = ("image", "image/heif"), [".tif"] = ("image", "image/tiff"),
        [".tiff"] = ("image", "image/tiff"),
        [".mp4"] = ("video", "video/mp4"), [".m4v"] = ("video", "video/mp4"), [".mov"] = ("video", "video/quicktime"),
        [".mkv"] = ("video", "video/x-matroska"), [".webm"] = ("video", "video/webm"), [".avi"] = ("video", "video/x-msvideo"),
        [".wmv"] = ("video", "video/x-ms-wmv"), [".flv"] = ("video", "video/x-flv"), [".mpg"] = ("video", "video/mpeg"),
        [".mpeg"] = ("video", "video/mpeg"), [".3gp"] = ("video", "video/3gpp"), [".ts"] = ("video", "video/mp2t"),
        [".mts"] = ("video", "video/mp2t"), [".m2ts"] = ("video", "video/mp2t"),
    };

    public static (string Type, string Mime)? Of(string path) =>
        Map.TryGetValue(Path.GetExtension(path), out var t) ? t : null;

    /// <summary>Temp/partial/hidden files that must never be ingested.</summary>
    public static bool IsIgnored(string path)
    {
        var name = Path.GetFileName(path);
        if (name.StartsWith('.') || name.StartsWith("~$")) return true;
        var ext = Path.GetExtension(name).ToLowerInvariant();
        return ext is ".tmp" or ".part" or ".crdownload" or ".partial" or ".download" or ".!qb" or ".opdownload";
    }
}

/// <summary>Duplicate: the content was already in the vault (as <c>Id</c>); nothing was added and the original was removed.</summary>
public sealed record IngestResult(string Source, string? Id, string? Error, bool Busy = false, bool Duplicate = false);

public sealed class Ingestor(Vault vault, IThumbnailer? thumbs)
{
    /// <summary>Set while the vault is unlocked: enables the duplicate check. Null while locked.</summary>
    public volatile Hashes? Hashes;

    /// <summary>Encrypts one file into the vault, verifies it, then deletes the original.</summary>
    public IngestResult Ingest(string path)
    {
        var kind = MediaTypes.Of(path);
        if (kind == null) return new IngestResult(path, null, "not a media file");
        var hashes = Hashes;
        if (hashes != null)
        {
            try
            {
                var dup = hashes.FindDuplicate(new FileInfo(path).Length, () =>
                    new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.None, 1 << 20, FileOptions.SequentialScan));
                if (dup != null)
                {
                    File.Delete(path);
                    return new IngestResult(path, dup, null, Duplicate: true);
                }
            }
            catch (IOException e) when ((e.HResult & 0xFFFF) is 32 or 33)
            {
                return new IngestResult(path, null, e.Message, true); // still being written
            }
            catch { /* no check this time: ingest normally */ }
        }
        var id = Convert.ToHexString(Crypto.Random(16)).ToLowerInvariant();
        var dst = vault.MediaPath(id);
        var tmp = dst + ".tmp";
        byte[]? key = null;
        try
        {
            var fi = new FileInfo(path);
            var meta = new ItemMeta
            {
                Name = fi.Name,
                Mime = kind.Value.Mime,
                Type = kind.Value.Type,
                Size = fi.Length,
                Added = DateTime.UtcNow,
                Modified = fi.LastWriteTimeUtc,
            };
            byte[] hash;
            // FileShare.None: fails while another program still writes the file.
            using (var src = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.None, 1 << 20, FileOptions.SequentialScan))
            using (var outp = new FileStream(tmp, FileMode.CreateNew, FileAccess.Write, FileShare.None, 1 << 20))
            {
                (key, hash) = BlobWriter.Write(src, src.Length, outp, vault.PublicKey, Fmt.KindMedia, meta);
                outp.Flush(true);
            }
            var check = BlobWriter.HashPlain(tmp, key);
            if (!CryptographicOperations.FixedTimeEquals(check, hash))
                throw new IOException("verification failed: encrypted copy does not match the original");
            File.Move(tmp, dst);
            if (hashes != null) try { hashes.Added(id, meta.Size, hash, meta.Added); hashes.Save(); } catch { }

            try
            {
                var jpg = thumbs?.MakeJpeg(path, kind.Value.Type);
                if (jpg != null) WriteThumb(id, jpg);
            }
            catch { /* thumbnail is optional */ }

            File.Delete(path);
            return new IngestResult(path, id, null);
        }
        catch (Exception e)
        {
            try { File.Delete(tmp); } catch { }
            int code = e.HResult & 0xFFFF;
            bool busy = e is IOException && (code == 32 || code == 33); // sharing / lock violation: still being written
            return new IngestResult(path, null, e.Message, busy);
        }
        finally
        {
            if (key != null) CryptographicOperations.ZeroMemory(key);
        }
    }

    public void WriteThumb(string id, byte[] jpeg)
    {
        var path = vault.ThumbPath(id);
        var tmp = path + ".tmp";
        using (var ms = new MemoryStream(jpeg))
        using (var outp = File.Create(tmp))
        {
            var (k, _) = BlobWriter.Write(ms, jpeg.Length, outp, vault.PublicKey, Fmt.KindThumb, new ItemMeta { Of = id, Type = "thumb", Mime = "image/jpeg" });
            CryptographicOperations.ZeroMemory(k);
            outp.Flush(true);
        }
        File.Move(tmp, path, true);
    }

    /// <summary>Deletes leftover *.tmp blobs from an interrupted ingest.</summary>
    public static void CleanTemp(Vault v)
    {
        foreach (var f in Directory.EnumerateFiles(v.ObjectsDir, "*.tmp"))
            try { File.Delete(f); } catch { }
    }
}
