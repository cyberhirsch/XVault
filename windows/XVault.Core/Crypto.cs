using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace XVault.Core;

/// <summary>Constants and primitives of vault format v1 (see SPEC.md).</summary>
public static class Fmt
{
    public static readonly byte[] Magic = "XVB1"u8.ToArray();
    public const byte Version = 1;
    public const byte KindMedia = 1, KindThumb = 2, KindIndex = 3;
    public const int ChunkSize = 1 << 20;
    public const int TagLen = 16, NonceLen = 12, KeyLen = 32, PointLen = 65;
    public const int Pbkdf2Iterations = 600_000;
    public static readonly byte[] PrivKeyAad = "XVault-privkey-v1"u8.ToArray();
    public static readonly byte[] FileKeyAad = "XVault-filekey-v1"u8.ToArray();
    public static readonly byte[] MetaAad = "XVault-meta-v1"u8.ToArray();
    public static readonly byte[] HkdfInfo = "XVault wrap v1"u8.ToArray();
}

public static class Crypto
{
    public static byte[] Random(int n) => RandomNumberGenerator.GetBytes(n);

    public static byte[] Kek(string password, byte[] salt, int iterations) =>
        Rfc2898DeriveBytes.Pbkdf2(Encoding.UTF8.GetBytes(password), salt, iterations, HashAlgorithmName.SHA256, Fmt.KeyLen);

    public static byte[] Seal(byte[] key, byte[] nonce, ReadOnlySpan<byte> plain, ReadOnlySpan<byte> aad)
    {
        var outp = new byte[plain.Length + Fmt.TagLen];
        using var g = new AesGcm(key, Fmt.TagLen);
        g.Encrypt(nonce, plain, outp.AsSpan(0, plain.Length), outp.AsSpan(plain.Length), aad);
        return outp;
    }

    /// <summary>Throws CryptographicException when the tag does not verify.</summary>
    public static byte[] Open(byte[] key, byte[] nonce, ReadOnlySpan<byte> sealedData, ReadOnlySpan<byte> aad)
    {
        if (sealedData.Length < Fmt.TagLen) throw new CryptographicException("ciphertext too short");
        int n = sealedData.Length - Fmt.TagLen;
        var plain = new byte[n];
        using var g = new AesGcm(key, Fmt.TagLen);
        g.Decrypt(nonce, sealedData[..n], sealedData[n..], plain, aad);
        return plain;
    }

    public static ECDiffieHellman NewKeyPair() => ECDiffieHellman.Create(ECCurve.NamedCurves.nistP256);

    public static byte[] ExportPoint(ECDiffieHellman k)
    {
        var p = k.ExportParameters(false);
        var b = new byte[Fmt.PointLen];
        b[0] = 4;
        Pad32(p.Q.X!).CopyTo(b, 1);
        Pad32(p.Q.Y!).CopyTo(b, 33);
        return b;
    }

    public static ECDiffieHellman ImportPoint(byte[] point)
    {
        if (point.Length != Fmt.PointLen || point[0] != 4) throw new CryptographicException("bad public key");
        return ECDiffieHellman.Create(new ECParameters
        {
            Curve = ECCurve.NamedCurves.nistP256,
            Q = new ECPoint { X = point[1..33], Y = point[33..65] },
        });
    }

    static byte[] Pad32(byte[] v)
    {
        if (v.Length == 32) return v;
        var r = new byte[32];
        v.CopyTo(r, 32 - v.Length);
        return r;
    }

    public static byte[] WrapKey(ECDiffieHellman priv, byte[] otherPoint, byte[] ephPoint, byte[] vaultPoint)
    {
        using var other = ImportPoint(otherPoint);
        var shared = priv.DeriveRawSecretAgreement(other.PublicKey);
        var salt = new byte[ephPoint.Length + vaultPoint.Length];
        ephPoint.CopyTo(salt, 0);
        vaultPoint.CopyTo(salt, ephPoint.Length);
        return HKDF.DeriveKey(HashAlgorithmName.SHA256, shared, Fmt.KeyLen, salt, Fmt.HkdfInfo);
    }

    public static byte[] ChunkNonce(byte[] prefix, uint index)
    {
        var n = new byte[Fmt.NonceLen];
        prefix.CopyTo(n, 0);
        BinaryPrimitives.WriteUInt32BigEndian(n.AsSpan(8), index);
        return n;
    }
}
