package app.xvault.core

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Constants of vault format v1 — must match SPEC.md and the Windows app. */
object Fmt {
    val MAGIC = "XVB1".toByteArray(Charsets.US_ASCII)
    const val VERSION: Byte = 1
    const val KIND_MEDIA: Byte = 1
    const val KIND_THUMB: Byte = 2
    const val CHUNK_SIZE = 1 shl 20
    const val TAG_LEN = 16
    const val NONCE_LEN = 12
    const val KEY_LEN = 32
    const val POINT_LEN = 65
    const val PBKDF2_ITERATIONS = 600_000
    val PRIVKEY_AAD = "XVault-privkey-v1".toByteArray()
    val FILEKEY_AAD = "XVault-filekey-v1".toByteArray()
    val META_AAD = "XVault-meta-v1".toByteArray()
    val HKDF_INFO = "XVault wrap v1".toByteArray()
}

class AuthException(msg: String) : Exception(msg)

object Crypto {
    private val rng = SecureRandom()

    fun random(n: Int) = ByteArray(n).also { rng.nextBytes(it) }

    /**
     * PBKDF2-HMAC-SHA256 over the UTF-8 password. Hand-rolled on top of the platform HMAC (native on Android)
     * because Android's "PBKDF2WithHmacSHA256" runs in Java and needs tens of seconds for 600 000 rounds.
     * Output is identical to the standard algorithm (and to .NET's Rfc2898DeriveBytes.Pbkdf2).
     */
    fun kek(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val pw = password.toByteArray(Charsets.UTF_8)
        // HMAC keys may not be empty in some providers; an empty password is never accepted by the UI anyway.
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (pw.isEmpty()) ByteArray(1) else pw, "HmacSHA256"))
        pw.fill(0)
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        var u = mac.doFinal()
        val t = u.copyOf()
        for (i in 1 until iterations) {
            u = mac.doFinal(u)
            for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
        }
        u.fill(0)
        return t
    }

    /** AES-256-GCM; returns ciphertext followed by the 16-byte tag (same layout as .NET). */
    fun seal(key: ByteArray, nonce: ByteArray, plain: ByteArray, aad: ByteArray, off: Int = 0, len: Int = plain.size): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(Fmt.TAG_LEN * 8, nonce))
        c.updateAAD(aad)
        return c.doFinal(plain, off, len)
    }

    fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray, off: Int = 0, len: Int = sealed.size): ByteArray {
        try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(Fmt.TAG_LEN * 8, nonce))
            c.updateAAD(aad)
            return c.doFinal(sealed, off, len)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw AuthException("authentication failed")
        }
    }

    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), rng) }.generateKeyPair()

    private val p256: ECParameterSpec by lazy { (newKeyPair().public as ECPublicKey).params }

    fun exportPoint(pub: PublicKey): ByteArray {
        val w = (pub as ECPublicKey).w
        val out = ByteArray(Fmt.POINT_LEN)
        out[0] = 4
        unsigned32(w.affineX).copyInto(out, 1)
        unsigned32(w.affineY).copyInto(out, 33)
        return out
    }

    fun importPoint(b: ByteArray): PublicKey {
        require(b.size == Fmt.POINT_LEN && b[0] == 4.toByte()) { "bad public key" }
        val x = BigInteger(1, b.copyOfRange(1, 33))
        val y = BigInteger(1, b.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), p256))
    }

    fun importPkcs8(b: ByteArray): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(b))

    private fun unsigned32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(32)
        val n = minOf(raw.size, 32)
        System.arraycopy(raw, raw.size - n, out, 32 - n, n)
        return out
    }

    /** ECDH(priv, otherPoint) → HKDF-SHA256(salt = ephPoint‖vaultPoint). */
    fun wrapKey(priv: PrivateKey, otherPoint: ByteArray, ephPoint: ByteArray, vaultPoint: ByteArray): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(importPoint(otherPoint), true)
        val shared = ka.generateSecret()
        return hkdf32(shared, ephPoint + vaultPoint, Fmt.HKDF_INFO).also { shared.fill(0) }
    }

    private fun hkdf32(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(1)
        return mac.doFinal().also { prk.fill(0) }
    }

    fun chunkNonce(prefix: ByteArray, index: Long): ByteArray {
        val n = ByteArray(Fmt.NONCE_LEN)
        prefix.copyInto(n, 0, 0, 8)
        ByteBuffer.wrap(n, 8, 4).order(ByteOrder.BIG_ENDIAN).putInt(index.toInt())
        return n
    }
}
