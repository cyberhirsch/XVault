using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace XVault.Core;

public sealed class ItemMeta
{
    [JsonPropertyName("name")] public string Name { get; set; } = "";
    [JsonPropertyName("mime")] public string Mime { get; set; } = "application/octet-stream";
    [JsonPropertyName("type")] public string Type { get; set; } = "";
    [JsonPropertyName("size")] public long Size { get; set; }
    [JsonPropertyName("added")] public DateTime Added { get; set; }
    [JsonPropertyName("modified")] public DateTime? Modified { get; set; }
    [JsonPropertyName("of")] public string? Of { get; set; }

    [JsonIgnore] public bool IsVideo => Type == "video";
    [JsonIgnore] public bool IsImage => Type == "image";

    static readonly JsonSerializerOptions Opts = new() { DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull };
    public byte[] ToJson() => JsonSerializer.SerializeToUtf8Bytes(this, Opts);
    public static ItemMeta FromJson(byte[] b) => JsonSerializer.Deserialize<ItemMeta>(b, Opts) ?? new ItemMeta();
}

public sealed class BlobHeader
{
    public byte Kind;
    public int ChunkSize;
    public long Length;
    public byte[] NoncePrefix = [];
    public byte[] EphPub = [];
    public byte[] WrapNonce = [];
    public byte[] WrappedKey = [];
    public byte[] MetaCt = [];
    public int HeaderLen;
    public byte[] Aad = [];

    public long ChunkCount => Length == 0 ? 0 : (Length + ChunkSize - 1) / ChunkSize;
    public byte[] MetaNonce => Crypto.ChunkNonce(NoncePrefix, 0xFFFFFFFF);

    public ItemMeta DecryptMeta(byte[] fileKey) => ItemMeta.FromJson(Crypto.Open(fileKey, MetaNonce, MetaCt, Fmt.MetaAad));

    public byte[] Serialize()
    {
        var ms = new MemoryStream();
        Span<byte> b8 = stackalloc byte[8];
        ms.Write(Fmt.Magic);
        ms.WriteByte(Fmt.Version);
        ms.WriteByte(Kind);
        ms.Write([0, 0]);
        BinaryPrimitives.WriteInt32LittleEndian(b8, ChunkSize); ms.Write(b8[..4]);
        BinaryPrimitives.WriteInt64LittleEndian(b8, Length); ms.Write(b8);
        ms.Write(NoncePrefix);
        BinaryPrimitives.WriteUInt16LittleEndian(b8, (ushort)EphPub.Length); ms.Write(b8[..2]);
        ms.Write(EphPub);
        ms.Write(WrapNonce);
        ms.Write(WrappedKey);
        BinaryPrimitives.WriteInt32LittleEndian(b8, MetaCt.Length); ms.Write(b8[..4]);
        ms.Write(MetaCt);
        return ms.ToArray();
    }

    public static BlobHeader Read(Stream s)
    {
        var raw = new MemoryStream();
        byte[] Take(int n)
        {
            var b = new byte[n];
            s.ReadExactly(b);
            raw.Write(b);
            return b;
        }
        var fixedPart = Take(30);
        if (!fixedPart.AsSpan(0, 4).SequenceEqual(Fmt.Magic)) throw new InvalidDataException("not an XVault blob");
        if (fixedPart[4] != Fmt.Version) throw new InvalidDataException("unsupported blob version " + fixedPart[4]);
        var h = new BlobHeader
        {
            Kind = fixedPart[5],
            ChunkSize = BinaryPrimitives.ReadInt32LittleEndian(fixedPart.AsSpan(8)),
            Length = BinaryPrimitives.ReadInt64LittleEndian(fixedPart.AsSpan(12)),
            NoncePrefix = fixedPart[20..28],
        };
        int ephLen = BinaryPrimitives.ReadUInt16LittleEndian(fixedPart.AsSpan(28));
        if (ephLen != Fmt.PointLen || h.ChunkSize <= 0 || h.ChunkSize > 64 << 20 || h.Length < 0)
            throw new InvalidDataException("corrupt blob header");
        h.EphPub = Take(ephLen);
        h.WrapNonce = Take(Fmt.NonceLen);
        h.WrappedKey = Take(Fmt.KeyLen + Fmt.TagLen);
        int metaLen = BinaryPrimitives.ReadInt32LittleEndian(Take(4));
        if (metaLen < Fmt.TagLen || metaLen > 1 << 20) throw new InvalidDataException("corrupt blob meta");
        h.MetaCt = Take(metaLen);
        h.HeaderLen = (int)raw.Length;
        h.Aad = SHA256.HashData(raw.ToArray());
        return h;
    }
}

