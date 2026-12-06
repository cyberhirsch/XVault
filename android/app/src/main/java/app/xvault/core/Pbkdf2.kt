package app.xvault.core

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * PBKDF2-HMAC-SHA256 with a 32-byte output, optimised for many iterations: the HMAC inner/outer key states
 * are hashed once, then each iteration is exactly two SHA-256 block compressions on int arrays with no
 * allocation. Android's built-in PBKDF2 and per-call HMAC both take well over 10 s for 600 000 rounds.
 * Same result as the standard algorithm (verified against the JDK in KdfTest).
 */
object Pbkdf2 {
    private val K = intArrayOf(
        0x428a2f98L.toInt(), 0x71374491L.toInt(), 0xb5c0fbcfL.toInt(), 0xe9b5dba5L.toInt(), 0x3956c25bL.toInt(), 0x59f111f1L.toInt(), 0x923f82a4L.toInt(), 0xab1c5ed5L.toInt(),
        0xd807aa98L.toInt(), 0x12835b01L.toInt(), 0x243185beL.toInt(), 0x550c7dc3L.toInt(), 0x72be5d74L.toInt(), 0x80deb1feL.toInt(), 0x9bdc06a7L.toInt(), 0xc19bf174L.toInt(),
        0xe49b69c1L.toInt(), 0xefbe4786L.toInt(), 0x0fc19dc6L.toInt(), 0x240ca1ccL.toInt(), 0x2de92c6fL.toInt(), 0x4a7484aaL.toInt(), 0x5cb0a9dcL.toInt(), 0x76f988daL.toInt(),
        0x983e5152L.toInt(), 0xa831c66dL.toInt(), 0xb00327c8L.toInt(), 0xbf597fc7L.toInt(), 0xc6e00bf3L.toInt(), 0xd5a79147L.toInt(), 0x06ca6351L.toInt(), 0x14292967L.toInt(),
        0x27b70a85L.toInt(), 0x2e1b2138L.toInt(), 0x4d2c6dfcL.toInt(), 0x53380d13L.toInt(), 0x650a7354L.toInt(), 0x766a0abbL.toInt(), 0x81c2c92eL.toInt(), 0x92722c85L.toInt(),
        0xa2bfe8a1L.toInt(), 0xa81a664bL.toInt(), 0xc24b8b70L.toInt(), 0xc76c51a3L.toInt(), 0xd192e819L.toInt(), 0xd6990624L.toInt(), 0xf40e3585L.toInt(), 0x106aa070L.toInt(),
        0x19a4c116L.toInt(), 0x1e376c08L.toInt(), 0x2748774cL.toInt(), 0x34b0bcb5L.toInt(), 0x391c0cb3L.toInt(), 0x4ed8aa4aL.toInt(), 0x5b9cca4fL.toInt(), 0x682e6ff3L.toInt(),
        0x748f82eeL.toInt(), 0x78a5636fL.toInt(), 0x84c87814L.toInt(), 0x8cc70208L.toInt(), 0x90befffaL.toInt(), 0xa4506cebL.toInt(), 0xbef9a3f7L.toInt(), 0xc67178f2L.toInt(),
    )
    private val IV = intArrayOf(
        0x6a09e667L.toInt(), 0xbb67ae85L.toInt(), 0x3c6ef372L.toInt(), 0xa54ff53aL.toInt(), 0x510e527fL.toInt(), 0x9b05688cL.toInt(), 0x1f83d9abL.toInt(), 0x5be0cd19L.toInt(),
    )

