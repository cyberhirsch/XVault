using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace XVault.Core;

/// <summary>A vault folder. Locked: can only add files. Unlocked: can read them.</summary>
public sealed class Vault : IDisposable
{
    public string Root { get; }
    public string ObjectsDir => Path.Combine(Root, "objects");
    public byte[] PublicKey { get; }
    readonly JsonObject _json;
    ECDiffieHellman? _priv;

    public bool IsUnlocked => _priv != null;
    public static string HeaderPath(string root) => Path.Combine(root, "vault.json");
    public static bool Exists(string root) => File.Exists(HeaderPath(root));

    Vault(string root, JsonObject json)
    {
        Root = root;
        _json = json;
        PublicKey = Convert.FromBase64String((string)json["publicKey"]!);
        Directory.CreateDirectory(ObjectsDir);
    }

    public static Vault Open(string root)
    {
        var json = JsonNode.Parse(File.ReadAllText(HeaderPath(root)))!.AsObject();
        if ((string?)json["format"] != "xvault" || (int?)json["version"] != 1)
            throw new InvalidDataException("Not an XVault v1 vault: " + root);
        return new Vault(root, json);
    }

    public static Vault Create(string root, string password, int iterations = Fmt.Pbkdf2Iterations)
    {
        if (Exists(root)) throw new IOException("A vault already exists in " + root);
        Directory.CreateDirectory(root);
        using var kp = Crypto.NewKeyPair();
        var json = new JsonObject
        {
            ["format"] = "xvault",
            ["version"] = 1,
            ["kdf"] = "pbkdf2-sha256",
            ["publicKey"] = Convert.ToBase64String(Crypto.ExportPoint(kp)),
        };
        SetPrivateKey(json, kp.ExportPkcs8PrivateKey(), password, iterations);
        WriteAtomic(HeaderPath(root), json.ToJsonString(new JsonSerializerOptions { WriteIndented = true }));
        var v = new Vault(root, json);
        v.Unlock(password);
        return v;
    }

    static void SetPrivateKey(JsonObject json, byte[] pkcs8, string password, int iterations)
    {
        var salt = Crypto.Random(16);
        var nonce = Crypto.Random(Fmt.NonceLen);
        var kek = Crypto.Kek(password, salt, iterations);
        json["iterations"] = iterations;
        json["salt"] = Convert.ToBase64String(salt);
        json["privateKey"] = new JsonObject
        {
            ["nonce"] = Convert.ToBase64String(nonce),
            ["data"] = Convert.ToBase64String(Crypto.Seal(kek, nonce, pkcs8, Fmt.PrivKeyAad)),
        };
        CryptographicOperations.ZeroMemory(kek);
    }

    /// <summary>Returns false on a wrong password.</summary>
    public bool Unlock(string password)
    {
        var salt = Convert.FromBase64String((string)_json["salt"]!);
        int iters = (int)_json["iterations"]!;
        var pk = _json["privateKey"]!;
        var kek = Crypto.Kek(password, salt, iters);
        try
        {
            var pkcs8 = Crypto.Open(kek, Convert.FromBase64String((string)pk["nonce"]!),
                Convert.FromBase64String((string)pk["data"]!), Fmt.PrivKeyAad);
            var k = ECDiffieHellman.Create();
            k.ImportPkcs8PrivateKey(pkcs8, out _);
            CryptographicOperations.ZeroMemory(pkcs8);
            lock (_sync)
            {
                _priv?.Dispose();
                _priv = k;
            }
            return true;
        }
        catch (CryptographicException) { return false; }
        finally { CryptographicOperations.ZeroMemory(kek); }
    }

    public void ChangePassword(string newPassword)
    {
        byte[] pkcs8;
        lock (_sync) pkcs8 = (_priv ?? throw new InvalidOperationException("Vault is locked")).ExportPkcs8PrivateKey();
        SetPrivateKey(_json, pkcs8, newPassword, Fmt.Pbkdf2Iterations);
        CryptographicOperations.ZeroMemory(pkcs8);
        WriteAtomic(HeaderPath(Root), _json.ToJsonString(new JsonSerializerOptions { WriteIndented = true }));
    }

    public void Lock()
    {
        lock (_sync)
        {
            _priv?.Dispose();
            _priv = null;
        }
    }

    readonly object _sync = new();

    public byte[] UnwrapFileKey(BlobHeader h)
    {
        byte[] wk;
        lock (_sync)
        {
            var priv = _priv ?? throw new InvalidOperationException("Vault is locked");
            wk = Crypto.WrapKey(priv, h.EphPub, h.EphPub, PublicKey);
        }
        try { return Crypto.Open(wk, h.WrapNonce, h.WrappedKey, Fmt.FileKeyAad); }
        finally { CryptographicOperations.ZeroMemory(wk); }
    }

    public string MediaPath(string id) => Path.Combine(ObjectsDir, id + ".xvm");
    public string ThumbPath(string id) => Path.Combine(ObjectsDir, id + ".xvt");

    /// <summary>Reads every item's metadata. Requires unlocked. Unreadable blobs are reported, not thrown.</summary>
    public List<VaultItem> ListItems(Action<string>? onError = null)
    {
        var list = new List<VaultItem>();
        foreach (var f in Directory.EnumerateFiles(ObjectsDir, "*.xvm"))
        {
            if (!f.EndsWith(".xvm", StringComparison.OrdinalIgnoreCase)) continue;
            try { list.Add(ReadItem(Path.GetFileNameWithoutExtension(f))); }
            catch (Exception e) { onError?.Invoke($"{Path.GetFileName(f)}: {e.Message}"); }
        }
        list.Sort((a, b) => b.Meta.Added.CompareTo(a.Meta.Added));
        return list;
    }

    /// <summary>Reads one item's metadata. Requires unlocked.</summary>
    public VaultItem ReadItem(string id)
    {
        using var fs = File.OpenRead(MediaPath(id));
        var h = BlobHeader.Read(fs);
        var key = UnwrapFileKey(h);
        try { return new VaultItem(id, h.DecryptMeta(key), File.Exists(ThumbPath(id))); }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    /// <summary>Opens a seekable plaintext stream over a blob. Requires unlocked.</summary>
    public DecryptStream OpenRead(string path)
    {
        var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 1 << 16, FileOptions.RandomAccess);
        try
        {
            var h = BlobHeader.Read(fs);
            return new DecryptStream(fs, h, UnwrapFileKey(h));
        }
        catch { fs.Dispose(); throw; }
    }

    public void Delete(string id)
    {
        File.Delete(MediaPath(id));
        if (File.Exists(ThumbPath(id))) File.Delete(ThumbPath(id));
    }

    static void WriteAtomic(string path, string text)
    {
        var tmp = path + ".tmp";
        File.WriteAllText(tmp, text);
        File.Move(tmp, path, true);
    }

    public void Dispose() => Lock();
}

public sealed record VaultItem(string Id, ItemMeta Meta, bool HasThumb);