public static class BlobWriter
{
    /// <summary>
    /// Encrypts <paramref name="src"/> (read to its end) into <paramref name="dst"/> for the vault public key.
    /// Returns the file key (caller verifies, then zeroes it) and the SHA-256 of the plaintext.
    /// </summary>
    public static (byte[] FileKey, byte[] PlainHash) Write(Stream src, long length, Stream dst, byte[] vaultPub,
        byte kind, ItemMeta meta, int chunkSize = Fmt.ChunkSize)
    {
        var fileKey = Crypto.Random(Fmt.KeyLen);
        using var eph = Crypto.NewKeyPair();
        var ephPub = Crypto.ExportPoint(eph);
        var wk = Crypto.WrapKey(eph, vaultPub, ephPub, vaultPub);
        var h = new BlobHeader
        {
            Kind = kind,
            ChunkSize = chunkSize,
            Length = length,
            NoncePrefix = Crypto.Random(8),
            EphPub = ephPub,
            WrapNonce = Crypto.Random(Fmt.NonceLen),
        };
        h.WrappedKey = Crypto.Seal(wk, h.WrapNonce, fileKey, Fmt.FileKeyAad);
        CryptographicOperations.ZeroMemory(wk);
        h.MetaCt = Crypto.Seal(fileKey, h.MetaNonce, meta.ToJson(), Fmt.MetaAad);
        var hdr = h.Serialize();
        dst.Write(hdr);
        var aad = SHA256.HashData(hdr);

        using var sha = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
        using var gcm = new AesGcm(fileKey, Fmt.TagLen);
        var plain = new byte[chunkSize];
        var ct = new byte[chunkSize];
        var tag = new byte[Fmt.TagLen];
        long done = 0;
        uint idx = 0;
        while (done < length)
        {
            int want = (int)Math.Min(chunkSize, length - done);
            src.ReadExactly(plain, 0, want);
            sha.AppendData(plain, 0, want);
            gcm.Encrypt(Crypto.ChunkNonce(h.NoncePrefix, idx), plain.AsSpan(0, want), ct.AsSpan(0, want), tag, aad);
            dst.Write(ct, 0, want);
            dst.Write(tag);
            done += want;
            idx++;
        }
        if (src.ReadByte() != -1) throw new IOException("source grew while encrypting");
        return (fileKey, sha.GetHashAndReset());
    }

    /// <summary>Decrypts a blob with a known file key and returns the plaintext SHA-256.</summary>
    public static byte[] HashPlain(string blobPath, byte[] fileKey)
    {
        using var fs = new FileStream(blobPath, FileMode.Open, FileAccess.Read, FileShare.Read, 1 << 20, FileOptions.SequentialScan);
        var h = BlobHeader.Read(fs);
        using var ds = new DecryptStream(fs, h, (byte[])fileKey.Clone());
        return SHA256.HashData(ds);
    }
}

/// <summary>Read-only, seekable plaintext view of a blob. Owns the underlying stream and key.</summary>
public sealed class DecryptStream : Stream
{
    readonly Stream _src;
    readonly BlobHeader _h;
    readonly byte[] _key;
    readonly AesGcm _gcm;
    readonly byte[] _ct;
    readonly byte[] _buf;
    long _bufChunk = -1;
    int _bufLen;
    long _pos;

    public BlobHeader Header => _h;

    public DecryptStream(Stream src, BlobHeader h, byte[] fileKey)
    {
        _src = src;
        _h = h;
        _key = fileKey;
        _gcm = new AesGcm(fileKey, Fmt.TagLen);
        _ct = new byte[h.ChunkSize + Fmt.TagLen];
        _buf = new byte[h.ChunkSize];
    }

    public ItemMeta Meta => _h.DecryptMeta(_key);

    void Load(long chunk)
    {
        if (chunk == _bufChunk) return;
        long start = chunk * _h.ChunkSize;
        int n = (int)Math.Min(_h.ChunkSize, _h.Length - start);
        _src.Position = _h.HeaderLen + chunk * (long)(_h.ChunkSize + Fmt.TagLen);
        _src.ReadExactly(_ct, 0, n + Fmt.TagLen);
        _bufChunk = -1;
        _gcm.Decrypt(Crypto.ChunkNonce(_h.NoncePrefix, (uint)chunk), _ct.AsSpan(0, n), _ct.AsSpan(n, Fmt.TagLen),
            _buf.AsSpan(0, n), _h.Aad);
        _bufChunk = chunk;
        _bufLen = n;
    }

    public override int Read(byte[] buffer, int offset, int count) => Read(buffer.AsSpan(offset, count));

    public override int Read(Span<byte> buffer)
    {
        if (_pos >= _h.Length || buffer.Length == 0) return 0;
        long chunk = _pos / _h.ChunkSize;
        Load(chunk);
        int inChunk = (int)(_pos - chunk * _h.ChunkSize);
        int n = Math.Min(buffer.Length, _bufLen - inChunk);
        _buf.AsSpan(inChunk, n).CopyTo(buffer);
        _pos += n;
        return n;
    }

    public override long Seek(long offset, SeekOrigin origin)
    {
        long p = origin switch
        {
            SeekOrigin.Begin => offset,
            SeekOrigin.Current => _pos + offset,
            _ => _h.Length + offset,
        };
        if (p < 0) throw new IOException("seek before start");
        _pos = p;
        return p;
    }

    public override bool CanRead => true;
    public override bool CanSeek => true;
    public override bool CanWrite => false;
    public override long Length => _h.Length;
    public override long Position { get => _pos; set => Seek(value, SeekOrigin.Begin); }
    public override void Flush() { }
    public override void SetLength(long value) => throw new NotSupportedException();
    public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _gcm.Dispose();
            _src.Dispose();
            CryptographicOperations.ZeroMemory(_key);
            CryptographicOperations.ZeroMemory(_buf);
        }
        base.Dispose(disposing);
    }
}