    /** Compresses one 64-byte block (as 16 big-endian words in w[0..15]) into [s]. Uses w[16..63] as scratch. */
    private fun compress(s: IntArray, w: IntArray) {
        for (t in 16 until 64) {
            val x = w[t - 15]; val y = w[t - 2]
            val s0 = Integer.rotateRight(x, 7) xor Integer.rotateRight(x, 18) xor (x ushr 3)
            val s1 = Integer.rotateRight(y, 17) xor Integer.rotateRight(y, 19) xor (y ushr 10)
            w[t] = w[t - 16] + s0 + w[t - 7] + s1
        }
        var a = s[0]; var b = s[1]; var c = s[2]; var d = s[3]
        var e = s[4]; var f = s[5]; var g = s[6]; var h = s[7]
        for (t in 0 until 64) {
            val t1 = h + (Integer.rotateRight(e, 6) xor Integer.rotateRight(e, 11) xor Integer.rotateRight(e, 25)) +
                ((e and f) xor (e.inv() and g)) + K[t] + w[t]
            val t2 = (Integer.rotateRight(a, 2) xor Integer.rotateRight(a, 13) xor Integer.rotateRight(a, 22)) +
                ((a and b) xor (a and c) xor (b and c))
            h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
        }
        s[0] += a; s[1] += b; s[2] += c; s[3] += d; s[4] += e; s[5] += f; s[6] += g; s[7] += h
    }

    private fun padState(key: ByteArray, pad: Int): IntArray {
        val w = IntArray(64)
        for (i in 0 until 16) {
            var v = 0
            for (j in 0 until 4) {
                val idx = i * 4 + j
                val kb = if (idx < key.size) key[idx].toInt() and 0xff else 0
                v = (v shl 8) or (kb xor pad)
            }
            w[i] = v
        }
        return IV.copyOf().also { compress(it, w) }
    }

    fun derive(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        require(iterations >= 1)
        val key = if (password.size > 64) MessageDigest.getInstance("SHA-256").digest(password) else password
        val inner = padState(key, 0x36)
        val outer = padState(key, 0x5c)

        // U1 = HMAC(P, salt || INT(1)) — one call, salt has arbitrary length.
        require(password.isNotEmpty()) { "empty password" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        mac.update(salt); mac.update(byteArrayOf(0, 0, 0, 1))
        val u1 = mac.doFinal()

        val u = IntArray(8) { i -> ((u1[i * 4].toInt() and 0xff) shl 24) or ((u1[i * 4 + 1].toInt() and 0xff) shl 16) or
            ((u1[i * 4 + 2].toInt() and 0xff) shl 8) or (u1[i * 4 + 3].toInt() and 0xff) }
        u1.fill(0)
        val t = u.copyOf()
        val w = IntArray(64)
        val st = IntArray(8)
        repeat(iterations - 1) {
            // inner hash: H((K^ipad) || U), message = 32 bytes after the 64-byte key block → total 96 bytes = 768 bits
            System.arraycopy(inner, 0, st, 0, 8)
            System.arraycopy(u, 0, w, 0, 8)
            w[8] = Int.MIN_VALUE; w[9] = 0; w[10] = 0; w[11] = 0; w[12] = 0; w[13] = 0; w[14] = 0; w[15] = 768
            compress(st, w)
            // outer hash: H((K^opad) || inner)
            System.arraycopy(st, 0, w, 0, 8)
            System.arraycopy(outer, 0, st, 0, 8)
            w[8] = Int.MIN_VALUE; w[9] = 0; w[10] = 0; w[11] = 0; w[12] = 0; w[13] = 0; w[14] = 0; w[15] = 768
            compress(st, w)
            for (i in 0 until 8) { u[i] = st[i]; t[i] = t[i] xor st[i] }
        }
        val out = ByteArray(32)
        for (i in 0 until 8) {
            out[i * 4] = (t[i] ushr 24).toByte(); out[i * 4 + 1] = (t[i] ushr 16).toByte()
            out[i * 4 + 2] = (t[i] ushr 8).toByte(); out[i * 4 + 3] = t[i].toByte()
        }
        u.fill(0); t.fill(0); w.fill(0); st.fill(0); inner.fill(0); outer.fill(0)
        return out
    }
}
